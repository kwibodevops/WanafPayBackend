package com.wanafpay.backend.merchantaccess;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    MerchantMessages(Environment config, ObjectProvider<JavaMailSender> mail, ObjectMapper json) {
        this.config = config;
        this.mail = mail;
        this.json = json;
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
        try {
            String username = config.getRequiredProperty("WANAFPAY_AT_USERNAME");
            String host = username.equals("sandbox") ? "api.sandbox.africastalking.com" : "api.africastalking.com";
            String form = "username=" + field(username) + "&to=" + field(phone) + "&message=" + field(body);
            String sender = config.getProperty("WANAFPAY_AT_SENDER_ID", "");
            if (!sender.isBlank()) {
                form += "&from=" + field(sender);
            }
            var request = HttpRequest.newBuilder(URI.create("https://" + host + "/version1/messaging"))
                    .timeout(Duration.ofSeconds(10)).header("Accept", "application/json")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("apiKey", config.getRequiredProperty("WANAFPAY_AT_API_KEY"))
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            var recipients = json.readTree(response.body()).path("SMSMessageData").path("Recipients");
            int status = recipients.size() == 1 ? recipients.get(0).path("statusCode").asInt(-1) : -1;
            if (response.statusCode() / 100 != 2 || status < 100 || status > 102) {
                throw unavailable();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException | IllegalStateException | IllegalArgumentException e) {
            throw unavailable();
        }
    }

    private static String field(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Message delivery could not be confirmed.");
    }
}
