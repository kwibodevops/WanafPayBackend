package com.wanafpay.backend.customer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class CustomerOtpDelivery {

    private static final Logger log = LoggerFactory.getLogger(CustomerOtpDelivery.class);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Environment environment;
    private final ObjectMapper json;

    public CustomerOtpDelivery(Environment environment, ObjectMapper json) {
        this.environment = environment;
        this.json = json;
    }

    void requireConfigured() {
        if (!local() && (endpoint() == null || token().isBlank())) {
            throw CustomerAuthService.problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "CUSTOMER_AUTH_UNAVAILABLE", "Customer verification is temporarily unavailable.");
        }
    }

    String send(String phone, CustomerAuthService.Purpose purpose, UUID challengeId, String otp) {
        if (local()) {
            return otp;
        }

        try {
            var request = HttpRequest.newBuilder(endpoint())
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token())
                    .header("Idempotency-Key", challengeId.toString())
                    .POST(HttpRequest.BodyPublishers.ofString(
                            json.writeValueAsString(new Message(phone, purpose, challengeId, otp))))
                    .build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status < 200 || status >= 300) {
                log.warn("OTP delivery gateway returned HTTP {} for challenge {}", status, challengeId);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.warn("OTP delivery interrupted for challenge {}", challengeId);
        } catch (IOException | IllegalArgumentException exception) {
            log.warn("OTP delivery failed for challenge {}", challengeId);
        }
        return null;
    }

    private boolean local() {
        String address = environment.getProperty("server.address", "");
        return environment.acceptsProfiles(Profiles.of("local-otp"))
                && ("127.0.0.1".equals(address) || "::1".equals(address));
    }

    private URI endpoint() {
        try {
            URI uri = URI.create(environment.getProperty("WANAFPAY_OTP_WEBHOOK_URL", ""));
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null && uri.getFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid configuration is handled by requireConfigured().
        }
        return null;
    }

    private String token() {
        return environment.getProperty("WANAFPAY_OTP_WEBHOOK_TOKEN", "");
    }

    private record Message(String phone, CustomerAuthService.Purpose purpose, UUID challengeId, String otp) {}
}
