package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "trackwaypay.webhooks.url")
class WebhookDeliveryWorker {
    private static final int MAX_ATTEMPTS = 5;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final URI destination;
    private final String secret;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    WebhookDeliveryWorker(JdbcClient jdbc, ObjectMapper json,
                          @Value("${trackwaypay.webhooks.url:}") String url,
                          @Value("${trackwaypay.webhooks.secret:}") String secret) {
        this.jdbc = jdbc;
        this.json = json;
        this.secret = secret;
        this.destination = url.isBlank() ? null : URI.create(url);
        if (destination != null && (secret.length() < 32 || destination.getHost() == null
                || !("http".equals(destination.getScheme()) || "https".equals(destination.getScheme())))) {
            throw new IllegalArgumentException("Webhook delivery requires an HTTP(S) URL and a 32-character secret");
        }
    }

    @Scheduled(fixedDelayString = "${trackwaypay.webhooks.poll-ms:500}")
    void deliverNext() {
        if (destination != null) {
            claim().ifPresent(this::deliver);
        }
    }

    private record Delivery(UUID lease, int attempts, WebhookPayload payload) {}

    private Optional<Delivery> claim() {
        UUID lease = UUID.randomUUID();
        return jdbc.sql("""
                WITH due AS (
                    SELECT event_id FROM webhook_deliveries
                    WHERE state = 'PENDING' AND next_attempt_at <= now()
                      AND (lease_until IS NULL OR lease_until <= now())
                    ORDER BY next_attempt_at, event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claim AS (
                    UPDATE webhook_deliveries d SET lease_id = ?, lease_until = now() + interval '30 seconds'
                    FROM due WHERE d.event_id = due.event_id
                    RETURNING d.event_id, d.attempts
                )
                SELECT claim.event_id, claim.attempts, ev.status, p.merchant_id, p.id, p.order_reference, p.amount_paise
                FROM claim JOIN payment_events ev ON ev.id = claim.event_id
                JOIN payments p ON p.id = ev.payment_id
                """).param(lease).query((row, index) -> new Delivery(lease, row.getInt("attempts"),
                new WebhookPayload(row.getLong("event_id"), row.getObject("merchant_id", UUID.class),
                        row.getObject("id", UUID.class), row.getString("order_reference"),
                        row.getLong("amount_paise"), eventType(row.getString("status"))))).optional();
    }

    private void deliver(Delivery delivery) {
        byte[] body = json.writeValueAsBytes(delivery.payload());
        long timestamp = Instant.now().getEpochSecond();
        HttpRequest request = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(4))
                .header("Content-Type", "application/json")
                .header("TrackwayPay-Timestamp", Long.toString(timestamp))
                .header("TrackwayPay-Signature", WebhookSignature.sign(secret, timestamp, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();

        Integer status = null;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException unreachable) {
            // The receiver may already have processed the request.
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            return; // The persisted lease expires and another worker can retry.
        }

        int attempts = delivery.attempts() + 1;
        boolean success = status != null && status >= 200 && status < 300;
        boolean retry = !success && attempts < MAX_ATTEMPTS
                && (status == null || status == 408 || status == 429 || status >= 500);
        String state = success ? "DELIVERED" : retry ? "PENDING" : "FAILED";
        jdbc.sql("""
                UPDATE webhook_deliveries SET attempts = ?, state = ?, last_http_status = ?,
                    next_attempt_at = now() + (? * interval '1 second'),
                    lease_id = NULL, lease_until = NULL
                WHERE event_id = ? AND lease_id = ?
                """).params(attempts, state, status, 1L << attempts, delivery.payload().eventId(), delivery.lease())
                .update();
    }

    private static String eventType(String status) {
        return "payment." + (status.equals("DECLINED") ? "failed" : status.toLowerCase(java.util.Locale.ROOT));
    }
}