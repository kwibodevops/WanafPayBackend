package com.wanafpay.backend.crossborder;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.wanafpay.backend.ledger.WalletService;
import com.wanafpay.backend.ledger.LedgerPostingService;
import com.wanafpay.backend.ledger.LedgerPostingService.Movement;
import com.wanafpay.backend.risk.CustomerRiskService;

import static com.wanafpay.backend.crossborder.FxQuoteService.problem;

@Service
public class CrossBorderTransferService {

    private static final String TRANSFER_FIELDS = """
            id, quote_id, sender_customer_id, request_reference, purpose_code,
            hold_id, consent_recorded_by, consent_recorded_at, status
            """;
    private static final String ATTEMPT_FIELDS = "id, route, status, submitted_at, resolved_at, sending_partner_reference";
    private static final String SETTLEMENT_FIELDS = """
            id, attempt_id, event_type, sending_partner_reference, receiving_partner_reference, source_amount_minor,
            destination_amount_minor, source_journal_id, destination_journal_id, recorded_by, recorded_at
            """;

    private final JdbcClient jdbc;
    private final FxQuoteService quotes;
    private final WalletService wallets;
    private final LedgerPostingService ledger;
    private final CustomerRiskService risk;
    private final Environment environment;

    public CrossBorderTransferService(JdbcClient jdbc, FxQuoteService quotes, WalletService wallets,
            CustomerRiskService risk, Environment environment, LedgerPostingService ledger) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.wallets = wallets;
        this.ledger = ledger;
        this.risk = risk;
        this.environment = environment;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferView submit(UUID sender, UUID quoteId, String reference, Purpose purpose,
            boolean acceptedQuote, String actor) {
        if (!acceptedQuote || quoteId == null || purpose == null || reference == null
                || !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_CROSS_BORDER_REQUEST",
                    "Provide an approved quote, purpose and valid request reference.");
        }

        var quote = quotes.get(sender, quoteId);
        lockCustomers(sender, quote.recipientCustomerId());
        var prior = jdbc.sql("SELECT " + TRANSFER_FIELDS + """
                FROM cross_border_transfers WHERE sender_customer_id = :sender AND request_reference = :reference
                """).param("sender", sender).param("reference", reference)
                .query(CrossBorderTransferService::mapTransfer).optional();
        if (prior.isPresent()) {
            Transfer transfer = prior.get();
            if (!transfer.quoteId().equals(quoteId) || transfer.purposeCode() != purpose) {
                throw problem(HttpStatus.CONFLICT, "CROSS_BORDER_REQUEST_CONFLICT",
                        "The reference is already associated with different transfer details.");
            }
            return view(transfer);
        }
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM cross_border_transfers WHERE quote_id = :quote)")
                .param("quote", quoteId).query(Boolean.class).single()) {
            throw problem(HttpStatus.CONFLICT, "QUOTE_ALREADY_USED", "This quote has already authorised a transfer.");
        }

        checkEligibility(quote);
        UUID id = UUID.randomUUID();
        UUID hold = wallets.placeHold(sender, "cross-border:" + id, quote.totalDebitMinor()).id();
        // Recheck after acquiring the wallet lock. Errors roll back the reservation.
        quotes.requireActive(sender, quoteId);
        Transfer transfer = jdbc.sql("""
                INSERT INTO cross_border_transfers
                    (id, quote_id, sender_customer_id, request_reference, purpose_code, hold_id, consent_recorded_by)
                VALUES (:id, :quote, :sender, :reference, :purpose, :hold, :actor)
                RETURNING
                """ + TRANSFER_FIELDS).param("id", id).param("quote", quoteId).param("sender", sender)
                .param("reference", reference).param("purpose", purpose.name()).param("hold", hold)
                .param("actor", actor).query(CrossBorderTransferService::mapTransfer).single();
        createAttempt(id, Route.DIRECT);
        return view(transfer);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TransferView status(UUID sender, UUID id) {
        return view(find(sender, id, false));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferView setOutcome(UUID sender, UUID id, UUID attemptId, AttemptStatus outcome, String partnerReference) {
        if (outcome != AttemptStatus.ACCEPTED && outcome != AttemptStatus.FAILED) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_ROUTE_OUTCOME", "Choose ACCEPTED or FAILED.");
        }
        if (partnerReference != null && (outcome != AttemptStatus.ACCEPTED || !validReference(partnerReference))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PARTNER_REFERENCE",
                    "A sending partner reference can accompany acceptance only.");
        }
        Transfer transfer = find(sender, id, true);
        Attempt attempt = attempts(id).stream().filter(item -> item.id().equals(attemptId)).findFirst()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "ROUTE_ATTEMPT_NOT_FOUND", "No matching route attempt exists."));
        if (attempt.status() == outcome) {
            if (partnerReference != null && attempt.sendingPartnerReference() != null
                    && !partnerReference.equals(attempt.sendingPartnerReference())) {
                throw problem(HttpStatus.CONFLICT, "PARTNER_REFERENCE_CONFLICT", "The sending reference is already recorded.");
            }
            if (partnerReference != null && attempt.sendingPartnerReference() == null) {
                recordSendingReference(attemptId, partnerReference);
            }
            return view(transfer);
        }
        if (attempt.status() != AttemptStatus.PENDING || transfer.status() != TransferStatus.PENDING) {
            throw problem(HttpStatus.CONFLICT, "ROUTE_OUTCOME_FINAL", "The route attempt already has a different outcome.");
        }
        jdbc.sql("""
                UPDATE cross_border_simulator_attempts SET status = :status, resolved_at = clock_timestamp()
                WHERE id = :id
                """).param("status", outcome.name()).param("id", attemptId).update();
        if (outcome == AttemptStatus.ACCEPTED) {
            if (partnerReference != null) {
                recordSendingReference(attemptId, partnerReference);
            }
            return view(updateStatus(id, TransferStatus.ACCEPTED));
        }

        boolean canRetry = attempt.route() == Route.DIRECT && backupEnabled()
                && quotes.get(sender, transfer.quoteId()).status() == FxQuoteService.QuoteStatus.ACTIVE;
        return canRetry ? view(updateStatus(id, TransferStatus.FALLBACK_AVAILABLE)) : fail(transfer);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferView fallback(UUID sender, UUID id) {
        Transfer transfer = find(sender, id, true);
        if (attempts(id).stream().anyMatch(attempt -> attempt.route() == Route.TERRAPAY)) {
            return view(transfer);
        }
        if (transfer.status() != TransferStatus.FALLBACK_AVAILABLE) {
            throw problem(HttpStatus.CONFLICT, "FALLBACK_NOT_AVAILABLE",
                    "Fallback requires a definitive failure of the direct route.");
        }
        if (!backupEnabled()) {
            return fail(transfer);
        }
        var quote = quotes.get(sender, transfer.quoteId());
        if (quote.status() == FxQuoteService.QuoteStatus.EXPIRED) {
            return fail(transfer);
        }
        // Funding is already on hold. Recheck current wallet and risk eligibility before the new attempt.
        lockCustomers(sender, quote.recipientCustomerId());
        checkEligibility(quote);
        quotes.requireActive(sender, transfer.quoteId());
        createAttempt(id, Route.TERRAPAY);
        return view(updateStatus(id, TransferStatus.PENDING));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferView closeFailed(UUID sender, UUID id) {
        Transfer transfer = find(sender, id, true);
        if (transfer.status() == TransferStatus.FAILED) {
            return view(transfer);
        }
        if (transfer.status() != TransferStatus.FALLBACK_AVAILABLE) {
            throw problem(HttpStatus.CONFLICT, "TRANSFER_NOT_CLOSABLE", "Only a definitively failed route can be closed.");
        }
        return fail(transfer);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferView settle(UUID sender, UUID id, SettlementRequest request, String actor) {
        if (request.attemptId() == null || request.type() == null || request.sourceAmountMinor() == null
                || request.sourceAmountMinor() <= 0 || request.destinationAmountMinor() == null
                || request.destinationAmountMinor() < 0 || !validReference(request.sendingPartnerReference())
                || !validReference(request.receivingPartnerReference())) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_SETTLEMENT_EVIDENCE",
                    "Provide the accepted attempt, both partner references, currencies and amounts.");
        }

        Transfer transfer = find(sender, id, true);
        var quote = quotes.get(sender, transfer.quoteId());
        if (!quote.sourceCurrency().equals(request.sourceCurrency())
                || !quote.destinationCurrency().equals(request.destinationCurrency())) {
            throw problem(HttpStatus.CONFLICT, "SETTLEMENT_CURRENCY_MISMATCH", "The currencies must match the accepted quote.");
        }
        var previous = settlements(id).stream().filter(item -> item.type() == request.type()).findFirst();
        if (previous.isPresent()) {
            Settlement saved = previous.get();
            if (!saved.attemptId().equals(request.attemptId())
                    || !saved.sendingPartnerReference().equals(request.sendingPartnerReference())
                    || !saved.receivingPartnerReference().equals(request.receivingPartnerReference())
                    || saved.sourceAmountMinor() != request.sourceAmountMinor()
                    || saved.destinationAmountMinor() != request.destinationAmountMinor()) {
                throw problem(HttpStatus.CONFLICT, "SETTLEMENT_EVENT_CONFLICT", "This settlement event has different evidence.");
            }
            return view(transfer);
        }

        boolean delivery = request.type() == SettlementType.DELIVERED;
        boolean alreadyDelivered = transfer.status() == TransferStatus.DELIVERED;
        if (transfer.status() != TransferStatus.ACCEPTED && !(alreadyDelivered && !delivery)) {
            throw problem(HttpStatus.CONFLICT, "CROSS_BORDER_NOT_SETTLEABLE",
                    "Record partner acceptance before delivery or a confirmed return.");
        }
        Attempt accepted = attempts(id).stream().filter(item ->
                item.id().equals(request.attemptId()) && item.status() == AttemptStatus.ACCEPTED).findFirst()
                .orElseThrow(() -> problem(HttpStatus.CONFLICT, "ACCEPTED_ATTEMPT_REQUIRED",
                        "Settlement must reference the accepted route attempt."));

        if (delivery && accepted.sendingPartnerReference() != null
                && !accepted.sendingPartnerReference().equals(request.sendingPartnerReference())) {
            throw problem(HttpStatus.CONFLICT, "PARTNER_REFERENCE_CONFLICT",
                    "The sending reference differs from the recorded acceptance.");
        }
        if (request.sourceAmountMinor() != quote.totalDebitMinor()
                || request.destinationAmountMinor() != (delivery || alreadyDelivered ? quote.receiveAmountMinor() : 0L)) {
            throw problem(HttpStatus.CONFLICT, "SETTLEMENT_AMOUNT_MISMATCH",
                    "Delivery and full-return evidence must match the accepted quote and payout state.");
        }
        if (delivery && accepted.sendingPartnerReference() == null) {
            recordSendingReference(accepted.id(), request.sendingPartnerReference());
        }
        UUID eventId = insertSettlement(id, quote, request, actor);

        if (!delivery && !alreadyDelivered) {
            Transfer returned = updateStatus(id, TransferStatus.RETURNED);
            wallets.releaseHold(sender, transfer.holdId());
            return view(returned);
        }

        // Lock both ledger wallets in the same order as domestic journal posting.
        var locked = jdbc.sql("""
                SELECT wallet_reference FROM customer_onboarding
                WHERE mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                    AND ((customer_id = :sender AND wallet_reference = :source)
                         OR (customer_id = :recipient AND wallet_reference = :destination))
                ORDER BY customer_id FOR UPDATE
                """).param("sender", sender).param("source", quote.senderWalletReference())
                .param("recipient", quote.recipientCustomerId()).param("destination", quote.recipientWalletReference())
                .query(UUID.class).list();
        if (locked.size() != 2) {
            throw problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLETS_REQUIRED",
                    "Both original wallets must be available for ledger posting.");
        }
        UUID sourceJournal = postLeg(sender, delivery ? Movement.XBR_SEND : Movement.XBR_RETURN_CREDIT,
                (delivery ? "xbr:send:" : "xbr:return-credit:") + eventId, request.sourceAmountMinor(),
                delivery ? transfer.holdId() : null, actor);
        UUID destinationJournal = postLeg(quote.recipientCustomerId(),
                delivery ? Movement.XBR_RECEIVE : Movement.XBR_RETURN_DEBIT,
                (delivery ? "xbr:receive:" : "xbr:return-debit:") + eventId,
                request.destinationAmountMinor(), null, actor);
        jdbc.sql("""
                UPDATE cross_border_settlement_events SET source_journal_id = :source, destination_journal_id = :destination
                WHERE id = :id
                """).param("source", sourceJournal).param("destination", destinationJournal).param("id", eventId).update();
        return view(updateStatus(id, delivery ? TransferStatus.DELIVERED : TransferStatus.RETURNED));
    }

    private UUID postLeg(UUID customer, Movement movement, String reference, long amount, UUID hold, String actor) {
        var confirmation = new LedgerPostingService.Confirmation(customer, null, movement, reference, amount, hold);
        return ledger.postSimulatedConfirmation(confirmation, actor).journal().id();
    }

    private UUID insertSettlement(UUID transfer, FxQuoteService.Quote quote, SettlementRequest request, String actor) {
        return jdbc.sql("""
                INSERT INTO cross_border_settlement_events (
                    id, transfer_id, attempt_id, event_type, source_partner, destination_partner,
                    sending_partner_reference, receiving_partner_reference,
                    source_amount_minor, destination_amount_minor, recorded_by
                ) VALUES (:id, :transfer, :attempt, :type, :sourcePartner, :destinationPartner,
                          :sending, :receiving, :sourceAmount, :destinationAmount, :actor)
                ON CONFLICT DO NOTHING RETURNING id
                """).param("id", UUID.randomUUID()).param("transfer", transfer).param("attempt", request.attemptId())
                .param("type", request.type().name()).param("sourcePartner", quote.sourcePartner())
                .param("destinationPartner", quote.destinationPartner()).param("sending", request.sendingPartnerReference())
                .param("receiving", request.receivingPartnerReference()).param("sourceAmount", request.sourceAmountMinor())
                .param("destinationAmount", request.destinationAmountMinor()).param("actor", actor)
                .query(UUID.class).optional().orElseThrow(() -> problem(HttpStatus.CONFLICT, "SETTLEMENT_REFERENCE_CONFLICT",
                        "A partner reference already identifies another settlement."));
    }

    private void recordSendingReference(UUID attempt, String reference) {
        jdbc.sql("""
                UPDATE cross_border_simulator_attempts SET sending_partner_reference = :reference WHERE id = :id
                """).param("reference", reference).param("id", attempt).update();
    }

    private static boolean validReference(String reference) {
        return reference != null && reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}");
    }

    private List<Settlement> settlements(UUID transfer) {
        return jdbc.sql("SELECT " + SETTLEMENT_FIELDS + """
                FROM cross_border_settlement_events WHERE transfer_id = :transfer ORDER BY recorded_at, id
                """).param("transfer", transfer).query((rs, row) -> new Settlement(
                        rs.getObject("id", UUID.class), rs.getObject("attempt_id", UUID.class),
                        SettlementType.valueOf(rs.getString("event_type")), rs.getString("sending_partner_reference"),
                        rs.getString("receiving_partner_reference"), rs.getLong("source_amount_minor"),
                        rs.getLong("destination_amount_minor"), rs.getObject("source_journal_id", UUID.class),
                        rs.getObject("destination_journal_id", UUID.class), rs.getString("recorded_by"),
                        rs.getObject("recorded_at", OffsetDateTime.class))).list();
    }

    private TransferView fail(Transfer transfer) {
        Transfer failed = updateStatus(transfer.id(), TransferStatus.FAILED);
        wallets.releaseHold(transfer.senderCustomerId(), transfer.holdId());
        return view(failed);
    }

    private void checkEligibility(FxQuoteService.Quote quote) {
        int active = jdbc.sql("""
                SELECT count(*) FROM customer_onboarding
                WHERE mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                AND ((customer_id = :sender AND wallet_reference = :source)
                  OR (customer_id = :recipient AND wallet_reference = :destination))
                """).param("sender", quote.senderCustomerId()).param("source", quote.senderWalletReference())
                .param("recipient", quote.recipientCustomerId()).param("destination", quote.recipientWalletReference())
                .query(Integer.class).single();
        if (active != 2) {
            throw problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLETS_REQUIRED", "Both quoted wallets must remain active.");
        }
        var assessment = risk.assess(quote.senderCustomerId(), CustomerRiskService.Operation.CROSS_BORDER_TRANSFER,
                quote.sourceCurrency(), quote.totalDebitMinor());
        if (assessment.decision() != CustomerRiskService.Decision.ALLOW) {
            throw problem(HttpStatus.CONFLICT, assessment.reasonCode(), "The transfer exceeds policy or requires review.");
        }
        boolean recipientBlocked = jdbc.sql("""
                SELECT COALESCE((
                    SELECT status IN ('OPEN', 'RESTRICTED') FROM customer_risk_reviews
                    WHERE customer_id = :recipient ORDER BY review_sequence DESC LIMIT 1
                ), false)
                """).param("recipient", quote.recipientCustomerId()).query(Boolean.class).single();
        if (recipientBlocked) {
            throw problem(HttpStatus.CONFLICT, "RECIPIENT_WALLET_UNAVAILABLE", "The recipient wallet is unavailable.");
        }
    }

    private void lockCustomers(UUID sender, UUID recipient) {
        jdbc.sql("SELECT id FROM customers WHERE id IN (:sender, :recipient) ORDER BY id FOR UPDATE")
                .param("sender", sender).param("recipient", recipient).query(UUID.class).list();
    }

    private boolean backupEnabled() {
        return Boolean.parseBoolean(environment.getProperty("WANAFPAY_TERRAPAY_SIMULATOR_ENABLED", "false"));
    }

    private void createAttempt(UUID id, Route route) {
        jdbc.sql("""
                INSERT INTO cross_border_simulator_attempts (id, transfer_id, route) VALUES (:id, :transfer, :route)
                """).param("id", UUID.randomUUID()).param("transfer", id).param("route", route.name()).update();
    }

    private List<Attempt> attempts(UUID id) {
        return jdbc.sql("SELECT " + ATTEMPT_FIELDS + """
                 FROM cross_border_simulator_attempts WHERE transfer_id = :transfer ORDER BY submitted_at, id
                """).param("transfer", id).query((rs, row) -> new Attempt(rs.getObject("id", UUID.class),
                        Route.valueOf(rs.getString("route")), AttemptStatus.valueOf(rs.getString("status")),
                        rs.getObject("submitted_at", OffsetDateTime.class), rs.getObject("resolved_at", OffsetDateTime.class),
                        rs.getString("sending_partner_reference")))
                .list();
    }

    private Transfer find(UUID sender, UUID id, boolean lock) {
        return jdbc.sql("SELECT " + TRANSFER_FIELDS + """
                FROM cross_border_transfers WHERE sender_customer_id = :sender AND id = :id
                """ + (lock ? " FOR UPDATE" : "")).param("id", id).param("sender", sender)
                .query(CrossBorderTransferService::mapTransfer).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "CROSS_BORDER_TRANSFER_NOT_FOUND", "No matching transfer exists."));
    }

    private Transfer updateStatus(UUID id, TransferStatus status) {
        return jdbc.sql("UPDATE cross_border_transfers SET status = :status WHERE id = :id RETURNING " + TRANSFER_FIELDS)
                .param("id", id).param("status", status.name()).query(CrossBorderTransferService::mapTransfer).single();
    }

    private TransferView view(Transfer transfer) {
        return new TransferView(transfer, quotes.get(transfer.senderCustomerId(), transfer.quoteId()),
                attempts(transfer.id()), settlements(transfer.id()));
    }

    private static Transfer mapTransfer(ResultSet rs, int row) throws SQLException {
        return new Transfer(rs.getObject("id", UUID.class), rs.getObject("quote_id", UUID.class),
                rs.getObject("sender_customer_id", UUID.class), rs.getString("request_reference"),
                Purpose.valueOf(rs.getString("purpose_code")), rs.getObject("hold_id", UUID.class),
                rs.getString("consent_recorded_by"), rs.getObject("consent_recorded_at", OffsetDateTime.class),
                TransferStatus.valueOf(rs.getString("status")));
    }

    public enum Purpose { FAMILY_SUPPORT, PERSONAL_TRANSFER }
    public enum Route { DIRECT, TERRAPAY }
    public enum AttemptStatus { PENDING, ACCEPTED, FAILED }
    public enum TransferStatus { PENDING, ACCEPTED, FALLBACK_AVAILABLE, FAILED, DELIVERED, RETURNED }
    public enum SettlementType { DELIVERED, RETURNED }

    public record Attempt(UUID id, Route route, AttemptStatus status, OffsetDateTime submittedAt,
            OffsetDateTime resolvedAt, String sendingPartnerReference) {}

    public record SettlementRequest(UUID attemptId, SettlementType type, String sendingPartnerReference,
            String receivingPartnerReference, String sourceCurrency, String destinationCurrency,
            Long sourceAmountMinor, Long destinationAmountMinor) {}

    public record Settlement(UUID id, UUID attemptId, SettlementType type, String sendingPartnerReference,
            String receivingPartnerReference, long sourceAmountMinor, long destinationAmountMinor,
            UUID sourceJournalId, UUID destinationJournalId, String recordedBy, OffsetDateTime recordedAt) {}

    public record Transfer(UUID id, UUID quoteId, UUID senderCustomerId, String requestReference,
            Purpose purposeCode, UUID holdId, String consentRecordedBy, OffsetDateTime consentRecordedAt,
            TransferStatus status) {}

    public record TransferView(Transfer transfer, FxQuoteService.Quote quote, List<Attempt> attempts,
            List<Settlement> settlements) {}
}
