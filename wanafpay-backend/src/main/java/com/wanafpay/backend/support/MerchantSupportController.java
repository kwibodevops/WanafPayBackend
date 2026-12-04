package com.wanafpay.backend.support;

import java.util.UUID;

import org.springframework.http.CacheControl;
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

import com.wanafpay.backend.support.MerchantSupportService.OpenTicket;
import com.wanafpay.backend.support.MerchantSupportService.Reply;
import com.wanafpay.backend.support.MerchantSupportService.TicketDetail;
import com.wanafpay.backend.support.MerchantSupportService.TicketPage;
import com.wanafpay.backend.support.SupportService.Status;

@RestController
@RequestMapping("/v1/merchants/{merchantId}/support/tickets")
public class MerchantSupportController {

    private final MerchantSupportService tickets;

    public MerchantSupportController(MerchantSupportService tickets) {
        this.tickets = tickets;
    }

    @GetMapping
    public ResponseEntity<TicketPage> list(@PathVariable("merchantId") UUID merchantId,
            @RequestParam(name = "status", required = false) Status status,
            @RequestParam(name = "offset", defaultValue = "0") int offset, Authentication auth) {
        return result(tickets.list(merchantId, auth.getName(), status, offset));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, headers = "X-WanafPay-Web=true")
    public ResponseEntity<TicketDetail> open(@PathVariable("merchantId") UUID merchantId,
            @RequestBody OpenTicket request, Authentication auth) {
        return result(tickets.open(merchantId, auth.getName(), request));
    }

    @GetMapping("/{ticketId}")
    public ResponseEntity<TicketDetail> detail(@PathVariable("merchantId") UUID merchantId,
            @PathVariable("ticketId") UUID ticketId, Authentication auth) {
        return result(tickets.detail(merchantId, ticketId, auth.getName()));
    }

    @PostMapping(path = "/{ticketId}/messages", consumes = MediaType.APPLICATION_JSON_VALUE,
            headers = "X-WanafPay-Web=true")
    public ResponseEntity<TicketDetail> reply(@PathVariable("merchantId") UUID merchantId,
            @PathVariable("ticketId") UUID ticketId, @RequestBody Reply request, Authentication auth) {
        return result(tickets.reply(merchantId, ticketId, auth.getName(), request));
    }

    private static <T> ResponseEntity<T> result(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
