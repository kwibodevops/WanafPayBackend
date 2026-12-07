package com.wanafpay.backend.messaging;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AfricasTalkingSms {
    private final Environment config;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public AfricasTalkingSms(Environment config, ObjectMapper json) {
        this.config = config;
        this.json = json;
    }

    public boolean liveConfigured() {
        String username = config.getProperty("WANAFPAY_AT_USERNAME", "");
        return !username.isBlank() && !username.strip().equalsIgnoreCase("sandbox")
                && !config.getProperty("WANAFPAY_AT_API_KEY", "").isBlank();
    }

    public void send(String phone, String body) {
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
            var recipients = json.readTree(response.body());
            if (recipients == null) throw unavailable();
            recipients = recipients.path("SMSMessageData").path("Recipients");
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
