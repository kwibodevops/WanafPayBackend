package com.wanafpay.backend.merchant;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class MerchantManagementService {

    private static final String MERCHANT_FIELDS = """
            id, country_code, legal_name, registration_number, kyb_status, submitted_by, submitted_at,
            decided_by, decided_at, decision_code
            """;
    private static final String STAFF_FIELDS = """
            username, role, branch_id, updated_by, updated_at, revoked_at
            """;
    private static final String PAYOUT_FIELDS = """
            id, destination_last_four, rail, schedule, status, proposed_by, proposed_at, decided_by, decided_at, decision_code
            """;

    private final JdbcClient jdbc;
    private final UserDetailsService users;
    private final BCryptPasswordEncoder passwords;

    public MerchantManagementService(JdbcClient jdbc,
            @Qualifier("merchantAndStaffUsers") UserDetailsService users, BCryptPasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.users = users;
        this.passwords = passwords;
    }

    public void validateRegistration(Registration request) {
        displayName(request.legalName(), 120);
        String number = request.registrationNumber() == null ? ""
                : request.registrationNumber().strip().toUpperCase(Locale.ROOT);
        if (!number.matches("[A-Z0-9][A-Z0-9 ./-]{1,59}")
                || (!"TZ".equals(request.countryCode()) && !"AE".equals(request.countryCode()))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_MERCHANT_DETAILS", "Provide a supported market and registration number.");
        }
        requireOpaqueRef(request.businessEvidenceRef());
        requireOpaqueRef(request.ownershipEvidenceRef());
        requireOpaqueRef(request.settlementEvidenceRef());
    }

    @Transactional
    public Merchant register(Registration request, String actor) {
        validateRegistration(request);
        String name = request.legalName().strip();
        String number = request.registrationNumber().strip().toUpperCase(Locale.ROOT);
        String owner = actor.equals(request.ownerUsername()) && actor.contains("@")
                ? actor : localMerchantUser(request.ownerUsername());

        Merchant merchant = jdbc.sql("""
                INSERT INTO merchants (id, country_code, legal_name, registration_number,
                    business_evidence_ref, ownership_evidence_ref, settlement_evidence_ref, submitted_by)
                VALUES (:id, :country, :name, :number, :business, :ownership, :settlement, :actor)
                ON CONFLICT (country_code, registration_number) DO NOTHING
                RETURNING
                """ + MERCHANT_FIELDS).param("id", UUID.randomUUID()).param("country", request.countryCode())
                .param("name", name).param("number", number).param("business", request.businessEvidenceRef())
                .param("ownership", request.ownershipEvidenceRef()).param("settlement", request.settlementEvidenceRef())
                .param("actor", actor).query(Merchant.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "MERCHANT_ALREADY_REGISTERED", "This registration already exists."));
        jdbc.sql("""
                INSERT INTO merchant_staff (merchant_id, username, role, updated_by)
                VALUES (:merchant, :owner, 'OWNER', :actor)
                """).param("merchant", merchant.id()).param("owner", owner).param("actor", actor).update();
        audit(merchant.id(), actor, "MERCHANT_SUBMITTED", null);
        return merchant;
    }

    @Transactional(readOnly = true)
    public Merchant merchant(UUID id, String actor, boolean platformAdmin) {
        Merchant current = find(id, false);
        if (!platformAdmin) {
            membership(id, actor);
        }
        return current;
    }

    @Transactional(readOnly = true)
    public KybEvidence evidence(UUID id) {
        return jdbc.sql("""
                SELECT business_evidence_ref, ownership_evidence_ref, settlement_evidence_ref
                FROM merchants WHERE id = :id
                """).param("id", id).query(KybEvidence.class).optional().orElseThrow(MerchantManagementService::missing);
    }

    @Transactional
    public Merchant decideKyb(UUID id, Decision decision, String reason, String actor) {
        requireDecision(decision, reason);
        find(id, true);
        Merchant result = jdbc.sql("""
                UPDATE merchants SET kyb_status = :status, decided_by = :actor,
                    decided_at = clock_timestamp(), decision_code = :reason
                WHERE id = :id AND kyb_status = 'SUBMITTED' RETURNING
                """ + MERCHANT_FIELDS).param("status", decision.name()).param("actor", actor)
                .param("reason", reason).param("id", id).query(Merchant.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "KYB_DECISION_FINAL", "The merchant case already has a decision."));
        audit(id, actor, "MERCHANT_KYB_" + decision.name(), null);
        return result;
    }

    @Transactional
    public Branch createBranch(UUID id, String name, String actor) {
        find(id, true);
        requireOwner(id, actor);
        Branch branch = jdbc.sql("""
                INSERT INTO merchant_branches (id, merchant_id, name) VALUES (:id, :merchant, :name)
                ON CONFLICT (merchant_id, lower(name)) DO NOTHING RETURNING id, name
                """).param("id", UUID.randomUUID()).param("merchant", id).param("name", displayName(name, 80))
                .query(Branch.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "MERCHANT_BRANCH_EXISTS", "A branch already uses this name."));
        audit(id, actor, "MERCHANT_BRANCH_CREATED", branch.id().toString());
        return branch;
    }

    @Transactional(readOnly = true)
    public List<Branch> branches(UUID id, String actor, boolean platformAdmin) {
        find(id, false);
        Staff staff = platformAdmin ? null : membership(id, actor);
        if (staff != null && staff.role() == StaffRole.CASHIER) {
            return jdbc.sql("SELECT id, name FROM merchant_branches WHERE merchant_id = :merchant AND id = :branch")
                    .param("merchant", id).param("branch", staff.branchId()).query(Branch.class).list();
        }
        return jdbc.sql("SELECT id, name FROM merchant_branches WHERE merchant_id = :merchant ORDER BY name, id")
                .param("merchant", id).query(Branch.class).list();
    }

    @Transactional(readOnly = true)
    public List<Staff> staff(UUID id, String actor, boolean platformAdmin) {
        find(id, false);
        if (!platformAdmin) {
            requireOwner(id, actor);
        }
        return jdbc.sql("SELECT " + STAFF_FIELDS + " FROM merchant_staff WHERE merchant_id = :id ORDER BY username")
                .param("id", id).query(Staff.class).list();
    }

    @Transactional
    public Staff setStaff(UUID id, String username, StaffRole role, UUID branchId, String actor) {
        find(id, true);
        requireOwner(id, actor);
        if ((role != StaffRole.CASHIER && role != StaffRole.FINANCE) || (role == StaffRole.CASHIER) != (branchId != null)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_MERCHANT_ROLE", "Assign a finance role or a cashier role with a branch.");
        }
        String member = localMerchantUser(username);
        if (branchId != null && !jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM merchant_branches WHERE id = :branch AND merchant_id = :merchant)
                """).param("branch", branchId).param("merchant", id).query(Boolean.class).single()) {
            throw problem(HttpStatus.BAD_REQUEST, "BRANCH_NOT_IN_MERCHANT", "Choose a branch of this merchant.");
        }
        Staff staff = jdbc.sql("""
                INSERT INTO merchant_staff (merchant_id, username, role, branch_id, updated_by)
                VALUES (:merchant, :username, :role, :branch, :actor)
                ON CONFLICT (merchant_id, username) DO UPDATE SET role = excluded.role, branch_id = excluded.branch_id,
                    updated_by = excluded.updated_by, updated_at = clock_timestamp(), revoked_at = NULL
                WHERE merchant_staff.role <> 'OWNER'
                RETURNING
                """ + STAFF_FIELDS).param("merchant", id).param("username", member).param("role", role.name())
                .param("branch", branchId, java.sql.Types.OTHER).param("actor", actor)
                .query(Staff.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "MERCHANT_OWNER_PROTECTED", "The owner's role cannot be changed here."));
        audit(id, actor, "MERCHANT_STAFF_ASSIGNED", member);
        return staff;
    }

    @Transactional
    public Staff revokeStaff(UUID id, String username, String actor) {
        find(id, true);
        requireOwner(id, actor);
        Staff result = jdbc.sql("""
                UPDATE merchant_staff SET revoked_at = clock_timestamp(), updated_by = :actor, updated_at = clock_timestamp()
                WHERE merchant_id = :merchant AND username = :username AND role <> 'OWNER' AND revoked_at IS NULL
                RETURNING
                """ + STAFF_FIELDS).param("merchant", id).param("username", username).param("actor", actor)
                .query(Staff.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "MERCHANT_STAFF_NOT_REVOCABLE", "No active revocable staff member matches."));
        audit(id, actor, "MERCHANT_STAFF_REVOKED", username);
        return result;
    }

    @Transactional(readOnly = true)
    public PayoutSettings payout(UUID id, String actor, boolean platformAdmin) {
        Merchant merchant = find(id, false);
        if (!platformAdmin && !java.util.Set.of(StaffRole.OWNER, StaffRole.FINANCE).contains(membership(id, actor).role())) {
            throw denied();
        }
        PayoutChange effective = payoutByStatus(id, "APPROVED");
        PayoutChange pending = payoutByStatus(id, "PENDING");
        return new PayoutSettings(merchant.kybStatus() == KybStatus.APPROVED, effective, pending);
    }

    @Transactional(readOnly = true)
    public List<PayoutChange> payoutHistory(UUID id, String actor, boolean platformAdmin) {
        find(id, false);
        if (!platformAdmin && !java.util.Set.of(StaffRole.OWNER, StaffRole.FINANCE).contains(membership(id, actor).role())) {
            throw denied();
        }
        return jdbc.sql("SELECT " + PAYOUT_FIELDS + """
                FROM merchant_payout_changes WHERE merchant_id = :merchant
                ORDER BY proposed_at DESC, id DESC LIMIT 50
                """).param("merchant", id).query(PayoutChange.class).list();
    }

    @Transactional(readOnly = true)
    public PayoutReviewEvidence payoutEvidence(UUID id, UUID changeId) {
        return jdbc.sql("""
                SELECT destination_ref FROM merchant_payout_changes WHERE merchant_id = :merchant AND id = :id
                """).param("merchant", id).param("id", changeId).query(PayoutReviewEvidence.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "PAYOUT_CHANGE_NOT_FOUND", "No matching payout change exists."));
    }

    @Transactional
    public PayoutChange proposePayout(UUID id, PayoutProposal request, String actor) {
        Merchant merchant = find(id, true);
        requireOwner(id, actor);
        requireApproved(merchant);
        requireOpaqueRef(request.destinationRef());
        if (request.destinationLastFour() == null || !request.destinationLastFour().matches("[0-9]{4}")
                || request.rail() == null || request.schedule() == null) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PAYOUT_SETTINGS", "Provide a destination suffix, rail and schedule.");
        }
        verifyPassphrase(actor, request.currentPassphrase());
        PayoutChange result = jdbc.sql("""
                INSERT INTO merchant_payout_changes (id, merchant_id, destination_ref, destination_last_four, rail, schedule, proposed_by)
                VALUES (:id, :merchant, :reference, :suffix, :rail, :schedule, :actor)
                ON CONFLICT (merchant_id) WHERE status = 'PENDING' DO NOTHING RETURNING
                """ + PAYOUT_FIELDS).param("id", UUID.randomUUID()).param("merchant", id)
                .param("reference", request.destinationRef()).param("suffix", request.destinationLastFour())
                .param("rail", request.rail().name()).param("schedule", request.schedule().name())
                .param("actor", actor).query(PayoutChange.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "PAYOUT_CHANGE_PENDING", "A payout change already awaits a decision."));
        audit(id, actor, "PAYOUT_CHANGE_PROPOSED", result.id().toString());
        return result;
    }

    @Transactional
    public PayoutChange decidePayout(UUID id, UUID changeId, Decision decision, String reason, String actor) {
        requireDecision(decision, reason);
        requireApproved(find(id, true));
        PayoutChange saved = jdbc.sql("SELECT " + PAYOUT_FIELDS + """
                FROM merchant_payout_changes WHERE merchant_id = :merchant AND id = :id
                """).param("merchant", id).param("id", changeId).query(PayoutChange.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "PAYOUT_CHANGE_NOT_FOUND", "No matching payout change exists."));
        if (saved.proposedBy().equals(actor)) {
            throw problem(HttpStatus.FORBIDDEN, "INDEPENDENT_PAYOUT_APPROVER_REQUIRED", "A different person must decide this change.");
        }
        PayoutChange result = jdbc.sql("""
                UPDATE merchant_payout_changes SET status = :status, decided_by = :actor,
                    decided_at = clock_timestamp(), decision_code = :reason
                WHERE merchant_id = :merchant AND id = :id AND status = 'PENDING' RETURNING
                """ + PAYOUT_FIELDS).param("status", decision.name()).param("actor", actor).param("reason", reason)
                .param("merchant", id).param("id", changeId).query(PayoutChange.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "PAYOUT_DECISION_FINAL", "The payout change already has a decision."));
        audit(id, actor, "PAYOUT_CHANGE_" + decision.name(), changeId.toString());
        return result;
    }

    private PayoutChange payoutByStatus(UUID id, String status) {
        return jdbc.sql("SELECT " + PAYOUT_FIELDS + """
                FROM merchant_payout_changes WHERE merchant_id = :id AND status = :status
                ORDER BY decided_at DESC NULLS LAST, proposed_at DESC, id DESC LIMIT 1
                """).param("id", id).param("status", status).query(PayoutChange.class).optional().orElse(null);
    }

    private Merchant find(UUID id, boolean lock) {
        return jdbc.sql("SELECT " + MERCHANT_FIELDS + " FROM merchants WHERE id = :id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(Merchant.class).optional().orElseThrow(MerchantManagementService::missing);
    }

    private Staff membership(UUID id, String username) {
        return jdbc.sql("SELECT " + STAFF_FIELDS + """
                FROM merchant_staff WHERE merchant_id = :id AND username = :username AND revoked_at IS NULL
                """).param("id", id).param("username", username).query(Staff.class).optional()
                .orElseThrow(MerchantManagementService::denied);
    }

    private void requireOwner(UUID id, String actor) {
        if (membership(id, actor).role() != StaffRole.OWNER) {
            throw denied();
        }
    }

    private static void requireApproved(Merchant merchant) {
        if (merchant.kybStatus() != KybStatus.APPROVED) {
            throw problem(HttpStatus.CONFLICT, "MERCHANT_KYB_REQUIRED", "Merchant verification approval is required.");
        }
    }

    private String localMerchantUser(String username) {
        if (username == null || !username.matches("[a-zA-Z0-9._-]{1,100}")) {
            throw problem(HttpStatus.BAD_REQUEST, "MERCHANT_USER_UNAVAILABLE", "Choose an available local merchant user.");
        }
        String normalized = username.toLowerCase(Locale.ROOT);
        try {
            if (users.loadUserByUsername(normalized).getAuthorities().stream()
                .noneMatch(authority -> "ROLE_OPERATOR".equals(authority.getAuthority())
                        || "ROLE_MERCHANT_USER".equals(authority.getAuthority()))) {
                throw new org.springframework.security.core.userdetails.UsernameNotFoundException(normalized);
            }
        } catch (org.springframework.security.core.userdetails.UsernameNotFoundException exception) {
            throw problem(HttpStatus.BAD_REQUEST, "MERCHANT_USER_UNAVAILABLE", "Choose an available local merchant user.");
        }
        return normalized;
    }

    private void verifyPassphrase(String actor, String passphrase) {
        if (passphrase == null || passphrase.getBytes(StandardCharsets.UTF_8).length > 72
                || !passwords.matches(passphrase, users.loadUserByUsername(actor).getPassword())) {
            throw problem(HttpStatus.FORBIDDEN, "PAYOUT_STEP_UP_FAILED", "Re-enter the current passphrase to authorize this request.");
        }
    }

    private void audit(UUID id, String actor, String action, String subjectRef) {
        jdbc.sql("""
                INSERT INTO merchant_admin_events (merchant_id, actor, action, subject_ref)
                VALUES (:id, :actor, :action, :subject)
                """).param("id", id).param("actor", actor).param("action", action)
                .param("subject", subjectRef, java.sql.Types.VARCHAR).update();
    }

    private static String displayName(String value, int max) {
        if (value == null || value.strip().isEmpty() || value.strip().length() > max) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_MERCHANT_NAME", "Provide a name within the supported length.");
        }
        return value.strip();
    }

    private static void requireOpaqueRef(String reference) {
        if (reference == null || !reference.matches("ref_[A-Za-z0-9][A-Za-z0-9_-]{3,95}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_OPAQUE_REFERENCE", "Provide an opaque reference starting with ref_.");
        }
    }

    private static void requireDecision(Decision decision, String reason) {
        if (decision == null || reason == null || !reason.matches("[A-Z][A-Z0-9_]{2,39}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_MERCHANT_DECISION", "Provide a decision and an uppercase reason code.");
        }
    }

    private static ErrorResponseException missing() {
        return problem(HttpStatus.NOT_FOUND, "MERCHANT_NOT_FOUND", "No matching merchant exists.");
    }

    private static ErrorResponseException denied() {
        return problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED", "The merchant role does not permit this action.");
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum KybStatus { SUBMITTED, APPROVED, REJECTED }
    public enum Decision { APPROVED, REJECTED }
    public enum StaffRole { OWNER, FINANCE, CASHIER, DEVELOPER, SUPPORT }
    public enum PayoutRail { BANK, MOBILE_MONEY }
    public enum PayoutSchedule { MANUAL, DAILY }

    public record Registration(String legalName, String registrationNumber, String countryCode,
            String businessEvidenceRef, String ownershipEvidenceRef, String settlementEvidenceRef, String ownerUsername) {}
    public record Merchant(UUID id, String countryCode, String legalName, String registrationNumber,
            KybStatus kybStatus, String submittedBy, OffsetDateTime submittedAt,
            String decidedBy, OffsetDateTime decidedAt, String decisionCode) {}
    public record KybEvidence(String businessEvidenceRef, String ownershipEvidenceRef, String settlementEvidenceRef) {}
    public record Branch(UUID id, String name) {}
    public record Staff(String username, StaffRole role, UUID branchId, String updatedBy,
            OffsetDateTime updatedAt, OffsetDateTime revokedAt) {}
    public record PayoutProposal(String destinationRef, String destinationLastFour, PayoutRail rail,
            PayoutSchedule schedule, String currentPassphrase) {}
    public record PayoutChange(UUID id, String destinationLastFour, PayoutRail rail, PayoutSchedule schedule,
            String status, String proposedBy, OffsetDateTime proposedAt, String decidedBy,
            OffsetDateTime decidedAt, String decisionCode) {}
    public record PayoutReviewEvidence(String destinationRef) {}
    public record PayoutSettings(boolean kybApproved, PayoutChange effective, PayoutChange pending) {}
}
