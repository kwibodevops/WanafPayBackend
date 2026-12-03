package com.wanafpay.backend.merchantaccess;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

import com.wanafpay.backend.merchant.MerchantManagementService;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1")
class MerchantAccountController {
    private final MerchantAccounts accounts;
    private final java.util.concurrent.Executor executor;
    private final MerchantMessages messages;
    private final MerchantManagementService merchants;
    private final Environment config;

    MerchantAccountController(MerchantAccounts accounts, MerchantMessages messages,
            MerchantManagementService merchants, Environment config,
            @org.springframework.beans.factory.annotation.Qualifier("merchantRecoveryExecutor")
            java.util.concurrent.Executor executor) {
        this.executor = executor;
        this.accounts = accounts;
        this.messages = messages;
        this.merchants = merchants;
        this.config = config;
    }

    @PostMapping(path = "/merchant-auth/challenges", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<ChallengeResponse> challenge(@RequestBody ChallengeInput input) {
        enabled();
        var delivery = accounts.start(input.email(), input.phone(), input.invitationToken());
        sendCodes(delivery);
        return result(HttpStatus.ACCEPTED, new ChallengeResponse(delivery.id()));
    }

    @PostMapping(path = "/merchant-auth/verify", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<WorkspaceResponse> verify(@RequestBody MerchantAccounts.Verification input) {
        enabled();
        return result(HttpStatus.CREATED, new WorkspaceResponse(accounts.finish(input)));
    }

    @PostMapping(path = "/merchant-auth/registration", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<ChallengeResponse> register(@RequestBody RegistrationInput input) {
        enabled();
        var delivery = accounts.registerDraft(input.email(), input.phone(), input.password(), input.business());
        sendCodes(delivery);
        return result(HttpStatus.ACCEPTED, new ChallengeResponse(delivery.id()));
    }

    @PostMapping(path = "/merchant-auth/registration/resume", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<ChallengeResponse> resume(@RequestBody Credentials input) {
        enabled();
        return result(HttpStatus.OK, new ChallengeResponse(accounts.resume(input.email(), input.password())));
    }

    @PostMapping(path = "/merchant-auth/registration/resend", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<ChallengeResponse> resend(@RequestBody Credentials input) {
        enabled();
        var delivery = accounts.resend(input.email(), input.password());
        sendCodes(delivery);
        return result(HttpStatus.ACCEPTED, new ChallengeResponse(delivery.id()));
    }

    @PostMapping(path = "/merchant-auth/registration/verify", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<WorkspaceResponse> complete(@RequestBody RegistrationVerification input) {
        enabled();
        return result(HttpStatus.CREATED, new WorkspaceResponse(accounts.completeDraft(input.email(), input.password(),
                input.challengeId(), input.emailCode(), input.smsCode())));
    }

    @PostMapping(path = "/merchant-auth/password-reset", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<ChallengeResponse> reset(@RequestBody ResetInput input) {
        UUID id = UUID.randomUUID();
        submitDelivery(() -> {
            var delivery = accounts.resetChallenge(input.email(), id);
            if (delivery != null) sendCodes(delivery);
        });
        return result(HttpStatus.ACCEPTED, new ChallengeResponse(id));
    }

    @PostMapping(path = "/merchant-auth/password-reset/verify", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<Void> resetVerify(@RequestBody ResetVerification input) {
        String email = accounts.resetPassword(input.challengeId(), input.emailCode(), input.smsCode(), input.password());
        submitDelivery(() -> messages.email(email, "WanafPay password changed",
                "Your WanafPay merchant password was changed. Contact support if you did not request this change."));
        return result(HttpStatus.NO_CONTENT, null);
    }

    private void sendCodes(MerchantAccounts.Delivery delivery) {
        messages.email(delivery.email(), "WanafPay email verification",
                "Your WanafPay email code is " + delivery.emailCode() + ". It expires in 10 minutes.");
        messages.sms(delivery.phone(),
                "Your WanafPay SMS code is " + delivery.smsCode() + ". It expires in 10 minutes.");
    }

    private void submitDelivery(Runnable work) {
        try {
            executor.execute(() -> {
                try { work.run(); }
                catch (RuntimeException exception) {
                    org.slf4j.LoggerFactory.getLogger(MerchantAccountController.class)
                            .warn("Merchant password recovery notification or challenge was not issued.");
                }
            });
        } catch (org.springframework.core.task.TaskRejectedException exception) {
            org.slf4j.LoggerFactory.getLogger(MerchantAccountController.class)
                    .warn("Merchant password recovery delivery queue was busy.");
        }
    }

    @GetMapping("/merchant-auth/workspaces")
    ResponseEntity<List<MerchantAccounts.Workspace>> workspaces(Principal principal) {
        return result(HttpStatus.OK, accounts.workspaces(principal.getName()));
    }

    @GetMapping("/merchants/{merchantId}/developer/sandbox-payments")
    ResponseEntity<List<MerchantAccounts.SandboxPayment>> sandboxPayments(@PathVariable("merchantId") UUID merchant,
            Principal principal) {
        return result(HttpStatus.OK, accounts.sandboxPayments(merchant, principal.getName()));
    }

    @GetMapping("/merchants/{merchantId}/team")
    ResponseEntity<List<MerchantManagementService.Staff>> team(@PathVariable("merchantId") UUID merchant,
            Principal principal) {
        return result(HttpStatus.OK, merchants.staff(merchant, principal.getName(), false));
    }

    @PostMapping(path = "/merchants/{merchantId}/team/invite", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<InvitationResponse> invite(@PathVariable("merchantId") UUID merchant,
            @RequestBody TeamInput input, Principal principal) {
        enabled();
        var delivery = accounts.invite(merchant, principal.getName(), input.email(), input.role());
        messages.email(delivery.email(), "WanafPay workspace invitation",
                "You have been invited to " + delivery.business() + " as " + delivery.role()
                + ". Enter this invitation code on the WanafPay invitation page: " + delivery.token()
                + "\nThis invitation expires in 24 hours.");
        return result(HttpStatus.ACCEPTED, new InvitationResponse(delivery.id()));
    }

    @PostMapping(path = "/merchants/{merchantId}/team/role", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<Void> role(@PathVariable("merchantId") UUID merchant, @RequestBody TeamInput input,
            Principal principal) {
        accounts.change(merchant, principal.getName(), input.email(), input.role(), false);
        return result(HttpStatus.NO_CONTENT, null);
    }

    @PostMapping(path = "/merchants/{merchantId}/team/revoke", consumes = "application/json", headers = "X-WanafPay-Web=true")
    ResponseEntity<Void> revoke(@PathVariable("merchantId") UUID merchant, @RequestBody TeamInput input,
            Principal principal) {
        accounts.change(merchant, principal.getName(), input.email(), null, true);
        return result(HttpStatus.NO_CONTENT, null);
    }

    private void enabled() {
        if (!config.getProperty("WANAFPAY_MERCHANT_SIGNUP_ENABLED", Boolean.class, false)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Merchant registration is disabled.");
        }
    }

    private static <T> ResponseEntity<T> result(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    record RegistrationInput(String email, String phone, String password, MerchantAccounts.Business business) {}
    record Credentials(String email, String password) {}
    record RegistrationVerification(String email, String password, UUID challengeId, String emailCode, String smsCode) {}
    record ResetInput(String email) {}
    record ResetVerification(UUID challengeId, String emailCode, String smsCode, String password) {}
    record ChallengeInput(String email, String phone, String invitationToken) {}
    record TeamInput(String email, MerchantAccounts.Role role) {}
    record ChallengeResponse(UUID challengeId) {}
    record WorkspaceResponse(UUID merchantId) {}
    record InvitationResponse(UUID invitationId) {}
}
