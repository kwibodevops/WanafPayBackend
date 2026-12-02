package com.wanafpay.backend.reconciliation;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class ReconciliationService {

    private static final int MAX_ITEMS = 10000;
    private static final BigInteger LIMIT = BigInteger.TEN.pow(38);
    private static final String RUN_FIELDS = """
            id, partner_code, currency_code, statement_reference, from_at, to_at, categories, submitted_by, created_at
            """;
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;
    private final ReconciliationLedgerSource ledger;

    public ReconciliationService(JdbcClient jdbc, JdbcTemplate batches, ReconciliationLedgerSource ledger) {
        this.jdbc = jdbc;
        this.batches = batches;
        this.ledger = ledger;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public RunSummary run(RunRequest request, String actor) {
        if (request.partner() == null || request.statementReference() == null
                || !request.statementReference().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")
                || request.fromAt() == null || request.toAt() == null || request.categories() == null
                || request.categories().isEmpty() || request.categories().size() > Category.values().length
                || request.items() == null || request.items().size() > MAX_ITEMS
                || !request.categories().stream().allMatch(java.util.Objects::nonNull)) {
            throw invalid("Provide a partner, statement reference, window, categories and up to 10000 items.");
        }
        OffsetDateTime from = request.fromAt().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime to = request.toAt().truncatedTo(ChronoUnit.MICROS);
        if (!from.isBefore(to) || !jdbc.sql("SELECT :cutoff <= clock_timestamp()")
                .param("cutoff", to).query(Boolean.class).single()) {
            throw invalid("The statement window must end after it starts and cannot end in the future.");
        }

        var categories = EnumSet.copyOf(request.categories());
        if (categories.size() != request.categories().size()) {
            throw invalid("Each reconciliation category may appear only once.");
        }
        Map<ItemKey, BigInteger> reported = reportedItems(request.items(), categories);
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO reconciliation_runs (id, partner_code, currency_code, statement_reference,
                        from_at, to_at, categories, submitted_by)
                    VALUES (:id, :partner, :currency, :reference, :from, :to, :categories, :actor)
                    """).param("id", id).param("partner", request.partner().name()).param("currency", request.partner().currency())
                    .param("reference", request.statementReference()).param("from", from).param("to", to)
                    .param("categories", String.join(",", categories.stream().map(Enum::name).toList()))
                    .param("actor", actor).update();
        } catch (DuplicateKeyException exception) {
            throw problem(HttpStatus.CONFLICT, "STATEMENT_REFERENCE_ALREADY_USED",
                    "This partner statement reference already has a reconciliation run.");
        }

        Map<ItemKey, BigInteger> expected = new HashMap<>();
        for (Category category : categories) {
            expected.putAll(ledger.read(request.partner(), from, to, category));
            if (expected.size() > MAX_ITEMS || expected.values().stream().anyMatch(value -> value.abs().compareTo(LIMIT) >= 0)) {
                throw problem(HttpStatus.CONFLICT, "RECONCILIATION_WINDOW_TOO_LARGE",
                        "The ledger result exceeds the run limits. Use a narrower transaction window or scope.");
            }
        }
        var results = ReconciliationMatcher.match(expected, reported);
        batches.batchUpdate("""
                INSERT INTO reconciliation_items (run_id, category, reference, expected_amount_minor,
                    partner_amount_minor, outcome)
                VALUES (?, ?, ?, ?, ?, ?)
                """, results, 250, (statement, item) -> {
                    statement.setObject(1, id);
                    statement.setString(2, item.key().category().name());
                    statement.setString(3, item.key().reference());
                    if (item.expected() == null) {
                        statement.setNull(4, Types.NUMERIC);
                    } else {
                        statement.setBigDecimal(4, new BigDecimal(item.expected()));
                    }
                    if (item.reported() == null) {
                        statement.setNull(5, Types.NUMERIC);
                    } else {
                        statement.setBigDecimal(5, new BigDecimal(item.reported()));
                    }
                    statement.setString(6, item.outcome().name());
                });
        return summary(find(id));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RunSummary get(UUID id) {
        return summary(find(id));
    }

    @Transactional(readOnly = true)
    public List<RunRecord> recent(int limit) {
        validatePage(limit, 0);
        return jdbc.sql("SELECT " + RUN_FIELDS + " FROM reconciliation_runs ORDER BY created_at DESC, id DESC LIMIT :limit")
                .param("limit", limit).query(RunRecord.class).list();
    }

    @Transactional(readOnly = true)
    public List<Item> items(UUID id, boolean exceptionsOnly, int limit, int offset) {
        validatePage(limit, offset);
        find(id);
        return jdbc.sql("""
                SELECT category, reference, expected_amount_minor, partner_amount_minor, outcome,
                    partner_amount_minor - expected_amount_minor AS difference_minor
                FROM reconciliation_items WHERE run_id=:id AND (NOT :exceptions OR outcome<>'MATCHED')
                ORDER BY category, reference LIMIT :limit OFFSET :offset
                """).param("id", id).param("exceptions", exceptionsOnly).param("limit", limit).param("offset", offset)
                .query(Item.class).list();
    }

    private RunRecord find(UUID id) {
        return jdbc.sql("SELECT " + RUN_FIELDS + " FROM reconciliation_runs WHERE id=:id")
                .param("id", id).query(RunRecord.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "RECONCILIATION_RUN_NOT_FOUND", "The reconciliation run does not exist."));
    }

    private RunSummary summary(RunRecord run) {
        Map<ReconciliationMatcher.Outcome, Long> counts = new EnumMap<>(ReconciliationMatcher.Outcome.class);
        for (var outcome : ReconciliationMatcher.Outcome.values()) {
            counts.put(outcome, 0L);
        }
        jdbc.sql("""
                SELECT outcome, count(*) AS item_count FROM reconciliation_items WHERE run_id=:id GROUP BY outcome
                """).param("id", run.id()).query((rs, row) -> Map.entry(
                        ReconciliationMatcher.Outcome.valueOf(rs.getString("outcome")), rs.getLong("item_count")))
                .list().forEach(entry -> counts.put(entry.getKey(), entry.getValue()));
        long matched = counts.get(ReconciliationMatcher.Outcome.MATCHED);
        long exceptions = counts.values().stream().mapToLong(Long::longValue).sum() - matched;
        return new RunSummary(run, counts, matched, exceptions);
    }

    private static Map<ItemKey, BigInteger> reportedItems(List<StatementItem> items, EnumSet<Category> categories) {
        Map<ItemKey, BigInteger> result = new HashMap<>();
        for (StatementItem item : items) {
            if (item == null || item.category() == null || !categories.contains(item.category()) || item.amountMinor() == null
                    || !item.amountMinor().isIntegralNumber()
                    || item.amountMinor().bigIntegerValue().abs().compareTo(LIMIT) >= 0 || item.reference() == null
                    || !item.reference().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,149}")) {
                throw invalid("Each item must have a selected category, valid reference and integer amount in minor units.");
            }
            if (result.putIfAbsent(new ItemKey(item.category(), item.reference()), item.amountMinor().bigIntegerValue()) != null) {
                throw invalid("A statement cannot repeat the same category and reference.");
            }
        }
        return result;
    }

    private static void validatePage(int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) {
            throw invalid("Use a page size of 1 to 100 and a non-negative offset.");
        }
    }

    private static ErrorResponseException invalid(String message) {
        return problem(HttpStatus.BAD_REQUEST, "INVALID_RECONCILIATION_INPUT", message);
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Category { WALLET_BALANCE, TRANSACTION, FX_FEE, MERCHANT_SETTLEMENT }

    public enum Partner {
        SELCOM("TZS"), UAE_PARTNER("AED");
        private final String currency;
        Partner(String currency) { this.currency = currency; }
        public String currency() { return currency; }
    }

    record ItemKey(Category category, String reference) implements Comparable<ItemKey> {
        @Override
        public int compareTo(ItemKey other) {
            int categories = category.compareTo(other.category);
            return categories == 0 ? reference.compareTo(other.reference) : categories;
        }
    }

    public record StatementItem(Category category, String reference, JsonNode amountMinor) {}

    public record RunRequest(Partner partner, String statementReference, OffsetDateTime fromAt, OffsetDateTime toAt,
            List<Category> categories, List<StatementItem> items) {}

    public record RunRecord(UUID id, Partner partnerCode, String currencyCode, String statementReference,
            OffsetDateTime fromAt, OffsetDateTime toAt, String categories, String submittedBy, OffsetDateTime createdAt) {}

    public record RunSummary(RunRecord run, Map<ReconciliationMatcher.Outcome, Long> counts,
            long matchedCount, long exceptionCount) {}

    public record Item(Category category, String reference, BigDecimal expectedAmountMinor,
            BigDecimal partnerAmountMinor, String outcome, BigDecimal differenceMinor) {}
}
