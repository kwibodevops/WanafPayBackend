package com.wanafpay.backend.operations;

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

import com.wanafpay.backend.operations.OperationsService.Adjustment;
import com.wanafpay.backend.operations.OperationsService.Decision;
import com.wanafpay.backend.operations.OperationsService.Notification;
import com.wanafpay.backend.operations.OperationsService.Receipt;
import com.wanafpay.backend.operations.OperationsService.Status;

@RestController
@RequestMapping("/v1/admin/operations")
public class OperationsController {

    private final OperationsService operations;
    private final Environment environment;

    public OperationsController(OperationsService operations, Environment environment) {
        this.operations = operations;
        this.environment = environment;
    }

    @PostMapping(path="/adjustments", consumes=MediaType.APPLICATION_JSON_VALUE, headers="X-WanafPay-Simulator=true")
    public ResponseEntity<Adjustment> propose(@RequestBody Proposal request, Principal principal) {
        local();
        return result(operations.propose(request.caseId(), request.reason(), principal.getName()));
    }

    @PostMapping(path="/adjustments/{adjustmentId}/decision", consumes=MediaType.APPLICATION_JSON_VALUE,
            headers="X-WanafPay-Simulator=true")
    public ResponseEntity<Adjustment> decide(@PathVariable("adjustmentId") UUID id, @RequestBody Review request,
            Principal principal) {
        local();
        return result(operations.decide(id, request.decision(), request.note(), principal.getName()));
    }

    @GetMapping("/adjustments/{adjustmentId}")
    public ResponseEntity<Adjustment> adjustment(@PathVariable("adjustmentId") UUID id) {
        local();
        return result(operations.adjustment(id));
    }

    @GetMapping("/adjustments")
    public ResponseEntity<List<Adjustment>> adjustments(@RequestParam(name="status", required=false) Status status,
            @RequestParam(name="limit", defaultValue="20") int limit,
            @RequestParam(name="offset", defaultValue="0") int offset) {
        local();
        return result(operations.adjustments(status, limit, offset));
    }

    @GetMapping("/receipts/{journalId}")
    public ResponseEntity<Receipt> receipt(@PathVariable("journalId") UUID journalId) {
        local();
        return result(operations.receipt(journalId));
    }

    @GetMapping("/customers/{customerId}/notifications")
    public ResponseEntity<List<Notification>> notifications(@PathVariable("customerId") UUID customer,
            @RequestParam(name="unreadOnly", defaultValue="false") boolean unread,
            @RequestParam(name="limit", defaultValue="20") int limit,
            @RequestParam(name="offset", defaultValue="0") int offset) {
        local();
        return result(operations.notifications(customer, unread, limit, offset));
    }

    @PostMapping(path="/customers/{customerId}/notifications/{notificationId}/read",
            headers="X-WanafPay-Simulator=true")
    public ResponseEntity<Notification> read(@PathVariable("customerId") UUID customer,
            @PathVariable("notificationId") UUID notification) {
        local();
        return result(operations.markRead(customer, notification));
    }

    private void local() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw OperationsService.problem(HttpStatus.SERVICE_UNAVAILABLE, "OPERATIONS_SIMULATOR_DISABLED",
                    "Operations are unavailable in this environment.");
        }
    }

    private static <T> ResponseEntity<T> result(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    public record Proposal(UUID caseId, String reason) {}
    public record Review(Decision decision, String note) {}
}
