package com.wanafpay.backend.crossborder;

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

import com.wanafpay.backend.crossborder.CrossBorderTransferService.AttemptStatus;
import com.wanafpay.backend.crossborder.CrossBorderTransferService.Purpose;
import com.wanafpay.backend.crossborder.CrossBorderTransferService.SettlementRequest;
import com.wanafpay.backend.crossborder.CrossBorderTransferService.TransferView;

@RestController
@RequestMapping("/v1/admin/customers/{customerId}/transfers/cross-border")
public class CrossBorderTransferController {

    private final CrossBorderTransferService transfers;
    private final Environment environment;

    public CrossBorderTransferController(CrossBorderTransferService transfers, Environment environment) {
        this.transfers = transfers;
        this.environment = environment;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<TransferView> submit(@PathVariable("customerId") UUID customerId,
            @RequestBody SubmitRequest request, Principal principal) {
        requireSimulator();
        return result(transfers.submit(customerId, request.quoteId(), request.requestReference(), request.purposeCode(),
                request.acceptedQuote(), principal.getName()));
    }

    @GetMapping("/{transferId}")
    public ResponseEntity<TransferView> status(@PathVariable("customerId") UUID customerId,
            @PathVariable("transferId") UUID transferId) {
        requireSimulator();
        return result(transfers.status(customerId, transferId));
    }

    @PostMapping(path = "/{transferId}/attempts/{attemptId}/outcome", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<TransferView> outcome(@PathVariable("customerId") UUID customerId,
            @PathVariable("transferId") UUID transferId, @PathVariable("attemptId") UUID attemptId,
            @RequestBody OutcomeRequest request) {
        requireSimulator();
        return result(transfers.setOutcome(customerId, transferId, attemptId, request.status(), request.sendingPartnerReference()));
    }

    @PostMapping(path = "/{transferId}/fallback", headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<TransferView> fallback(@PathVariable("customerId") UUID customerId,
            @PathVariable("transferId") UUID transferId) {
        requireSimulator();
        return result(transfers.fallback(customerId, transferId));
    }

    @PostMapping(path = "/{transferId}/close-failed", headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<TransferView> closeFailed(@PathVariable("customerId") UUID customerId,
            @PathVariable("transferId") UUID transferId) {
        requireSimulator();
        return result(transfers.closeFailed(customerId, transferId));
    }

    @PostMapping(path = "/{transferId}/settlements", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<TransferView> settle(@PathVariable("customerId") UUID customerId,
            @PathVariable("transferId") UUID transferId, @RequestBody SettlementRequest request, Principal principal) {
        requireSimulator();
        return result(transfers.settle(customerId, transferId, request, principal.getName()));
    }

    private void requireSimulator() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw FxQuoteService.problem(HttpStatus.SERVICE_UNAVAILABLE, "CROSS_BORDER_SIMULATOR_DISABLED",
                    "Cross-border transfer simulation is unavailable in this environment.");
        }
    }

    private static ResponseEntity<TransferView> result(TransferView body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record SubmitRequest(UUID quoteId, String requestReference, Purpose purposeCode, boolean acceptedQuote) {}
    public record OutcomeRequest(AttemptStatus status, String sendingPartnerReference) {}
}
