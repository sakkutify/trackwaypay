package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
final class RazorpayTestGateway {
    static final class RefundRejected extends ResponseStatusException {
        RefundRejected() {
            super(HttpStatus.BAD_REQUEST, "Razorpay rejected the test refund");
        }
    }

    private static final URI API = URI.create("https://api.razorpay.com/v1/");
    private final ObjectMapper json;
    private final URI base;
    private final String authorization;
    private final String webhookSecret;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Autowired
    RazorpayTestGateway(ObjectMapper json,
                        @Value("${trackwaypay.razorpay.key-id:}") String keyId,
                        @Value("${trackwaypay.razorpay.key-secret:}") String secret,
                        @Value("${trackwaypay.razorpay.webhook-secret:}") String webhookSecret) {
        this(json, API, keyId, secret, webhookSecret);
    }

    RazorpayTestGateway(ObjectMapper json, URI base, String keyId, String secret, String webhookSecret) {
        this.json = json;
        this.base = base;
        this.webhookSecret = webhookSecret;
        if (keyId.isBlank() && secret.isBlank() && webhookSecret.isBlank()) {
            authorization = null;
        } else {
            if (!keyId.matches("rzp_test_[A-Za-z0-9]+") || secret.isBlank() || webhookSecret.length() < 32) {
                throw new IllegalArgumentException("Configure Razorpay Test credentials and a webhook secret of at least 32 characters");
            }
            authorization = "Basic " + Base64.getEncoder()
                    .encodeToString((keyId + ":" + secret).getBytes(StandardCharsets.UTF_8));
        }
    }

    boolean enabled() {
        return authorization != null;
    }

    String webhookSecret() {
        return webhookSecret;
    }

    void requireEnabled() {
        if (!enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Razorpay Test Mode is not configured");
        }
    }

    JsonNode findLink(String reference) {
        JsonNode links = get("payment_links?reference_id=" + reference).path("payment_links");
        if (!links.isArray() || links.size() > 1) throw providerUnavailable();
        return links.isEmpty() ? null : links.get(0);
    }

    JsonNode createLink(String reference, String orderReference, long amount) {
        return call("POST", "payment_links", Map.of(
                "amount", amount, "currency", "INR", "accept_partial", false,
                "description", "TrackwayPay Test Mode · " + orderReference, "reference_id", reference,
                "notify", Map.of("email", false, "sms", false),
                "reminder_enable", false), null);
    }

    JsonNode link(String id) {
        return get("payment_links/" + providerId(id, "plink_"));
    }

    JsonNode payments(String id) {
        return get("orders/" + providerId(id, "order_") + "/payments").path("items");
    }

    JsonNode payment(String id) {
        return get("payments/" + providerId(id, "pay_"));
    }

    JsonNode refund(String paymentId, long amount, String key) {
        return call("POST", "payments/" + providerId(paymentId, "pay_") + "/refund",
                Map.of("amount", amount, "speed", "normal"), key);
    }

    JsonNode refund(String paymentId, String refundId) {
        return get("payments/" + providerId(paymentId, "pay_") + "/refunds/" + providerId(refundId, "rfnd_"));
    }

    static String providerId(String value, String prefix) {
        if (value == null || !value.startsWith(prefix) || !value.matches("[A-Za-z0-9_]{6,80}")) {
            throw providerUnavailable();
        }
        return value;
    }

    private JsonNode get(String path) {
        return call("GET", path, null, null);
    }

    private JsonNode call(String method, String path, Map<String, ?> body, String refundKey) {
        requireEnabled();
        HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path))
                .header("Authorization", authorization).header("Accept", "application/json")
                .timeout(Duration.ofSeconds(8));
        if (refundKey != null) builder.header("X-Refund-Idempotency", refundKey);
        if (body != null) builder.header("Content-Type", "application/json");
        try {
            HttpResponse<byte[]> response = http.send(builder.method(method, body == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (refundKey != null && response.statusCode() == 400) throw new RefundRejected();
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw providerUnavailable();
            JsonNode result = json.readTree(response.body());
            if (!result.isObject()) throw providerUnavailable();
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw providerUnavailable();
        } catch (IOException | JacksonException failure) {
            throw providerUnavailable();
        }
    }

    static ResponseStatusException providerUnavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Razorpay Test Mode could not confirm this operation. Retry using the same order.");
    }
}
