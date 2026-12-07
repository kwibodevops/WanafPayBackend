package com.wanafpay.backend.merchantaccess;

import com.wanafpay.backend.messaging.AfricasTalkingSms;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class MerchantMessages {
    private final Environment config;
    private final ObjectProvider<JavaMailSender> mail;
    private final AfricasTalkingSms sms;

    MerchantMessages(Environment config, ObjectProvider<JavaMailSender> mail, AfricasTalkingSms sms) {
        this.config = config;
        this.mail = mail;
        this.sms = sms;
    }

    void email(String recipient, String subject, String body) {
        try {
            var message = new SimpleMailMessage();
            message.setFrom(config.getRequiredProperty("WANAFPAY_MAIL_FROM"));
            message.setTo(recipient);
            message.setSubject(subject);
            message.setText(body);
            mail.getObject().send(message);
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    void sms(String phone, String body) {
        sms.send(phone, body);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Message delivery could not be confirmed.");
    }
}
