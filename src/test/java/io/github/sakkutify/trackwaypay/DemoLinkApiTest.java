package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "TRACKWAYPAY_DB_URL", matches = "jdbc:postgresql:.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trackwaypay.settlement.enabled=false",
        "trackwaypay.demo.google-signup-enabled=true",
        "trackwaypay.whatsapp.test-recipients=+919876543210"
})
@Import({PaymentApiTest.TestTokens.class, DemoLinkApiTest.ProviderConfig.class})
class DemoLinkApiTest {
    private static final String API = "/api/demo-orders";
    private static final String HOOK = "/api/razorpay/test-webhook";
    private static final String WEBHOOK_SECRET = "demo-razorpay-webhook-secret-test-only";
    private static final String WA_MOBILE = "+919876543210";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ProviderStub PROVIDER = new ProviderStub();
    private static final String CASHFREE_SECRET = "cashfree-sandbox-fixture-secret";
    private static final CashfreeStub CASHFREE = new CashfreeStub();

    @Autowired private JdbcClient jdbc;
    @Autowired private CashfreeGateway cashfree;
    private static final AtomicInteger SHARED_LINK_REQUESTS = new AtomicInteger();
    @Autowired private PlatformTransactionManager transactions;
    @LocalServerPort private int port;
    private final HttpClient http = HttpClient.newHttpClient();
    private final String merchant = PaymentApiTest.token(UUID.randomUUID());

    @TestConfiguration(proxyBeanMethods = false)
    static class ProviderConfig {
        @Bean
        @Primary
        RazorpayGateway testGateway(ObjectMapper json) {
            return new RazorpayGateway(json, PROVIDER.url(), "rzp_test_Fixture", "fake-secret", WEBHOOK_SECRET);
        }

            @Bean
        @Primary
        CashfreeGateway cashfreeFixture(ObjectMapper json) {
            return new CashfreeGateway(json, CASHFREE.url(), "cashfree-test-id", CASHFREE_SECRET,
                    "https://trackwaypay.example/api/cashfree/test-webhook");
        }

        @Bean
        @Primary
        MerchantRateLimiter demoOrderLimiter(StringRedisTemplate redis) {
            return new MerchantRateLimiter(redis, 60, Duration.ofMinutes(1)) {
                @Override void reserve(UUID merchantId) {}
                @Override void reserveSharedDemoLinks() { SHARED_LINK_REQUESTS.incrementAndGet(); }
            };
        }
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.server.stop(0);
        CASHFREE.server.stop(0);
    }

    @Test
    void rejectsLiveCredentials() {
        assertThatThrownBy(() -> new RazorpayGateway(JSON, PROVIDER.url(), "rzp_live_Danger",
                "secret", WEBHOOK_SECRET)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createsTestLinkRecoversAmbiguousResponseAndReusesOrder() throws Exception {
        String idempotencyKey = UUID.randomUUID().toString();
        String body = order("retry-provider", 149900);
        int before = PROVIDER.created.get();
        JsonNode result = call("POST", API, merchant, idempotencyKey, body, 201);
        var created = result.path("order");
        assertThat(created.path("state").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(created.path("checkoutUrl").asText()).startsWith("https://rzp.io/");
        assertThat(call("POST", API, merchant, idempotencyKey, body, 201).path("order").path("id"))
                .isEqualTo(created.path("id"));
        assertThat(call("POST", API, merchant, UUID.randomUUID().toString(), body, 201)
                .path("order").path("id")).isEqualTo(created.path("id"));
        assertThat(PROVIDER.created.get() - before).isEqualTo(1);
        call("POST", API, merchant, idempotencyKey, order("retry-provider", 150000), 409);
        String foreign = PaymentApiTest.token(UUID.randomUUID());
        String path = API + "/" + created.path("id").asText();
        call("GET", path, foreign, null, null, 404);
        call("POST", path + "/refund", foreign, null, null, 404);
        call("GET", API, null, null, null, 401);
    }

    @Test
    void authenticatesWebhookDeduplicatesPaymentAndPostsTestRefundAndSettlement() throws Exception {
        var linked = call("POST", API, merchant, UUID.randomUUID().toString(), order("full-flow", 25000), 201)
                .path("order");
        String id = linked.path("id").asText();
        String path = API + "/" + id;
        Link row = PROVIDER.links.get("tw_" + id.replace("-", ""));
        String failed = JSON.writeValueAsString(Map.of("event", "payment.failed", "payload", Map.of(
                "payment", Map.of("entity", row.payment("failed")))));
        String paid = JSON.writeValueAsString(Map.of("event", "payment_link.paid", "payload", Map.of(
                "payment_link", Map.of("entity", row.link("paid")), "payment", Map.of("entity", row.payment("captured")))));
        String paidId = UUID.randomUUID().toString();
        webhook(paidId, paid, "0".repeat(64), 401);
        assertState(path, "AWAITING_PAYMENT");
        webhook(UUID.randomUUID().toString(), failed, sign(failed), 204);
        assertState(path, "FAILED");
        webhook(paidId, paid, sign(paid), 204);
        webhook(paidId, paid, sign(paid), 204);
        webhook(UUID.randomUUID().toString(), failed, sign(failed), 204);
        JsonNode payment = assertState(path, "PAID");
        assertThat(payment.path("receiptNumber").asText()).startsWith("TW-TEST-");
        assertThat(payment.path("ledger").size()).isEqualTo(1);

        call("POST", path + "/simulate-settlement", merchant, null, null, 200);
        call("POST", path + "/simulate-settlement", merchant, null, null, 200);
        assertThat(assertState(path, "PAID").path("ledger").size()).isEqualTo(2);
        int before = PROVIDER.refunds.get();
        assertThat(call("POST", path + "/refund", merchant, null, null, 200)
                .path("order").path("state").asText()).isEqualTo("REFUND_PENDING");
        call("POST", path + "/refund", merchant, null, null, 200);
        assertThat(PROVIDER.refunds.get() - before).isEqualTo(1);
        assertThat(PROVIDER.refundKeys).containsKey(id);

        String processed = JSON.writeValueAsString(Map.of("event", "refund.processed", "payload", Map.of(
                "refund", Map.of("entity", row.refund("processed")))));
        webhook(UUID.randomUUID().toString(), processed, sign(processed), 204);
        JsonNode refunded = assertState(path, "REFUNDED");
        assertThat(refunded.path("ledger").valueStream().map(line -> line.path("journalKind").asText()))
                .containsExactly("PAYMENT", "SIMULATED_SETTLEMENT", "REFUND");
        assertThat(refunded.path("ledger").valueStream().map(line -> line.path("amountPaise").asLong()))
                .containsOnly(25000L);
        webhook(UUID.randomUUID().toString(), paid, sign(paid), 204);
        assertState(path, "REFUNDED");
    }

    @Test
    void separatesSimulatedRefundFromProviderRefundAfterDefinitiveRejection() throws Exception {
        JsonNode order = call("POST", API, merchant, UUID.randomUUID().toString(),
                order("sandbox-refund-rejected", 10000), 201).path("order");
        String id = order.path("id").asText();
        String path = API + "/" + id;
        Link row = PROVIDER.links.get("tw_" + id.replace("-", ""));
        String paid = JSON.writeValueAsString(Map.of("event", "payment_link.paid", "payload", Map.of(
                "payment_link", Map.of("entity", row.link("paid")), "payment", Map.of("entity", row.payment("captured")))));
        webhook(UUID.randomUUID().toString(), paid, sign(paid), 204);
        call("POST", path + "/simulate-refund", merchant, null, null, 409);
        call("POST", path + "/refund", merchant, null, null, 200);
        JsonNode unavailable = assertState(path, "REFUND_UNAVAILABLE");
        assertThat(unavailable.path("ledger").size()).isEqualTo(1);
        call("POST", path + "/simulate-refund", merchant, null, null, 200);
        call("POST", path + "/simulate-refund", merchant, null, null, 200);
        JsonNode simulated = assertState(path, "SIMULATED_REFUND");
        assertThat(simulated.path("order").path("refundedAt").isNull()).isTrue();
        assertThat(simulated.path("ledger").size()).isEqualTo(2);
        String processed = JSON.writeValueAsString(Map.of("event", "refund.processed", "payload", Map.of(
                "refund", Map.of("entity", row.refund("processed")))));
        webhook(UUID.randomUUID().toString(), processed, sign(processed), 204);
        JsonNode confirmed = assertState(path, "REFUNDED");
        assertThat(confirmed.path("order").path("refundedAt").isString()).isTrue();
        assertThat(confirmed.path("ledger").size()).isEqualTo(2);
    }

    @Test
    void createsAPrefilledChatForAConsentingTestRecipient() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ORD-124 & Co";
        call("POST", API, merchant, key, whatsappOrder(reference, WA_MOBILE, "Asha", false), 400);
        call("POST", API, merchant, key, whatsappOrder(reference, "+919876543211", "Asha", true), 403);
        call("POST", API, merchant, key, whatsappOrder(reference, "not-a-number", "Asha", true), 400);

        String body = whatsappOrder(reference, WA_MOBILE, "Asha", true);
        var result = call("POST", API, merchant, key, body, 201);
        String path = API + "/" + result.path("order").path("id").asText();
        var share = URI.create(result.path("whatsappShareUrl").asText());
        assertThat(share.getHost()).isEqualTo("wa.me");
        assertThat(share.getPath()).isEqualTo("/919876543210");
        assertThat(message(share)).startsWith("Hello Asha,").contains(reference, "₹249.99",
                result.path("order").path("checkoutUrl").asText()).doesNotContain("Demo Payment", "Test Mode");
        assertThat(call("POST", API, merchant, key, body, 201).path("whatsappShareUrl"))
                .isEqualTo(result.path("whatsappShareUrl"));
        assertThat(call("GET", path, merchant, null, null, 200).path("whatsappShareUrl").isNull()).isTrue();
    }

    @Test
    void liveOrdersKeepTheSameWhatsAppWordingAndAreIsolatedFromTestOrders() {
        UUID merchantId = UUID.randomUUID();
        String reference = "WA-" + merchantId.toString().substring(0, 8);
        UUID key = UUID.randomUUID();
        var testGateway = new RazorpayGateway(JSON, PROVIDER.url(), "rzp_test_Fixture", "fake-secret", WEBHOOK_SECRET);
        var testOrders = new DemoLinkOrders(jdbc, transactions, testGateway, cashfree);
        var testWhatsapp = new PaymentLinkWhatsApp(testGateway, WA_MOBILE);
        var testOrder = testOrders.create(merchantId, key, reference, 24999,
                testWhatsapp.validate(new PaymentLinkWhatsApp.Request(WA_MOBILE, null, true)));

        var liveGateway = new RazorpayGateway(JSON, PROVIDER.url(), RazorpayGateway.Mode.LIVE, "rzp_live_Fixture",
                "fake-secret", WEBHOOK_SECRET, merchantId.toString());
        var liveOrders = new DemoLinkOrders(jdbc, transactions, liveGateway, cashfree);
        var liveWhatsapp = new PaymentLinkWhatsApp(liveGateway, "");
        var liveOrder = liveOrders.create(merchantId, key, reference, 24999,
                liveWhatsapp.validate(new PaymentLinkWhatsApp.Request("+919876543211", "", true)));
        assertThat(liveOrder.order().id()).isNotEqualTo(testOrder.order().id());
        assertThat(liveOrders.list(merchantId)).containsExactly(liveOrder.order());
        assertThat(testOrders.list(merchantId)).containsExactly(testOrder.order());
        assertThatThrownBy(() -> liveOrders.list(UUID.randomUUID())).hasMessageContaining("not authorized");
        String testMessage = message(URI.create(testOrder.whatsappShareUrl())).replace(testOrder.order().checkoutUrl(), "<link>");
        String liveMessage = message(URI.create(liveOrder.whatsappShareUrl())).replace(liveOrder.order().checkoutUrl(), "<link>");
        assertThat(liveMessage).isEqualTo(testMessage).startsWith("Hello there,");
    }

    @Test
    void permitsAnyConsentingTesterWhenNoFixedListIsConfigured() {
        var gateway = new RazorpayGateway(JSON, PROVIDER.url(), "rzp_test_Fixture", "fake-secret", WEBHOOK_SECRET);
        var sharing = new PaymentLinkWhatsApp(gateway, "");
        String newTester = "+919876543211";
        assertThatThrownBy(() -> sharing.validate(new PaymentLinkWhatsApp.Request(newTester, null, false)))
                .hasMessageContaining("consent is required");
        assertThat(sharing.validate(new PaymentLinkWhatsApp.Request(newTester, null, true)).mobile())
                .isEqualTo(newTester);
    }

    private static String message(URI share) {
        return URLDecoder.decode(share.getRawQuery().substring("text=".length()), StandardCharsets.UTF_8);
    }

    private static String whatsappOrder(String reference, String mobile, String name, boolean consent) {
        return JSON.writeValueAsString(Map.of("orderReference", reference, "amountPaise", 24999,
                "whatsapp", Map.of("mobile", mobile, "customerName", name, "consent", consent)));
    }

    @Test
    void reservesPartialRefundBalanceAndPostsOnceOnSignedConfirmation() throws Exception {
        String id = captureForReconciliation("partial-refund");
        String path = API + "/" + id;
        String key = UUID.randomUUID().toString();
        var first = call("POST", path + "/refunds", merchant, key, "{\"amountPaise\":3000}", 200);
        var operation = first.path("refunds").get(0);
        assertThat(operation.path("state").asText()).isEqualTo("PENDING");
        assertThat(first.path("refundablePaise").asLong()).isEqualTo(7000);
        call("POST", path + "/refunds", merchant, UUID.randomUUID().toString(), "{\"amountPaise\":8000}", 409);
        call("POST", path + "/refunds", merchant, key, "{\"amountPaise\":3001}", 409);
        call("POST", path + "/refund", merchant, null, null, 409);
        var replay = call("POST", path + "/refunds", merchant, key, "{\"amountPaise\":3000}", 200);
        assertThat(replay.path("refunds")).isEqualTo(first.path("refunds"));

        Link link = PROVIDER.links.get("tw_" + id.replace("-", ""));
        String operationId = operation.path("id").asText();
        String paid = JSON.writeValueAsString(Map.of("event", "refund.processed", "payload",
                Map.of("refund", Map.of("entity", customRefund(link, operationId, 3000, "processed")))));
        webhook(UUID.randomUUID().toString(), paid, sign(paid), 204);
        webhook(UUID.randomUUID().toString(), paid, sign(paid), 204);
        var confirmed = assertState(path, "PAID");
        assertThat(confirmed.path("refunds").get(0).path("state").asText()).isEqualTo("PROCESSED");
        assertThat(confirmed.path("refundablePaise").asLong()).isEqualTo(7000);
        assertThat(confirmed.path("ledger").valueStream().map(row -> row.path("amountPaise").asLong()))
                .containsExactly(10000L, 3000L);
        var report = List.of(Map.of("kind", "REFUND", "reference", operation.path("providerId").asText(), "amountPaise", 3000));
        assertThat(compare("RAZORPAY", report).valueStream().filter(row -> row.path("kind").asText().equals("REFUND"))
                .map(row -> row.path("status").asText())).containsExactly("MATCHED");

        var remainder = call("POST", path + "/refunds", merchant, UUID.randomUUID().toString(),
                "{\"amountPaise\":7000}", 200).path("refunds").get(1);
        String finalEvent = JSON.writeValueAsString(Map.of("event", "refund.processed", "payload", Map.of(
                "refund", Map.of("entity", customRefund(link, remainder.path("id").asText(), 7000, "processed")))));
        webhook(UUID.randomUUID().toString(), finalEvent, sign(finalEvent), 204);
        assertThat(assertState(path, "REFUNDED").path("ledger").valueStream()
                .map(row -> row.path("amountPaise").asLong())).containsExactly(10000L, 3000L, 7000L);
    }

    @Test
    void labelsRejectedPartialRefundSimulationAndExcludesItFromProviderMatching() throws Exception {
        String path = API + "/" + captureForReconciliation("sandbox-refund-rejected");
        var rejected = call("POST", path + "/refunds", merchant, UUID.randomUUID().toString(),
                "{\"amountPaise\":3000}", 200);
        var operation = rejected.path("refunds").get(0);
        assertThat(operation.path("state").asText()).isEqualTo("REJECTED");
        String simulate = path + "/refunds/" + operation.path("id").asText() + "/simulate";
        call("POST", simulate, merchant, null, null, 200);
        var details = call("POST", simulate, merchant, null, null, 200);
        assertThat(details.path("refundablePaise").asLong()).isEqualTo(7000);
        assertThat(details.path("ledger").valueStream().map(row -> row.path("journalKind").asText()))
                .containsExactly("PAYMENT", "SIMULATED_PARTIAL_REFUND");
        assertThat(compare("RAZORPAY", List.of()).valueStream().map(row -> row.path("kind").asText()))
                .containsExactly("PAYMENT");
    }

    @Test
    void comparesReportsPerGatewayAndDistinguishesAmountMissingAndTimingBreaks() throws Exception {
        String old = captureForReconciliation("old");
        String recent = captureForReconciliation("recent");
        String found = captureForReconciliation("found");
        jdbc.sql("UPDATE demo_link_journals SET posted_at = now() - interval '3 days' WHERE order_id = ?")
                .param(UUID.fromString(old)).update();
        String foundReference = PROVIDER.links.get("tw_" + found.replace("-", "")).payment("captured").get("id").toString();
        var merchantId = jdbc.sql("SELECT merchant_id FROM demo_link_orders WHERE id = ?").param(UUID.fromString(recent))
                .query(UUID.class).single();
        var simulated = UUID.randomUUID();
        jdbc.sql("INSERT INTO payments (id, order_reference, amount_paise, status, merchant_id) VALUES (?, ?, 9000, 'SETTLED', ?)")
                .params(simulated, "fixture-settlement", merchantId).update();
        jdbc.sql("""
                INSERT INTO ledger_journals (payment_id, amount_paise, debit_account, credit_account, kind)
                VALUES (?, 9000, 'Cash', 'Clearing', 'SETTLEMENT')
                """).param(simulated).update();
        var report = List.of(Map.of("kind", "PAYMENT", "reference", foundReference, "amountPaise", 9999),
                Map.of("kind", "PAYMENT", "reference", "pay_report_only", "amountPaise", 10000));
        assertThat(compare("RAZORPAY", report).valueStream().map(row -> row.path("status").asText()))
                .containsExactlyInAnyOrder("AMOUNT_MISMATCH", "MISSING_IN_LEDGER", "AWAITING_SETTLEMENT", "MISSING_IN_REPORT");
        assertThat(compare("SIMULATOR", List.of(Map.of("kind", "PAYMENT", "reference", simulated.toString(), "amountPaise", 9000)))
                .valueStream().map(row -> row.path("status").asText())).containsExactly("MATCHED");
    }

    @Test
    void cashfreeLinksRefundsAndReportsAreIdempotentAndGatewayScoped() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = "{\"orderReference\":\"cashfree-flow\",\"amountPaise\":24999,\"gateway\":\"CASHFREE\"}";
        var workspace = call("GET", API, merchant, null, null, 200);
        assertThat(workspace.path("cashfreeEnabled").asBoolean()).isTrue();
        var demoConfig = call("GET", "/api/demo-config", null, null, null, 200);
        assertThat(demoConfig.path("signupEnabled").asBoolean()).isFalse();
        assertThat(demoConfig.path("googleSignupEnabled").asBoolean()).isTrue();
        int priorRequests = SHARED_LINK_REQUESTS.get();
        var created = call("POST", API, merchant, key, body, 201).path("order");
        assertThat(SHARED_LINK_REQUESTS.get()).isEqualTo(priorRequests + 1);
        String id = created.path("id").asText();
        String path = API + "/" + id;
        assertThat(created.path("gateway").asText()).isEqualTo("CASHFREE");
        assertThat(created.path("checkoutUrl").asText()).startsWith("https://payments-test.cashfree.com/");
        assertThat(call("POST", API, merchant, key, body, 201).path("order").path("id").asText()).isEqualTo(id);
        call("POST", API, merchant, key, body.replace("CASHFREE", "RAZORPAY"), 409);
        call("GET", path, PaymentApiTest.token(UUID.randomUUID()), null, null, 404);

        String reference = "tw_" + id.replace("-", "");
        var fixture = CASHFREE.links.get(reference);
        String payment = JSON.writeValueAsString(Map.of("type", "PAYMENT_LINK_EVENT", "data", Map.of("link_id", reference)));
        cashfreeHook(payment, false, 401);
        assertState(path, "AWAITING_PAYMENT");
        CASHFREE.paid.add(reference);
        cashfreeHook(payment, true, 200);
        cashfreeHook(payment, true, 200);
        var paid = assertState(path, "PAID");
        assertThat(paid.path("providerPaymentId").asText()).isEqualTo(fixture.paymentId());
        assertThat(paid.path("ledger").size()).isEqualTo(1);

        String refundKey = UUID.randomUUID().toString();
        String amount = "{\"amountPaise\":1001}";
        var refund = call("POST", path + "/refunds", merchant, refundKey, amount, 200).path("refunds").get(0);
        assertThat(refund.path("state").asText()).isEqualTo("PENDING");
        assertThat(call("POST", path + "/refunds", merchant, refundKey, amount, 200).path("refunds").size()).isEqualTo(1);
        call("POST", path + "/refunds", merchant, UUID.randomUUID().toString(), "{\"amountPaise\":24999}", 409);
        String notification = JSON.writeValueAsString(Map.of("type", "REFUND_STATUS_WEBHOOK", "data",
                Map.of("refund", fixture.refund(refund.path("id").asText(), new BigDecimal("10.01"), "SUCCESS"))));
        cashfreeHook(notification, true, 200);
        cashfreeHook(notification, true, 200);
        var confirmed = assertState(path, "PAID");
        assertThat(confirmed.path("refundablePaise").asLong()).isEqualTo(23998);
        assertThat(confirmed.path("ledger").valueStream().map(entry -> entry.path("amountPaise").asLong()))
                .containsExactly(24999L, 1001L);

        var report = List.of(Map.of("kind", "PAYMENT", "reference", fixture.paymentId(), "amountPaise", 24999),
                Map.of("kind", "REFUND", "reference", refund.path("providerId").asText(), "amountPaise", 1000));
        assertThat(compare("CASHFREE", report).valueStream().map(entry -> entry.path("status").asText()))
                .containsExactly("MATCHED", "AMOUNT_MISMATCH");
        assertThat(compare("RAZORPAY", report).valueStream().map(entry -> entry.path("status").asText()))
                .containsExactly("MISSING_IN_LEDGER", "MISSING_IN_LEDGER");

        String retryKey = UUID.randomUUID().toString();
        CASHFREE.refundErrors.put(reference, 503);
        call("POST", path + "/refunds", merchant, retryKey, amount, 502);
        var submitting = assertState(path, "PAID").path("refunds").get(1);
        assertThat(submitting.path("state").asText()).isEqualTo("SUBMITTING");
        CASHFREE.refundErrors.put(reference, 409);
        call("POST", path + "/refunds", merchant, retryKey, amount, 502);
        assertThat(assertState(path, "PAID").path("refunds").get(1)).isEqualTo(submitting);
        CASHFREE.refundErrors.put(reference, 400);
        var rejectedDetails = call("POST", path + "/refunds", merchant, retryKey, amount, 200);
        var rejected = rejectedDetails.path("refunds").get(1);
        assertThat(rejected.path("id")).isEqualTo(submitting.path("id"));
        assertThat(rejected.path("state").asText()).isEqualTo("REJECTED");
        assertThat(rejectedDetails.path("refundablePaise").asLong()).isEqualTo(23998);
        assertThat(rejectedDetails.path("ledger")).isEqualTo(confirmed.path("ledger"));
        CASHFREE.refundErrors.put(reference, 503);
        assertThat(call("POST", path + "/refunds", merchant, retryKey, amount, 200).path("refunds"))
                .isEqualTo(rejectedDetails.path("refunds"));
    }

    private void cashfreeHook(String body, boolean valid, int expected) throws Exception {
        String timestamp = Long.toString(System.currentTimeMillis());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(CASHFREE_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal((timestamp + body).getBytes(StandardCharsets.UTF_8)));
        if (!valid) signature = "A".repeat(43) + "=";
        var request = HttpRequest.newBuilder(uri("/api/cashfree/test-webhook"))
                .header("Content-Type", "application/json").header("x-webhook-timestamp", timestamp)
                .header("x-webhook-signature", signature).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
    }

    private JsonNode compare(String source, List<?> rows) throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String body = JSON.writeValueAsString(Map.of("source", source, "from", today.minusDays(5).toString(),
                "until", today.plusDays(1).toString(), "lines", rows));
        return call("POST", API + "/reconciliation", merchant, null, body, 200);
    }

    private String captureForReconciliation(String reference) throws Exception {
        String id = call("POST", API, merchant, UUID.randomUUID().toString(), order(reference, 10000), 201)
                .path("order").path("id").asText();
        Link row = PROVIDER.links.get("tw_" + id.replace("-", ""));
        String paid = JSON.writeValueAsString(Map.of("event", "payment_link.paid", "payload", Map.of(
                "payment_link", Map.of("entity", row.link("paid")), "payment", Map.of("entity", row.payment("captured")))));
        webhook(UUID.randomUUID().toString(), paid, sign(paid), 204);
        return id;
    }

    private static Map<String, Object> customRefund(Link link, String receipt, long amount, String status) {
        return Map.of("id", "rfnd_" + receipt.replace("-", ""), "payment_id", "pay_" + link.suffix(),
                "amount", amount, "currency", "INR", "status", status, "receipt", receipt);
    }

    private JsonNode assertState(String path, String state) throws Exception {
        JsonNode detail = call("GET", path, merchant, null, null, 200);
        assertThat(detail.path("order").path("state").asText()).isEqualTo(state);
        return detail;
    }

    private static String order(String reference, int amount) {
        return JSON.writeValueAsString(Map.of("orderReference", reference, "amountPaise", amount));
    }

    private JsonNode call(String method, String path, String bearer, String key, String body, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(15));
        if (bearer != null) builder.header("Authorization", "Bearer " + bearer);
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }

    private void webhook(String event, String payload, String signature, int expected) throws Exception {
        var response = http.send(HttpRequest.newBuilder(uri(HOOK))
                .header("Content-Type", "application/json").header("X-Razorpay-Event-Id", event)
                .header("X-Razorpay-Signature", signature).POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(expected);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private record Link(String reference, String suffix, long amount, boolean rejectRefund) {
        Map<String, Object> link(String status) {
            return Map.of("id", "plink_" + suffix, "reference_id", reference, "amount", amount,
                    "currency", "INR", "amount_paid", "paid".equals(status) ? amount : 0,
                    "order_id", "order_" + suffix, "status", status, "short_url", "https://rzp.io/rzp/" + suffix);
        }
        Map<String, Object> payment(String status) {
            return Map.of("id", "pay_" + suffix, "order_id", "order_" + suffix, "status", status,
                    "amount", amount, "currency", "INR");
        }
        Map<String, Object> refund(String status) {
            return Map.of("id", "rfnd_" + suffix, "payment_id", "pay_" + suffix, "amount", amount, "status", status);
        }
    }

    private record CashfreeLink(String reference, String paymentId, BigDecimal amount) {
        String orderId() { return "order_" + reference; }

        Map<String, Object> link(boolean paid) {
            return Map.of("link_id", reference, "link_status", paid ? "PAID" : "ACTIVE", "link_currency", "INR",
                    "link_amount", amount, "link_amount_paid", paid ? amount : 0,
                    "link_url", "https://payments-test.cashfree.com/links/" + reference);
        }

        Map<String, Object> refund(String id, BigDecimal value, String status) {
            return Map.of("refund_id", id, "cf_refund_id", "50001", "cf_payment_id", paymentId, "order_id", orderId(),
                    "refund_status", status, "refund_currency", "INR", "refund_amount", value);
        }
    }

    private static final class CashfreeStub {
        private final HttpServer server;
        private final Map<String, CashfreeLink> links = new ConcurrentHashMap<>();
        private final java.util.Set<String> paid = ConcurrentHashMap.newKeySet();
        private final Map<String, Integer> refundErrors = new ConcurrentHashMap<>();

        CashfreeStub() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/pg/", this::handle);
                server.start();
            } catch (IOException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }

        URI url() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/pg/");
        }

        private void handle(HttpExchange request) throws IOException {
            try (request) {
                String path = request.getRequestURI().getPath();
                String[] parts = path.split("/");
                if (!"2026-01-01".equals(request.getRequestHeaders().getFirst("x-api-version"))) {
                    ProviderStub.reply(request, 400, Map.of());
                } else if (path.equals("/pg/links") && request.getRequestMethod().equals("POST")) {
                    JsonNode body = JSON.readTree(request.getRequestBody());
                    String id = body.path("link_id").asText();
                    String key = request.getRequestHeaders().getFirst("x-idempotency-key");
                    if (key == null || !id.equals("tw_" + key.replace("-", ""))
                            || body.path("link_partial_payments").asBoolean(true)
                            || body.path("link_notify").path("send_sms").asBoolean(true)) {
                        ProviderStub.reply(request, 400, Map.of());
                        return;
                    }
                    var link = links.computeIfAbsent(id, ignored -> new CashfreeLink(id, "91000001", body.path("link_amount").decimalValue()));
                    ProviderStub.reply(request, 201, link.link(false));
                } else if (parts.length >= 4 && "links".equals(parts[2])) {
                    var link = links.get(parts[3]);
                    if (link == null) {
                        ProviderStub.reply(request, 404, Map.of());
                    } else if (parts.length == 4) {
                        ProviderStub.reply(request, 200, link.link(paid.contains(link.reference())));
                    } else {
                        ProviderStub.reply(request, 200, List.of(Map.of("link_id", link.reference(), "order_id", link.orderId(),
                                "order_status", "PAID", "order_currency", "INR", "order_amount", link.amount())));
                    }
                } else if (parts.length == 5 && "orders".equals(parts[2])) {
                    var link = links.get(parts[3].substring("order_".length()));
                    if ("payments".equals(parts[4])) {
                        ProviderStub.reply(request, 200, List.of(Map.of("cf_payment_id", link.paymentId(), "order_id", link.orderId(),
                                "payment_status", "SUCCESS", "payment_currency", "INR", "payment_amount", link.amount())));
                    } else if ("refunds".equals(parts[4])) {
                        JsonNode body = JSON.readTree(request.getRequestBody());
                        String receipt = body.path("refund_id").asText();
                        if (!receipt.equals(request.getRequestHeaders().getFirst("x-idempotency-key"))) {
                            ProviderStub.reply(request, 400, Map.of());
                            return;
                        }
                        Integer refundError = refundErrors.get(link.reference());
                        if (refundError != null) {
                            ProviderStub.reply(request, refundError, Map.of());
                            return;
                        }
                        ProviderStub.reply(request, 200, link.refund(receipt, body.path("refund_amount").decimalValue(), "PENDING"));
                    }
                } else {
                    ProviderStub.reply(request, 404, Map.of());
                }
            }
        }
    }

    private static final class ProviderStub {
        private final HttpServer server;
        private final AtomicInteger created = new AtomicInteger();
        private final AtomicInteger refunds = new AtomicInteger();
        private final Map<String, Link> links = new ConcurrentHashMap<>();
        private final Map<String, Boolean> refundKeys = new ConcurrentHashMap<>();

        ProviderStub() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/v1/", this::handle);
                server.start();
            } catch (IOException error) {
                throw new ExceptionInInitializerError(error);
            }
        }

        URI url() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/");
        }

        private void handle(HttpExchange request) throws IOException {
            try (request) {
                String path = request.getRequestURI().getPath();
                if (path.equals("/v1/payment_links") && request.getRequestMethod().equals("GET")) {
                    String ref = request.getRequestURI().getQuery().substring("reference_id=".length());
                    Link found = links.get(ref);
                    reply(request, 200, Map.of("payment_links", found == null ? List.of() : List.of(found.link("created"))));
                } else if (path.equals("/v1/payment_links") && request.getRequestMethod().equals("POST")) {
                    JsonNode input = JSON.readTree(request.getRequestBody());
                    String ref = input.path("reference_id").asText();
                    Link link = new Link(ref, ref.substring(3, 17), input.path("amount").asLong(),
                            input.path("description").asText().endsWith("sandbox-refund-rejected"));
                    String testAuth = "Basic " + java.util.Base64.getEncoder().encodeToString(
                            "rzp_test_Fixture:fake-secret".getBytes(StandardCharsets.UTF_8));
                    boolean isTest = testAuth.equals(request.getRequestHeaders().getFirst("Authorization"));
                    if (input.path("accept_partial").asBoolean() || input.path("description").asText().contains("Test Mode") != isTest
                            || input.path("notify").path("sms").asBoolean()) {
                        reply(request, 400, Map.of("error", "Unexpected link configuration"));
                        return;
                    }
                    if (links.putIfAbsent(ref, link) != null) {
                        reply(request, 409, Map.of("error", "Duplicate reference"));
                        return;
                    }
                    created.incrementAndGet();
                    boolean ambiguous = input.path("description").asText().endsWith("retry-provider");
                    reply(request, ambiguous ? 502 : 200, ambiguous ? Map.of("error", "Ambiguous creation") : link.link("created"));
                } else if (path.matches("/v1/payments/pay_[A-Za-z0-9]+/refund")) {
                    String payment = path.split("/")[3];
                    Link link = links.values().stream().filter(l -> payment.equals("pay_" + l.suffix())).findFirst().orElseThrow();
                    if (link.rejectRefund()) {
                        reply(request, 400, Map.of("error", "Test refund rejected"));
                        return;
                    }
                    String key = request.getRequestHeaders().getFirst("X-Refund-Idempotency");
                    JsonNode input = JSON.readTree(request.getRequestBody());
                    String receipt = input.path("receipt").asText("");
                    if (!receipt.isBlank()) {
                        if (!receipt.equals(key)) {
                            reply(request, 400, Map.of("error", "Missing operation key"));
                        } else {
                            reply(request, 200, customRefund(link, receipt, input.path("amount").asLong(), "pending"));
                        }
                        return;
                    }
                    if (key != null && refundKeys.putIfAbsent(key, true) == null) refunds.incrementAndGet();
                    reply(request, key == null ? 400 : 200, link.refund("pending"));
                } else {
                    reply(request, 404, Map.of("error", "Unknown provider route"));
                }
            }
        }

        private static void reply(HttpExchange request, int status, Object body) throws IOException {
            byte[] encoded = JSON.writeValueAsBytes(body);
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(status, encoded.length);
            request.getResponseBody().write(encoded);
        }
    }
}
