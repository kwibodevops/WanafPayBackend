package com.wanafpay.backend.developer;

import java.util.List;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wanafpay.backend.checkout.MerchantCheckoutService;
import com.wanafpay.backend.checkout.MerchantCheckoutService.RequestInput;
import com.wanafpay.backend.checkout.MerchantCheckoutService.RequestView;
import com.wanafpay.backend.developer.MerchantDeveloperService.AccessStatus;
import com.wanafpay.backend.developer.MerchantDeveloperService.Credential;
import com.wanafpay.backend.developer.MerchantDeveloperService.IssuedCredential;
import com.wanafpay.backend.developer.MerchantDeveloperService.KeyEnvironment;
import com.wanafpay.backend.developer.MerchantDeveloperService.LiveAccess;
import com.wanafpay.backend.developer.MerchantDeveloperService.Scope;
import com.wanafpay.backend.settlement.MerchantSettlementService;
import com.wanafpay.backend.settlement.MerchantSettlementService.Settlement;
import com.wanafpay.backend.settlement.MerchantSettlementService.Status;
import com.wanafpay.backend.settlement.MerchantSettlementService.Summary;

@RestController
public class MerchantIntegrationController {

    private final MerchantDeveloperService developers;
    private final MerchantWebhookService webhooks;
    private final MerchantSettlementService settlements;
    private final MerchantCheckoutService checkout;
    private final Environment environment;

    public MerchantIntegrationController(MerchantDeveloperService developers, MerchantWebhookService webhooks,
            MerchantSettlementService settlements, MerchantCheckoutService checkout, Environment environment) {
        this.developers = developers;
        this.webhooks = webhooks;
        this.settlements = settlements;
        this.checkout = checkout;
        this.environment = environment;
    }

    @GetMapping("/v1/merchants/{merchantId}/settlements")
    public ResponseEntity<Summary> settlements(@PathVariable("merchantId") UUID id, Authentication auth) {
        local();
        return response(settlements.summary(id, auth.getName()));
    }

    @PostMapping(path="/v1/merchants/{merchantId}/settlements", consumes=MediaType.APPLICATION_JSON_VALUE,
            headers="X-WanafPay-Simulator=true")
    public ResponseEntity<Settlement> requestPayout(@PathVariable("merchantId") UUID id, @RequestBody PayoutRequest body,
            Authentication auth) {
        local();
        return response(settlements.request(id, body.requestReference(), body.amountMinor(), auth.getName()));
    }

    @PostMapping(path="/v1/admin/merchants/{merchantId}/settlements/{settlementId}/outcome",
            consumes=MediaType.APPLICATION_JSON_VALUE, headers="X-WanafPay-Simulator=true")
    public ResponseEntity<Settlement> outcome(@PathVariable("merchantId") UUID id,
            @PathVariable("settlementId") UUID settlementId, @RequestBody SettlementOutcome body, Authentication auth) {
        local();
        return response(settlements.resolve(id, settlementId, body.status(), auth.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/developer/credentials")
    public ResponseEntity<List<Credential>> credentials(@PathVariable("merchantId") UUID id, Authentication auth) {
        local();
        return response(developers.credentials(id, auth.getName()));
    }

    @PostMapping(path="/v1/merchants/{merchantId}/developer/credentials", consumes=MediaType.APPLICATION_JSON_VALUE,
            headers="X-WanafPay-Simulator=true")
    public ResponseEntity<IssuedCredential> issue(@PathVariable("merchantId") UUID id, @RequestBody KeyRequest body,
            Authentication auth) {
        local();
        return response(developers.issue(id, body.environment(), body.scope(), auth.getName()));
    }

    @PostMapping(path="/v1/merchants/{merchantId}/developer/credentials/{credentialId}/revoke",
            headers="X-WanafPay-Simulator=true")
    public ResponseEntity<Credential> revoke(@PathVariable("merchantId") UUID id,
            @PathVariable("credentialId") UUID credentialId, Authentication auth) {
        local();
        return response(developers.revoke(id, credentialId, auth.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/developer/live-access")
    public ResponseEntity<LiveAccess> liveStatus(@PathVariable("merchantId") UUID id, Authentication auth) {
        local();
        boolean admin = auth.getAuthorities().stream().anyMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()));
        return response(developers.live(id, auth.getName(), admin));
    }

    @PostMapping(path="/v1/merchants/{merchantId}/developer/live-access", headers="X-WanafPay-Simulator=true")
    public ResponseEntity<LiveAccess> requestLive(@PathVariable("merchantId") UUID id, Authentication auth) {
        local();
        return response(developers.requestLive(id, auth.getName()));
    }

    @PostMapping(path="/v1/admin/merchants/{merchantId}/developer/live-access/decision",
            consumes=MediaType.APPLICATION_JSON_VALUE, headers="X-WanafPay-Simulator=true")
    public ResponseEntity<LiveAccess> decideLive(@PathVariable("merchantId") UUID id, @RequestBody LiveDecision body,
            Authentication auth) {
        local();
        return response(developers.decideLive(id, body.status(), auth.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/webhooks/events")
    public ResponseEntity<List<MerchantWebhookService.Event>> events(@PathVariable("merchantId") UUID id,
            Authentication auth) {
        local();
        return response(webhooks.events(id, auth.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/webhooks/signing-secret")
    public ResponseEntity<MerchantWebhookService.SigningSecret> secret(@PathVariable("merchantId") UUID id,
            Authentication auth) {
        local();
        return response(webhooks.signingSecret(id, auth.getName()));
    }

    @PostMapping(path="/v1/merchants/{merchantId}/webhooks/events/{eventId}/deliver",
            headers="X-WanafPay-Simulator=true")
    public ResponseEntity<MerchantWebhookService.Event> deliver(@PathVariable("merchantId") UUID id,
            @PathVariable("eventId") UUID eventId, @RequestParam(name="replay", defaultValue="false") boolean replay,
            Authentication auth) {
        local();
        return response(webhooks.deliver(id, eventId, auth.getName(), replay));
    }

    @PostMapping(path="/v1/sandbox/payment-requests", consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RequestView> sandboxCreate(@RequestHeader(name="Authorization", required=false) String auth,
            @RequestBody RequestInput body) {
        local();
        Credential key = developers.authenticateSandbox(auth, Scope.CHECKOUT_WRITE);
        return response(checkout.createFromSandboxKey(key.merchantId(), body, key.id()));
    }

    @GetMapping("/v1/sandbox/payment-requests/{token}")
    public ResponseEntity<RequestView> sandboxRead(@RequestHeader(name="Authorization", required=false) String auth,
            @PathVariable("token") UUID token) {
        local();
        Credential key = developers.authenticateSandbox(auth, Scope.CHECKOUT_READ);
        return response(checkout.previewForSandboxKey(key.merchantId(), token));
    }

    private void local() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-auth"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw MerchantDeveloperService.problem(HttpStatus.SERVICE_UNAVAILABLE, "MERCHANT_SIMULATOR_DISABLED",
                    "Merchant integrations are unavailable in this environment.");
        }
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record PayoutRequest(String requestReference, Long amountMinor) {}
    public record SettlementOutcome(Status status) {}
    public record KeyRequest(KeyEnvironment environment, Scope scope) {}
    public record LiveDecision(AccessStatus status) {}
}
