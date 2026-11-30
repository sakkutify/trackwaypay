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
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
final class RazorpayGateway {
    enum Mode { TEST, LIVE }

    static final class RefundRejected extends ResponseStatusException {
        RefundRejected() {
            super(HttpStatus.BAD_REQUEST, "Razorpay rejected the refund");
        }
    }

    private static final URI API = URI.create("https://api.razorpay.com/v1/");
    private final ObjectMapper json;
    private final URI base;
    private final String authorization;
    private final String webhookSecret;
    private final Mode mode;
    private final Set<UUID> liveMerchants;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Autowired
    RazorpayGateway(ObjectMapper json,
                    @Value("${trackwaypay.razorpay.mode:TEST}") Mode mode,
                    @Value("${trackwaypay.razorpay.key-id:}") String testKey,
                    @Value("${trackwaypay.razorpay.key-secret:}") String testSecret,
                    @Value("${trackwaypay.razorpay.webhook-secret:}") String testWebhook,
                    @Value("${trackwaypay.razorpay.live-key-id:}") String liveKey,
                    @Value("${trackwaypay.razorpay.live-key-secret:}") String liveSecret,
                    @Value("${trackwaypay.razorpay.live-webhook-secret:}") String liveWebhook,
                    @Value("${trackwaypay.razorpay.live-merchants:}") String liveMerchants) {
        this(json, API, mode, mode == Mode.TEST ? testKey : liveKey, mode == Mode.TEST ? testSecret : liveSecret,
                mode == Mode.TEST ? testWebhook : liveWebhook, liveMerchants);
    }

    RazorpayGateway(ObjectMapper json, URI base, String keyId, String secret, String webhookSecret) {
        this(json, base, Mode.TEST, keyId, secret, webhookSecret, "");
    }

    RazorpayGateway(ObjectMapper json, URI base, Mode mode, String keyId, String secret, String webhookSecret,
                    String liveMerchants) {
        this.mode = mode;
        this.liveMerchants = liveMerchants.lines().flatMap(line -> java.util.Arrays.stream(line.split(",")))
                .map(String::strip).filter(value -> !value.isEmpty()).map(UUID::fromString).collect(Collectors.toUnmodifiableSet());
        if (mode == Mode.LIVE && this.liveMerchants.isEmpty()) {
            throw new IllegalArgumentException("Configure the authorized Live Mode merchant IDs");
        }
        this.json = json;
        this.base = base;
        this.webhookSecret = webhookSecret;
        if (mode == Mode.TEST && keyId.isBlank() && secret.isBlank() && webhookSecret.isBlank()) {
            authorization = null;
        } else {
            String prefix = mode == Mode.TEST ? "rzp_test_" : "rzp_live_";
            if (!keyId.matches(prefix + "[A-Za-z0-9]+") || secret.isBlank() || webhookSecret.length() < 32) {
                throw new IllegalArgumentException("Configure the selected Razorpay mode credentials and a webhook secret of at least 32 characters");
            }
            authorization = "Basic " + Base64.getEncoder()
                    .encodeToString((keyId + ":" + secret).getBytes(StandardCharsets.UTF_8));
        }
    }

    Mode mode() {
        return mode;
    }

    boolean testMode() {
        return mode == Mode.TEST;
    }

    void requireMerchant(UUID merchant) {
        if (!testMode() && !liveMerchants.contains(merchant)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Merchant is not authorized for Live Mode");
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
                "description", (testMode() ? "TrackwayPay Test Mode · " : "TrackwayPay · ") + orderReference, "reference_id", reference,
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

    JsonNode partialRefund(String paymentId, long amount, UUID operationId) {
        return call("POST", "payments/" + providerId(paymentId, "pay_") + "/refund",
                Map.of("amount", amount, "speed", "normal", "receipt", operationId.toString()), operationId.toString());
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
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Razorpay could not confirm this operation. Retry using the same order.");
    }
}
