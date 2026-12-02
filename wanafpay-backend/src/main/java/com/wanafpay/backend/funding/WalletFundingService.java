package com.wanafpay.backend.funding;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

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
            id, customer_id, request_reference, operation, amount_minor, partner_code,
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
        if (operation == null || amountMinor == null || amountMinor <= 0 || requestReference == null
                || !requestReference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_FUNDING_REQUEST",
                    "Provide an operation, a reference and a positive amount in minor units.");
        }

        // Serialize requests for the same customer and coordinate with customer risk updates.
        jdbc.sql("SELECT id FROM customers WHERE id = :customer FOR UPDATE")
                .param("customer", customerId).query(UUID.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "The customer does not exist."));

        var existing = jdbc.sql("SELECT " + FIELDS + """
                FROM wallet_funding_operations WHERE customer_id = :customer AND request_reference = :reference
                """).param("customer", customerId).param("reference", requestReference)
                .query(WalletFundingService::map).optional();
        if (existing.isPresent()) {
            Funding saved = existing.get();
            if (saved.operation() != operation || saved.amountMinor() != amountMinor) {
                throw problem(HttpStatus.CONFLICT, "FUNDING_REQUEST_CONFLICT",
                        "This reference identifies a different funding request.");
            }
            return saved;
        }

        Wallet wallet = jdbc.sql("""
                SELECT wallet_reference, partner_code, currency_code FROM customer_onboarding
                WHERE customer_id = :customer AND mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                FOR UPDATE
                """).param("customer", customerId)
                .query((rs, row) -> new Wallet(rs.getString("wallet_reference"),
                        PartnerAdapter.Route.valueOf(rs.getString("partner_code")), rs.getString("currency_code")))
                .optional().orElseThrow(() -> problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLET_REQUIRED",
                        "The customer must have an active simulated wallet."));

        UUID id = UUID.randomUUID();
        UUID holdId = null;
        if (operation == Operation.CASH_OUT) {
            var assessment = risk.assess(customerId, CustomerRiskService.Operation.CASH_OUT,
                    wallet.currency(), amountMinor);
            if (assessment.decision() != CustomerRiskService.Decision.ALLOW) {
                throw problem(HttpStatus.CONFLICT, assessment.reasonCode(),
                        "The cash-out is blocked or requires review under the current risk policy.");
            }
            holdId = wallets.placeHold(customerId, "funding:" + id, amountMinor).id();
        }

        var submitted = partners.submit(customerId, null, PartnerAdapter.Operation.valueOf(operation.name()),
                "funding:" + id, amountMinor);
        if (submitted.partner() != wallet.route() || !submitted.currencyCode().equals(wallet.currency())
                || !submitted.command().walletReference().equals(wallet.reference())
                || submitted.status() != PartnerAdapter.Status.PENDING) {
            throw problem(HttpStatus.CONFLICT, "FUNDING_PARTNER_MISMATCH", "The simulator returned an unexpected operation.");
        }

        return jdbc.sql("""
                INSERT INTO wallet_funding_operations (id, customer_id, request_reference, operation,
                    amount_minor, partner_code, currency_code, partner_reference, hold_id)
                VALUES (:id, :customer, :reference, :operation, :amount, :partner, :currency, :partnerReference, :hold)
                RETURNING
                """ + FIELDS).param("id", id).param("customer", customerId)
                .param("reference", requestReference).param("operation", operation.name()).param("amount", amountMinor)
                .param("partner", submitted.partner().name()).param("currency", submitted.currencyCode())
                .param("partnerReference", UUID.fromString(submitted.partnerReference()))
                .param("hold", holdId, java.sql.Types.OTHER).query(WalletFundingService::map).single();
    }

    @Transactional(readOnly = true)
    public Funding status(UUID customerId, UUID id) {
        return find(customerId, id, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Funding reconcile(UUID customerId, UUID id, String actor) {
        Funding pending = find(customerId, id, true);
        if (pending.status() != PartnerAdapter.Status.PENDING) {
            return pending;
        }

        var outcome = partners.inquire(pending.partner(), pending.partnerReference());
        if (outcome.command().amountMinor() != pending.amountMinor()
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
            var event = new LedgerPostingService.Confirmation(customerId, null,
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

    private Funding find(UUID customerId, UUID id, boolean lock) {
        return jdbc.sql("SELECT " + FIELDS + """
                FROM wallet_funding_operations WHERE id = :id AND customer_id = :customer
                """ + (lock ? " FOR UPDATE" : "")).param("id", id).param("customer", customerId)
                .query(WalletFundingService::map).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "FUNDING_NOT_FOUND",
                                "No funding operation exists for this customer and reference."));
    }

    private static Funding map(ResultSet rs, int row) throws SQLException {
        return new Funding(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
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

    public enum Operation { TOP_UP, CASH_OUT }

    public record Funding(UUID id, UUID customerId, String requestReference, Operation operation,
            long amountMinor, PartnerAdapter.Route partner, String currencyCode, UUID partnerReference,
            UUID holdId, UUID journalId, PartnerAdapter.Status status, OffsetDateTime createdAt,
            OffsetDateTime resolvedAt) {}

    private record Wallet(String reference, PartnerAdapter.Route route, String currency) {}
}
