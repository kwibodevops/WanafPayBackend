package com.wanafpay.backend.checkout;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import com.wanafpay.backend.risk.CustomerRiskService;
import com.wanafpay.backend.developer.MerchantWebhookService;
import com.wanafpay.backend.settlement.MerchantSettlementService;

@Service
public class MerchantCheckoutService {

    private static final String REQUEST_FIELDS = """
            id, merchant_id, branch_id, kind, order_reference, description, currency_code, amount_minor,
            min_amount_minor, max_amount_minor, reusable, due_at, expires_at, revoked_at, created_at, sandbox_developer
            """;
    private static final String PAYMENT_FIELDS = """
            id, request_id, merchant_id, customer_id, pocket_id, request_reference, amount_minor, currency_code, journal_id, confirmed_at
            """;
    private static final String REFUND_FIELDS = """
            id, payment_id, merchant_id, request_reference, amount_minor, requested_amount_minor, reason_code, journal_id, refunded_at
            """;
    private final JdbcClient jdbc;
    private final LedgerPostingService ledger;
    private final WalletService wallets;
    private final CustomerRiskService risk;
    private final MerchantWebhookService webhooks;
    private final MerchantSettlementService settlements;

    public MerchantCheckoutService(JdbcClient jdbc, LedgerPostingService ledger, WalletService wallets,
            CustomerRiskService risk, MerchantWebhookService webhooks, MerchantSettlementService settlements) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.wallets = wallets;
        this.risk = risk;
        this.webhooks = webhooks;
        this.settlements = settlements;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RequestView create(UUID merchantId, RequestInput data, String actor) {
        return createRequest(merchantId, data, actor, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RequestView createFromSandboxKey(UUID merchantId, RequestInput data, UUID credentialId) {
        return createRequest(merchantId, data, "api:" + credentialId, true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RequestView previewForSandboxKey(UUID merchantId, UUID token) {
        PaymentRequest request = requestForMerchant(merchantId, token);
        if (!request.sandboxDeveloper()) {
            throw missing();
        }
        return view(request, merchant(merchantId, false));
    }

    private RequestView createRequest(UUID merchantId, RequestInput data, String actor, boolean sandboxKey) {
        requireReference(data.orderReference());
        validateRequest(data);
        Merchant merchant = merchant(merchantId, true);
        if (!sandboxKey) {
            requireApproved(merchant);
        }
        if (sandboxKey && data.branchId() != null) {
            throw problem(HttpStatus.BAD_REQUEST, "API_BRANCH_NOT_SUPPORTED", "Sandbox developer checkout uses merchant-wide requests.");
        }
        if (!sandboxKey) {
            requireWrite(merchantId, actor, data.branchId());
        }

        OffsetDateTime dueAt = precision(data.dueAt());
        OffsetDateTime expiresAt = precision(data.expiresAt());
        var existing = jdbc.sql("SELECT " + REQUEST_FIELDS + """
                FROM merchant_payment_requests WHERE merchant_id = :merchant AND order_reference = :reference
                    AND sandbox_developer = :sandbox
                """).param("merchant", merchantId).param("reference", data.orderReference()).param("sandbox", sandboxKey)
                .query(PaymentRequest.class).optional();
        if (existing.isPresent()) {
            PaymentRequest saved = existing.get();
            if (!Objects.equals(saved.branchId(), data.branchId()) || saved.kind() != data.kind()
                    || !saved.description().equals(data.description().strip()) || saved.reusable() != data.reusable()
                    || !Objects.equals(saved.amountMinor(), data.amountMinor())
                    || !Objects.equals(saved.minAmountMinor(), data.minAmountMinor())
                    || !Objects.equals(saved.maxAmountMinor(), data.maxAmountMinor())
                    || !sameTime(saved.dueAt(), dueAt) || !sameTime(saved.expiresAt(), expiresAt)) {
                throw problem(HttpStatus.CONFLICT, "CHECKOUT_REQUEST_CONFLICT", "This order reference has different saved terms.");
            }
            return view(saved, merchant);
        }

        if (expiresAt != null && !jdbc.sql("SELECT :expiry > clock_timestamp()")
                .param("expiry", expiresAt).query(Boolean.class).single()) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_CHECKOUT_EXPIRY", "Set an expiry in the future.");
        }
        PaymentRequest saved = jdbc.sql("""
                INSERT INTO merchant_payment_requests (id, merchant_id, branch_id, kind, order_reference,
                    description, currency_code, amount_minor, min_amount_minor, max_amount_minor,
                    reusable, due_at, expires_at, created_by, sandbox_developer)
                VALUES (:id, :merchant, :branch, :kind, :reference, :description, :currency, :amount,
                    :min, :max, :reusable, :due, :expiry, :actor, :sandbox)
                RETURNING
                """ + REQUEST_FIELDS).param("id", UUID.randomUUID()).param("merchant", merchantId)
                .param("branch", data.branchId(), java.sql.Types.OTHER).param("kind", data.kind().name())
                .param("reference", data.orderReference()).param("description", data.description().strip())
                .param("currency", merchant.currencyCode()).param("amount", data.amountMinor(), java.sql.Types.BIGINT)
                .param("min", data.minAmountMinor(), java.sql.Types.BIGINT).param("max", data.maxAmountMinor(), java.sql.Types.BIGINT)
                .param("reusable", data.reusable()).param("due", dueAt, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("expiry", expiresAt, java.sql.Types.TIMESTAMP_WITH_TIMEZONE).param("actor", actor).param("sandbox", sandboxKey)
                .query(PaymentRequest.class).single();
        return view(saved, merchant);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RequestView preview(UUID token) {
        PaymentRequest request = request(token);
        return view(request, merchant(request.merchantId(), false));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RequestView revoke(UUID merchantId, UUID token, String actor) {
        Merchant merchant = merchant(merchantId, true);
        PaymentRequest request = requestForMerchant(merchantId, token);
        requireWrite(merchantId, actor, request.branchId());
        if (request.revokedAt() == null) {
            jdbc.sql("UPDATE merchant_payment_requests SET revoked_at = clock_timestamp() WHERE id = :id")
                    .param("id", token).update();
        }
        return view(request(token), merchant);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentView confirm(UUID token, ConfirmInput input, String actor) {
        requireReference(input.requestReference());
        if (!input.approved() || input.customerId() == null || input.amountMinor() == null
                || input.amountMinor() <= 0 || input.currencyCode() == null) {
            throw problem(HttpStatus.BAD_REQUEST, "CHECKOUT_APPROVAL_REQUIRED",
                    "Provide the simulated customer, approved currency and positive amount.");
        }
        PaymentRequest original = request(token);
        Merchant merchant = merchant(original.merchantId(), true);
        PaymentRequest request = request(token);
        var prior = jdbc.sql("SELECT " + PAYMENT_FIELDS + """
                FROM merchant_payments WHERE request_id = :request AND customer_id = :customer AND request_reference = :reference
                """).param("request", token).param("customer", input.customerId()).param("reference", input.requestReference())
                .query(Payment.class).optional();
        if (prior.isPresent()) {
            Payment saved = prior.get();
            if (saved.amountMinor() != input.amountMinor() || !saved.currencyCode().equals(input.currencyCode())
                    || !Objects.equals(saved.pocketId(), input.pocketId())) {
                throw problem(HttpStatus.CONFLICT, "PAYMENT_REQUEST_CONFLICT", "The authorisation reference has different saved terms.");
            }
            return paymentView(saved);
        }

        if (!request.sandboxDeveloper()) {
            requireApproved(merchant);
        }
        if (view(request, merchant).status() != RequestStatus.OPEN) {
            throw problem(HttpStatus.CONFLICT, "CHECKOUT_NOT_PAYABLE", "The payment request is already paid, expired or revoked.");
        }
        long amount = input.amountMinor();
        if (!request.currencyCode().equals(input.currencyCode()) || (request.amountMinor() != null
                ? amount != request.amountMinor() : amount < request.minAmountMinor() || amount > request.maxAmountMinor())) {
            throw problem(HttpStatus.CONFLICT, "CHECKOUT_TERMS_MISMATCH", "The approved amount or currency does not match the merchant terms.");
        }

        jdbc.sql("SELECT id FROM customers WHERE id = :id FOR UPDATE")
                .param("id", input.customerId()).query(UUID.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "The simulated customer does not exist."));
        var assessment = risk.assess(input.customerId(), CustomerRiskService.Operation.MERCHANT_PAYMENT,
                request.currencyCode(), amount);
        if (assessment.decision() != CustomerRiskService.Decision.ALLOW) {
            throw problem(HttpStatus.CONFLICT, assessment.reasonCode(), "The simulated wallet payment is blocked or requires review.");
        }

        UUID id = UUID.randomUUID();
        if (input.pocketId() != null) {
            wallets.move(input.customerId(), input.pocketId(), "merchant:payment:" + id,
                    WalletService.Direction.TO_WALLET, amount);
        }
        UUID hold = wallets.placeHold(input.customerId(), "merchant:payment:" + id, amount).id();
        // Check the deadline again after waiting for the customer wallet.
        if (expired(request.expiresAt())) {
            throw problem(HttpStatus.CONFLICT, "CHECKOUT_NOT_PAYABLE", "The payment request expired before confirmation.");
        }
        UUID journal = ledger.postMerchantConfirmation(new LedgerPostingService.Confirmation(
                input.customerId(), null, Movement.MERCHANT_PAYMENT, "merchant:payment:" + id, amount, hold),
                merchant.id(), actor).journal().id();
        Payment payment = jdbc.sql("""
                INSERT INTO merchant_payments (id, request_id, merchant_id, customer_id, pocket_id, request_reference,
                    amount_minor, currency_code, journal_id)
                VALUES (:id, :request, :merchant, :customer, :pocket, :reference, :amount, :currency, :journal)
                RETURNING
                """ + PAYMENT_FIELDS).param("id", id).param("request", token).param("merchant", merchant.id())
                .param("customer", input.customerId()).param("pocket", input.pocketId(), java.sql.Types.OTHER)
                .param("reference", input.requestReference()).param("amount", amount)
                .param("currency", request.currencyCode()).param("journal", journal).query(Payment.class).single();
        audit(merchant.id(), actor, "SIMULATED_MERCHANT_PAYMENT", id);
        webhooks.record(merchant.id(), "payment.confirmed", id, Map.of("paymentId", id, "requestId", token,
                "amountMinor", amount, "currencyCode", payment.currencyCode()));
        return paymentView(payment);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaymentHistory history(UUID merchantId, String actor, String search, int offset) {
        return history(merchantId, actor, new HistoryQuery(search, null, null, null), offset);
    }

    /**
     * Payment list for the dashboard. from/to are calendar days in the merchant's market time zone
     * (both inclusive). status filters on refunds: PAID (none), PARTIALLY_REFUNDED or REFUNDED.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaymentHistory history(UUID merchantId, String actor, HistoryQuery query, int offset) {
        String term = query.search() == null ? "" : query.search().strip();
        if (offset < 0 || offset > 100_000 || term.length() > 100
                || (query.from() != null && query.to() != null && query.from().isAfter(query.to()))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_HISTORY_QUERY",
                    "Use a search term up to 100 characters, a valid offset and a start date before the end date.");
        }
        merchant(merchantId, false);
        Staff member = staff(merchantId, actor);
        if (!java.util.Set.of("OWNER", "FINANCE", "SUPPORT", "CASHIER").contains(member.role())) {
            throw denied();
        }
        String filtered = """
                WITH listed AS (
                    SELECT p.id, r.order_reference, p.request_reference, p.amount_minor, p.currency_code, p.confirmed_at,
                           r.kind AS request_kind, r.description, r.branch_id,
                           left(c.phone, 4) || ' ' || substr(c.phone, 5, 3) || ' *** ' || right(c.phone, 3) AS customer_phone,
                           c.country_code AS customer_country,
                           COALESCE((SELECT sum(f.amount_minor) FROM merchant_refunds f
                               WHERE f.merchant_id=p.merchant_id AND f.payment_id=p.id), 0) AS refunded_minor
                    FROM merchant_payments p
                    JOIN merchant_payment_requests r ON r.id=p.request_id AND r.merchant_id=p.merchant_id
                    JOIN merchants m ON m.id=p.merchant_id
                    JOIN customers c ON c.id=p.customer_id
                    WHERE p.merchant_id=:merchant AND NOT r.sandbox_developer
                        AND (:role <> 'CASHIER' OR r.branch_id=:branch)
                        AND (:term='' OR strpos(lower(r.order_reference), lower(:term))>0
                            OR strpos(lower(p.request_reference), lower(:term))>0 OR p.id::text=lower(:term)
                            OR strpos(lower(r.description), lower(:term))>0)
                        AND (CAST(:fromDay AS date) IS NULL OR p.confirmed_at >= (CAST(:fromDay AS timestamp)
                            AT TIME ZONE (CASE m.country_code WHEN 'TZ' THEN 'Africa/Dar_es_Salaam'
                                WHEN 'AE' THEN 'Asia/Dubai' ELSE 'UTC' END)))
                        AND (CAST(:toDay AS date) IS NULL OR p.confirmed_at < ((CAST(:toDay AS timestamp) + interval '1 day')
                            AT TIME ZONE (CASE m.country_code WHEN 'TZ' THEN 'Africa/Dar_es_Salaam'
                                WHEN 'AE' THEN 'Asia/Dubai' ELSE 'UTC' END)))
                ), statused AS (
                    SELECT listed.*, CASE WHEN refunded_minor = 0 THEN 'PAID'
                        WHEN refunded_minor < amount_minor THEN 'PARTIALLY_REFUNDED' ELSE 'REFUNDED' END AS status
                    FROM listed
                )
                SELECT %s FROM statused WHERE (CAST(:status AS text) IS NULL OR status = :status) %s
                """;
        var items = bindHistory(jdbc.sql(filtered.formatted("*", "ORDER BY confirmed_at DESC, id DESC LIMIT 26 OFFSET :offset")),
                merchantId, member, term, query).param("offset", offset).query(PaymentHistoryItem.class).list();
        long total = bindHistory(jdbc.sql(filtered.formatted("count(*)", "")), merchantId, member, term, query)
                .query(Long.class).single();
        boolean hasMore = items.size() > 25 && offset + 25 <= 100_000;
        return new PaymentHistory(items.subList(0, Math.min(25, items.size())), hasMore, total);
    }

    private static JdbcClient.StatementSpec bindHistory(JdbcClient.StatementSpec spec, UUID merchantId, Staff member,
            String term, HistoryQuery query) {
        return spec.param("merchant", merchantId).param("role", member.role())
                .param("branch", member.branchId(), java.sql.Types.OTHER).param("term", term)
                .param("fromDay", query.from(), java.sql.Types.DATE).param("toDay", query.to(), java.sql.Types.DATE)
                .param("status", query.status() == null ? null : query.status().name(), java.sql.Types.VARCHAR);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaymentView payment(UUID merchantId, UUID paymentId, String actor) {
        merchant(merchantId, false);
        Payment payment = findPayment(merchantId, paymentId);
        Staff member = staff(merchantId, actor);
        PaymentRequest checkout = request(payment.requestId());
        if (member.role().equals("DEVELOPER") && !checkout.sandboxDeveloper()) {
            throw denied();
        }
        requireBranchAccess(merchantId, member, checkout.branchId());
        return paymentView(payment);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Refund refund(UUID merchantId, UUID paymentId, RefundInput input, String actor) {
        requireReference(input.requestReference());
        if ((input.amountMinor() != null && input.amountMinor() <= 0) || input.reasonCode() == null
                || !input.reasonCode().matches("[A-Z][A-Z0-9_]{2,39}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_REFUND", "Provide a positive amount or omit it for the remaining total, and include a reason.");
        }
        merchant(merchantId, true);
        if (!java.util.Set.of("OWNER", "FINANCE").contains(staff(merchantId, actor).role())) {
            throw denied();
        }
        Payment payment = findPayment(merchantId, paymentId);
        var prior = jdbc.sql("SELECT " + REFUND_FIELDS + """
                FROM merchant_refunds WHERE payment_id = :payment AND request_reference = :reference
                """).param("payment", paymentId).param("reference", input.requestReference()).query(Refund.class).optional();
        if (prior.isPresent()) {
            Refund saved = prior.get();
            if (!Objects.equals(saved.requestedAmountMinor(), input.amountMinor())
                    || !saved.reasonCode().equals(input.reasonCode())) {
                throw problem(HttpStatus.CONFLICT, "REFUND_REQUEST_CONFLICT", "This reference has different refund terms.");
            }
            return saved;
        }
        long remaining = paymentView(payment).refundableMinor();
        long amount = input.amountMinor() == null ? remaining : input.amountMinor();
        if (amount <= 0 || amount > remaining) {
            throw problem(HttpStatus.CONFLICT, "REFUND_EXCEEDS_REMAINING", "The amount exceeds the unrefunded portion.");
        }
        var payable = settlements.balance(merchantId, payment.currencyCode()).availableMinor();
        if (payable.compareTo(java.math.BigDecimal.valueOf(amount)) < 0) {
            throw problem(HttpStatus.CONFLICT, "MERCHANT_PAYABLE_TOO_LOW", "The merchant payable balance cannot cover this refund.");
        }

        UUID id = UUID.randomUUID();
        UUID journal = ledger.postMerchantConfirmation(new LedgerPostingService.Confirmation(payment.customerId(), null,
                Movement.MERCHANT_REFUND, "merchant:refund:" + id, amount, null), merchantId, actor).journal().id();
        Refund refund = jdbc.sql("""
                INSERT INTO merchant_refunds (id, payment_id, merchant_id, request_reference, amount_minor,
                    requested_amount_minor, reason_code, journal_id)
                VALUES (:id, :payment, :merchant, :reference, :amount, :requested, :reason, :journal)
                RETURNING
                """ + REFUND_FIELDS).param("id", id).param("payment", paymentId).param("merchant", merchantId)
                .param("reference", input.requestReference()).param("amount", amount)
                .param("requested", input.amountMinor(), java.sql.Types.BIGINT)
                .param("reason", input.reasonCode()).param("journal", journal).query(Refund.class).single();
        audit(merchantId, actor, "SIMULATED_MERCHANT_REFUND", id);
        webhooks.record(merchantId, "refund.confirmed", id, Map.of("refundId", id, "paymentId", paymentId,
                "amountMinor", amount, "currencyCode", payment.currencyCode()));
        return refund;
    }

    private RequestView view(PaymentRequest request, Merchant merchant) {
        long count = jdbc.sql("SELECT count(*) FROM merchant_payments WHERE request_id = :id")
                .param("id", request.id()).query(Long.class).single();
        RequestStatus status;
        if (!request.reusable() && count > 0) {
            status = RequestStatus.PAID;
        } else if (request.revokedAt() != null) {
            status = RequestStatus.REVOKED;
        } else if (expired(request.expiresAt())) {
            status = RequestStatus.EXPIRED;
        } else {
            status = RequestStatus.OPEN;
        }
        if (status == RequestStatus.OPEN && !request.sandboxDeveloper() && !merchant.kybStatus().equals("APPROVED")) {
            status = RequestStatus.UNAVAILABLE;
        }
        String path = "/v1/pay/" + request.id();
        String qr = request.kind() == Kind.DYNAMIC_QR || request.kind() == Kind.STATIC_QR
                ? "wanafpay://pay/" + request.id() : null;
        return new RequestView(request, merchant.legalName(), status, count, path, qr);
    }

    private boolean expired(OffsetDateTime value) {
        return value != null && jdbc.sql("SELECT :expiry <= clock_timestamp()")
                .param("expiry", value).query(Boolean.class).single();
    }

    private PaymentView paymentView(Payment payment) {
        List<Refund> refunds = jdbc.sql("SELECT " + REFUND_FIELDS + """
                FROM merchant_refunds WHERE payment_id = :id ORDER BY refunded_at, id
                """).param("id", payment.id()).query(Refund.class).list();
        long refunded = refunds.stream().mapToLong(Refund::amountMinor).sum();
        return new PaymentView(payment, refunded, payment.amountMinor() - refunded, refunds);
    }

    private Payment findPayment(UUID merchantId, UUID paymentId) {
        return jdbc.sql("SELECT " + PAYMENT_FIELDS + " FROM merchant_payments WHERE merchant_id = :merchant AND id = :id")
                .param("merchant", merchantId).param("id", paymentId).query(Payment.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "MERCHANT_PAYMENT_NOT_FOUND", "No matching merchant payment exists."));
    }

    private PaymentRequest request(UUID token) {
        return jdbc.sql("SELECT " + REQUEST_FIELDS + " FROM merchant_payment_requests WHERE id = :id")
                .param("id", token).query(PaymentRequest.class).optional().orElseThrow(MerchantCheckoutService::missing);
    }

    private PaymentRequest requestForMerchant(UUID merchant, UUID token) {
        PaymentRequest request = request(token);
        if (!request.merchantId().equals(merchant)) {
            throw missing();
        }
        return request;
    }

    private Merchant merchant(UUID id, boolean lock) {
        return jdbc.sql("""
                SELECT m.id, m.legal_name, m.kyb_status, a.currency_code
                FROM merchants m JOIN markets a ON a.country_code = m.country_code WHERE m.id = :id
                """ + (lock ? " FOR UPDATE OF m" : ""))
                .param("id", id).query(Merchant.class).optional().orElseThrow(MerchantCheckoutService::missing);
    }

    private Staff staff(UUID merchant, String actor) {
        return jdbc.sql("""
                SELECT role, branch_id FROM merchant_staff WHERE merchant_id = :merchant
                    AND username = :actor AND revoked_at IS NULL
                """).param("merchant", merchant).param("actor", actor).query(Staff.class).optional()
                .orElseThrow(MerchantCheckoutService::denied);
    }

    private void requireWrite(UUID merchant, String actor, UUID branch) {
        Staff member = staff(merchant, actor);
        if (!java.util.Set.of("OWNER", "FINANCE", "CASHIER").contains(member.role())) {
            throw denied();
        }
        requireBranchAccess(merchant, member, branch);
    }

    private void requireBranchAccess(UUID merchant, Staff staff, UUID branch) {
        if (staff.role().equals("CASHIER") && !Objects.equals(staff.branchId(), branch)) {
            throw denied();
        }
        if (branch != null && !jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM merchant_branches WHERE id = :branch AND merchant_id = :merchant)
                """).param("branch", branch).param("merchant", merchant).query(Boolean.class).single()) {
            throw denied();
        }
    }

    private void audit(UUID merchant, String actor, String action, UUID subject) {
        jdbc.sql("""
                INSERT INTO merchant_admin_events (merchant_id, actor, action, subject_ref)
                VALUES (:merchant, :actor, :action, :subject)
                """).param("merchant", merchant).param("actor", actor).param("action", action)
                .param("subject", subject.toString()).update();
    }

    private static void validateRequest(RequestInput data) {
        boolean fixed = data.amountMinor() != null && data.amountMinor() > 0
                && data.minAmountMinor() == null && data.maxAmountMinor() == null;
        boolean variable = data.amountMinor() == null && data.reusable() && data.minAmountMinor() != null
                && data.maxAmountMinor() != null && data.minAmountMinor() > 0
                && data.maxAmountMinor() >= data.minAmountMinor();
        if (data.kind() == null || data.description() == null || data.description().strip().isEmpty()
                || data.description().strip().length() > 160 || !(fixed || variable)
                || (data.reusable() && data.kind() != Kind.STATIC_QR && data.kind() != Kind.PAYMENT_LINK)
                || (!data.reusable() && data.kind() == Kind.STATIC_QR)
                || (data.kind() != Kind.STATIC_QR && data.expiresAt() == null)
                || ((data.kind() == Kind.INVOICE) != (data.dueAt() != null))) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_CHECKOUT_TERMS", "Provide valid terms for this payment request type.");
        }
    }

    private static void requireReference(String reference) {
        if (reference == null || !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_CHECKOUT_REFERENCE", "Provide a valid request or order reference.");
        }
    }

    private static OffsetDateTime precision(OffsetDateTime value) {
        return value == null ? null : value.truncatedTo(ChronoUnit.MICROS);
    }

    private static boolean sameTime(OffsetDateTime a, OffsetDateTime b) {
        return a == null ? b == null : b != null && a.isEqual(b);
    }

    private static void requireApproved(Merchant merchant) {
        if (!merchant.kybStatus().equals("APPROVED")) {
            throw problem(HttpStatus.CONFLICT, "MERCHANT_KYB_REQUIRED", "Merchant verification approval is required.");
        }
    }

    private static ErrorResponseException missing() {
        return problem(HttpStatus.NOT_FOUND, "CHECKOUT_NOT_FOUND", "No matching merchant or payment request exists.");
    }

    private static ErrorResponseException denied() {
        return problem(HttpStatus.FORBIDDEN, "MERCHANT_ACCESS_DENIED", "The merchant role does not permit this action.");
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum Kind { CHECKOUT, STATIC_QR, DYNAMIC_QR, PAYMENT_LINK, INVOICE }
    public enum RequestStatus { OPEN, PAID, EXPIRED, REVOKED, UNAVAILABLE }
    public record RequestInput(Kind kind, String orderReference, String description, UUID branchId, Long amountMinor,
            Long minAmountMinor, Long maxAmountMinor, boolean reusable, OffsetDateTime dueAt, OffsetDateTime expiresAt) {}
    public record ConfirmInput(UUID customerId, UUID pocketId, String requestReference, String currencyCode,
            Long amountMinor, boolean approved) {}
    public record RefundInput(String requestReference, Long amountMinor, String reasonCode) {}
    public record PaymentRequest(UUID id, UUID merchantId, UUID branchId, Kind kind, String orderReference, String description,
            String currencyCode, Long amountMinor, Long minAmountMinor, Long maxAmountMinor, boolean reusable,
            OffsetDateTime dueAt, OffsetDateTime expiresAt, OffsetDateTime revokedAt, OffsetDateTime createdAt,
            boolean sandboxDeveloper) {}
    public record RequestView(PaymentRequest request, String merchantName, RequestStatus status,
            long paymentCount, String checkoutPath, String qrPayload) {}
    public record Payment(UUID id, UUID requestId, UUID merchantId, UUID customerId, UUID pocketId, String requestReference,
            long amountMinor, String currencyCode, UUID journalId, OffsetDateTime confirmedAt) {}
    public record Refund(UUID id, UUID paymentId, UUID merchantId, String requestReference, long amountMinor,
            Long requestedAmountMinor, String reasonCode, UUID journalId, OffsetDateTime refundedAt) {}
    public enum PaymentStatus { PAID, PARTIALLY_REFUNDED, REFUNDED }
    public record HistoryQuery(String search, java.time.LocalDate from, java.time.LocalDate to, PaymentStatus status) {}
    /** customerPhone is masked, for example "+255 712 *** 481". requestKind tells how the customer paid. */
    public record PaymentHistoryItem(UUID id, String orderReference, String requestReference,
            long amountMinor, String currencyCode, OffsetDateTime confirmedAt, long refundedMinor,
            Kind requestKind, String description, UUID branchId, String customerPhone, String customerCountry,
            PaymentStatus status) {}
            
    /** total counts every payment that matches the filters, not just this page. */
    public record PaymentHistory(java.util.List<PaymentHistoryItem> items, boolean hasMore, long total) {}
    public record PaymentView(Payment payment, long refundedMinor, long refundableMinor, List<Refund> refunds) {}
    private record Merchant(UUID id, String legalName, String kybStatus, String currencyCode) {}
    private record Staff(String role, UUID branchId) {}
}
