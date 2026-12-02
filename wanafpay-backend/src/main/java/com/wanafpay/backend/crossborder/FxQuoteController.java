package com.wanafpay.backend.crossborder;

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
@RequestMapping("/v1/admin/customers/{customerId}/transfers/cross-border/quotes")
public class FxQuoteController {

    private final FxQuoteService quotes;
    private final Environment environment;

    public FxQuoteController(FxQuoteService quotes, Environment environment) {
        this.quotes = quotes;
        this.environment = environment;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<FxQuoteService.Quote> create(@PathVariable("customerId") UUID customerId,
            @RequestBody QuoteRequest request) {
        requireSimulator();
        return result(quotes.create(customerId, request.recipientCustomerId(), request.requestReference(),
                request.sendAmountMinor()));
    }

    @GetMapping("/{quoteId}")
    public ResponseEntity<FxQuoteService.Quote> get(@PathVariable("customerId") UUID customerId,
            @PathVariable("quoteId") UUID quoteId) {
        requireSimulator();
        return result(quotes.get(customerId, quoteId));
    }

    @GetMapping("/{quoteId}/validate")
    public ResponseEntity<FxQuoteService.Quote> validate(@PathVariable("customerId") UUID customerId,
            @PathVariable("quoteId") UUID quoteId) {
        requireSimulator();
        return result(quotes.requireActive(customerId, quoteId));
    }

    private void requireSimulator() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw FxQuoteService.problem(HttpStatus.SERVICE_UNAVAILABLE, "FX_QUOTE_SIMULATOR_DISABLED",
                    "FX quote simulation is unavailable in this environment.");
        }
    }

    private static ResponseEntity<FxQuoteService.Quote> result(FxQuoteService.Quote quote) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(quote);
    }

    public record QuoteRequest(UUID recipientCustomerId, String requestReference, Long sendAmountMinor) {}
}
