package com.wanafpay.backend.merchantdashboard;

import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponseException;

/** Looks up the signed-in person's active role in one merchant workspace. */
@Component
public class MerchantMembers {

    private static final Set<String> PAYMENT_ROLES = Set.of("OWNER", "FINANCE", "SUPPORT");
    private static final Set<String> FINANCE_ROLES = Set.of("OWNER", "FINANCE");

    private final JdbcClient jdbc;

    public MerchantMembers(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Member require(UUID merchantId, String actor) {
        Workspace workspace = jdbc.sql("""
                SELECT m.id, m.legal_name, m.kyb_status, m.country_code, a.currency_code
                FROM merchants m JOIN markets a ON a.country_code = m.country_code WHERE m.id = :id
                """).param("id", merchantId).query(Workspace.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "MERCHANT_NOT_FOUND", "No matching merchant exists."));
        Staff staff = jdbc.sql("""
                SELECT role, branch_id FROM merchant_staff
                WHERE merchant_id = :merchant AND username = :actor AND revoked_at IS NULL
                """).param("merchant", merchantId).param("actor", actor).query(Staff.class).optional()
                .orElseThrow(() -> problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED",
                        "The merchant role does not permit this action."));
        return new Member(workspace, actor, staff.role(), staff.branchId());
    }

    public static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public record Workspace(UUID id, String legalName, String kybStatus, String countryCode, String currencyCode) {}

    private record Staff(String role, UUID branchId) {}

    public record Member(Workspace workspace, String username, String role, UUID branchId) {

        /** OWNER, FINANCE and SUPPORT read every payment; a CASHIER reads the payments of one branch. */
        public boolean readsAllPayments() {
            return PAYMENT_ROLES.contains(role);
        }

        public boolean readsBranchPayments() {
            return "CASHIER".equals(role) && branchId != null;
        }

        public boolean readsFinance() {
            return FINANCE_ROLES.contains(role);
        }

        public boolean isOwner() {
            return "OWNER".equals(role);
        }
    }
}
