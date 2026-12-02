package com.wanafpay.backend.developer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.wanafpay.backend.developer.MerchantDeveloperService.problem;

@Service
public class MerchantWebhookService {

    private static final String FIELDS = """
            id, event_type, subject_id, created_at, attempt_count, delivered_at, last_http_status
            """;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Environment environment;
    private final MerchantDeveloperService developers;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public MerchantWebhookService(JdbcClient jdbc, ObjectMapper json, Environment environment,
            MerchantDeveloperService developers) {
        this.jdbc = jdbc;
        this.json = json;
        this.environment = environment;
        this.developers = developers;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID merchant, String type, UUID subject, Map<String, ?> details) {
        UUID id = UUID.randomUUID();
        String raw;
        try {
            raw = json.writeValueAsString(Map.of("id", id, "type", type, "merchantId", merchant,
                    "createdAt", Instant.now().toString(), "data", details));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to prepare merchant webhook", exception);
        }
        jdbc.sql("""
                INSERT INTO merchant_webhook_events (id, merchant_id, event_type, subject_id, payload)
                VALUES (:id, :merchant, :type, :subject, :raw)
                ON CONFLICT (merchant_id,event_type,subject_id) DO NOTHING
                """).param("id", id).param("merchant", merchant).param("type", type)
                .param("subject", subject).param("raw", raw).update();
    }

    @Transactional(readOnly = true)
    public List<Event> events(UUID merchant, String actor) {
        developers.requireOwner(merchant, actor);
        return jdbc.sql("SELECT " + FIELDS + """
                FROM merchant_webhook_events WHERE merchant_id=:merchant ORDER BY created_at DESC,id DESC LIMIT 50
                """).param("merchant", merchant).query(Event.class).list();
    }

    public SigningSecret signingSecret(UUID merchant, String actor) {
        developers.requireOwner(merchant, actor);
        return new SigningSecret(Base64.getUrlEncoder().withoutPadding().encodeToString(secret(merchant)));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Event deliver(UUID merchant, UUID id, String actor, boolean replay) {
        developers.requireOwner(merchant, actor);
        Event current = jdbc.sql("SELECT " + FIELDS + """
                FROM merchant_webhook_events WHERE merchant_id=:merchant AND id=:id FOR UPDATE
                """).param("merchant", merchant).param("id", id).query(Event.class).optional().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "WEBHOOK_EVENT_NOT_FOUND", "The webhook event does not exist."));
        if (current.deliveredAt() != null && !replay) {
            return current;
        }
        String payload = jdbc.sql("SELECT payload FROM merchant_webhook_events WHERE id=:id")
                .param("id", id).query(String.class).single();
        long timestamp = Instant.now().getEpochSecond();
        var request = HttpRequest.newBuilder(destination()).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-WanafPay-Event-Id", id.toString())
                .header("X-WanafPay-Timestamp", Long.toString(timestamp))
                .header("X-WanafPay-Signature", "v1=" + WebhookSignatures.sign(secret(merchant), timestamp, payload))
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build();

        Integer status;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            status = null;
        } catch (IOException exception) {
            status = null;
        }
        boolean success = status != null && status >= 200 && status < 300;

        return jdbc.sql("""
                UPDATE merchant_webhook_events SET attempt_count=attempt_count+1,
                    last_http_status=:http, delivered_at=CASE WHEN :success THEN COALESCE(delivered_at,clock_timestamp())
                                                            ELSE delivered_at END
                WHERE id=:id RETURNING
                """ + FIELDS).param("http", status, java.sql.Types.INTEGER).param("success", success)
                .param("id", id).query(Event.class).single();
    }

    private URI destination() {
        try {
            URI value = URI.create(environment.getProperty("WANAFPAY_WEBHOOK_SIMULATOR_URL", ""));
            if ("http".equals(value.getScheme()) && "127.0.0.1".equals(value.getHost())
                    && value.getPort() > 0 && value.getPort() <= 65535
                    && value.getUserInfo() == null && value.getFragment() == null) {
                return value;
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid endpoint uses the same response as missing configuration.
        }
        throw problem(HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_SIMULATOR_URL_REQUIRED",
                "Configure a loopback HTTP webhook receiver with an explicit port.");
    }

    private byte[] secret(UUID merchant) {
        try {
            byte[] master = Base64.getDecoder().decode(environment.getProperty("WANAFPAY_WEBHOOK_MASTER_SECRET", ""));
            if (master.length >= 32) {
                return WebhookSignatures.hmac(master, "wanafpay:webhook:v1:" + merchant);
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid configuration is handled below.
        }
        throw problem(HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_SIGNING_UNAVAILABLE",
                "Configure the base64 webhook master secret before sending.");
    }

    public record Event(UUID id, String eventType, UUID subjectId, OffsetDateTime createdAt, int attemptCount,
            OffsetDateTime deliveredAt, Integer lastHttpStatus) {}
    public record SigningSecret(String secretBase64Url) {}
}
