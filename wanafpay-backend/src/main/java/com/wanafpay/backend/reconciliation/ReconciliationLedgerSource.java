package com.wanafpay.backend.reconciliation;

import java.math.BigInteger;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.wanafpay.backend.reconciliation.ReconciliationService.Category;
import com.wanafpay.backend.reconciliation.ReconciliationService.ItemKey;
import com.wanafpay.backend.reconciliation.ReconciliationService.Partner;

@Repository
class ReconciliationLedgerSource {

    private final JdbcClient jdbc;

    ReconciliationLedgerSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Map<ItemKey, BigInteger> read(Partner partner, OffsetDateTime from, OffsetDateTime to, Category category) {
        String sql = switch (category) {
            case WALLET_BALANCE -> """
                    SELECT w.wallet_reference::text AS reference, COALESCE(sum(
                        CASE WHEN j.id IS NULL THEN 0 WHEN e.side='CREDIT' THEN e.amount_minor ELSE -e.amount_minor END
                    ),0) AS amount_minor
                    FROM customer_onboarding w
                    LEFT JOIN ledger.accounts a ON a.wallet_reference=w.wallet_reference AND a.mode='SIMULATED'
                    LEFT JOIN ledger.entries e ON e.account_id=a.id
                    LEFT JOIN ledger.journals j ON j.id=e.journal_id AND j.posted_at<:to
                    WHERE w.mode='SIMULATED' AND w.status='WALLET_ACTIVE' AND w.partner_code=:partner
                        AND w.currency_code=:currency AND w.updated_at<:to
                        AND CAST(:from AS timestamptz)<:to
                    GROUP BY w.wallet_reference
                    """;
            case TRANSACTION -> """
                    SELECT COALESCE(p.id::text,j.partner_event_reference) AS reference,
                        CASE WHEN j.movement='CASH_OUT' THEN -j.amount_minor ELSE j.amount_minor END AS amount_minor
                    FROM ledger.journals j
                    LEFT JOIN partner_simulator_operations p ON j.partner_event_reference='funding:' || p.id::text
                        AND p.partner_code=j.partner_code AND p.currency_code=j.currency_code
                    WHERE j.mode='SIMULATED' AND j.partner_code=:partner AND j.currency_code=:currency
                        AND j.posted_at>=:from AND j.posted_at<:to
                        AND j.movement IN ('TOP_UP','CASH_OUT','DOMESTIC_TRANSFER')
                    UNION ALL
                    SELECT 'XBR_' || e.event_type || ':' ||
                        CASE WHEN e.source_journal_id=j.id THEN e.sending_partner_reference ELSE e.receiving_partner_reference END,
                        CASE WHEN j.movement IN ('XBR_SEND','XBR_RETURN_DEBIT') THEN -j.amount_minor ELSE j.amount_minor END
                    FROM cross_border_settlement_events e
                    JOIN ledger.journals j ON j.id=e.source_journal_id OR j.id=e.destination_journal_id
                    WHERE j.mode='SIMULATED' AND j.partner_code=:partner AND j.currency_code=:currency
                        AND j.posted_at>=:from AND j.posted_at<:to
                    """;
            case FX_FEE -> """
                    SELECT 'XBR_' || e.event_type || ':' || e.sending_partner_reference AS reference,
                        CASE WHEN e.event_type='DELIVERED' THEN q.fee_minor ELSE -q.fee_minor END AS amount_minor
                    FROM cross_border_settlement_events e
                    JOIN cross_border_transfers t ON t.id=e.transfer_id
                    JOIN cross_border_fx_quotes q ON q.id=t.quote_id
                    JOIN ledger.journals j ON j.id=e.source_journal_id
                    WHERE j.mode='SIMULATED' AND j.partner_code=:partner AND j.currency_code=:currency
                        AND j.posted_at>=:from AND j.posted_at<:to
                    """;
            case MERCHANT_SETTLEMENT -> """
                    SELECT s.id::text AS reference, j.amount_minor
                    FROM merchant_settlements s JOIN ledger.journals j ON j.id=s.journal_id
                    WHERE j.mode='SIMULATED' AND j.movement='MERCHANT_PAYOUT'
                        AND j.partner_code=:partner AND j.currency_code=:currency
                        AND j.posted_at>=:from AND j.posted_at<:to
                    """;
        };

        return jdbc.sql("SELECT * FROM (" + sql + ") expected_rows LIMIT 10001").param("partner", partner.name()).param("currency", partner.currency())
                .param("from", from).param("to", to).query((rs, row) -> Map.entry(
                        new ItemKey(category, rs.getString("reference")), rs.getBigDecimal("amount_minor").toBigIntegerExact()))
                .list().stream().collect(HashMap::new, (map, entry) -> putUnique(map, entry), (left, right) ->
                        right.entrySet().forEach(entry -> putUnique(left, entry)));
    }

    private static void putUnique(Map<ItemKey, BigInteger> map, Map.Entry<ItemKey, BigInteger> entry) {
        if (map.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
            throw ReconciliationService.problem(HttpStatus.CONFLICT, "AMBIGUOUS_LEDGER_REFERENCE",
                    "More than one ledger result has the same statement item reference.");
        }
    }
}
