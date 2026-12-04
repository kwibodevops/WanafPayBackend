package com.wanafpay.backend.checkout;

import java.security.Principal;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wanafpay.backend.checkout.MerchantCheckoutService.ConfirmInput;
import com.wanafpay.backend.checkout.MerchantCheckoutService.Kind;
import com.wanafpay.backend.checkout.MerchantCheckoutService.PaymentView;
import com.wanafpay.backend.checkout.MerchantCheckoutService.Refund;
import com.wanafpay.backend.checkout.MerchantCheckoutService.RefundInput;
import com.wanafpay.backend.checkout.MerchantCheckoutService.RequestInput;
import com.wanafpay.backend.checkout.MerchantCheckoutService.RequestStatus;
import com.wanafpay.backend.checkout.MerchantCheckoutService.RequestView;

@RestController
public class MerchantCheckoutController {

    private final MerchantCheckoutService checkout;
    private final Environment environment;

    public MerchantCheckoutController(MerchantCheckoutService checkout, Environment environment) {
        this.checkout = checkout;
        this.environment = environment;
    }

    @PostMapping(path = "/v1/merchants/{merchantId}/payment-requests", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<RequestView> create(@PathVariable("merchantId") UUID merchantId,
            @RequestBody RequestInput request, Principal principal) {
        requireLocal();
        return result(checkout.create(merchantId, request, principal.getName()));
    }

    @PostMapping(path = "/v1/merchants/{merchantId}/payment-requests/{token}/revoke",
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<RequestView> revoke(@PathVariable("merchantId") UUID merchantId,
            @PathVariable("token") UUID token, Principal principal) {
        requireLocal();
        return result(checkout.revoke(merchantId, token, principal.getName()));
    }

    @GetMapping("/v1/pay/{token}")
    public ResponseEntity<PublicCheckout> preview(@PathVariable("token") UUID token) {
        requireLocal();
        RequestView info = checkout.preview(token);
        var request = info.request();
        return result(new PublicCheckout(info.merchantName(), request.kind(), request.description(),
                request.currencyCode(), request.amountMinor(), request.minAmountMinor(), request.maxAmountMinor(),
                request.dueAt(), request.expiresAt(), info.status()));
    }

    @PostMapping(path = "/v1/admin/pay/{token}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<PaymentView> confirm(@PathVariable("token") UUID token,
            @RequestBody ConfirmInput request, Principal principal) {
        requireLocal();
        return result(checkout.confirm(token, request, principal.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/payments")
    public ResponseEntity<MerchantCheckoutService.PaymentHistory> history(@PathVariable("merchantId") UUID merchantId,
            @RequestParam(name = "search", required = false) String search,
            @RequestParam(name = "from", required = false)
                @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE)
                java.time.LocalDate from,
            @RequestParam(name = "to", required = false)
                @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE)
                java.time.LocalDate to,
            @RequestParam(name = "status", required = false) MerchantCheckoutService.PaymentStatus status,
            @RequestParam(name = "offset", defaultValue = "0") int offset, Principal principal) {
        requireLocal();
        return result(checkout.history(merchantId, principal.getName(),
                new MerchantCheckoutService.HistoryQuery(search, from, to, status), offset));
    }

    @GetMapping("/v1/merchants/{merchantId}/payments/{paymentId}")
    public ResponseEntity<PaymentView> payment(@PathVariable("merchantId") UUID merchantId,
            @PathVariable("paymentId") UUID paymentId, Principal principal) {
        requireLocal();
        return result(checkout.payment(merchantId, paymentId, principal.getName()));
    }

    @PostMapping(path = "/v1/merchants/{merchantId}/payments/{paymentId}/refunds",
            consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<Refund> refund(@PathVariable("merchantId") UUID merchantId,
            @PathVariable("paymentId") UUID paymentId, @RequestBody RefundInput request, Principal principal) {
        requireLocal();
        return result(checkout.refund(merchantId, paymentId, request, principal.getName()));
    }

    private void requireLocal() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-auth"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw MerchantCheckoutService.problem(HttpStatus.SERVICE_UNAVAILABLE, "CHECKOUT_SIMULATOR_DISABLED",
                    "Merchant checkout simulation is unavailable in this environment.");
        }
    }

    private static <T> ResponseEntity<T> result(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record PublicCheckout(String merchantName, Kind kind, String description, String currencyCode,
            Long amountMinor, Long minAmountMinor, Long maxAmountMinor, OffsetDateTime dueAt,
            OffsetDateTime expiresAt, RequestStatus status) {}
}
