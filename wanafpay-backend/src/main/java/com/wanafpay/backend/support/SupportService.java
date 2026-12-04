package com.wanafpay.backend.support;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class SupportService {

    private static final String CASE_FIELDS = """
            id, origin, topic, summary, transaction_reference, reconciliation_run_id, reconciliation_category,
            reconciliation_reference, status, opened_by, assigned_to, opened_at, updated_at, resolved_at, merchant_id
            """;
    private final JdbcClient jdbc;
    private final InMemoryUserDetailsManager staff;

    public SupportService(JdbcClient jdbc, InMemoryUserDetailsManager staff) {
        this.jdbc = jdbc;
        this.staff = staff;
    }

    @Transactional
    public CaseRecord open(OpenRequest request, String actor) {
        String summary = request.summary() == null ? "" : request.summary().strip();
        if (request.topic() == null || request.topic() == Topic.RECONCILIATION || summary.isEmpty() || summary.length() > 180
                || (request.transactionReference() != null && !validReference(request.transactionReference()))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_SUPPORT_CASE", "Provide a topic, summary and optional reference.");
        }
        return jdbc.sql("""
                INSERT INTO support_cases (id,origin,topic,summary,transaction_reference,opened_by)
                VALUES (:id,'MANUAL',:topic,:summary,:reference,:actor)
                RETURNING
                """ + CASE_FIELDS).param("id", UUID.randomUUID()).param("topic", request.topic().name())
                .param("summary", summary).param("reference", request.transactionReference(), java.sql.Types.VARCHAR)
                .param("actor", actor).query(CaseRecord.class).single();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CaseDetail detail(UUID id) {
        CaseRecord record = find(id, false);
        Evidence evidence = record.reconciliationRunId() == null ? null : jdbc.sql("""
                SELECT r.partner_code,r.currency_code,r.statement_reference,r.from_at,r.to_at,
                       i.outcome,i.expected_amount_minor,i.partner_amount_minor,
                       i.partner_amount_minor-i.expected_amount_minor AS difference_minor
                FROM reconciliation_runs r JOIN reconciliation_items i ON i.run_id=r.id
                WHERE r.id=:run AND i.category=:category AND i.reference=:reference
                """).param("run", record.reconciliationRunId()).param("category", record.reconciliationCategory())
                .param("reference", record.reconciliationReference()).query(Evidence.class).single();
        return new CaseDetail(record, evidence);
    }

    @Transactional(readOnly = true)
    public List<CaseRecord> queue(Status status, Origin origin, Boolean assigned, int limit, int offset) {
        validatePage(limit, offset);
        return jdbc.sql("SELECT " + CASE_FIELDS + """
                FROM support_cases
                WHERE (CAST(:status AS text) IS NULL OR status=:status)
                  AND (CAST(:origin AS text) IS NULL OR origin=:origin)
                  AND (CAST(:assigned AS boolean) IS NULL OR (assigned_to IS NOT NULL)=:assigned)
                ORDER BY updated_at DESC,id LIMIT :limit OFFSET :offset
                """).param("status", status == null ? null : status.name(), java.sql.Types.VARCHAR)
                .param("origin", origin == null ? null : origin.name(), java.sql.Types.VARCHAR)
                .param("assigned", assigned, java.sql.Types.BOOLEAN)
                .param("limit", limit).param("offset", offset).query(CaseRecord.class).list();
    }

    @Transactional(readOnly = true)
    public List<CaseEvent> timeline(UUID id, int limit, int offset) {
        validatePage(limit, offset);
        find(id, false);
        return jdbc.sql("""
                SELECT id, actor, action, note, assignee, occurred_at FROM support_case_events
                WHERE case_id=:id ORDER BY id DESC LIMIT :limit OFFSET :offset
                """).param("id", id).param("limit", limit).param("offset", offset).query(CaseEvent.class).list();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CaseRecord act(UUID id, ActionRequest request, String actor, boolean admin) {
        if (request.action() == null) {
            throw problem(HttpStatus.BAD_REQUEST, "SUPPORT_ACTION_REQUIRED", "Choose a case action.");
        }
        String note = request.note() == null ? null : request.note().strip();
        if (note != null && (note.isEmpty() || note.length() > 2000)
                || ((request.action() == Action.NOTE || request.action() == Action.RESOLVE
                    || request.action() == Action.REOPEN) && note == null)
                || ((request.action() == Action.ASSIGN) != (request.assignee() != null))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_SUPPORT_ACTION", "Provide the fields required for this case action.");
        }

        CaseRecord current = find(id, true);
        Status next = current.status();
        String assignee = current.assignedTo();
        String event;
        switch (request.action()) {
            case ASSIGN -> {
                if (current.status() == Status.RESOLVED) {
                    throw transition();
                }
                String target = validAssignee(request.assignee());
                if (!admin && (!actor.equals(target) || (assignee != null && !actor.equals(assignee)))) {
                    throw denied();
                }
                if (target.equals(assignee) && note == null) {
                    return current;
                }
                assignee = target;
                next = Status.IN_PROGRESS;
                event = "ASSIGNED";
            }
            case NOTE -> event = "NOTE";
            case RESOLVE -> {
                if (current.status() != Status.IN_PROGRESS) {
                    throw transition();
                }
                requireAssignee(current, actor, admin);
                next = Status.RESOLVED;
                event = "RESOLVED";
            }
            case REOPEN -> {
                if (current.status() != Status.RESOLVED) {
                    throw transition();
                }
                requireAssignee(current, actor, admin);
                next = Status.IN_PROGRESS;
                event = "REOPENED";
            }
            default -> throw new IllegalStateException("Unsupported support case action");
        }

        CaseRecord updated = jdbc.sql("""
                UPDATE support_cases SET status=:status, assigned_to=:assignee, updated_at=clock_timestamp(),
                    resolved_at=CASE WHEN :status='RESOLVED' THEN COALESCE(resolved_at,clock_timestamp()) ELSE NULL END
                WHERE id=:id RETURNING
                """ + CASE_FIELDS).param("id", id).param("status", next.name())
                .param("assignee", assignee, java.sql.Types.VARCHAR).query(CaseRecord.class).single();
        // A reply is shown to the merchant only when staff choose to share it on a merchant ticket.
        boolean shared = current.merchantId() != null && Boolean.TRUE.equals(request.shareWithMerchant());
        jdbc.sql("""
                INSERT INTO support_case_events (case_id,actor,action,note,assignee,merchant_visible)
                VALUES (:id,:actor,:action,:note,:assignee,:shared)
                """).param("id", id).param("actor", actor).param("action", event)
                .param("note", note, java.sql.Types.VARCHAR).param("assignee", assignee, java.sql.Types.VARCHAR)
                .param("shared", shared).update();
        return updated;
    }

    @Transactional(readOnly = true)
    public List<TraceItem> trace(String reference, int limit) {
        validatePage(limit, 0);
        if (!validReference(reference)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_TRACE_REFERENCE", "Use one exact transaction ID or reference.");
        }
        return jdbc.sql("""
                SELECT kind,id,status,operation,currency,amount_minor,occurred_at,request_reference,
                    partner_references,journal_ids
                FROM support_transaction_trace WHERE :reference=ANY(search_keys)
                ORDER BY occurred_at DESC, kind, id LIMIT :limit
                """).param("reference", reference).param("limit", limit)
                .query((rs, row) -> new TraceItem(rs.getString("kind"), rs.getObject("id", UUID.class),
                        rs.getString("status"), rs.getString("operation"), rs.getString("currency"),
                        rs.getLong("amount_minor"), rs.getObject("occurred_at", OffsetDateTime.class),
                        rs.getString("request_reference"),
                        Arrays.stream((String[]) rs.getArray("partner_references").getArray()).toList(),
                        Arrays.stream((String[]) rs.getArray("journal_ids").getArray()).toList())).list();
    }

    private CaseRecord find(UUID id, boolean lock) {
        return jdbc.sql("SELECT " + CASE_FIELDS + " FROM support_cases WHERE id=:id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(CaseRecord.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "SUPPORT_CASE_NOT_FOUND", "The support case does not exist."));
    }

    private String validAssignee(String value) {
        String target = value.strip().toLowerCase(Locale.ROOT);
        if (!target.matches("[a-z0-9._-]{1,100}") || !staff.userExists(target)
                || staff.loadUserByUsername(target).getAuthorities().stream().noneMatch(
                        authority -> "ROLE_ADMIN".equals(authority.getAuthority()) || "ROLE_OPERATOR".equals(authority.getAuthority()))) {
            throw problem(HttpStatus.BAD_REQUEST, "SUPPORT_ASSIGNEE_UNAVAILABLE", "Choose a local support staff account.");
        }
        return target;
    }

    private static boolean validReference(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,149}");
    }

    private static void requireAssignee(CaseRecord current, String actor, boolean admin) {
        if (!admin && !actor.equals(current.assignedTo())) {
            throw denied();
        }
    }

    private static void validatePage(int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_SUPPORT_PAGE", "Use a limit between 1 and 100 with a non-negative offset.");
        }
    }

    private static ErrorResponseException transition() {
        return problem(HttpStatus.CONFLICT, "INVALID_SUPPORT_TRANSITION", "The action is unavailable in the current case status.");
    }

    private static ErrorResponseException denied() {
        return problem(HttpStatus.FORBIDDEN, "SUPPORT_CASE_ACCESS_DENIED", "The case assignment does not permit this action.");
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Origin { MANUAL, RECONCILIATION, MERCHANT }
    public enum Topic { PAYMENT, TRANSFER, PAYOUT, REFUND, RECONCILIATION, OTHER }
    public enum Status { OPEN, IN_PROGRESS, RESOLVED }
    public enum Action { ASSIGN, NOTE, RESOLVE, REOPEN }
    public record OpenRequest(Topic topic, String summary, String transactionReference) {}
    public record ActionRequest(Action action, String assignee, String note, Boolean shareWithMerchant) {}
    public record CaseRecord(UUID id, Origin origin, Topic topic, String summary, String transactionReference,
            UUID reconciliationRunId, String reconciliationCategory, String reconciliationReference, Status status,
            String openedBy, String assignedTo, OffsetDateTime openedAt, OffsetDateTime updatedAt, OffsetDateTime resolvedAt,
            UUID merchantId) {}
    public record CaseEvent(long id, String actor, String action, String note, String assignee, OffsetDateTime occurredAt) {}
    public record Evidence(String partnerCode, String currencyCode, String statementReference, OffsetDateTime fromAt,
            OffsetDateTime toAt, String outcome, BigDecimal expectedAmountMinor, BigDecimal partnerAmountMinor,
            BigDecimal differenceMinor) {}
    public record CaseDetail(CaseRecord supportCase, Evidence reconciliationEvidence) {}
    public record TraceItem(String kind, UUID id, String status, String operation, String currency, long amountMinor,
            OffsetDateTime occurredAt, String requestReference, List<String> partnerReferences, List<String> journalIds) {}
}
