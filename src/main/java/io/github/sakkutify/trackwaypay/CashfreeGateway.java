package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
final class CashfreeGateway {
    private static final String API_VERSION = "2026-01-01";
    private static final URI SANDBOX = URI.create("https://sandbox.cashfree.com/pg/");
    private static final String LINK = "cfL_";
    private static final String ORDER = "cfO_";
    private static final String PAYMENT = "cfP_";
    private static final String REFUND = "cfR_";

    record Snapshot(JsonNode link, JsonNode payment) {}

    private final ObjectMapper json;
    private final URI base;
    private final String clientId;
    private final String secret;
    private final String webhook;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    @Autowired
    CashfreeGateway(ObjectMapper json,
                    @Value("${trackwaypay.cashfree.client-id:}") String clientId,
                    @Value("${trackwaypay.cashfree.client-secret:}") String secret,
                    @Value("${trackwaypay.cashfree.webhook-url:}") String webhook) {
        this(json, SANDBOX, clientId, secret, webhook);
    }

    CashfreeGateway(ObjectMapper json, URI base, String clientId, String secret, String webhook) {
        this.json = json;
        this.base = base;
        this.clientId = clientId;
        this.secret = secret;
        this.webhook = webhook;
        if (clientId.isBlank() && secret.isBlank() && webhook.isBlank()) return;
        URI url = URI.create(webhook);
        if (clientId.isBlank() || secret.isBlank() || !"https".equals(url.getScheme()) || url.getHost() == null
                || url.getUserInfo() != null || url.getQuery() != null || url.getFragment() != null
                || !"/api/cashfree/test-webhook".equals(url.getPath())) {
            throw new IllegalArgumentException("Configure Cashfree Sandbox credentials and its HTTPS webhook endpoint");
        }
    }

    boolean enabled() {
        return !clientId.isBlank();
    }

    String webhookSecret() {
        return secret;
    }

    void requireEnabled() {
        if (!enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Cashfree Sandbox is unavailable");
    }

    JsonNode findLink(String reference) {
        JsonNode result = request("links/" + reference, null, null, ResponsePolicy.ALLOW_MISSING);
        return result == null ? null : normalizeLink(result);
    }

    JsonNode createLink(String reference, String description, long amount, UUID orderId) {
        JsonNode created = request("links", Map.of("link_id", reference, "link_purpose", description,
                "link_amount", BigDecimal.valueOf(amount, 2), "link_currency", "INR",
                "link_partial_payments", false, "link_auto_reminders", false,
                "customer_details", Map.of("customer_name", "TrackwayPay sandbox", "customer_phone", "9999999999"),
                "link_notify", Map.of("send_sms", false, "send_email", false, "send_whatsapp", false),
                "link_meta", Map.of("notify_url", webhook)), orderId, ResponsePolicy.REQUIRED);
        return normalizeLink(created);
    }

    Snapshot observe(String reference) {
        JsonNode link = findLink(reference);
        if (link == null) throw unavailable();
        if (!"paid".equals(link.path("status").asText())) return new Snapshot(link, null);
        JsonNode orders = request("links/" + reference + "/orders?status=PAID", null, null, ResponsePolicy.REQUIRED);
        if (!orders.isArray() || orders.size() != 1) throw unavailable();
        JsonNode order = orders.get(0);
        String orderId = identifier(order.path("order_id").asText(""));
        if (!reference.equals(order.path("link_id").asText(reference)) || !"PAID".equals(order.path("order_status").asText())
                || !"INR".equals(order.path("order_currency").asText())
                || paise(order, "order_amount") != link.path("amount").asLong()) throw unavailable();

        JsonNode payments = request("orders/" + orderId + "/payments", null, null, ResponsePolicy.REQUIRED);
        if (!payments.isArray()) throw unavailable();
        JsonNode successful = null;
        for (JsonNode attempt : payments) {
            if (!"SUCCESS".equals(attempt.path("payment_status").asText())) continue;
            if (successful != null || !orderId.equals(attempt.path("order_id").asText())) throw unavailable();
            successful = attempt;
        }
        if (successful == null) throw unavailable();
        JsonNode payment = json.createObjectNode()
                .put("id", PAYMENT + numericId(successful, "cf_payment_id")).put("order_id", ORDER + orderId)
                .put("amount", paise(successful, "payment_amount"))
                .put("currency", successful.path("payment_currency").asText("")).put("status", "captured");
        return new Snapshot(link, payment);
    }

    JsonNode createRefund(String providerOrder, long amount, UUID operationId) {
        return normalizeRefund(entity(request("orders/" + unprefix(providerOrder, ORDER) + "/refunds",
                Map.of("refund_id", operationId.toString(), "refund_amount", BigDecimal.valueOf(amount, 2), "refund_speed", "STANDARD"),
                operationId, ResponsePolicy.REFUND_CREATION)));
    }

    JsonNode getRefund(String providerOrder, UUID operationId) {
        return normalizeRefund(entity(request("orders/" + unprefix(providerOrder, ORDER) + "/refunds/" + operationId,
                null, null, ResponsePolicy.REQUIRED)));
    }

    String orderKey(JsonNode refund) {
        return ORDER + identifier(refund.path("order_id").asText(""));
    }

    JsonNode normalizeRefund(JsonNode refund) {
        String state = switch (refund.path("refund_status").asText("")) {
            case "SUCCESS" -> "processed";
            case "PENDING", "PENDING_APPROVAL", "ONHOLD" -> "pending";
            case "CANCELLED", "REJECTED", "FAILED" -> "failed";
            default -> throw unavailable();
        };
        return json.createObjectNode()
                .put("id", REFUND + numericId(refund, "cf_refund_id"))
                .put("payment_id", PAYMENT + numericId(refund, "cf_payment_id"))
                .put("order_id", orderKey(refund))
                .put("receipt", refund.path("refund_id").asText(""))
                .put("amount", paise(refund, "refund_amount"))
                .put("currency", refund.path("refund_currency").asText("")).put("status", state);
    }

    private ObjectNode normalizeLink(JsonNode value) {
        String ref = identifier(value.path("link_id").asText(""));
        String state = switch (value.path("link_status").asText("")) {
            case "PAID" -> "paid";
            case "EXPIRED" -> "expired";
            case "CANCELLED" -> "cancelled";
            case "ACTIVE" -> "created";
            default -> throw unavailable();
        };
        return json.createObjectNode()
                .put("id", LINK + ref).put("reference_id", ref)
                .put("amount", paise(value, "link_amount")).put("amount_paid", paise(value, "link_amount_paid"))
                .put("currency", value.path("link_currency").asText(""))
                .put("short_url", value.path("link_url").asText("")).put("status", state);
    }

    static String validateProviderId(String value, String razorpayPrefix) {
        String prefix = switch (razorpayPrefix) {
            case "plink_" -> LINK;
            case "order_" -> ORDER;
            case "pay_" -> PAYMENT;
            case "rfnd_" -> REFUND;
            default -> throw new IllegalArgumentException("Unknown payment identifier type");
        };
        unprefix(value, prefix);
        return value;
    }

    private static JsonNode entity(JsonNode value) {
        if (value.isObject()) return value;
        if (value.isArray() && value.size() == 1 && value.get(0).isObject()) return value.get(0);
        throw unavailable();
    }

    private static String unprefix(String value, String prefix) {
        if (value == null || !value.startsWith(prefix)) throw unavailable();
        return identifier(value.substring(prefix.length()));
    }

    private static String numericId(JsonNode node, String field) {
        String id = node.path(field).asText("");
        if (!id.matches("[0-9]{1,32}")) throw unavailable();
        return id;
    }

    private static String identifier(String value) {
        if (!value.matches("[A-Za-z0-9_-]{1,72}")) throw unavailable();
        return value;
    }

    private static long paise(JsonNode node, String field) {
        try {
            JsonNode value = node.path(field);
            if (!value.isNumber()) throw unavailable();
            return value.decimalValue().movePointRight(2).longValueExact();
        } catch (ArithmeticException invalid) {
            throw unavailable();
        }
    }

    private enum ResponsePolicy { REQUIRED, ALLOW_MISSING, REFUND_CREATION }

    static final class RefundRejected extends ResponseStatusException {
        RefundRejected() {
            super(HttpStatus.BAD_REQUEST, "Cashfree rejected the refund");
        }
    }

    private JsonNode request(String path, Map<String, ?> payload, UUID key, ResponsePolicy policy) {
        requireEnabled();
        var builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(8))
                .header("x-api-version", API_VERSION).header("x-client-id", clientId).header("x-client-secret", secret)
                .header("Accept", "application/json");
        if (key != null) builder.header("x-idempotency-key", key.toString());
        try {
            if (payload == null) builder.GET();
            else builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (policy == ResponsePolicy.ALLOW_MISSING && status == 404) return null;
            if (policy == ResponsePolicy.REFUND_CREATION && (status == 400 || status == 422)) {
                throw new RefundRejected();
            }
            if (status < 200 || status >= 300) throw unavailable();
            JsonNode value = json.readTree(response.body());
            if (value == null || !(value.isArray() || value.isObject())) throw unavailable();
            return value;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | JacksonException failure) {
            throw unavailable();
        }
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Cashfree could not confirm the operation. Retry using the same order.");
    }
}
