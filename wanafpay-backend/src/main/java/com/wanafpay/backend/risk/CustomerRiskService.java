package com.wanafpay.backend.risk;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class CustomerRiskService {

    private static final String REVIEW_FIELDS = """
            id, customer_id, reason_code, status, opened_by, opened_at,
            decided_by, decided_at, decision_code
            """;

    private final JdbcClient jdbc;

    public CustomerRiskService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Assessment assess(UUID customerId, Operation operation, String currencyCode, Long amountMinor) {
        if (operation == null || currencyCode == null || !currencyCode.matches("[A-Z]{3}")
                || amountMinor == null || amountMinor <= 0) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_ASSESSMENT",
                    "Provide an operation, a three-letter currency, and a positive amount in minor units.");
        }

        Profile profile = jdbc.sql("""
                SELECT c.country_code, m.currency_code, c.phone_verified_at, o.status AS wallet_status,
                       r.status AS risk_status, p.id AS policy_id, p.max_amount_minor, p.review_from_minor
                FROM customers c
                JOIN markets m ON m.country_code = c.country_code
                LEFT JOIN customer_onboarding o ON o.customer_id = c.id
                LEFT JOIN LATERAL (
                    SELECT status FROM customer_risk_reviews WHERE customer_id = c.id
                    ORDER BY review_sequence DESC LIMIT 1
                ) r ON true
                LEFT JOIN LATERAL (
                    SELECT id, max_amount_minor, review_from_minor FROM transaction_limit_versions
                    WHERE country_code = c.country_code AND operation = :operation
                    ORDER BY id DESC LIMIT 1
                ) p ON true
                WHERE c.id = :customerId
                """).param("customerId", customerId).param("operation", operation.name())
                .query((rs, row) -> new Profile(rs.getString("country_code"), rs.getString("currency_code"),
                        rs.getObject("phone_verified_at", OffsetDateTime.class) != null,
                        rs.getString("wallet_status"), rs.getString("risk_status"),
                        rs.getObject("policy_id", Long.class), rs.getObject("max_amount_minor", Long.class),
                        rs.getObject("review_from_minor", Long.class)))
                .optional().orElseThrow(CustomerRiskService::missingCustomer);

        Tier tier = verificationTier(profile);
        Decision decision = Decision.ALLOW;
        String reason = "WITHIN_POLICY";
        if (!profile.currencyCode().equals(currencyCode)) {
            decision = Decision.BLOCK;
            reason = "CURRENCY_MISMATCH";
        } else if ("RESTRICTED".equals(profile.riskStatus())) {
            decision = Decision.BLOCK;
            reason = "CUSTOMER_RESTRICTED";
        } else if (tier != Tier.WALLET_VERIFIED) {
            decision = Decision.BLOCK;
            reason = "VERIFIED_WALLET_REQUIRED";
        } else if (profile.maxAmountMinor() == null) {
            decision = Decision.BLOCK;
            reason = "LIMIT_POLICY_REQUIRED";
        } else if (amountMinor > profile.maxAmountMinor()) {
            decision = Decision.BLOCK;
            reason = "PER_TRANSACTION_LIMIT_EXCEEDED";
        } else if ("OPEN".equals(profile.riskStatus())) {
            decision = Decision.REVIEW;
            reason = "OPEN_RISK_REVIEW";
        } else if (profile.reviewFromMinor() != null && amountMinor >= profile.reviewFromMinor()) {
            decision = Decision.REVIEW;
            reason = "AMOUNT_REVIEW_REQUIRED";
        }

        return new Assessment(customerId, profile.countryCode(), profile.currencyCode(), tier,
                operation, amountMinor, profile.policyId(), profile.maxAmountMinor(), decision, reason);
    }

    @Transactional
    public LimitPolicy addPolicy(String countryCode, Operation operation, Long maxAmountMinor,
            Long reviewFromMinor, String actor) {
        if (operation == null || maxAmountMinor == null || maxAmountMinor <= 0
                || (reviewFromMinor != null && (reviewFromMinor <= 0 || reviewFromMinor > maxAmountMinor))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_LIMIT_POLICY",
                    "Set a positive maximum and an optional review threshold within that maximum.");
        }

        String currency = jdbc.sql("SELECT currency_code FROM markets WHERE country_code = :country FOR UPDATE")
                .param("country", countryCode).query(String.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "MARKET_NOT_FOUND",
                        "This market is unavailable."));

        return jdbc.sql("""
                INSERT INTO transaction_limit_versions
                    (country_code, operation, max_amount_minor, review_from_minor, created_by)
                VALUES (:country, :operation, :maximum, :review, :actor)
                RETURNING id, created_at
                """).param("country", countryCode).param("operation", operation.name())
                .param("maximum", maxAmountMinor).param("review", reviewFromMinor, java.sql.Types.BIGINT)
                .param("actor", actor)
                .query((rs, row) -> new LimitPolicy(rs.getLong("id"), countryCode, currency, operation,
                        maxAmountMinor, reviewFromMinor, actor, rs.getObject("created_at", OffsetDateTime.class)))
                .single();
    }

    public List<RiskReview> reviews(UUID customerId) {
        requireCustomer(customerId);
        return jdbc.sql("SELECT " + REVIEW_FIELDS + """
                FROM customer_risk_reviews WHERE customer_id = :customerId
                ORDER BY review_sequence DESC LIMIT 50
                """).param("customerId", customerId).query(CustomerRiskService::mapReview).list();
    }

    @Transactional
    public RiskReview openReview(UUID customerId, String reasonCode, String actor) {
        requireReasonCode(reasonCode);
        lockCustomer(customerId);
        return jdbc.sql("""
                INSERT INTO customer_risk_reviews (id, customer_id, reason_code, opened_by)
                VALUES (:id, :customerId, :reason, :actor)
                ON CONFLICT (customer_id) WHERE status = 'OPEN' DO NOTHING
                RETURNING
                """ + REVIEW_FIELDS).param("id", UUID.randomUUID()).param("customerId", customerId)
                .param("reason", reasonCode).param("actor", actor)
                .query(CustomerRiskService::mapReview).optional()
                .orElseThrow(() -> problem(HttpStatus.CONFLICT, "RISK_REVIEW_ALREADY_OPEN",
                        "An open risk review already exists for this customer."));
    }

    @Transactional
    public RiskReview resolveReview(UUID customerId, UUID reviewId, Outcome outcome,
            String reasonCode, String actor) {
        requireReasonCode(reasonCode);
        if (outcome == null) {
            throw problem(HttpStatus.BAD_REQUEST, "REVIEW_OUTCOME_REQUIRED", "Select a review outcome.");
        }

        lockCustomer(customerId);
        RiskReview current = jdbc.sql("SELECT " + REVIEW_FIELDS + """
                FROM customer_risk_reviews WHERE id = :id AND customer_id = :customerId
                """).param("id", reviewId).param("customerId", customerId)
                .query(CustomerRiskService::mapReview).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "RISK_REVIEW_NOT_FOUND",
                                "The risk review does not belong to this customer."));

        if (!"OPEN".equals(current.status())) {
            throw problem(HttpStatus.CONFLICT, "RISK_REVIEW_ALREADY_DECIDED",
                    "The review already has a decision.");
        }
        if (current.openedBy().equals(actor)) {
            throw problem(HttpStatus.FORBIDDEN, "INDEPENDENT_REVIEW_REQUIRED",
                    "A different authorised staff member must decide the review.");
        }

        return jdbc.sql("""
                UPDATE customer_risk_reviews
                SET status = :outcome, decided_by = :actor, decided_at = clock_timestamp(),
                    decision_code = :reason
                WHERE id = :id
                RETURNING
                """ + REVIEW_FIELDS).param("outcome", outcome.name()).param("actor", actor)
                .param("reason", reasonCode).param("id", reviewId)
                .query(CustomerRiskService::mapReview).single();
    }

    private void requireCustomer(UUID id) {
        jdbc.sql("SELECT id FROM customers WHERE id = :id").param("id", id)
                .query(UUID.class).optional().orElseThrow(CustomerRiskService::missingCustomer);
    }

    private void lockCustomer(UUID id) {
        jdbc.sql("SELECT id FROM customers WHERE id = :id FOR UPDATE").param("id", id)
                .query(UUID.class).optional().orElseThrow(CustomerRiskService::missingCustomer);
    }

    private static Tier verificationTier(Profile profile) {
        if (!profile.phoneVerified()) {
            return Tier.UNVERIFIED;
        }
        if ("WALLET_ACTIVE".equals(profile.walletStatus())) {
            return Tier.WALLET_VERIFIED;
        }
        return "WALLET_PENDING".equals(profile.walletStatus()) ? Tier.KYC_APPROVED : Tier.PHONE_VERIFIED;
    }

    private static void requireReasonCode(String code) {
        if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,39}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_RISK_REASON_CODE",
                    "Use a reason code of 3 to 40 uppercase letters, digits, or underscores.");
        }
    }

    private static RiskReview mapReview(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new RiskReview(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getString("reason_code"), rs.getString("status"), rs.getString("opened_by"),
                rs.getObject("opened_at", OffsetDateTime.class), rs.getString("decided_by"),
                rs.getObject("decided_at", OffsetDateTime.class), rs.getString("decision_code"));
    }

    private static ErrorResponseException missingCustomer() {
        return problem(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "The customer does not exist.");
    }

    private static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Operation { DOMESTIC_TRANSFER, CROSS_BORDER_TRANSFER, CASH_OUT, MERCHANT_PAYMENT }
    public enum Tier { UNVERIFIED, PHONE_VERIFIED, KYC_APPROVED, WALLET_VERIFIED }
    public enum Decision { ALLOW, REVIEW, BLOCK }
    public enum Outcome { CLEARED, RESTRICTED }

    public record Assessment(UUID customerId, String countryCode, String currencyCode, Tier tier,
            Operation operation, long amountMinor, Long policyVersion, Long maxAmountMinor,
            Decision decision, String reasonCode) {}

    public record LimitPolicy(long version, String countryCode, String currencyCode,
            Operation operation, long maxAmountMinor, Long reviewFromMinor, String createdBy,
            OffsetDateTime createdAt) {}

    public record RiskReview(UUID id, UUID customerId, String reasonCode, String status,
            String openedBy, OffsetDateTime openedAt, String decidedBy, OffsetDateTime decidedAt,
            String decisionCode) {}

    private record Profile(String countryCode, String currencyCode, boolean phoneVerified,
            String walletStatus, String riskStatus, Long policyId, Long maxAmountMinor,
            Long reviewFromMinor) {}
}
