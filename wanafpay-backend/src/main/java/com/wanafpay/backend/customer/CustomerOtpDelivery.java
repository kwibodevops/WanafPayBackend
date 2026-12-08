package com.wanafpay.backend.customer;

import java.util.UUID;
import org.springframework.web.ErrorResponseException;
import com.wanafpay.backend.messaging.AfricasTalkingSms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class CustomerOtpDelivery {

    private static final Logger log = LoggerFactory.getLogger(CustomerOtpDelivery.class);
    private final AfricasTalkingSms sms;

    public CustomerOtpDelivery(AfricasTalkingSms sms) {
        this.sms = sms;
    }

    void requireConfigured() {
        if (!sms.liveConfigured()) {
            throw unavailable();
        }
    }

    void send(String phone, UUID challengeId, String otp) {
        try {
            sms.send(phone, "Your WanafPay verification code is " + otp + ". Do not share this code.");
        } catch (ResponseStatusException exception) {
            log.warn("Africa's Talking could not confirm OTP delivery for challenge {}", challengeId);
            throw unavailable();
        }
    }

    private static ErrorResponseException unavailable() {
    return CustomerAuthService.problem(HttpStatus.SERVICE_UNAVAILABLE,
            "CUSTOMER_AUTH_UNAVAILABLE", "Customer verification is temporarily unavailable.");
}
}
