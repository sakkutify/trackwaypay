package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class DemoStoreWebhook {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final String secret;

    DemoStoreWebhook(JdbcClient jdbc, ObjectMapper json, @Value("${trackwaypay.webhooks.secret:}") String secret) {
        this.jdbc = jdbc;
        this.json = json;
        this.secret = secret;
    }

    @PostMapping(path = "/api/demo-store/webhooks", consumes = "application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void receive(@RequestHeader("TrackwayPay-Timestamp") long timestamp,
                 @RequestHeader("TrackwayPay-Signature") String signature, HttpServletRequest request) throws IOException {
        if (secret.length() < 32) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Demo receiver disabled");
        }
        long now = Instant.now().getEpochSecond();
        if (timestamp < now - 300 || timestamp > now + 300 || signature.length() != 64) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }
        byte[] body = request.getInputStream().readNBytes(4097);
        if (body.length > 4096) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Webhook payload too large");
        }
        if (!WebhookSignature.matches(secret, timestamp, body, signature)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }

        WebhookPayload event;
        try {
            event = json.readValue(body, WebhookPayload.class);
        } catch (JacksonException malformed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid webhook payload", malformed);
        }
        if (event == null || event.eventId() <= 0 || event.merchantId() == null || event.paymentId() == null
                || event.orderReference() == null || event.orderReference().isBlank()
                || event.orderReference().length() > 100 || event.amountPaise() <= 0
                || event.type() == null || !Set.of("payment.failed", "payment.captured",
                        "payment.settled", "payment.refunded").contains(event.type())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid webhook event");
        }
        jdbc.sql("""
                INSERT INTO demo_webhook_receipts (event_id, merchant_id, payment_id, event_type, order_reference)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING
                """).params(event.eventId(), event.merchantId(), event.paymentId(), event.type(),
                event.orderReference()).update();
    }
}