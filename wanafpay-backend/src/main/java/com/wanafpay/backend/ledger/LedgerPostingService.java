package com.wanafpay.backend.ledger;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class LedgerPostingService {

    private static final String JOURNAL_FIELDS = """
            id, mode, partner_code, currency_code, partner_event_reference, movement,
            wallet_reference, recipient_wallet_reference, amount_minor, posted_at, merchant_id
            """;

    private final JdbcClient jdbc;

    public LedgerPostingService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Journal postSimulatedConfirmation(Confirmation event, String actor) {
        return post(event, actor, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Journal postMerchantConfirmation(Confirmation event, UUID merchantId, String actor) {
        return post(event, actor, Objects.requireNonNull(merchantId));
    }

    private Journal post(Confirmation event, String actor, UUID merchantId) {
        validate(event);
        if (event.movement().merchantMovement() != (merchantId != null)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_LEDGER_EVENT", "This movement requires its merchant account.");
        }
        UUID secondCustomer = event.recipientCustomerId() == null ? event.customerId() : event.recipientCustomerId();
        // Reserve, release and posting all lock the onboarding row before touching the wallet.
        jdbc.sql("""
                SELECT customer_id FROM customer_onboarding
                WHERE customer_id IN (:first, :second) ORDER BY customer_id FOR UPDATE
                """).param("first", event.customerId()).param("second", secondCustomer)
                .query(UUID.class).list();
        Wallet wallet = activeWallet(event.customerId());
        Wallet recipient = event.recipientCustomerId() == null ? null : activeWallet(event.recipientCustomerId());
        if (recipient != null && (!wallet.partnerCode().equals(recipient.partnerCode())
                || !wallet.currencyCode().equals(recipient.currencyCode())
                || wallet.reference().equals(recipient.reference()))) {
            throw problem(HttpStatus.CONFLICT, "WALLET_ROUTE_MISMATCH",
                    "A domestic transfer needs two different wallets at the same partner and in the same currency.");
        }

        UUID recipientReference = recipient == null ? null : recipient.reference();
        var inserted = jdbc.sql("""
                INSERT INTO ledger.journals (
                    id, mode, partner_code, currency_code, partner_event_reference, movement,
                    wallet_reference, recipient_wallet_reference, amount_minor, merchant_id
                )
                VALUES (:id, 'SIMULATED', :partner, :currency, :event, :movement,
                    :wallet, :recipient, :amount, :merchant)
                ON CONFLICT (mode, partner_code, partner_event_reference) DO NOTHING
                RETURNING id
                """).param("id", UUID.randomUUID()).param("partner", wallet.partnerCode())
                .param("currency", wallet.currencyCode()).param("event", event.partnerEventReference())
                .param("movement", event.movement().name()).param("wallet", wallet.reference())
                .param("recipient", recipientReference, java.sql.Types.OTHER)
                .param("amount", event.amountMinor()).param("merchant", merchantId, java.sql.Types.OTHER)
                .query(UUID.class).optional();

        if (inserted.isEmpty()) {
            Header existing = jdbc.sql("SELECT " + JOURNAL_FIELDS + """
                    FROM ledger.journals
                    WHERE mode = 'SIMULATED' AND partner_code = :partner AND partner_event_reference = :event
                    """).param("partner", wallet.partnerCode()).param("event", event.partnerEventReference())
                    .query(LedgerPostingService::mapHeader).single();
            UUID priorHold = jdbc.sql("SELECT id FROM ledger.wallet_holds WHERE consumed_journal_id = :id")
                    .param("id", existing.id()).query(UUID.class).optional().orElse(null);
            if (!Objects.equals(priorHold, event.holdId()) || existing.movement() != event.movement() || existing.amountMinor() != event.amountMinor()
                    || !existing.walletReference().equals(wallet.reference())
                    || !Objects.equals(existing.recipientWalletReference(), recipientReference)
                    || !Objects.equals(existing.merchantId(), merchantId)) {
                throw problem(HttpStatus.CONFLICT, "PARTNER_EVENT_CONFLICT",
                        "This partner event reference already identifies a different movement.");
            }
            return journal(existing);
        }

        Account walletAccount = Account.wallet(wallet.reference());
        Account clearing;
        if (event.movement().adjustment()) {
            clearing = new Account("ADJUSTMENT_CLEARING", "ADJUSTMENT_CLEARING", null, null);
        } else if (merchantId == null) {
            clearing = new Account("CLEARING", "PARTNER_CLEARING", null, null);
        } else {
            clearing = new Account("MERCHANT:" + merchantId, "MERCHANT_PAYABLE", null, merchantId);
        }
        Account debit = event.movement().creditsWallet() ? clearing : walletAccount;
        Account credit = switch (event.movement()) {
            case TOP_UP, XBR_RECEIVE, XBR_RETURN_CREDIT, MERCHANT_REFUND, ADJUSTMENT_CREDIT -> walletAccount;
            case CASH_OUT, XBR_SEND, XBR_RETURN_DEBIT, MERCHANT_PAYMENT, ADJUSTMENT_DEBIT -> clearing;
            case MERCHANT_PAYOUT -> throw new IllegalArgumentException("Use the merchant payout posting method");
            case DOMESTIC_TRANSFER -> Account.wallet(recipientReference);
        };
        UUID debitId;
        UUID creditId;
        if (debit.key().compareTo(credit.key()) < 0) {
            debitId = ensureAccount(wallet, debit);
            creditId = ensureAccount(wallet, credit);
        } else {
            creditId = ensureAccount(wallet, credit);
            debitId = ensureAccount(wallet, debit);
        }

        UUID id = inserted.get();
        if (event.holdId() != null) {
            int consumed = jdbc.sql("""
                    UPDATE ledger.wallet_holds
                    SET status = 'CONSUMED', closed_at = clock_timestamp(), consumed_journal_id = :journal
                    WHERE id = :hold AND wallet_reference = :wallet AND amount_minor = :amount AND status = 'ACTIVE'
                    """).param("journal", id).param("hold", event.holdId()).param("wallet", wallet.reference())
                    .param("amount", event.amountMinor()).update();
            if (consumed != 1) {
                throw problem(HttpStatus.CONFLICT, "HOLD_CONFIRMATION_MISMATCH",
                        "No matching active hold exists for this debit confirmation.");
            }
        }
        insertEntries(id, wallet, debitId, creditId, event.amountMinor(), actor);
        return getJournal(id);
    }

    private void insertEntries(UUID id, Wallet wallet, UUID debitId, UUID creditId, long amount, String actor) {
        jdbc.sql("""
                INSERT INTO ledger.entries
                    (journal_id, account_id, mode, partner_code, currency_code, side, amount_minor)
                VALUES (:id, :debit, 'SIMULATED', :partner, :currency, 'DEBIT', :amount),
                       (:id, :credit, 'SIMULATED', :partner, :currency, 'CREDIT', :amount)
                """).param("id", id).param("debit", debitId).param("credit", creditId)
                .param("partner", wallet.partnerCode()).param("currency", wallet.currencyCode())
                .param("amount", amount).update();

        jdbc.sql("""
                INSERT INTO access_audit_events (actor, action, http_status)
                VALUES (:actor, 'SIMULATED_LEDGER_POST', 200)
                """).param("actor", actor).update();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID postMerchantPayout(UUID merchantId, UUID settlementId, String partner,
            String currency, long amount, String actor) {
        var scope = new Wallet(null, partner, currency);
        UUID clearing = ensureAccount(scope, new Account("CLEARING", "PARTNER_CLEARING", null, null));
        UUID payable = ensureAccount(scope, new Account("MERCHANT:" + merchantId, "MERCHANT_PAYABLE", null, merchantId));
        UUID journalId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO ledger.journals (id, mode, partner_code, currency_code,
                    partner_event_reference, movement, amount_minor, merchant_id)
                VALUES (:id, 'SIMULATED', :partner, :currency, :event, 'MERCHANT_PAYOUT', :amount, :merchant)
                """).param("id", journalId).param("partner", partner).param("currency", currency)
                .param("event", "merchant:payout:" + settlementId).param("amount", amount)
                .param("merchant", merchantId).update();
        insertEntries(journalId, scope, payable, clearing, amount, actor);
        return journalId;
    }

    @Transactional(readOnly = true)
    public Journal getJournal(UUID id) {
        Header header = jdbc.sql("SELECT " + JOURNAL_FIELDS + " FROM ledger.journals WHERE id = :id")
                .param("id", id).query(LedgerPostingService::mapHeader).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "JOURNAL_NOT_FOUND", "The journal does not exist."));
        return journal(header);
    }

    private Journal journal(Header header) {
        List<Entry> entries = jdbc.sql("""
                SELECT a.account_key, a.account_type, e.side, e.amount_minor
                FROM ledger.entries e JOIN ledger.accounts a ON a.id = e.account_id
                WHERE e.journal_id = :id
                ORDER BY CASE WHEN e.side = 'DEBIT' THEN 0 ELSE 1 END
                """).param("id", header.id()).query(Entry.class).list();
        return new Journal(header, entries);
    }

    private UUID ensureAccount(Wallet wallet, Account account) {
        jdbc.sql("""
                INSERT INTO ledger.accounts
                    (id, mode, partner_code, currency_code, account_key, account_type, wallet_reference, merchant_id)
                VALUES (:id, 'SIMULATED', :partner, :currency, :key, :type, :wallet, :merchant)
                ON CONFLICT (mode, partner_code, currency_code, account_key) DO NOTHING
                """).param("id", UUID.randomUUID()).param("partner", wallet.partnerCode())
                .param("currency", wallet.currencyCode()).param("key", account.key()).param("type", account.type())
                .param("wallet", account.reference(), java.sql.Types.OTHER)
                .param("merchant", account.merchantId(), java.sql.Types.OTHER).update();

        return jdbc.sql("""
                SELECT id FROM ledger.accounts WHERE mode = 'SIMULATED'
                    AND partner_code = :partner AND currency_code = :currency AND account_key = :key
                """).param("partner", wallet.partnerCode()).param("currency", wallet.currencyCode())
                .param("key", account.key()).query(UUID.class).single();
    }

    private Wallet activeWallet(UUID customerId) {
        return jdbc.sql("""
                SELECT wallet_reference, partner_code, currency_code FROM customer_onboarding
                WHERE customer_id = :customerId AND mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                """).param("customerId", customerId)
                .query((rs, row) -> new Wallet(rs.getObject("wallet_reference", UUID.class),
                        rs.getString("partner_code"), rs.getString("currency_code"))).optional()
                .orElseThrow(() -> problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLET_REQUIRED",
                        "The customer must have an active simulated wallet."));
    }

    private static Header mapHeader(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Header(rs.getObject("id", UUID.class), rs.getString("mode"), rs.getString("partner_code"),
                rs.getString("currency_code"), rs.getString("partner_event_reference"),
                Movement.valueOf(rs.getString("movement")), rs.getObject("wallet_reference", UUID.class),
                rs.getObject("recipient_wallet_reference", UUID.class), rs.getLong("amount_minor"),
                rs.getObject("posted_at", OffsetDateTime.class), rs.getObject("merchant_id", UUID.class));
    }

    private static void validate(Confirmation event) {
        if (event.customerId() == null || event.movement() == null || event.amountMinor() == null
                || event.amountMinor() <= 0 || event.partnerEventReference() == null
                || (event.movement().creditsWallet() && event.holdId() != null)
                || ((event.movement() == Movement.XBR_SEND || event.movement() == Movement.MERCHANT_PAYMENT || event.movement() == Movement.ADJUSTMENT_DEBIT)
                    && event.holdId() == null)
                || (event.movement() == Movement.XBR_RETURN_DEBIT && event.holdId() != null)
                || !event.partnerEventReference().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")
                || (event.recipientCustomerId() != null) != (event.movement() == Movement.DOMESTIC_TRANSFER)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_LEDGER_EVENT",
                    "Provide a customer, movement, event reference and positive amount in minor units. "
                    + "Provide a recipient only for a domestic transfer.");
        }
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Movement {
        TOP_UP, CASH_OUT, DOMESTIC_TRANSFER, XBR_SEND, XBR_RECEIVE, XBR_RETURN_DEBIT, XBR_RETURN_CREDIT, MERCHANT_PAYMENT, MERCHANT_REFUND, MERCHANT_PAYOUT, ADJUSTMENT_CREDIT, ADJUSTMENT_DEBIT;

        boolean creditsWallet() {
            return this == TOP_UP || this == XBR_RECEIVE || this == XBR_RETURN_CREDIT || this == MERCHANT_REFUND || this == ADJUSTMENT_CREDIT;
        }

        boolean adjustment() {
            return this == ADJUSTMENT_CREDIT || this == ADJUSTMENT_DEBIT;
        }

        boolean merchantMovement() {
            return this == MERCHANT_PAYMENT || this == MERCHANT_REFUND || this == MERCHANT_PAYOUT;
        }

        boolean crossBorder() {
            return this == XBR_SEND || this == XBR_RECEIVE || this == XBR_RETURN_DEBIT || this == XBR_RETURN_CREDIT;
        }
    }

    public record Confirmation(UUID customerId, UUID recipientCustomerId, Movement movement,
            String partnerEventReference, Long amountMinor, UUID holdId) {}

    public record Header(UUID id, String mode, String partnerCode, String currencyCode,
            String partnerEventReference, Movement movement, UUID walletReference,
            UUID recipientWalletReference, long amountMinor, OffsetDateTime postedAt, UUID merchantId) {}

    public record Entry(String accountKey, String accountType, String side, long amountMinor) {}

    public record Journal(Header journal, List<Entry> entries) {}

    private record Wallet(UUID reference, String partnerCode, String currencyCode) {}

    private record Account(String key, String type, UUID reference, UUID merchantId) {
        static Account wallet(UUID reference) {
            return new Account("WALLET:" + reference, "CUSTOMER_WALLET", reference, null);
        }
    }
}
