package com.wanafpay.backend.risk;

import java.security.Principal;
import java.util.List;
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

import com.wanafpay.backend.risk.CustomerRiskService.Assessment;
import com.wanafpay.backend.risk.CustomerRiskService.LimitPolicy;
import com.wanafpay.backend.risk.CustomerRiskService.Operation;
import com.wanafpay.backend.risk.CustomerRiskService.Outcome;
import com.wanafpay.backend.risk.CustomerRiskService.RiskReview;

@RestController
@RequestMapping("/v1/admin")
public class CustomerRiskController {

    private final CustomerRiskService service;

    public CustomerRiskController(CustomerRiskService service) {
        this.service = service;
    }

    @PostMapping(path = "/risk/limits/{countryCode}", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Risk=true")
    public ResponseEntity<LimitPolicy> addLimit(@PathVariable("countryCode") String countryCode,
            @RequestBody LimitRequest request, Principal principal) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(service.addPolicy(countryCode, request.operation(), request.maxAmountMinor(),
                        request.reviewFromMinor(), principal.getName()));
    }

    @PostMapping(path = "/customers/{customerId}/risk/assessment", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Risk=true")
    public ResponseEntity<Assessment> assess(@PathVariable("customerId") UUID customerId,
            @RequestBody AssessmentRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.assess(customerId, request.operation(), request.currencyCode(), request.amountMinor()));
    }

    @GetMapping("/customers/{customerId}/risk/reviews")
    public ResponseEntity<List<RiskReview>> reviews(@PathVariable("customerId") UUID customerId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.reviews(customerId));
    }

    @PostMapping(path = "/customers/{customerId}/risk/reviews", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Risk=true")
    public ResponseEntity<RiskReview> open(@PathVariable("customerId") UUID customerId,
            @RequestBody OpenReviewRequest request, Principal principal) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(service.openReview(customerId, request.reasonCode(), principal.getName()));
    }

    @PostMapping(path = "/customers/{customerId}/risk/reviews/{reviewId}/decision",
            consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Risk=true")
    public ResponseEntity<RiskReview> resolve(@PathVariable("customerId") UUID customerId,
            @PathVariable("reviewId") UUID reviewId, @RequestBody DecisionRequest request, Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.resolveReview(customerId, reviewId, request.outcome(),
                        request.reasonCode(), principal.getName()));
    }

    public record LimitRequest(Operation operation, Long maxAmountMinor, Long reviewFromMinor) {}
    public record AssessmentRequest(Operation operation, String currencyCode, Long amountMinor) {}
    public record OpenReviewRequest(String reasonCode) {}
    public record DecisionRequest(Outcome outcome, String reasonCode) {}
}
