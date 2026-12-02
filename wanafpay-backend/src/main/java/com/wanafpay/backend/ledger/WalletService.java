package com.wanafpay.backend.ledger;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.wanafpay.backend.ledger.LedgerPostingService.problem;

@Service
public class WalletService {

    private final JdbcClient jdbc;

    public WalletService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Balance balance(UUID customerId) {
        return balanceFor(activeWallet(customerId, false));
    }

    @Transactional(readOnly = true)
    public List<Pocket> pockets(UUID customerId) {
        return jdbc.sql("""
                SELECT id, name, balance_minor FROM ledger.pocket_balances
                WHERE wallet_reference = :wallet ORDER BY created_at, id
                """).param("wallet", activeWallet(customerId, false)).query(Pocket.class).list();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Pocket createPocket(UUID customerId, String name) {
        if (name == null || name.strip().isEmpty() || name.strip().length() > 60) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_POCKET_NAME", "Choose a pocket name of 1 to 60 characters.");
        }
        UUID wallet = activeWallet(customerId, true);
        return jdbc.sql("""
                INSERT INTO ledger.pockets (id, wallet_reference, name)
                VALUES (:id, :wallet, :name)
                ON CONFLICT (wallet_reference, lower(name)) DO NOTHING
                RETURNING id, name, 0::numeric AS balance_minor
                """).param("id", UUID.randomUUID()).param("wallet", wallet).param("name", name.strip())
                .query(Pocket.class).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "POCKET_NAME_EXISTS", "This wallet already has that pocket name."));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PocketMove move(UUID customerId, UUID pocketId, String reference, Direction direction, Long amount) {
        requireAmountAndReference(reference, amount);
        if (direction == null) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_POCKET_DIRECTION", "Choose TO_POCKET or TO_WALLET.");
        }
        UUID wallet = activeWallet(customerId, true);
        var prior = jdbc.sql("""
                SELECT id, pocket_id, request_reference, direction, amount_minor, created_at
                FROM ledger.pocket_moves WHERE wallet_reference = :wallet AND request_reference = :reference
                """).param("wallet", wallet).param("reference", reference).query(PocketMove.class).optional();
        if (prior.isPresent()) {
            PocketMove saved = prior.get();
            if (!saved.pocketId().equals(pocketId) || !saved.direction().equals(direction.name())
                    || saved.amountMinor() != amount) {
                throw problem(HttpStatus.CONFLICT, "WALLET_REQUEST_CONFLICT", "This reference is already in use.");
            }
            return saved;
        }

        Pocket pocket = jdbc.sql("""
                SELECT id, name, balance_minor FROM ledger.pocket_balances
                WHERE id = :id AND wallet_reference = :wallet
                """).param("id", pocketId).param("wallet", wallet).query(Pocket.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "POCKET_NOT_FOUND", "The pocket does not exist."));
        BigDecimal available = direction == Direction.TO_POCKET
                ? balanceFor(wallet).availableMinor() : pocket.balanceMinor();
        requireFunds(available, amount);

        return jdbc.sql("""
                INSERT INTO ledger.pocket_moves (id, wallet_reference, pocket_id, request_reference, direction, amount_minor)
                VALUES (:id, :wallet, :pocket, :reference, :direction, :amount)
                RETURNING id, pocket_id, request_reference, direction, amount_minor, created_at
                """).param("id", UUID.randomUUID()).param("wallet", wallet).param("pocket", pocketId)
                .param("reference", reference).param("direction", direction.name()).param("amount", amount)
                .query(PocketMove.class).single();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Hold placeHold(UUID customerId, String reference, Long amount) {
        requireAmountAndReference(reference, amount);
        UUID wallet = activeWallet(customerId, true);
        var prior = jdbc.sql("""
                SELECT id, request_reference, amount_minor, status, created_at, closed_at, consumed_journal_id
                FROM ledger.wallet_holds WHERE wallet_reference = :wallet AND request_reference = :reference
                """).param("wallet", wallet).param("reference", reference).query(Hold.class).optional();
        if (prior.isPresent()) {
            Hold saved = prior.get();
            if (saved.amountMinor() != amount) {
                throw problem(HttpStatus.CONFLICT, "WALLET_REQUEST_CONFLICT", "This reference is already in use.");
            }
            return saved;
        }
        requireFunds(balanceFor(wallet).availableMinor(), amount);
        return jdbc.sql("""
                INSERT INTO ledger.wallet_holds (id, wallet_reference, request_reference, amount_minor)
                VALUES (:id, :wallet, :reference, :amount)
                RETURNING id, request_reference, amount_minor, status, created_at, closed_at, consumed_journal_id
                """).param("id", UUID.randomUUID()).param("wallet", wallet)
                .param("reference", reference).param("amount", amount).query(Hold.class).single();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Hold releaseHold(UUID customerId, UUID holdId) {
        UUID wallet = activeWallet(customerId, true);
        boolean crossBorderLocked = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM cross_border_transfers t
                    JOIN ledger.wallet_holds h ON h.id = t.hold_id
                    WHERE h.id = :hold AND h.wallet_reference = :wallet
                      AND h.status = 'ACTIVE' AND t.status NOT IN ('FAILED', 'RETURNED')
                )
                """).param("hold", holdId).param("wallet", wallet).query(Boolean.class).single();
        if (crossBorderLocked) {
            throw problem(HttpStatus.CONFLICT, "CROSS_BORDER_HOLD_NOT_RELEASABLE",
                    "A cross-border hold can be released only after final failure or a confirmed return.");
        }
        boolean pendingFunding = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM wallet_funding_operations f
                    JOIN partner_simulator_operations p ON p.id = f.partner_reference
                    JOIN ledger.wallet_holds h ON h.id = f.hold_id
                    WHERE h.id = :hold AND h.wallet_reference = :wallet
                      AND h.status = 'ACTIVE' AND p.status <> 'FAILED'
                )
                """).param("hold", holdId).param("wallet", wallet).query(Boolean.class).single();
        if (pendingFunding) {
            throw problem(HttpStatus.CONFLICT, "FUNDING_HOLD_NOT_RELEASABLE",
                    "A managed operation hold can be released only after the partner confirms failure.");
        }
        var updated = jdbc.sql("""
                UPDATE ledger.wallet_holds SET status = 'RELEASED', closed_at = clock_timestamp()
                WHERE id = :id AND wallet_reference = :wallet AND status = 'ACTIVE'
                RETURNING id, request_reference, amount_minor, status, created_at, closed_at, consumed_journal_id
                """).param("id", holdId).param("wallet", wallet).query(Hold.class).optional();
        if (updated.isPresent()) {
            return updated.get();
        }
        Hold saved = jdbc.sql("""
                SELECT id, request_reference, amount_minor, status, created_at, closed_at, consumed_journal_id
                FROM ledger.wallet_holds WHERE id = :id AND wallet_reference = :wallet
                """).param("id", holdId).param("wallet", wallet).query(Hold.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "HOLD_NOT_FOUND", "The hold does not exist."));
        if (!"RELEASED".equals(saved.status())) {
            throw problem(HttpStatus.CONFLICT, "HOLD_NOT_RELEASABLE", "A consumed hold cannot be released.");
        }
        return saved;
    }

    @Transactional(readOnly = true)
    public List<HistoryItem> history(UUID customerId, int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_HISTORY_PAGE", "Choose a limit of 1 to 100 and a non-negative offset.");
        }
        return jdbc.sql("""
                SELECT id, type, status, direction, amount_minor, occurred_at
                FROM (
                    SELECT j.id, j.movement AS type, 'POSTED' AS status,
                        CASE WHEN j.movement IN ('TOP_UP', 'XBR_RECEIVE', 'XBR_RETURN_CREDIT', 'MERCHANT_REFUND', 'ADJUSTMENT_CREDIT') OR j.recipient_wallet_reference = :wallet
                             THEN 'IN' ELSE 'OUT' END AS direction, j.amount_minor, j.posted_at AS occurred_at
                    FROM ledger.journals j
                    WHERE j.wallet_reference = :wallet OR j.recipient_wallet_reference = :wallet
                    UNION ALL
                    SELECT id, 'POCKET_MOVE', 'POSTED', direction, amount_minor, created_at
                    FROM ledger.pocket_moves WHERE wallet_reference = :wallet
                    UNION ALL
                    SELECT id, 'HOLD', status, 'RESERVE', amount_minor, created_at
                    FROM ledger.wallet_holds WHERE wallet_reference = :wallet
                ) history ORDER BY occurred_at DESC, type, id LIMIT :limit OFFSET :offset
                """).param("wallet", activeWallet(customerId, false)).param("limit", limit)
                .param("offset", offset).query(HistoryItem.class).list();
    }

    private UUID activeWallet(UUID customerId, boolean lock) {
        return jdbc.sql("""
                SELECT wallet_reference FROM customer_onboarding
                WHERE customer_id = :customer AND status = 'WALLET_ACTIVE' AND mode = 'SIMULATED'
                """ + (lock ? " FOR UPDATE" : "")).param("customer", customerId).query(UUID.class)
                .optional().orElseThrow(() -> problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLET_REQUIRED",
                        "The customer must have an active simulated wallet."));
    }

    private Balance balanceFor(UUID wallet) {
        return jdbc.sql("""
                SELECT wallet_reference, currency_code, posted_minor, allocated_minor, held_minor, available_minor
                FROM ledger.wallet_balances WHERE wallet_reference = :wallet
                """).param("wallet", wallet).query(Balance.class).single();
    }

    private static void requireAmountAndReference(String reference, Long amount) {
        if (amount == null || amount <= 0 || reference == null
                || !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_WALLET_REQUEST",
                    "Provide a reference and a positive amount in minor units.");
        }
    }

    private static void requireFunds(BigDecimal available, long amount) {
        if (available.compareTo(BigDecimal.valueOf(amount)) < 0) {
            throw problem(HttpStatus.CONFLICT, "INSUFFICIENT_AVAILABLE_FUNDS", "The source balance is too low.");
        }
    }

    public enum Direction { TO_POCKET, TO_WALLET }

    public record Balance(UUID walletReference, String currencyCode, BigDecimal postedMinor,
            BigDecimal allocatedMinor, BigDecimal heldMinor, BigDecimal availableMinor) {}

    public record Pocket(UUID id, String name, BigDecimal balanceMinor) {}

    public record PocketMove(UUID id, UUID pocketId, String requestReference, String direction,
            long amountMinor, OffsetDateTime createdAt) {}

    public record Hold(UUID id, String requestReference, long amountMinor, String status,
            OffsetDateTime createdAt, OffsetDateTime closedAt, UUID consumedJournalId) {}

    public record HistoryItem(UUID id, String type, String status, String direction,
            long amountMinor, OffsetDateTime occurredAt) {}
}
