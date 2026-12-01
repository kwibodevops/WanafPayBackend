package com.wanafpay.backend.ledger;

import java.util.List;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/admin/customers/{customerId}/wallet")
public class WalletController {

    private final WalletService wallets;
    private final Environment environment;

    public WalletController(WalletService wallets, Environment environment) {
        this.wallets = wallets;
        this.environment = environment;
    }

    @GetMapping("/balance")
    public ResponseEntity<WalletService.Balance> balance(@PathVariable("customerId") UUID customerId) {
        return result(wallets.balance(customerId));
    }

    @GetMapping("/pockets")
    public ResponseEntity<List<WalletService.Pocket>> pockets(@PathVariable("customerId") UUID customerId) {
        return result(wallets.pockets(customerId));
    }

    @GetMapping("/history")
    public ResponseEntity<List<WalletService.HistoryItem>> history(@PathVariable("customerId") UUID customerId,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        return result(wallets.history(customerId, limit, offset));
    }

    @PostMapping(path = "/pockets", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<WalletService.Pocket> createPocket(@PathVariable("customerId") UUID customerId,
            @RequestBody PocketRequest request) {
        requireSimulator();
        return result(wallets.createPocket(customerId, request.name()));
    }

    @PostMapping(path = "/pockets/{pocketId}/moves", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<WalletService.PocketMove> move(@PathVariable("customerId") UUID customerId,
            @PathVariable("pocketId") UUID pocketId, @RequestBody MoveRequest request) {
        requireSimulator();
        return result(wallets.move(customerId, pocketId, request.requestReference(), request.direction(),
                request.amountMinor()));
    }

    @PostMapping(path = "/holds", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<WalletService.Hold> placeHold(@PathVariable("customerId") UUID customerId,
            @RequestBody HoldRequest request) {
        requireSimulator();
        return result(wallets.placeHold(customerId, request.requestReference(), request.amountMinor()));
    }

    @PostMapping(path = "/holds/{holdId}/release", headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<WalletService.Hold> releaseHold(@PathVariable("customerId") UUID customerId,
            @PathVariable("holdId") UUID holdId) {
        requireSimulator();
        return result(wallets.releaseHold(customerId, holdId));
    }

    private void requireSimulator() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw LedgerPostingService.problem(HttpStatus.SERVICE_UNAVAILABLE, "LEDGER_SIMULATOR_DISABLED",
                    "The ledger simulator is unavailable in this environment.");
        }
    }

    private static <T> ResponseEntity<T> result(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    public record PocketRequest(String name) {}
    public record MoveRequest(String requestReference, WalletService.Direction direction, Long amountMinor) {}
    public record HoldRequest(String requestReference, Long amountMinor) {}
}
