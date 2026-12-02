package com.wanafpay.backend.support;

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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wanafpay.backend.support.SupportService.ActionRequest;
import com.wanafpay.backend.support.SupportService.CaseDetail;
import com.wanafpay.backend.support.SupportService.CaseEvent;
import com.wanafpay.backend.support.SupportService.CaseRecord;
import com.wanafpay.backend.support.SupportService.OpenRequest;
import com.wanafpay.backend.support.SupportService.Origin;
import com.wanafpay.backend.support.SupportService.Status;
import com.wanafpay.backend.support.SupportService.TraceItem;

@RestController
@RequestMapping("/v1/admin/support")
public class SupportController {

    private final SupportService support;
    private final Environment environment;

    public SupportController(SupportService support, Environment environment) {
        this.support = support;
        this.environment = environment;
    }

    @PostMapping(path="/cases", consumes=MediaType.APPLICATION_JSON_VALUE, headers="X-WanafPay-Simulator=true")
    public ResponseEntity<CaseRecord> open(@RequestBody OpenRequest request, Authentication auth) {
        local();
        return result(support.open(request, auth.getName()));
    }

    @GetMapping("/cases")
    public ResponseEntity<List<CaseRecord>> queue(@RequestParam(name="status", required=false) Status status,
            @RequestParam(name="origin", required=false) Origin origin,
            @RequestParam(name="assigned", required=false) Boolean assigned,
            @RequestParam(name="limit", defaultValue="20") int limit,
            @RequestParam(name="offset", defaultValue="0") int offset) {
        local();
        return result(support.queue(status, origin, assigned, limit, offset));
    }

    @GetMapping("/cases/{caseId}")
    public ResponseEntity<CaseDetail> detail(@PathVariable("caseId") UUID id) {
        local();
        return result(support.detail(id));
    }

    @GetMapping("/cases/{caseId}/events")
    public ResponseEntity<List<CaseEvent>> events(@PathVariable("caseId") UUID id,
            @RequestParam(name="limit", defaultValue="20") int limit,
            @RequestParam(name="offset", defaultValue="0") int offset) {
        local();
        return result(support.timeline(id, limit, offset));
    }

    @PostMapping(path="/cases/{caseId}/actions", consumes=MediaType.APPLICATION_JSON_VALUE, headers="X-WanafPay-Simulator=true")
    public ResponseEntity<CaseRecord> act(@PathVariable("caseId") UUID id, @RequestBody ActionRequest request,
            Authentication auth) {
        local();
        boolean admin = auth.getAuthorities().stream().anyMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()));
        return result(support.act(id, request, auth.getName(), admin));
    }

    @GetMapping("/traces")
    public ResponseEntity<List<TraceItem>> trace(@RequestParam("reference") String reference,
            @RequestParam(name="limit", defaultValue="20") int limit) {
        local();
        return result(support.trace(reference, limit));
    }

    private void local() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-auth"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw SupportService.problem(HttpStatus.SERVICE_UNAVAILABLE, "SUPPORT_SIMULATOR_DISABLED",
                    "Support tools are unavailable in this environment.");
        }
    }

    private static <T> ResponseEntity<T> result(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
