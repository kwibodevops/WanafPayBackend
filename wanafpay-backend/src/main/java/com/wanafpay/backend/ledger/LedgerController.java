package com.wanafpay.backend.ledger;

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
@RequestMapping("/v1/admin/ledger")
public class LedgerController {

    private final LedgerPostingService ledger;
    private final Environment environment;

    public LedgerController(LedgerPostingService ledger, Environment environment) {
        this.ledger = ledger;
        this.environment = environment;
    }

    @PostMapping(path = "/simulate/confirmed-events", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Simulator=true")
    public ResponseEntity<LedgerPostingService.Journal> postSimulated(
            @RequestBody LedgerPostingService.Confirmation event, Principal principal) {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-ledger"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw LedgerPostingService.problem(HttpStatus.SERVICE_UNAVAILABLE, "LEDGER_SIMULATOR_DISABLED",
                    "The ledger simulator is unavailable in this environment.");
        }
        if ((event.movement() != null && (event.movement().crossBorder() || event.movement().merchantMovement() || event.movement().adjustment()))
                || (event.partnerEventReference() != null
                    && (event.partnerEventReference().startsWith("funding:")
                        || event.partnerEventReference().startsWith("xbr:")
                        || event.partnerEventReference().startsWith("merchant:")
                        || event.partnerEventReference().startsWith("adjustment:")))) {
            throw LedgerPostingService.problem(HttpStatus.BAD_REQUEST, "RESERVED_SIMULATOR_REFERENCE",
                    "Use the corresponding managed operation endpoint to record this event.");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ledger.postSimulatedConfirmation(event, principal.getName()));
    }

    @GetMapping("/journals/{journalId}")
    public ResponseEntity<LedgerPostingService.Journal> journal(@PathVariable("journalId") UUID journalId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ledger.getJournal(journalId));
    }
}
