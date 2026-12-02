package com.wanafpay.backend.partner;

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

import com.wanafpay.backend.partner.PartnerAdapter.Operation;
import com.wanafpay.backend.partner.PartnerAdapter.OperationResult;
import com.wanafpay.backend.partner.PartnerAdapter.Route;
import com.wanafpay.backend.partner.PartnerAdapter.Status;

@RestController
@RequestMapping("/v1/admin/partners/simulator")
public class PartnerSimulatorController {

    private final PartnerSimulationService simulation;
    private final Environment environment;

    public PartnerSimulatorController(PartnerSimulationService simulation, Environment environment) {
        this.simulation = simulation;
        this.environment = environment;
    }

    @PostMapping(path = "/operations", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<OperationResult> submit(@RequestBody SubmitRequest request) {
        requireSimulator();
        if (request.requestReference() != null && request.requestReference().startsWith("funding:")) {
            throw PartnerSimulationService.problem(HttpStatus.BAD_REQUEST, "RESERVED_SIMULATOR_REFERENCE",
                    "The funding prefix is reserved for managed wallet operations.");
        }
        return result(simulation.submit(request.customerId(), request.recipientCustomerId(), request.operation(),
                request.requestReference(), request.amountMinor()));
    }

    @GetMapping("/operations/{partner}/{reference}")
    public ResponseEntity<OperationResult> inquire(@PathVariable("partner") Route partner,
            @PathVariable("reference") UUID reference) {
        requireSimulator();
        return result(simulation.inquire(partner, reference));
    }

    @PostMapping(path = "/operations/{partner}/{reference}/outcome", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<OperationResult> resolve(@PathVariable("partner") Route partner,
            @PathVariable("reference") UUID reference, @RequestBody OutcomeRequest request) {
        requireSimulator();
        return result(simulation.resolve(partner, reference, request.status()));
    }

    private void requireSimulator() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw PartnerSimulationService.problem(HttpStatus.SERVICE_UNAVAILABLE, "PARTNER_SIMULATOR_DISABLED",
                    "The partner simulator is unavailable in this environment.");
        }
    }

    private static ResponseEntity<OperationResult> result(OperationResult body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record SubmitRequest(UUID customerId, UUID recipientCustomerId, Operation operation,
            String requestReference, Long amountMinor) {}

    public record OutcomeRequest(Status status) {}
}
