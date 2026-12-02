package com.wanafpay.backend.merchant;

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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wanafpay.backend.merchant.MerchantManagementService.Branch;
import com.wanafpay.backend.merchant.MerchantManagementService.Decision;
import com.wanafpay.backend.merchant.MerchantManagementService.KybEvidence;
import com.wanafpay.backend.merchant.MerchantManagementService.Merchant;
import com.wanafpay.backend.merchant.MerchantManagementService.PayoutChange;
import com.wanafpay.backend.merchant.MerchantManagementService.PayoutProposal;
import com.wanafpay.backend.merchant.MerchantManagementService.PayoutReviewEvidence;
import com.wanafpay.backend.merchant.MerchantManagementService.PayoutSettings;
import com.wanafpay.backend.merchant.MerchantManagementService.Registration;
import com.wanafpay.backend.merchant.MerchantManagementService.Staff;
import com.wanafpay.backend.merchant.MerchantManagementService.StaffRole;

@RestController
@RequestMapping("/v1/merchants")
public class MerchantManagementController {

    private final MerchantManagementService merchants;
    private final Environment environment;

    public MerchantManagementController(MerchantManagementService merchants, Environment environment) {
        this.merchants = merchants;
        this.environment = environment;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<Merchant> register(@RequestBody Registration request, Authentication auth) {
        return result(merchants.register(request, actor(auth)));
    }

    @GetMapping("/{merchantId}")
    public ResponseEntity<Merchant> merchant(@PathVariable("merchantId") UUID id, Authentication auth) {
        return result(merchants.merchant(id, actor(auth), isAdmin(auth)));
    }

    @GetMapping("/{merchantId}/kyb/evidence")
    public ResponseEntity<KybEvidence> evidence(@PathVariable("merchantId") UUID id) {
        requireLocal();
        return result(merchants.evidence(id));
    }

    @PostMapping(path = "/{merchantId}/kyb/decision", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<Merchant> decideKyb(@PathVariable("merchantId") UUID id,
            @RequestBody DecisionRequest request, Authentication auth) {
        return result(merchants.decideKyb(id, request.decision(), request.reasonCode(), actor(auth)));
    }

    @GetMapping("/{merchantId}/branches")
    public ResponseEntity<List<Branch>> branches(@PathVariable("merchantId") UUID id, Authentication auth) {
        return result(merchants.branches(id, actor(auth), isAdmin(auth)));
    }

    @PostMapping(path = "/{merchantId}/branches", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<Branch> createBranch(@PathVariable("merchantId") UUID id,
            @RequestBody BranchRequest request, Authentication auth) {
        return result(merchants.createBranch(id, request.name(), actor(auth)));
    }

    @GetMapping("/{merchantId}/staff")
    public ResponseEntity<List<Staff>> staff(@PathVariable("merchantId") UUID id, Authentication auth) {
        return result(merchants.staff(id, actor(auth), isAdmin(auth)));
    }

    @PostMapping(path = "/{merchantId}/staff", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<Staff> assignStaff(@PathVariable("merchantId") UUID id,
            @RequestBody StaffRequest request, Authentication auth) {
        return result(merchants.setStaff(id, request.username(), request.role(), request.branchId(), actor(auth)));
    }

    @PostMapping(path = "/{merchantId}/staff/{username}/revoke", headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<Staff> revokeStaff(@PathVariable("merchantId") UUID id,
            @PathVariable("username") String username, Authentication auth) {
        return result(merchants.revokeStaff(id, username, actor(auth)));
    }

    @GetMapping("/{merchantId}/payout")
    public ResponseEntity<PayoutSettings> payout(@PathVariable("merchantId") UUID id, Authentication auth) {
        return result(merchants.payout(id, actor(auth), isAdmin(auth)));
    }

    @GetMapping("/{merchantId}/payout/history")
    public ResponseEntity<List<PayoutChange>> payoutHistory(@PathVariable("merchantId") UUID id, Authentication auth) {
        return result(merchants.payoutHistory(id, actor(auth), isAdmin(auth)));
    }

    @PostMapping(path = "/{merchantId}/payout/changes", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<PayoutChange> proposePayout(@PathVariable("merchantId") UUID id,
            @RequestBody PayoutProposal request, Authentication auth) {
        return result(merchants.proposePayout(id, request, actor(auth)));
    }

    @GetMapping("/{merchantId}/payout/changes/{changeId}/evidence")
    public ResponseEntity<PayoutReviewEvidence> payoutEvidence(@PathVariable("merchantId") UUID id,
            @PathVariable("changeId") UUID changeId) {
        requireLocal();
        return result(merchants.payoutEvidence(id, changeId));
    }

    @PostMapping(path = "/{merchantId}/payout/changes/{changeId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<PayoutChange> decidePayout(@PathVariable("merchantId") UUID id,
            @PathVariable("changeId") UUID changeId, @RequestBody DecisionRequest request, Authentication auth) {
        return result(merchants.decidePayout(id, changeId, request.decision(), request.reasonCode(), actor(auth)));
    }

    private String actor(Authentication auth) {
        requireLocal();
        return auth.getName();
    }

    private void requireLocal() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-auth"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw MerchantManagementService.problem(HttpStatus.SERVICE_UNAVAILABLE, "MERCHANT_SIMULATOR_DISABLED",
                    "Merchant administration is unavailable in this environment.");
        }
    }

    private static boolean isAdmin(Authentication auth) {
        return auth.getAuthorities().stream().anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
    }

    private static <T> ResponseEntity<T> result(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record BranchRequest(String name) {}
    public record StaffRequest(String username, StaffRole role, UUID branchId) {}
    public record DecisionRequest(Decision decision, String reasonCode) {}
}
