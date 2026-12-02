package com.wanafpay.backend.funding;

import java.security.Principal;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/admin/customers/{customerId}/funding")
public class WalletFundingController {

    private final WalletFundingService funding;
    private final Environment environment;

    public WalletFundingController(WalletFundingService funding, Environment environment) {
        this.funding = funding;
        this.environment = environment;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<WalletFundingService.Funding> start(@PathVariable("customerId") UUID customerId,
            @RequestBody StartRequest request) {
        requireSimulator();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                funding.start(customerId, request.operation(), request.requestReference(), request.amountMinor()));
    }

    @GetMapping("/{fundingId}")
    public ResponseEntity<WalletFundingService.Funding> status(@PathVariable("customerId") UUID customerId,
            @PathVariable("fundingId") UUID fundingId) {
        requireSimulator();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(funding.status(customerId, fundingId));
    }

    @PostMapping(path = "/{fundingId}/reconcile", headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<WalletFundingService.Funding> reconcile(@PathVariable("customerId") UUID customerId,
            @PathVariable("fundingId") UUID fundingId, Principal principal) {
        requireSimulator();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                funding.reconcile(customerId, fundingId, principal.getName()));
    }

    private void requireSimulator() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw WalletFundingService.problem(HttpStatus.SERVICE_UNAVAILABLE, "FUNDING_SIMULATOR_DISABLED",
                    "Wallet funding simulation is unavailable in this environment.");
        }
    }

    public record StartRequest(WalletFundingService.Operation operation, String requestReference, Long amountMinor) {}
}
