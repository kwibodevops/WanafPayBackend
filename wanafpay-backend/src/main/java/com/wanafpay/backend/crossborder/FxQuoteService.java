package com.wanafpay.backend.crossborder;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class FxQuoteService {

    private static final String QUOTE_FIELDS = """
            id, sender_customer_id, recipient_customer_id, sender_wallet_reference, recipient_wallet_reference,
            request_reference, mode, source_partner, destination_partner, source_currency, destination_currency,
            send_amount_minor, fee_minor, total_debit_minor, receive_amount_minor, rate, fee_bps, rate_source,
            created_at, expires_at, clock_timestamp() >= expires_at AS expired
            """;

    private final JdbcClient jdbc;
    private final SimulatedFxDesk desk;

    public FxQuoteService(JdbcClient jdbc, SimulatedFxDesk desk) {
        this.jdbc = jdbc;
        this.desk = desk;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Quote create(UUID senderId, UUID recipientId, String reference, Long sendMinor) {
        if (recipientId == null || senderId.equals(recipientId) || sendMinor == null || sendMinor <= 0
                || reference == null || !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_FX_QUOTE_REQUEST",
                    "Provide a different recipient, a request reference, and a positive source amount.");
        }
        var prior = byReference(senderId, reference);
        if (prior.isPresent()) {
            return replay(prior.get(), recipientId, sendMinor);
        }
        Wallet sender = activeWallet(senderId);
        Wallet recipient = activeWallet(recipientId);
        boolean supported = ("TZS".equals(sender.currency()) && "AED".equals(recipient.currency()))
                || ("AED".equals(sender.currency()) && "TZS".equals(recipient.currency()));
        if (!supported) {
            throw problem(HttpStatus.CONFLICT, "CROSS_BORDER_CORRIDOR_REQUIRED",
                    "Choose a recipient wallet in the other supported market.");
        }

        SimulatedFxDesk.Terms terms = desk.terms(sender.currency());
        FxQuoteMath.Amounts amounts;
        try {
            amounts = FxQuoteMath.calculate(sendMinor, terms.rate(), terms.feeBps());
        } catch (ArithmeticException exception) {
            throw problem(HttpStatus.BAD_REQUEST, "FX_AMOUNT_TOO_LARGE", "The calculated amounts exceed the supported range.");
        }
        if (amounts.receive() < 1) {
            throw problem(HttpStatus.BAD_REQUEST, "FX_AMOUNT_TOO_SMALL", "The recipient amount rounds down to zero.");
        }
        var inserted = jdbc.sql("""
                WITH quote_time AS (SELECT clock_timestamp() AS issued)
                INSERT INTO cross_border_fx_quotes (
                    id, sender_customer_id, recipient_customer_id, sender_wallet_reference, recipient_wallet_reference,
                    request_reference, source_partner, destination_partner, source_currency, destination_currency,
                    send_amount_minor, fee_minor, total_debit_minor, receive_amount_minor, rate, fee_bps,
                    rate_source, created_at, expires_at
                )
                SELECT :id, :sender, :recipient, :senderWallet, :recipientWallet,
                    :reference, :sourcePartner, :destinationPartner, :sourceCurrency, :destinationCurrency,
                    :sendAmount, :fee, :total, :receiveAmount, :rate, :feeBps,
                    'SIMULATED_FX_DESK', issued, issued + make_interval(secs => :ttl)
                FROM quote_time WHERE true
                ON CONFLICT (sender_customer_id, request_reference) DO NOTHING
                RETURNING
                """ + QUOTE_FIELDS)
                .param("id", UUID.randomUUID()).param("sender", senderId).param("recipient", recipientId)
                .param("senderWallet", sender.reference()).param("recipientWallet", recipient.reference())
                .param("reference", reference).param("sourcePartner", sender.partner())
                .param("destinationPartner", recipient.partner()).param("sourceCurrency", sender.currency())
                .param("destinationCurrency", recipient.currency()).param("sendAmount", sendMinor)
                .param("fee", amounts.fee()).param("total", amounts.totalDebit())
                .param("receiveAmount", amounts.receive()).param("rate", terms.rate())
                .param("feeBps", terms.feeBps()).param("ttl", terms.ttlSeconds())
                .query(FxQuoteService::map).optional();
        if (inserted.isPresent()) {
            return inserted.get();
        }
        return replay(byReference(senderId, reference).orElseThrow(), recipientId, sendMinor);
    }

    @Transactional(readOnly = true)
    public Quote get(UUID senderId, UUID quoteId) {
        return jdbc.sql("SELECT " + QUOTE_FIELDS + """
                FROM cross_border_fx_quotes WHERE sender_customer_id = :sender AND id = :id
                """).param("sender", senderId).param("id", quoteId)
                .query(FxQuoteService::map).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "FX_QUOTE_NOT_FOUND", "No quote exists for this sender and reference."));
    }

    @Transactional(readOnly = true)
    public Quote requireActive(UUID senderId, UUID quoteId) {
        Quote quote = get(senderId, quoteId);
        if (quote.status() == QuoteStatus.EXPIRED) {
            throw problem(HttpStatus.CONFLICT, "QUOTE_EXPIRED", "Request a new quote and approve its terms.");
        }
        return quote;
    }

    private Optional<Quote> byReference(UUID senderId, String reference) {
        return jdbc.sql("SELECT " + QUOTE_FIELDS + """
                FROM cross_border_fx_quotes WHERE sender_customer_id = :sender AND request_reference = :reference
                """).param("sender", senderId).param("reference", reference).query(FxQuoteService::map).optional();
    }

    private Wallet activeWallet(UUID customerId) {
        return jdbc.sql("""
                SELECT wallet_reference, partner_code, currency_code FROM customer_onboarding
                WHERE customer_id = :id AND mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                """).param("id", customerId).query((rs, row) ->
                        new Wallet(rs.getObject("wallet_reference", UUID.class), rs.getString("partner_code"),
                                rs.getString("currency_code"))).optional().orElseThrow(() ->
                        problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLETS_REQUIRED",
                                "Both customers must have active simulated wallets."));
    }

    private static Quote replay(Quote quote, UUID recipientId, long amount) {
        if (!quote.recipientCustomerId().equals(recipientId) || quote.sendAmountMinor() != amount) {
            throw problem(HttpStatus.CONFLICT, "FX_QUOTE_REQUEST_CONFLICT",
                    "This reference already identifies a different quote request.");
        }
        return quote;
    }

    private static Quote map(ResultSet rs, int row) throws SQLException {
        return new Quote(rs.getObject("id", UUID.class), rs.getObject("sender_customer_id", UUID.class),
                rs.getObject("recipient_customer_id", UUID.class), rs.getObject("sender_wallet_reference", UUID.class),
                rs.getObject("recipient_wallet_reference", UUID.class), rs.getString("request_reference"),
                rs.getString("mode"), rs.getString("source_partner"), rs.getString("destination_partner"),
                rs.getString("source_currency"), rs.getString("destination_currency"), rs.getLong("send_amount_minor"),
                rs.getLong("fee_minor"), rs.getLong("total_debit_minor"), rs.getLong("receive_amount_minor"),
                rs.getBigDecimal("rate").toPlainString(), "DESTINATION_PER_SOURCE", rs.getInt("fee_bps"),
                rs.getString("rate_source"), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class), rs.getBoolean("expired") ? QuoteStatus.EXPIRED : QuoteStatus.ACTIVE);
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum QuoteStatus { ACTIVE, EXPIRED }

    public record Quote(UUID id, UUID senderCustomerId, UUID recipientCustomerId, UUID senderWalletReference,
            UUID recipientWalletReference, String requestReference, String mode, String sourcePartner,
            String destinationPartner, String sourceCurrency, String destinationCurrency, long sendAmountMinor,
            long feeMinor, long totalDebitMinor, long receiveAmountMinor, String rate, String rateDirection,
            int feeBps, String rateSource, OffsetDateTime createdAt, OffsetDateTime expiresAt, QuoteStatus status) {}

    private record Wallet(UUID reference, String partner, String currency) {}
}
