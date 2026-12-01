package com.wanafpay.backend.onboarding;

import java.security.Principal;
import java.util.UUID;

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
@RequestMapping("/v1/admin/customers/{customerId}/onboarding")
public class CustomerOnboardingController {

    private final CustomerOnboardingService service;

    public CustomerOnboardingController(CustomerOnboardingService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<CustomerOnboardingService.Onboarding> status(
            @PathVariable UUID customerId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.status(customerId));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<CustomerOnboardingService.Onboarding> start(
            @PathVariable UUID customerId, @RequestBody StartRequest request, Principal principal) {
        if (request.mode() != Mode.SIMULATED) {
            throw CustomerOnboardingService.problem(HttpStatus.BAD_REQUEST,
                    "INVALID_ONBOARDING_MODE", "Select SIMULATED mode for a local onboarding test.");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.start(customerId, principal.getName()));
    }

    @PostMapping(path = "/simulate", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<CustomerOnboardingService.Onboarding> simulate(
            @PathVariable UUID customerId, @RequestBody SimulationRequest request, Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.simulate(customerId, request.event(), principal.getName()));
    }

    public enum Mode { SIMULATED }

    public record StartRequest(Mode mode) {}

    public record SimulationRequest(CustomerOnboardingService.PartnerEvent event) {}
}
