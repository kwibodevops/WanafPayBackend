package com.wanafpay.backend.settlement;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

import com.wanafpay.backend.developer.MerchantWebhookService;
import com.wanafpay.backend.ledger.LedgerPostingService;

@Service
public class MerchantSettlementService {
    private static final String FIELDS = """
            id, merchant_id, request_reference, payout_change_id, amount_minor, currency_code, status,
            journal_id, requested_at, resolved_at
            """;

    private final JdbcClient jdbc;
    private final LedgerPostingService ledger;
    private final MerchantWebhookService webhooks;

    public MerchantSettlementService(JdbcClient jdbc, LedgerPostingService ledger, MerchantWebhookService webhooks) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.webhooks = webhooks;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Summary summary(UUID merchantId, String actor) {
        Market market = market(merchantId, false);
        requireFinance(merchantId, actor);
        var history = jdbc.sql("SELECT " + FIELDS + """
                FROM merchant_settlements WHERE merchant_id=:merchant ORDER BY requested_at DESC, id DESC LIMIT 50
                """).param("merchant", merchantId).query(Settlement.class).list();
        return new Summary(balance(merchantId, market.currencyCode()), history);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Settlement request(UUID merchantId, String reference, Long amount, String actor) {
        if (reference == null || !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$") || amount == null || amount <= 0) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_SETTLEMENT_REQUEST", "Provide a reference and a positive amount.");
        }
        Market market = market(merchantId, true);
        requireFinance(merchantId, actor);
        var replay = jdbc.sql("SELECT " + FIELDS + """
                FROM merchant_settlements WHERE merchant_id=:merchant AND request_reference=:reference
                """).param("merchant", merchantId).param("reference", reference).query(Settlement.class).optional();
        if (replay.isPresent()) {
            if (replay.get().amountMinor() != amount) {
                throw problem(HttpStatus.CONFLICT, "SETTLEMENT_REQUEST_CONFLICT", "This reference has different terms.");
            }
            return replay.get();
        }
        if (!"APPROVED".equals(market.kybStatus())) {
            throw problem(HttpStatus.CONFLICT, "MERCHANT_KYB_REQUIRED", "Merchant verification approval is required.");
        }
        UUID destination = jdbc.sql("""
                SELECT id FROM merchant_payout_changes WHERE merchant_id=:merchant AND status='APPROVED'
                ORDER BY decided_at DESC, proposed_at DESC, id DESC LIMIT 1
                """).param("merchant", merchantId).query(UUID.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "APPROVED_PAYOUT_REQUIRED", "Approve a payout destination first."));
        if (balance(merchantId, market.currencyCode()).availableMinor().compareTo(BigDecimal.valueOf(amount)) < 0) {
            throw problem(HttpStatus.CONFLICT, "SETTLEMENT_BALANCE_TOO_LOW", "The available merchant payable is too low.");
        }

        return jdbc.sql("""
                INSERT INTO merchant_settlements (id, merchant_id, request_reference, payout_change_id, amount_minor, currency_code)
                VALUES (:id, :merchant, :reference, :destination, :amount, :currency)
                RETURNING
                """ + FIELDS).param("id", UUID.randomUUID()).param("merchant", merchantId).param("reference", reference)
                .param("destination", destination).param("amount", amount).param("currency", market.currencyCode())
                .query(Settlement.class).single();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Settlement resolve(UUID merchantId, UUID id, Status status, String actor) {
        if (status != Status.CONFIRMED && status != Status.FAILED) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_SETTLEMENT_OUTCOME", "Choose CONFIRMED or FAILED.");
        }
        Market market = market(merchantId, true);
        Settlement previous = jdbc.sql("SELECT " + FIELDS + """
                FROM merchant_settlements WHERE merchant_id=:merchant AND id=:id
                """).param("merchant", merchantId).param("id", id).query(Settlement.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "SETTLEMENT_NOT_FOUND", "The settlement does not exist."));
        if (previous.status() == status) {
            return previous;
        }
        if (previous.status() != Status.PENDING) {
            throw problem(HttpStatus.CONFLICT, "SETTLEMENT_OUTCOME_FINAL", "A different terminal outcome is already recorded.");
        }
        UUID journal = status == Status.CONFIRMED
                ? ledger.postMerchantPayout(merchantId, id, market.partner(), market.currencyCode(), previous.amountMinor(), actor)
                : null;
        Settlement result = jdbc.sql("""
                UPDATE merchant_settlements SET status=:status, journal_id=:journal, resolved_at=clock_timestamp()
                WHERE id=:id RETURNING
                """ + FIELDS).param("status", status.name()).param("id", id).param("journal", journal, java.sql.Types.OTHER)
                .query(Settlement.class).single();
        webhooks.record(merchantId, status == Status.CONFIRMED ? "settlement.confirmed" : "settlement.failed", id,
                Map.of("settlementId", id, "amountMinor", result.amountMinor(), "currencyCode", result.currencyCode()));
        return result;
    }

    public Balance balance(UUID merchant, String currency) {
        return jdbc.sql("""
                SELECT posted, reserved, posted - reserved AS available_minor FROM (
                    SELECT COALESCE((
                        SELECT sum(CASE WHEN e.side='CREDIT' THEN e.amount_minor ELSE -e.amount_minor END)
                        FROM ledger.accounts a JOIN ledger.entries e ON e.account_id=a.id
                        WHERE a.merchant_id=:merchant AND a.currency_code=:currency
                    ),0) AS posted,
                    COALESCE((
                        SELECT sum(amount_minor) FROM merchant_settlements
                        WHERE merchant_id=:merchant AND currency_code=:currency AND status='PENDING'
                    ),0) AS reserved
                ) totals
                """).param("merchant", merchant).param("currency", currency)
                .query((rs, row) -> new Balance(currency, rs.getBigDecimal("posted"), rs.getBigDecimal("reserved"),
                        rs.getBigDecimal("available_minor"))).single();
    }

    private Market market(UUID id, boolean lock) {
        return jdbc.sql("""
                SELECT a.currency_code, m.kyb_status
                FROM merchants m JOIN markets a ON a.country_code=m.country_code WHERE m.id=:id
                """ + (lock ? " FOR UPDATE OF m" : "")).param("id", id)
                .query((rs, row) -> new Market(rs.getString("currency_code"), rs.getString("kyb_status")))
                .optional().orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "MERCHANT_NOT_FOUND", "The merchant does not exist."));
    }

    private void requireFinance(UUID id, String actor) {
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM merchant_staff WHERE merchant_id=:id AND username=:actor
                    AND revoked_at IS NULL AND role IN ('OWNER','FINANCE'))
                """).param("id", id).param("actor", actor).query(Boolean.class).single()) {
            throw problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED", "The merchant role does not permit settlements.");
        }
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Status { PENDING, CONFIRMED, FAILED }
    public record Settlement(UUID id, UUID merchantId, String requestReference, UUID payoutChangeId,
            long amountMinor, String currencyCode, Status status, UUID journalId, OffsetDateTime requestedAt,
            OffsetDateTime resolvedAt) {}
    public record Balance(String currencyCode, BigDecimal postedMinor, BigDecimal reservedMinor, BigDecimal availableMinor) {}
    public record Summary(Balance balance, List<Settlement> settlements) {}
    private record Market(String currencyCode, String kybStatus) {
        String partner() { return currencyCode.equals("TZS") ? "SELCOM" : "UAE_PARTNER"; }
    }
}
