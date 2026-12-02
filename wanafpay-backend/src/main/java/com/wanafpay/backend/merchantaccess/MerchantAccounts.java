package com.wanafpay.backend.merchantaccess;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.wanafpay.backend.merchant.MerchantManagementService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class MerchantAccounts {
    private final JdbcClient jdbc;
    private final BCryptPasswordEncoder passwords;
    private final MerchantManagementService merchants;
    private final SecureRandom random = new SecureRandom();

    MerchantAccounts(JdbcClient jdbc, BCryptPasswordEncoder passwords, MerchantManagementService merchants) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.merchants = merchants;
    }

    @Transactional
    Delivery start(String email, String phone, String token) {
        email = email(email);
        if (phone == null || !phone.matches("\\+[1-9][0-9]{7,14}")) {
            throw error(HttpStatus.BAD_REQUEST, "Use a phone number in international format.");
        }
        // Serialize sends by recipient across all invitation and signup flows.
        lockKey("email:" + email);
        lockKey("phone:" + phone);
        var invitation = token == null ? null : invitation(token, false);
        if (invitation != null && !invitation.email().equals(email)) {
            throw invalidInvitation();
        }
        var account = account(email);
        if (account != null && (invitation == null || !account.phone().equals(phone))) {
            throw error(HttpStatus.CONFLICT, "Use the existing account and its verified phone for invitations.");
        }
        boolean limited = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM merchant_otp_challenges
                    WHERE (email=:email OR phone=:phone) AND created_at > clock_timestamp() - interval '60 seconds'
                ) OR (SELECT count(*) FROM merchant_otp_challenges
                    WHERE (email=:email OR phone=:phone) AND created_at > clock_timestamp() - interval '1 hour') >= 5
                """).param("email", email).param("phone", phone).query(Boolean.class).single();
        if (limited) {
            throw error(HttpStatus.TOO_MANY_REQUESTS, "Wait before requesting another code.");
        }
        jdbc.sql("UPDATE merchant_otp_challenges SET consumed=true WHERE email=:email AND NOT consumed")
                .param("email", email).update();
        var id = UUID.randomUUID();
        String emailCode = code();
        String smsCode = code();
        jdbc.sql("""
                INSERT INTO merchant_otp_challenges(id,email,phone,invitation_id,email_hash,sms_hash,expires_at)
                VALUES (:id,:email,:phone,:invitation,:emailHash,:smsHash,clock_timestamp()+interval '10 minutes')
                """).param("id", id).param("email", email).param("phone", phone)
                .param("invitation", invitation == null ? null : invitation.id(), java.sql.Types.OTHER)
                .param("emailHash", passwords.encode(emailCode)).param("smsHash", passwords.encode(smsCode)).update();
        return new Delivery(id, email, phone, emailCode, smsCode);
    }

    @Transactional(noRollbackFor = InvalidCode.class)
    UUID finish(Verification input) {
        if (input.challengeId() == null || input.password() == null || input.password().length() < 12
                || input.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw error(HttpStatus.BAD_REQUEST, "Provide a challenge and a password of at least 12 characters and at most 72 bytes.");
        }

        var suppliedInvite = input.invitationToken() == null ? null : invitation(input.invitationToken(), false);
        if (suppliedInvite != null) {
            lockMerchant(suppliedInvite.merchantId());
            suppliedInvite = invitation(input.invitationToken(), true);
        }
        Challenge challenge = jdbc.sql("""
                SELECT email, phone, invitation_id, email_hash, sms_hash FROM merchant_otp_challenges
                WHERE id=:id AND expires_at > clock_timestamp() AND failures < 5 AND NOT consumed FOR UPDATE
                """).param("id", input.challengeId()).query(Challenge.class).optional().orElseThrow(InvalidCode::new);
        if (!java.util.Objects.equals(challenge.invitationId(), suppliedInvite == null ? null : suppliedInvite.id())
                || !validCode(input.emailCode(), challenge.emailHash())
                || !validCode(input.smsCode(), challenge.smsHash())) {
            jdbc.sql("UPDATE merchant_otp_challenges SET failures=failures+1 WHERE id=:id")
                    .param("id", input.challengeId()).update();
            throw new InvalidCode();
        }

        String email = challenge.email();
        var current = account(email);
        if (current == null) {
            int inserted = jdbc.sql("""
                    INSERT INTO merchant_accounts(email,phone,password_hash) VALUES (:email,:phone,:hash)
                    ON CONFLICT DO NOTHING
                    """).param("email", email).param("phone", challenge.phone())
                    .param("hash", passwords.encode(input.password())).update();
            if (inserted != 1) {
                throw error(HttpStatus.CONFLICT, "Request a fresh verification challenge.");
            }
        } else if (suppliedInvite == null || !current.phone().equals(challenge.phone())
                || !passwords.matches(input.password(), current.passwordHash())) {
            throw error(HttpStatus.FORBIDDEN, "Provide the existing account password.");
        }

        UUID merchant;
        if (suppliedInvite == null) {
            Business b = input.business();
            if (b == null) {
                throw error(HttpStatus.BAD_REQUEST, "Provide the business details and verification evidence references.");
            }
            merchant = merchants.register(new MerchantManagementService.Registration(b.legalName(),
                    b.registrationNumber(), b.countryCode(), b.businessEvidenceRef(), b.ownershipEvidenceRef(),
                    b.settlementEvidenceRef(), email), email).id();
        } else {
            merchant = suppliedInvite.merchantId();
            int updated = jdbc.sql("""
                    INSERT INTO merchant_staff(merchant_id,username,role,updated_by)
                    VALUES (:merchant,:email,:role,:actor)
                    ON CONFLICT (merchant_id,username) DO UPDATE SET role=excluded.role,
                        branch_id=NULL, revoked_at=NULL, updated_at=clock_timestamp(), updated_by=excluded.updated_by
                    WHERE merchant_staff.revoked_at IS NOT NULL
                    """).param("merchant", merchant).param("email", email)
                    .param("role", suppliedInvite.role()).param("actor", suppliedInvite.createdBy()).update();
            if (updated != 1) {
                throw error(HttpStatus.CONFLICT, "This account is already a member of the workspace.");
            }
            jdbc.sql("UPDATE merchant_invitations SET used_at=clock_timestamp() WHERE id=:id")
                    .param("id", suppliedInvite.id()).update();
            audit(merchant, suppliedInvite.createdBy(), "MERCHANT_INVITATION_ACCEPTED", email);
        }
        jdbc.sql("UPDATE merchant_otp_challenges SET consumed=true WHERE id=:id").param("id", input.challengeId()).update();
        return merchant;
    }

    @Transactional
    InviteDelivery invite(UUID merchant, String actor, String email, Role role) {
        email = email(email);
        role = teamRole(role);
        lockMerchant(merchant);
        owner(merchant, actor);
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM merchant_staff WHERE merchant_id=:id AND username=:email AND revoked_at IS NULL)")
                .param("id", merchant).param("email", email).query(Boolean.class).single()) {
            throw error(HttpStatus.CONFLICT, "This account is already a member of the workspace.");
        }
        jdbc.sql("""
                UPDATE merchant_invitations SET used_at=clock_timestamp()
                WHERE merchant_id=:id AND email=:email AND used_at IS NULL
                AND created_at < clock_timestamp() - interval '60 seconds'
                """).param("id", merchant).param("email", email).update();
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO merchant_invitations(id,merchant_id,email,role,token_hash,created_by,expires_at)
                VALUES (:id,:merchant,:email,:role,:hash,:actor,clock_timestamp()+interval '24 hours')
                ON CONFLICT DO NOTHING
                """).param("id", id).param("merchant", merchant).param("email", email).param("role", role.name())
                .param("hash", hash(token)).param("actor", actor).update();
        if (inserted != 1) {
            throw error(HttpStatus.TOO_MANY_REQUESTS, "Wait one minute before resending this invitation.");
        }
        audit(merchant, actor, "MERCHANT_INVITATION_CREATED", email);
        String business = jdbc.sql("SELECT legal_name FROM merchants WHERE id=:id").param("id", merchant)
                .query(String.class).single();
        return new InviteDelivery(id, email, role, token, business);
    }

    @Transactional
    void change(UUID merchant, String actor, String email, Role role, boolean revoke) {
        email = email(email);
        lockMerchant(merchant);
        owner(merchant, actor);
        if (revoke) {
            int revoked = jdbc.sql("""
                    UPDATE merchant_staff SET revoked_at=clock_timestamp(),updated_at=clock_timestamp(),updated_by=:actor
                    WHERE merchant_id=:id AND username=:email AND role<>'OWNER' AND revoked_at IS NULL
                    """).param("id", merchant).param("email", email).param("actor", actor).update();
            int canceled = jdbc.sql("""
                    UPDATE merchant_invitations SET used_at=clock_timestamp()
                    WHERE merchant_id=:id AND email=:email AND used_at IS NULL
                    """).param("id", merchant).param("email", email).update();
            if (revoked + canceled == 0) {
                throw error(HttpStatus.NOT_FOUND, "No active staff member or invitation matches.");
            }
        } else {
            int updated = jdbc.sql("""
                    UPDATE merchant_staff SET role=:role,branch_id=NULL,updated_at=clock_timestamp(),updated_by=:actor
                    WHERE merchant_id=:id AND username=:email AND role<>'OWNER' AND revoked_at IS NULL
                    """).param("id", merchant).param("email", email).param("actor", actor)
                    .param("role", teamRole(role).name()).update();
            if (updated == 0) {
                throw error(HttpStatus.NOT_FOUND, "No active editable staff member matches.");
            }
        }
        audit(merchant, actor, revoke ? "MERCHANT_ACCESS_REVOKED" : "MERCHANT_ROLE_UPDATED", email);
    }

    List<Workspace> workspaces(String actor) {
        return jdbc.sql("""
                SELECT m.id, m.legal_name, m.kyb_status, s.role FROM merchant_staff s
                JOIN merchants m ON m.id=s.merchant_id WHERE s.username=:email AND s.revoked_at IS NULL
                ORDER BY m.legal_name,m.id
                """).param("email", actor).query((rs, row) -> {
            var role = Role.valueOf(rs.getString("role"));
            return new Workspace(rs.getObject("id", UUID.class), rs.getString("legal_name"),
                    rs.getString("kyb_status"), role, role.permissions());
        }).list();
    }

    @Transactional(readOnly = true)
    List<SandboxPayment> sandboxPayments(UUID id, String actor) {
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT FROM merchant_staff WHERE merchant_id=:id AND username=:actor
                    AND role IN ('OWNER','DEVELOPER') AND revoked_at IS NULL)
                """).param("id", id).param("actor", actor).query(Boolean.class).single()) {
            throw error(HttpStatus.FORBIDDEN, "Sandbox payments require developer access.");
        }
        return jdbc.sql("""
                SELECT r.id, r.order_reference, r.currency_code, r.amount_minor, r.created_at,
                    CASE WHEN r.revoked_at IS NOT NULL THEN 'REVOKED'
                         WHEN EXISTS (SELECT FROM merchant_payments p WHERE p.request_id=r.id) THEN 'PAID'
                         WHEN r.expires_at <= clock_timestamp() THEN 'EXPIRED' ELSE 'OPEN' END AS status
                FROM merchant_payment_requests r WHERE r.merchant_id=:id AND r.sandbox_developer
                ORDER BY r.created_at DESC,r.id DESC LIMIT 50
                """).param("id", id).query(SandboxPayment.class).list();
    }

    private Account account(String email) {
        return jdbc.sql("SELECT phone,password_hash FROM merchant_accounts WHERE email=:email")
                .param("email", email).query(Account.class).optional().orElse(null);
    }

    private Invitation invitation(String token, boolean lock) {
        if (!token.matches("[A-Za-z0-9_-]{43}")) {
            throw invalidInvitation();
        }
        return jdbc.sql("""
                SELECT id, merchant_id, email, role, created_by FROM merchant_invitations
                WHERE token_hash=:hash AND used_at IS NULL AND expires_at > clock_timestamp()
                """ + (lock ? " FOR UPDATE" : "")).param("hash", hash(token)).query(Invitation.class)
                .optional().orElseThrow(MerchantAccounts::invalidInvitation);
    }

    private void lockMerchant(UUID id) {
        jdbc.sql("SELECT id FROM merchants WHERE id=:id FOR UPDATE").param("id", id).query(UUID.class)
                .optional().orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Workspace unavailable."));
    }

    private void owner(UUID id, String actor) {
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT FROM merchant_staff WHERE merchant_id=:id AND username=:actor
                    AND role='OWNER' AND revoked_at IS NULL)
                """).param("id", id).param("actor", actor).query(Boolean.class).single()) {
            throw error(HttpStatus.FORBIDDEN, "The workspace owner must manage staff access.");
        }
    }

    private void audit(UUID id, String actor, String action, String subject) {
        jdbc.sql("INSERT INTO merchant_admin_events(merchant_id,actor,action,subject_ref) VALUES (:id,:actor,:action,:subject)")
                .param("id", id).param("actor", actor).param("action", action).param("subject", subject).update();
    }

    private void lockKey(String value) {
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:value, 321))")
                .param("value", value).query(Integer.class).single();
    }

    private boolean validCode(String value, String hash) {
        return value != null && value.matches("[0-9]{6}") && passwords.matches(value, hash);
    }

    private String code() {
        return String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
    }

    private static String hash(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Role teamRole(Role role) {
        if (role != Role.DEVELOPER && role != Role.FINANCE && role != Role.SUPPORT) {
            throw error(HttpStatus.BAD_REQUEST, "Choose DEVELOPER, FINANCE or SUPPORT.");
        }
        return role;
    }

    private static String email(String value) {
        if (value == null || value.length() > 100 || !value.matches("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")) {
            throw error(HttpStatus.BAD_REQUEST, "Provide a valid email address.");
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private static ResponseStatusException invalidInvitation() {
        return error(HttpStatus.BAD_REQUEST, "The invitation is invalid, expired or already used.");
    }

    private static ResponseStatusException error(HttpStatus status, String detail) {
        return new ResponseStatusException(status, detail);
    }

    private static final class InvalidCode extends ResponseStatusException {
        InvalidCode() {
            super(HttpStatus.BAD_REQUEST, "The verification codes are invalid or expired.");
        }
    }

    enum Role {
        OWNER, DEVELOPER, FINANCE, SUPPORT, CASHIER;

        List<String> permissions() {
            return switch (this) {
                case OWNER -> List.of("TEAM_MANAGE", "PAYMENT_READ", "PAYMENT_MANAGE", "SETTLEMENT_READ",
                        "PAYOUT_MANAGE", "SANDBOX_KEY_MANAGE", "SANDBOX_PAYMENT_READ", "LIVE_ACCESS_MANAGE",
                        "WEBHOOK_MANAGE");
                case DEVELOPER -> List.of("SANDBOX_KEY_MANAGE", "SANDBOX_PAYMENT_READ");
                case FINANCE -> List.of("PAYMENT_READ", "PAYMENT_MANAGE", "SETTLEMENT_READ");
                case SUPPORT -> List.of("PAYMENT_READ");
                case CASHIER -> List.of("BRANCH_PAYMENT_READ", "BRANCH_PAYMENT_MANAGE");
            };
        }
    }

    record Verification(UUID challengeId, String emailCode, String smsCode, String password,
                        String invitationToken, Business business) {}
    record Business(String legalName, String registrationNumber, String countryCode, String businessEvidenceRef,
                    String ownershipEvidenceRef, String settlementEvidenceRef) {}
    record Workspace(UUID merchantId, String legalName, String kybStatus, Role role, List<String> permissions) {}
    record SandboxPayment(UUID id, String orderReference, String currencyCode, Long amountMinor,
                          java.time.OffsetDateTime createdAt, String status) {}
    record Delivery(UUID id, String email, String phone, String emailCode, String smsCode) {}
    record InviteDelivery(UUID id, String email, Role role, String token, String business) {}
    private record Challenge(String email, String phone, UUID invitationId, String emailHash, String smsHash) {}
    private record Account(String phone, String passwordHash) {}
    private record Invitation(UUID id, UUID merchantId, String email, String role, String createdBy) {}
}
