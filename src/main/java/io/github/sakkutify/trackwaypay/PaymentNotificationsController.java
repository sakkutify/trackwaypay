package io.github.sakkutify.trackwaypay;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/payments/{paymentId}/notifications")
class PaymentNotificationsController {
    private final JdbcClient jdbc;

    PaymentNotificationsController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Notification(long eventId, String paymentStatus, String state, int attempts, Integer lastHttpStatus,
                        OffsetDateTime receivedAt) {}

    @GetMapping
    List<Notification> list(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID paymentId) {
        UUID merchantId = PaymentController.merchantId(jwt);
        boolean ownsPayment = jdbc.sql("SELECT EXISTS (SELECT 1 FROM payments WHERE id = ? AND merchant_id = ?)")
                .params(paymentId, merchantId).query(Boolean.class).single();
        if (!ownsPayment) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found");
        }

        return jdbc.sql("""
                SELECT d.event_id, e.status, d.state, d.attempts, d.last_http_status, r.received_at
                FROM webhook_deliveries d JOIN payment_events e ON e.id = d.event_id
                LEFT JOIN demo_webhook_receipts r ON r.event_id = d.event_id AND r.merchant_id = ?
                WHERE e.payment_id = ? ORDER BY d.event_id
                """).params(merchantId, paymentId).query((row, index) -> new Notification(row.getLong("event_id"),
                row.getString("status"), row.getString("state"), row.getInt("attempts"),
                row.getObject("last_http_status", Integer.class),
                row.getObject("received_at", OffsetDateTime.class))).list();
    }

    @PostMapping("/{eventId}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void replay(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID paymentId, @PathVariable long eventId) {
        UUID merchantId = PaymentController.merchantId(jwt);
        int queued = jdbc.sql("""
                UPDATE webhook_deliveries d SET state = 'PENDING', attempts = 0, next_attempt_at = now(),
                    last_http_status = NULL
                FROM payment_events e JOIN payments p ON p.id = e.payment_id
                WHERE d.event_id = e.id AND d.event_id = ? AND p.id = ? AND p.merchant_id = ?
                    AND d.state = 'FAILED'
                """).params(eventId, paymentId, merchantId).update();
        if (queued == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Failed delivery not found");
        }
    }
}