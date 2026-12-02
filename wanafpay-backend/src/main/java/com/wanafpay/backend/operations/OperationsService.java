package com.wanafpay.backend.operations;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

import com.wanafpay.backend.ledger.LedgerPostingService;
import com.wanafpay.backend.ledger.LedgerPostingService.Movement;
import com.wanafpay.backend.ledger.WalletService;

@Service
public class OperationsService {

    private static final String ADJUSTMENT_FIELDS = """
            id, case_id, wallet_reference, currency_code, expected_balance_minor, partner_balance_minor,
            direction, amount_minor, reason, status, proposed_by, proposed_at, decided_by, decided_at,
            decision_note, journal_id
            """;
    private static final String NOTIFICATION_FIELDS = """
            id,event_type,direction,subject_id,journal_id,currency_code,amount_minor,created_at,read_at
            """;
    private final JdbcClient jdbc;
    private final LedgerPostingService ledger;
    private final WalletService wallets;

    public OperationsService(JdbcClient jdbc, LedgerPostingService ledger, WalletService wallets) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.wallets = wallets;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Adjustment propose(UUID caseId, String reason, String actor) {
        String note = note(reason);
        if (caseId == null) {
            throw problem(HttpStatus.BAD_REQUEST, "ADJUSTMENT_CASE_REQUIRED", "Provide the support case ID.");
        }
        Evidence evidence = jdbc.sql("""
                SELECT w.wallet_reference,r.currency_code,i.expected_amount_minor,i.partner_amount_minor
                FROM support_cases c
                JOIN reconciliation_items i ON i.run_id=c.reconciliation_run_id
                    AND i.category=c.reconciliation_category AND i.reference=c.reconciliation_reference
                JOIN reconciliation_runs r ON r.id=i.run_id
                JOIN customer_onboarding w ON w.wallet_reference::text=i.reference
                    AND w.currency_code=r.currency_code AND w.partner_code=r.partner_code
                    AND w.mode='SIMULATED' AND w.status='WALLET_ACTIVE'
                WHERE c.id=:caseId AND c.status<>'RESOLVED' AND i.category='WALLET_BALANCE'
                  AND i.outcome='AMOUNT_MISMATCH'
                """).param("caseId", caseId).query(Evidence.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "ADJUSTMENT_EVIDENCE_REQUIRED",
                                "An open support case with a confirmed wallet-balance mismatch is required."));
        BigDecimal delta = evidence.partnerAmountMinor().subtract(evidence.expectedAmountMinor());
        long amount;
        try {
            amount = delta.abs().longValueExact();
        } catch (ArithmeticException exception) {
            throw problem(HttpStatus.BAD_REQUEST, "ADJUSTMENT_AMOUNT_UNSUPPORTED", "The statement difference exceeds journal limits.");
        }
        if (amount == 0 || evidence.partnerAmountMinor().signum() < 0) {
            throw problem(HttpStatus.BAD_REQUEST, "ADJUSTMENT_AMOUNT_UNSUPPORTED",
                    "The correction requires a nonzero difference and a non-negative reported wallet balance.");
        }
        return jdbc.sql("""
                INSERT INTO wallet_adjustments (id,case_id,wallet_reference,currency_code,expected_balance_minor,
                    partner_balance_minor,direction,amount_minor,reason,proposed_by)
                VALUES (:id,:caseId,:wallet,:currency,:expected,:reported,:direction,:amount,:reason,:actor)
                ON CONFLICT (case_id) WHERE status IN ('PENDING','APPROVED') DO NOTHING RETURNING
                """ + ADJUSTMENT_FIELDS).param("id", UUID.randomUUID()).param("caseId", caseId)
                .param("wallet", evidence.walletReference()).param("currency", evidence.currencyCode())
                .param("expected", evidence.expectedAmountMinor()).param("reported", evidence.partnerAmountMinor())
                .param("direction", delta.signum() > 0 ? "CREDIT" : "DEBIT").param("amount", amount)
                .param("reason", note).param("actor", actor).query(Adjustment.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "CASE_ADJUSTMENT_EXISTS", "This case already has a pending or approved adjustment."));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Adjustment decide(UUID id, Decision decision, String decisionNote, String actor) {
        if (decision == null) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_ADJUSTMENT_DECISION", "Choose APPROVED or REJECTED.");
        }
        String note = note(decisionNote);
        Adjustment current = find(id, true);
        if (current.proposedBy().equals(actor)) {
            throw problem(HttpStatus.FORBIDDEN, "INDEPENDENT_ADJUSTMENT_APPROVER_REQUIRED", "A different reviewer must decide.");
        }
        if (current.status() != Status.PENDING) {
            if (current.status().name().equals(decision.name()) && note.equals(current.decisionNote())) {
                return current;
            }
            throw problem(HttpStatus.CONFLICT, "ADJUSTMENT_DECISION_FINAL", "This adjustment already has a decision.");
        }
        UUID journal = null;
        if (decision == Decision.APPROVED) {
            journal = apply(current, actor);
        }
        return jdbc.sql("""
                UPDATE wallet_adjustments SET status=:status,decided_by=:actor,decided_at=clock_timestamp(),
                    decision_note=:note,journal_id=:journal
                WHERE id=:id RETURNING
                """ + ADJUSTMENT_FIELDS).param("status", decision.name()).param("actor", actor).param("note", note)
                .param("journal", journal, java.sql.Types.OTHER).param("id", id).query(Adjustment.class).single();
    }

    @Transactional(readOnly = true)
    public Adjustment adjustment(UUID id) {
        return find(id, false);
    }

    @Transactional(readOnly = true)
    public List<Adjustment> adjustments(Status status, int limit, int offset) {
        page(limit, offset);
        return jdbc.sql("SELECT " + ADJUSTMENT_FIELDS + """
                FROM wallet_adjustments WHERE (CAST(:status AS TEXT) IS NULL OR status=:status)
                ORDER BY proposed_at DESC,id LIMIT :limit OFFSET :offset
                """).param("status", status == null ? null : status.name(), java.sql.Types.VARCHAR)
                .param("limit", limit).param("offset", offset).query(Adjustment.class).list();
    }

    @Transactional(readOnly = true)
    public Receipt receipt(UUID journalId) {
        var header = ledger.getJournal(journalId).journal();
        return new Receipt(header.id(), header.mode(), header.movement(), header.amountMinor(), header.currencyCode(),
                header.partnerCode(), header.partnerEventReference(), header.postedAt());
    }

    @Transactional(readOnly = true)
    public List<Notification> notifications(UUID customerId, boolean unread, int limit, int offset) {
        page(limit, offset);
        return jdbc.sql("SELECT " + NOTIFICATION_FIELDS + """
                FROM customer_operation_notifications WHERE customer_id=:customer AND (NOT :unread OR read_at IS NULL)
                ORDER BY created_at DESC,id LIMIT :limit OFFSET :offset
                """).param("customer", customerId).param("unread", unread).param("limit", limit).param("offset", offset)
                .query(Notification.class).list();
    }

    @Transactional
    public Notification markRead(UUID customerId, UUID id) {
        return jdbc.sql("""
                UPDATE customer_operation_notifications SET read_at=COALESCE(read_at,clock_timestamp())
                WHERE id=:id AND customer_id=:customer RETURNING
                """ + NOTIFICATION_FIELDS).param("id", id).param("customer", customerId)
                .query(Notification.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND", "The notification does not exist."));
    }

    private UUID apply(Adjustment selected, String actor) {
        String caseStatus = jdbc.sql("SELECT status FROM support_cases WHERE id=:id FOR UPDATE")
                .param("id", selected.caseId()).query(String.class).single();
        if ("RESOLVED".equals(caseStatus)) {
            throw problem(HttpStatus.CONFLICT, "ADJUSTMENT_CASE_CLOSED", "Reopen the support case before approval.");
        }
        UUID customer = jdbc.sql("""
                SELECT customer_id FROM customer_onboarding
                WHERE wallet_reference=:wallet AND mode='SIMULATED' AND status='WALLET_ACTIVE'
                    AND currency_code=:currency FOR UPDATE
                """).param("wallet", selected.walletReference()).param("currency", selected.currencyCode()).query(UUID.class)
                .optional().orElseThrow(() -> problem(HttpStatus.CONFLICT, "ADJUSTMENT_WALLET_UNAVAILABLE", "The matched wallet is unavailable."));

        if (wallets.balance(customer).postedMinor().compareTo(selected.expectedBalanceMinor()) != 0) {
            throw problem(HttpStatus.CONFLICT, "ADJUSTMENT_STALE_EVIDENCE",
                    "The wallet balance changed after reconciliation. Use a new statement before adjusting it.");
        }
        boolean debit = selected.direction() == Direction.DEBIT;
        String event = "adjustment:" + selected.id();
        UUID hold = debit ? wallets.placeHold(customer, event, selected.amountMinor()).id() : null;
        var confirmation = new LedgerPostingService.Confirmation(customer, null,
                debit ? Movement.ADJUSTMENT_DEBIT : Movement.ADJUSTMENT_CREDIT, event, selected.amountMinor(), hold);
        return ledger.postSimulatedConfirmation(confirmation, actor).journal().id();
    }

    private Adjustment find(UUID id, boolean lock) {
        return jdbc.sql("SELECT " + ADJUSTMENT_FIELDS + " FROM wallet_adjustments WHERE id=:id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(Adjustment.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "ADJUSTMENT_NOT_FOUND", "The adjustment does not exist."));
    }

    private static String note(String value) {
        String stripped = value == null ? "" : value.strip();
        if (stripped.isEmpty() || stripped.length() > 500) {
            throw problem(HttpStatus.BAD_REQUEST, "ADJUSTMENT_NOTE_REQUIRED", "Enter a reason of 1 to 500 characters.");
        }
        return stripped;
    }

    private static void page(int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_OPERATIONS_PAGE", "Use a limit of 1 to 100 and a non-negative offset.");
        }
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Direction { CREDIT, DEBIT }
    public enum Status { PENDING, APPROVED, REJECTED }
    public enum Decision { APPROVED, REJECTED }
    public record Adjustment(UUID id, UUID caseId, UUID walletReference, String currencyCode,
            BigDecimal expectedBalanceMinor, BigDecimal partnerBalanceMinor, Direction direction, long amountMinor,
            String reason, Status status, String proposedBy, OffsetDateTime proposedAt, String decidedBy,
            OffsetDateTime decidedAt, String decisionNote, UUID journalId) {}
    public record Receipt(UUID journalId, String mode, Movement movement, long amountMinor, String currencyCode,
            String partnerCode, String reference, OffsetDateTime postedAt) {}
    public record Notification(UUID id, String eventType, String direction, UUID subjectId, UUID journalId,
            String currencyCode, Long amountMinor, OffsetDateTime createdAt, OffsetDateTime readAt) {}
    private record Evidence(UUID walletReference, String currencyCode, BigDecimal expectedAmountMinor, BigDecimal partnerAmountMinor) {}
}
