package com.wanafpay.backend.funding;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

import com.wanafpay.backend.ledger.LedgerPostingService;
import com.wanafpay.backend.ledger.WalletService;
import com.wanafpay.backend.partner.PartnerAdapter;
import com.wanafpay.backend.partner.PartnerSimulationService;
import com.wanafpay.backend.risk.CustomerRiskService;

@Service
public class WalletFundingService {

    private static final String FIELDS = """
            id, customer_id, recipient_customer_id, request_reference, operation, amount_minor, partner_code,
            currency_code, partner_reference, hold_id, journal_id, status, created_at, resolved_at
            """;

    private final JdbcClient jdbc;
    private final PartnerSimulationService partners;
    private final WalletService wallets;
    private final LedgerPostingService ledger;
    private final CustomerRiskService risk;

    public WalletFundingService(JdbcClient jdbc, PartnerSimulationService partners, WalletService wallets,
            LedgerPostingService ledger, CustomerRiskService risk) {
        this.jdbc = jdbc;
        this.partners = partners;
        this.wallets = wallets;
        this.ledger = ledger;
        this.risk = risk;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Funding start(UUID customerId, Operation operation, String requestReference, Long amountMinor) {
        return startOperation(customerId, null, operation, requestReference, amountMinor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Funding startDomestic(UUID customerId, UUID recipientCustomerId, String requestReference, Long amountMinor) {
        return startOperation(customerId, recipientCustomerId, Operation.DOMESTIC_TRANSFER, requestReference, amountMinor);
    }

    private Funding startOperation(UUID customerId, UUID recipientCustomerId, Operation operation,
            String requestReference, Long amountMinor) {
        if (operation == null || (operation == Operation.DOMESTIC_TRANSFER) != (recipientCustomerId != null)
                || customerId.equals(recipientCustomerId) || amountMinor == null || amountMinor <= 0 || requestReference == null
                || !requestReference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_FUNDING_REQUEST",
                    "Provide an operation, a reference and a positive amount in minor units.");
        }

        // Acquire both customers in one fixed order, including concurrent A-to-B and B-to-A submissions.
        UUID secondCustomer = recipientCustomerId == null ? customerId : recipientCustomerId;
        var customerIds = jdbc.sql("""
                SELECT id FROM customers WHERE id IN (:first, :second) ORDER BY id FOR UPDATE
                """).param("first", customerId).param("second", secondCustomer).query(UUID.class).list();
        if (!customerIds.contains(customerId)) {
            throw problem(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "The customer does not exist.");
        }
        if (!customerIds.contains(secondCustomer)) {
            throw problem(HttpStatus.CONFLICT, "RECIPIENT_WALLET_UNAVAILABLE", "The recipient wallet is unavailable.");
        }

        var existing = jdbc.sql("SELECT " + FIELDS + """
                FROM wallet_funding_operations WHERE customer_id = :customer AND request_reference = :reference
                """).param("customer", customerId).param("reference", requestReference)
                .query(WalletFundingService::map).optional();
        if (existing.isPresent()) {
            Funding saved = existing.get();
            if (saved.operation() != operation || saved.amountMinor() != amountMinor
                    || !Objects.equals(saved.recipientCustomerId(), recipientCustomerId)) {
                throw problem(HttpStatus.CONFLICT, "FUNDING_REQUEST_CONFLICT",
                        "This reference identifies a different funding request.");
            }
            return saved;
        }

        // Match the ledger posting lock order so opposite transfers cannot lock each other out.
        jdbc.sql("""
                SELECT customer_id FROM customer_onboarding
                WHERE customer_id IN (:first, :second) ORDER BY customer_id FOR UPDATE
                """).param("first", customerId).param("second", secondCustomer).query(UUID.class).list();
        Wallet wallet = activeWallet(customerId, "ACTIVE_SIMULATED_WALLET_REQUIRED");
        Wallet recipient = recipientCustomerId == null ? null
                : activeWallet(recipientCustomerId, "RECIPIENT_WALLET_UNAVAILABLE");
        if (recipient != null && (wallet.route() != recipient.route()
                || !wallet.currency().equals(recipient.currency()))) {
            throw problem(HttpStatus.CONFLICT, "DOMESTIC_ROUTE_REQUIRED",
                    "Both wallets must use the same market, partner and currency.");
        }
        if (recipient != null && jdbc.sql("""
                SELECT COALESCE((
                    SELECT status IN ('OPEN', 'RESTRICTED') FROM customer_risk_reviews
                    WHERE customer_id = :recipient ORDER BY review_sequence DESC LIMIT 1
                ), false)
                """).param("recipient", recipientCustomerId).query(Boolean.class).single()) {
            throw problem(HttpStatus.CONFLICT, "RECIPIENT_WALLET_UNAVAILABLE", "The recipient wallet is unavailable.");
        }

        UUID id = UUID.randomUUID();
        UUID holdId = null;
        if (operation != Operation.TOP_UP) {
            var assessment = risk.assess(customerId, CustomerRiskService.Operation.valueOf(operation.name()),
                    wallet.currency(), amountMinor);
            if (assessment.decision() != CustomerRiskService.Decision.ALLOW) {
                throw problem(HttpStatus.CONFLICT, assessment.reasonCode(),
                        "The outgoing operation is blocked or requires review under the current risk policy.");
            }
            holdId = wallets.placeHold(customerId, "funding:" + id, amountMinor).id();
        }

        var submitted = partners.submit(customerId, recipientCustomerId, PartnerAdapter.Operation.valueOf(operation.name()),
                "funding:" + id, amountMinor);
        if (submitted.partner() != wallet.route() || !submitted.currencyCode().equals(wallet.currency())
                || !submitted.command().walletReference().equals(wallet.reference())
                || !Objects.equals(submitted.command().recipientWalletReference(),
                        recipient == null ? null : recipient.reference())
                || submitted.status() != PartnerAdapter.Status.PENDING) {
            throw problem(HttpStatus.CONFLICT, "FUNDING_PARTNER_MISMATCH", "The simulator returned an unexpected operation.");
        }

        return jdbc.sql("""
                INSERT INTO wallet_funding_operations (id, customer_id, recipient_customer_id, request_reference, operation,
                    amount_minor, partner_code, currency_code, partner_reference, hold_id)
                VALUES (:id, :customer, :recipient, :reference, :operation, :amount, :partner, :currency, :partnerReference, :hold)
                RETURNING
                """ + FIELDS).param("id", id).param("customer", customerId)
                .param("recipient", recipientCustomerId, java.sql.Types.OTHER)
                .param("reference", requestReference).param("operation", operation.name()).param("amount", amountMinor)
                .param("partner", submitted.partner().name()).param("currency", submitted.currencyCode())
                .param("partnerReference", UUID.fromString(submitted.partnerReference()))
                .param("hold", holdId, java.sql.Types.OTHER).query(WalletFundingService::map).single();
    }

    @Transactional(readOnly = true)
    public Funding status(UUID customerId, UUID id) {
        return find(customerId, id, false, false);
    }

    @Transactional(readOnly = true)
    public Funding domesticStatus(UUID customerId, UUID id) {
        return find(customerId, id, false, true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Funding reconcile(UUID customerId, UUID id, String actor) {
        return reconcileOperation(customerId, id, actor, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Funding reconcileDomestic(UUID customerId, UUID id, String actor) {
        return reconcileOperation(customerId, id, actor, true);
    }

    private Funding reconcileOperation(UUID customerId, UUID id, String actor, boolean domestic) {
        Funding pending = find(customerId, id, true, domestic);
        if (pending.status() != PartnerAdapter.Status.PENDING) {
            return pending;
        }

        var outcome = partners.inquire(pending.partner(), pending.partnerReference());
        String expectedRecipient = pending.recipientCustomerId() == null ? null
                : activeWallet(pending.recipientCustomerId(), "RECIPIENT_WALLET_UNAVAILABLE").reference();
        if (outcome.command().amountMinor() != pending.amountMinor()
                || !Objects.equals(expectedRecipient, outcome.command().recipientWalletReference())
                || !outcome.command().operation().name().equals(pending.operation().name())
                || !outcome.command().requestReference().equals("funding:" + pending.id())
                || !outcome.currencyCode().equals(pending.currencyCode())) {
            throw problem(HttpStatus.CONFLICT, "FUNDING_PARTNER_MISMATCH", "The simulator result does not match this funding request.");
        }
        if (outcome.status() == PartnerAdapter.Status.PENDING) {
            return pending;
        }

        UUID journalId = null;
        if (outcome.status() == PartnerAdapter.Status.CONFIRMED) {
            var event = new LedgerPostingService.Confirmation(customerId, pending.recipientCustomerId(),
                    LedgerPostingService.Movement.valueOf(pending.operation().name()),
                    "funding:" + pending.partnerReference(), pending.amountMinor(), pending.holdId());
            journalId = ledger.postSimulatedConfirmation(event, actor).journal().id();
        } else if (pending.holdId() != null) {
            wallets.releaseHold(customerId, pending.holdId());
        }

        return jdbc.sql("""
                UPDATE wallet_funding_operations
                SET status = :status, journal_id = :journal, resolved_at = clock_timestamp()
                WHERE id = :id RETURNING
                """ + FIELDS).param("status", outcome.status().name())
                .param("journal", journalId, java.sql.Types.OTHER).param("id", id)
                .query(WalletFundingService::map).single();
    }

    private Funding find(UUID customerId, UUID id, boolean lock, boolean domestic) {
        return jdbc.sql("SELECT " + FIELDS + """
                FROM wallet_funding_operations WHERE id = :id AND customer_id = :customer
                    AND (operation = 'DOMESTIC_TRANSFER') = :domestic
                """ + (lock ? " FOR UPDATE" : "")).param("id", id).param("customer", customerId)
                .param("domestic", domestic)
                .query(WalletFundingService::map).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "FUNDING_NOT_FOUND",
                                "No funding operation exists for this customer and reference."));
    }

    private Wallet activeWallet(UUID customerId, String errorCode) {
        return jdbc.sql("""
                SELECT wallet_reference, partner_code, currency_code FROM customer_onboarding
                WHERE customer_id = :customer AND mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                """).param("customer", customerId)
                .query((rs, row) -> new Wallet(rs.getString("wallet_reference"),
                        PartnerAdapter.Route.valueOf(rs.getString("partner_code")), rs.getString("currency_code")))
                .optional().orElseThrow(() -> problem(HttpStatus.CONFLICT, errorCode,
                        "The customer must have an active simulated wallet."));
    }

    private static Funding map(ResultSet rs, int row) throws SQLException {
        return new Funding(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getObject("recipient_customer_id", UUID.class),
                rs.getString("request_reference"), Operation.valueOf(rs.getString("operation")),
                rs.getLong("amount_minor"), PartnerAdapter.Route.valueOf(rs.getString("partner_code")),
                rs.getString("currency_code"), rs.getObject("partner_reference", UUID.class),
                rs.getObject("hold_id", UUID.class), rs.getObject("journal_id", UUID.class),
                PartnerAdapter.Status.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("resolved_at", OffsetDateTime.class));
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Operation { TOP_UP, CASH_OUT, DOMESTIC_TRANSFER }

    public record Funding(UUID id, UUID customerId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID recipientCustomerId,
            String requestReference, Operation operation,
            long amountMinor, PartnerAdapter.Route partner, String currencyCode, UUID partnerReference,
            UUID holdId, UUID journalId, PartnerAdapter.Status status, OffsetDateTime createdAt,
            OffsetDateTime resolvedAt) {}

    private record Wallet(String reference, PartnerAdapter.Route route, String currency) {}
}
