package com.wanafpay.backend.developer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class MerchantDeveloperService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String CREDENTIAL_FIELDS = "id, merchant_id, environment, scope, created_by, created_at, revoked_at";
    private static final String ACCESS_FIELDS = "merchant_id, status, requested_by, requested_at, decided_by, decided_at";
    private final JdbcClient jdbc;

    public MerchantDeveloperService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<Credential> credentials(UUID id, String actor) {
        String role = developerRole(id, actor);
        return jdbc.sql("SELECT " + CREDENTIAL_FIELDS + """
                FROM merchant_api_credentials WHERE merchant_id=:id
                    AND (:role='OWNER' OR environment='SANDBOX') ORDER BY created_at DESC, id DESC LIMIT 50
                """).param("id", id).param("role", role).query(Credential.class).list();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssuedCredential issue(UUID id, KeyEnvironment environment, Scope scope, String actor) {
        lockMerchant(id);
        String role = developerRole(id, actor);
        if (environment == null || scope == null) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_CREDENTIAL_REQUEST", "Choose a key environment and scope.");
        }
        if (environment == KeyEnvironment.LIVE) {
            if (!role.equals("OWNER")) {
                throw problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED", "Only the owner can manage live credentials.");
            }
            requireKyb(id);
            if (accessRecord(id).status() != AccessStatus.APPROVED) {
                throw problem(HttpStatus.CONFLICT, "LIVE_ACCESS_APPROVAL_REQUIRED", "The live application must be approved first.");
            }
        }

        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        String key = (environment == KeyEnvironment.SANDBOX ? "wp_test_" : "wp_live_")
                + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        Credential saved = jdbc.sql("""
                INSERT INTO merchant_api_credentials (id, merchant_id, environment, scope, secret_hash, created_by)
                VALUES (:id, :merchant, :environment, :scope, :hash, :actor)
                RETURNING
                """ + CREDENTIAL_FIELDS).param("id", UUID.randomUUID()).param("merchant", id)
                .param("environment", environment.name()).param("scope", scope.name()).param("hash", hash(key))
                .param("actor", actor).query(Credential.class).single();
        return new IssuedCredential(saved, key);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Credential revoke(UUID id, UUID credentialId, String actor) {
        lockMerchant(id);
        String role = developerRole(id, actor);
        return jdbc.sql("""
                UPDATE merchant_api_credentials SET revoked_at=COALESCE(revoked_at,clock_timestamp())
                WHERE merchant_id=:merchant AND id=:id AND (:role='OWNER' OR environment='SANDBOX') RETURNING
                """ + CREDENTIAL_FIELDS).param("merchant", id).param("id", credentialId).param("role", role)
                .query(Credential.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "API_CREDENTIAL_NOT_FOUND", "The credential does not exist."));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LiveAccess requestLive(UUID id, String actor) {
        lockMerchant(id);
        requireOwner(id, actor);
        requireKyb(id);
        jdbc.sql("""
                INSERT INTO merchant_live_access (merchant_id, requested_by) VALUES (:id, :actor)
                ON CONFLICT (merchant_id) DO NOTHING
                """).param("id", id).param("actor", actor).update();
        return accessRecord(id);
    }

    @Transactional(readOnly = true)
    public LiveAccess live(UUID id, String actor, boolean admin) {
        if (!admin) {
            requireOwner(id, actor);
        }
        return accessRecord(id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LiveAccess decideLive(UUID id, AccessStatus status, String actor) {
        if (status != AccessStatus.APPROVED && status != AccessStatus.DECLINED) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_LIVE_ACCESS_DECISION", "Choose APPROVED or DECLINED.");
        }
        lockMerchant(id);
        if (status == AccessStatus.APPROVED) {
            requireKyb(id);
        }
        LiveAccess current = accessRecord(id);
        if (actor.equals(current.requestedBy())) {
            throw problem(HttpStatus.FORBIDDEN, "INDEPENDENT_LIVE_APPROVAL_REQUIRED", "The applicant cannot decide live access.");
        }
        if (current.status() == status) {
            return current;
        }
        if (current.status() != AccessStatus.UNDER_REVIEW) {
            throw problem(HttpStatus.CONFLICT, "LIVE_ACCESS_DECISION_FINAL", "The live application already has a decision.");
        }
        return jdbc.sql("""
                UPDATE merchant_live_access SET status=:status, decided_by=:actor, decided_at=clock_timestamp()
                WHERE merchant_id=:id RETURNING
                """ + ACCESS_FIELDS).param("status", status.name()).param("actor", actor).param("id", id)
                .query(LiveAccess.class).single();
    }

    public Credential authenticateSandbox(String authorization, Scope required) {
        if (authorization == null || !authorization.matches("Bearer wp_test_[A-Za-z0-9_-]{43}")) {
            throw problem(HttpStatus.UNAUTHORIZED, "INVALID_SANDBOX_KEY", "Provide a valid sandbox bearer key.");
        }
        Credential credential = jdbc.sql("SELECT " + CREDENTIAL_FIELDS + """
                FROM merchant_api_credentials WHERE secret_hash=:hash AND environment='SANDBOX' AND revoked_at IS NULL
                """).param("hash", hash(authorization.substring(7))).query(Credential.class).optional().orElseThrow(() ->
                        problem(HttpStatus.UNAUTHORIZED, "INVALID_SANDBOX_KEY", "Provide a valid sandbox bearer key."));
        if (credential.scope() != required) {
            throw problem(HttpStatus.FORBIDDEN, "API_SCOPE_REQUIRED", "This key lacks the required scope.");
        }
        return credential;
    }

    private String developerRole(UUID id, String actor) {
        return jdbc.sql("""
                SELECT role FROM merchant_staff WHERE merchant_id=:id AND username=:actor
                    AND revoked_at IS NULL AND role IN ('OWNER','DEVELOPER')
                """).param("id", id).param("actor", actor).query(String.class).optional().orElseThrow(() ->
                        problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED", "Sandbox credentials require developer access."));
    }

    void requireOwner(UUID id, String actor) {
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM merchant_staff WHERE merchant_id=:id AND username=:actor
                    AND revoked_at IS NULL AND role='OWNER')
                """).param("id", id).param("actor", actor).query(Boolean.class).single()) {
            throw problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED", "The merchant owner role is required.");
        }
    }

    private void lockMerchant(UUID id) {
        jdbc.sql("SELECT id FROM merchants WHERE id=:id FOR UPDATE").param("id", id).query(UUID.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "MERCHANT_NOT_FOUND", "The merchant does not exist."));
    }

    private void requireKyb(UUID id) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM merchants WHERE id=:id AND kyb_status='APPROVED')")
                .param("id", id).query(Boolean.class).single()) {
            throw problem(HttpStatus.CONFLICT, "MERCHANT_KYB_REQUIRED", "Merchant verification approval is required.");
        }
    }

    private LiveAccess accessRecord(UUID id) {
        return jdbc.sql("SELECT " + ACCESS_FIELDS + " FROM merchant_live_access WHERE merchant_id=:id")
                .param("id", id).query(LiveAccess.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "LIVE_ACCESS_NOT_REQUESTED", "No live access application exists."));
    }

    private static byte[] hash(String key) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum KeyEnvironment { SANDBOX, LIVE }
    public enum Scope { CHECKOUT_READ, CHECKOUT_WRITE }
    public enum AccessStatus { UNDER_REVIEW, APPROVED, DECLINED }
    public record Credential(UUID id, UUID merchantId, KeyEnvironment environment, Scope scope, String createdBy,
            OffsetDateTime createdAt, OffsetDateTime revokedAt) {}
    public record IssuedCredential(Credential credential, String apiKey) {}
    public record LiveAccess(UUID merchantId, AccessStatus status, String requestedBy, OffsetDateTime requestedAt,
            String decidedBy, OffsetDateTime decidedAt) {}
}
