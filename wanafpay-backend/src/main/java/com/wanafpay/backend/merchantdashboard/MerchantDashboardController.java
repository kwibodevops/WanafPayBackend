package com.wanafpay.backend.merchantdashboard;

import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wanafpay.backend.merchantdashboard.MerchantDashboardService.FxRates;
import com.wanafpay.backend.merchantdashboard.MerchantDashboardService.NotificationPage;
import com.wanafpay.backend.merchantdashboard.MerchantDashboardService.Overview;

@RestController
public class MerchantDashboardController {

    private final MerchantDashboardService dashboard;

    public MerchantDashboardController(MerchantDashboardService dashboard) {
        this.dashboard = dashboard;
    }

    @GetMapping("/v1/merchants/{merchantId}/overview")
    public ResponseEntity<Overview> overview(@PathVariable("merchantId") UUID merchantId, Authentication auth) {
        return result(dashboard.overview(merchantId, auth.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/fx-rates")
    public ResponseEntity<FxRates> rates(@PathVariable("merchantId") UUID merchantId, Authentication auth) {
        return result(dashboard.rates(merchantId, auth.getName()));
    }

    @GetMapping("/v1/merchants/{merchantId}/notifications")
    public ResponseEntity<NotificationPage> notifications(@PathVariable("merchantId") UUID merchantId,
            @RequestParam(name = "unreadOnly", defaultValue = "false") boolean unreadOnly,
            @RequestParam(name = "offset", defaultValue = "0") int offset, Authentication auth) {
        return result(dashboard.notifications(merchantId, auth.getName(), unreadOnly, offset));
    }

    @PostMapping(path = "/v1/merchants/{merchantId}/notifications/{notificationId}/read", headers = "X-WanafPay-Web=true")
    public ResponseEntity<NotificationPage> read(@PathVariable("merchantId") UUID merchantId,
            @PathVariable("notificationId") UUID notificationId, Authentication auth) {
        return result(dashboard.markRead(merchantId, notificationId, auth.getName()));
    }

    @PostMapping(path = "/v1/merchants/{merchantId}/notifications/read-all", headers = "X-WanafPay-Web=true")
    public ResponseEntity<NotificationPage> readAll(@PathVariable("merchantId") UUID merchantId, Authentication auth) {
        return result(dashboard.markAllRead(merchantId, auth.getName()));
    }

    private static <T> ResponseEntity<T> result(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
