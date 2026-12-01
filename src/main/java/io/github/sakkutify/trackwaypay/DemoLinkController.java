package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class DemoLinkController {
    private static final int MAX_WEBHOOK_BYTES = 64 * 1024;
    private final DemoLinkOrders orders;
    private final RazorpayGateway gateway;
    private final MerchantRateLimiter limiter;
    private final PaymentLinkWhatsApp whatsapp;
    private final CashfreeGateway cashfree;
    private final ObjectMapper json;
    private final SettlementReconciliation reconciliation;
    private final boolean publicDemoSignup;
    private final boolean googleDemoSignup;

    DemoLinkController(DemoLinkOrders orders, RazorpayGateway gateway, MerchantRateLimiter limiter,
                       ObjectMapper json, PaymentLinkWhatsApp whatsapp, SettlementReconciliation reconciliation, CashfreeGateway cashfree,
                       @Value("${trackwaypay.demo.signup-enabled:false}") boolean publicDemoSignup,
                       @Value("${trackwaypay.demo.google-signup-enabled:false}") boolean googleDemoSignup) {
        this.orders = orders;
        this.gateway = gateway;
        this.limiter = limiter;
        this.json = json;
        this.whatsapp = whatsapp;
        this.cashfree = cashfree;
        this.reconciliation = reconciliation;
        this.publicDemoSignup = publicDemoSignup && gateway.testMode();
        this.googleDemoSignup = googleDemoSignup && gateway.testMode();
    }

    record CreateOrder(String orderReference, long amountPaise, PaymentLinkWhatsApp.Request whatsapp, DemoLinkOrders.Gateway gateway) {}
    record Workspace(boolean enabled, RazorpayGateway.Mode mode, boolean razorpayEnabled, boolean cashfreeEnabled, List<DemoLinkOrders.Summary> orders) {}

    record DemoConfig(boolean signupEnabled, boolean googleSignupEnabled) {}

    @GetMapping("/api/demo-config")
    DemoConfig demoConfig() {
        return new DemoConfig(publicDemoSignup, googleDemoSignup);
    }

    @GetMapping("/api/demo-orders")
    Workspace list(@AuthenticationPrincipal Jwt jwt) {
        return new Workspace(gateway.enabled() || orders.cashfreeEnabled(), gateway.mode(), gateway.enabled(), orders.cashfreeEnabled(),
                orders.list(PaymentController.merchantId(jwt)));
    }

    @GetMapping("/api/demo-orders/{id}")
    DemoLinkOrders.Details details(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return orders.details(PaymentController.merchantId(jwt), id);
    }

    @PostMapping("/api/demo-orders")
    @ResponseStatus(HttpStatus.CREATED)
    DemoLinkOrders.Details create(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") UUID key,
                                 @RequestBody CreateOrder input) {
        var provider = input.gateway() == null ? DemoLinkOrders.Gateway.RAZORPAY : input.gateway();
        UUID merchant = reserve(jwt);
        if (gateway.testMode()) limiter.reserveSharedDemoLinks();
        return orders.create(merchant, key, input.orderReference(), input.amountPaise(), whatsapp.validate(input.whatsapp()), provider);
    }

    @PostMapping("/api/demo-orders/reconciliation")
    List<SettlementReconciliation.Finding> reconcile(@AuthenticationPrincipal Jwt jwt,
                                                     @RequestBody SettlementReconciliation.Report report) {
        if (!gateway.testMode() && report.source() != SettlementReconciliation.Source.RAZORPAY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The selected reports are available in Test Mode");
        }
        return reconciliation.compare(reserve(jwt), report);
    }

    @PostMapping("/api/demo-orders/{id}/sync")
    DemoLinkOrders.Details sync(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return orders.synchronize(reserve(jwt), id);
    }

    @PostMapping("/api/demo-orders/{id}/refund")
    DemoLinkOrders.Details refund(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return orders.refund(reserve(jwt), id);
    }

    record RefundAmount(long amountPaise) {}

    @PostMapping("/api/demo-orders/{id}/refunds")
    DemoLinkOrders.Details partialRefund(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                        @RequestHeader("Idempotency-Key") UUID key, @RequestBody RefundAmount refund) {
        return orders.partialRefund(reserve(jwt), id, key, refund.amountPaise());
    }

    @PostMapping("/api/demo-orders/{id}/refunds/{refundId}/simulate")
    DemoLinkOrders.Details simulatePartialRefund(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                                @PathVariable UUID refundId) {
        return orders.simulatePartialRefund(reserve(jwt), id, refundId);
    }

    @PostMapping("/api/demo-orders/{id}/simulate-refund")
    DemoLinkOrders.Details simulateRefund(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return orders.simulateRefund(reserve(jwt), id);
    }

    @PostMapping("/api/demo-orders/{id}/simulate-settlement")
    DemoLinkOrders.Details settle(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return orders.simulateSettlement(reserve(jwt), id);
    }

    @PostMapping(path = {"/api/razorpay/test-webhook", "/api/razorpay/live-webhook"}, consumes = "application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void webhook(@RequestHeader("X-Razorpay-Signature") String signature,
                 @RequestHeader("X-Razorpay-Event-Id") String eventId, HttpServletRequest request) throws IOException {
        String expectedPath = gateway.testMode() ? "/api/razorpay/test-webhook" : "/api/razorpay/live-webhook";
        if (!request.getServletPath().equals(expectedPath)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        gateway.requireEnabled();
        if (!signature.matches("[0-9a-f]{64}") || !eventId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Razorpay webhook headers");
        }
        byte[] body = request.getInputStream().readNBytes(MAX_WEBHOOK_BYTES + 1);
        if (body.length > MAX_WEBHOOK_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Webhook payload too large");
        }
        if (!WebhookSignature.matchesRaw(gateway.webhookSecret(), body, signature)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid Razorpay webhook signature");
        }
        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (JacksonException malformed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Razorpay webhook body");
        }
        if (!event.isObject() || !event.path("event").isString() || !event.path("payload").isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Razorpay webhook event");
        }
        orders.acceptEvent(eventId, event);
    }

    @PostMapping(path = "/api/cashfree/test-webhook", consumes = "application/json")
    @ResponseStatus(HttpStatus.OK)
    void cashfreeWebhook(@RequestHeader("x-webhook-timestamp") String timestamp,
                         @RequestHeader("x-webhook-signature") String signature,
                         HttpServletRequest request) throws IOException {
        orders.requireCashfree();
        byte[] body = request.getInputStream().readNBytes(MAX_WEBHOOK_BYTES + 1);
        if (body.length > MAX_WEBHOOK_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        if (!timestamp.matches("[0-9]{10,16}") || !signature.matches("[A-Za-z0-9+/]{43}=")
                || !WebhookSignature.matchesCashfree(cashfree.webhookSecret(), timestamp, body, signature)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid Cashfree webhook signature");
        }
        try {
            JsonNode event = json.readTree(body);
            if (event == null || !event.isObject() || !event.path("type").isString() || !event.path("data").isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Cashfree webhook event");
            }
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            orders.acceptCashfreeEvent(digest, event);
        } catch (JacksonException malformed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Cashfree webhook body");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Webhook digest unavailable", unavailable);
        }
    }

    private UUID reserve(Jwt jwt) {
        UUID merchant = PaymentController.merchantId(jwt);
        gateway.requireMerchant(merchant);
        limiter.reserve(merchant);
        return merchant;
    }
}
