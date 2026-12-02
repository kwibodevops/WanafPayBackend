package com.wanafpay.backend.reconciliation;

import java.security.Principal;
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

import com.wanafpay.backend.reconciliation.ReconciliationService.Item;
import com.wanafpay.backend.reconciliation.ReconciliationService.RunRecord;
import com.wanafpay.backend.reconciliation.ReconciliationService.RunRequest;
import com.wanafpay.backend.reconciliation.ReconciliationService.RunSummary;

@RestController
@RequestMapping("/v1/admin/reconciliation/runs")
public class ReconciliationController {

    private final ReconciliationService reconciliation;
    private final Environment environment;

    public ReconciliationController(ReconciliationService reconciliation, Environment environment) {
        this.reconciliation = reconciliation;
        this.environment = environment;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<RunSummary> run(@RequestBody RunRequest request, Principal principal) {
        local();
        return response(reconciliation.run(request, principal.getName()));
    }

    @GetMapping
    public ResponseEntity<List<RunRecord>> recent(@RequestParam(name = "limit", defaultValue = "20") int limit) {
        local();
        return response(reconciliation.recent(limit));
    }

    @GetMapping("/{runId}")
    public ResponseEntity<RunSummary> get(@PathVariable("runId") UUID id) {
        local();
        return response(reconciliation.get(id));
    }

    @GetMapping("/{runId}/items")
    public ResponseEntity<List<Item>> items(@PathVariable("runId") UUID id,
            @RequestParam(name = "exceptionsOnly", defaultValue = "true") boolean exceptionsOnly,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        local();
        return response(reconciliation.items(id, exceptionsOnly, limit, offset));
    }

    private void local() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw ReconciliationService.problem(HttpStatus.SERVICE_UNAVAILABLE, "RECONCILIATION_SIMULATOR_DISABLED",
                    "Statement reconciliation is unavailable in this environment.");
        }
    }

    private static <T> ResponseEntity<T> response(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
