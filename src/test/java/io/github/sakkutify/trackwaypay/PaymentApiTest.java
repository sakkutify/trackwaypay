package io.github.sakkutify.trackwaypay;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.boot.test.web.server.LocalServerPort;

import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "TRACKWAYPAY_DB_URL", matches = "jdbc:postgresql:.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trackwaypay.rate-limit.requests=10", "trackwaypay.rate-limit.window=5m",
        "trackwaypay.webhooks.secret=trackwaypay-webhook-test-secret-only"
})
@Import(PaymentApiTest.TestTokens.class)
class PaymentApiTest {
    private static final String PAYMENTS = "/api/payments";
    private static final String REQUEST = """
            {"orderReference":"test-order","amountPaise":100000}
            """;

    private static final String WEBHOOK_SECRET = "trackwaypay-webhook-test-secret-only";
    @Autowired private JdbcClient jdbc;
    @Autowired private ObjectMapper json;
    private static final SecretKey TOKEN_KEY = new SecretKeySpec(
            "trackwaypay-test-token-secret-only".getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    private final HttpClient http = HttpClient.newHttpClient();
    private final String bearer = token(UUID.randomUUID());

    @TestConfiguration(proxyBeanMethods = false)
    static class TestTokens {
        @Bean
        JwtDecoder testDecoder() {
            return NimbusJwtDecoder.withSecretKey(TOKEN_KEY).build();
        }
    }

    private static String token(UUID owner) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().subject(owner.toString()).issuedAt(now)
                .expiresAt(now.plusSeconds(120)).build();
        return new NimbusJwtEncoder(new ImmutableSecret<>(TOKEN_KEY))
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    @LocalServerPort
    private int port;

    @Test
    void retriesAfterTimeoutAndPreservesOriginalAuthorizationAfterCapture() throws Exception {
        String body = """
                {"orderReference":"timeout-order","amountPaise":100000,"outcome":"TIMEOUT_AFTER_AUTHORIZATION"}
                """;
        String authorizationKey = key();

        assertThat(send(post(PAYMENTS, authorizationKey, body)).statusCode()).isEqualTo(504);
        HttpResponse<String> authorized = send(post(PAYMENTS, authorizationKey, body));
        assertThat(authorized.statusCode()).isEqualTo(201);
        String id = JsonPath.read(authorized.body(), "$.id");

        String captureKey = key();
        HttpResponse<String> captured = send(post(PAYMENTS + "/" + id + "/capture", captureKey, ""));
        assertThat(captured.statusCode()).isEqualTo(200);
        HttpResponse<String> repeated = send(post(PAYMENTS + "/" + id + "/capture", captureKey, ""));
        assertThat(repeated.statusCode()).isEqualTo(200);
        assertThat(repeated.body()).isEqualTo(captured.body());
        assertThat(send(post(PAYMENTS, authorizationKey, body)).body()).isEqualTo(authorized.body());
        assertBalancedCapture(id);
    }

    @Test
    void competingCapturesWithDifferentKeysCanPostOnlyOnce() throws Exception {
        String id = authorize();
        String capturePath = PAYMENTS + "/" + id + "/capture";
        CompletableFuture<HttpResponse<String>> first =
                http.sendAsync(post(capturePath, key(), ""), HttpResponse.BodyHandlers.ofString());
        CompletableFuture<HttpResponse<String>> second =
                http.sendAsync(post(capturePath, key(), ""), HttpResponse.BodyHandlers.ofString());

        assertThat(List.of(first.get(15, TimeUnit.SECONDS).statusCode(),
                second.get(15, TimeUnit.SECONDS).statusCode())).containsExactlyInAnyOrder(200, 409);
        assertBalancedCapture(id);
    }

    @Test
    void rejectsDifferentBodyWithSameKeyAndRejectsCaptureOfDecline() throws Exception {
        String key = key();
        String declined = """
                {"orderReference":"declined-order","amountPaise":100000,"outcome":"DECLINE"}
                """;
        HttpResponse<String> response = send(post(PAYMENTS, key, declined));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("DECLINED");
        assertThat(send(post(PAYMENTS, key, REQUEST)).statusCode()).isEqualTo(409);
        String id = JsonPath.read(response.body(), "$.id");
        assertThat(send(post(PAYMENTS + "/" + id + "/capture", key(), "")).statusCode()).isEqualTo(409);
    }

    @Test
    void cancelsAuthorizationAndRefundsCaptureBeforeSettlement() throws Exception {
        String cancelledId = authorize();
        String cancelKey = key();
        String cancelPath = PAYMENTS + "/" + cancelledId + "/cancel";
        HttpResponse<String> cancelled = send(post(cancelPath, cancelKey, ""));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(cancelled.body(), "$.status")).isEqualTo("CANCELLED");
        assertThat(send(post(cancelPath, cancelKey, "")).body()).isEqualTo(cancelled.body());
        assertThat(send(post(PAYMENTS + "/" + cancelledId + "/capture", key(), "")).statusCode()).isEqualTo(409);

        String id = authorize();
        assertThat(send(post(PAYMENTS + "/" + id + "/capture", key(), "")).statusCode()).isEqualTo(200);
        String path = PAYMENTS + "/" + id + "/refund";
        String refundKey = key();
        HttpResponse<String> refunded = send(post(path, refundKey, ""));
        assertThat(refunded.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(refunded.body(), "$.status")).isEqualTo("REFUNDED");
        assertThat(send(post(path, refundKey, "")).body()).isEqualTo(refunded.body());
        assertThat(send(post(path, key(), "")).statusCode()).isEqualTo(409);
        HttpResponse<String> detail = send(get(PAYMENTS + "/" + id, bearer));
        assertThat(JsonPath.<List<String>>read(detail.body(), "$.ledger[*].journalKind"))
                .containsExactly("CAPTURE", "CAPTURE", "REFUND", "REFUND");
    }
    @Test
    void rejectsFractionalPaiseWithoutConsumingIdempotencyKey() throws Exception {
        String idempotencyKey = key();
        String fractional = """
                {"orderReference":"test-order","amountPaise":100000.9}
                """;
        assertThat(send(post(PAYMENTS, idempotencyKey, fractional)).statusCode()).isEqualTo(400);
        assertThat(send(post(PAYMENTS, idempotencyKey, REQUEST)).statusCode()).isEqualTo(201);
    }
    @Test
    void blocksUnauthenticatedAndCrossMerchantOperationsAndScopesIdempotencyKeys() throws Exception {
        assertThat(send(HttpRequest.newBuilder(uri(PAYMENTS)).POST(HttpRequest.BodyPublishers.noBody())
                .build()).statusCode()).isEqualTo(401);
        String key = key();
        HttpResponse<String> first = send(post(PAYMENTS, key, REQUEST));
        assertThat(first.statusCode()).isEqualTo(201);
        String firstId = JsonPath.read(first.body(), "$.id");
        String otherToken = token(UUID.randomUUID());
        HttpResponse<String> second = send(post(PAYMENTS, key, REQUEST, otherToken));
        assertThat(second.statusCode()).isEqualTo(201);
        String secondId = JsonPath.read(second.body(), "$.id");
        assertThat(secondId).isNotEqualTo(firstId);
        HttpResponse<String> merchantList = send(get(PAYMENTS, otherToken));
        assertThat(merchantList.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(merchantList.body(), "$[*].id")).containsExactly(secondId);
        assertThat(send(get(PAYMENTS + "/" + firstId, otherToken)).statusCode()).isEqualTo(404);
        for (String operation : List.of("capture", "cancel", "refund")) {
            assertThat(send(post(PAYMENTS + "/" + firstId + "/" + operation, key(), "", otherToken))
                    .statusCode()).isEqualTo(404);
        }
        assertThat(JsonPath.<String>read(send(get(PAYMENTS + "/" + firstId, bearer)).body(),
                "$.payment.status")).isEqualTo("AUTHORIZED");
    }

    @Test
    void rateLimitsOneMerchantWithoutAffectingAnotherOrBlockingReads() throws Exception {
        String id = authorize();
        for (int count = 1; count < 10; count++) {
            assertThat(send(post(PAYMENTS, key(), REQUEST)).statusCode()).isEqualTo(201);
        }
        assertThat(send(post(PAYMENTS, key(), REQUEST)).statusCode()).isEqualTo(429);
        assertThat(send(get(PAYMENTS + "/" + id, bearer)).statusCode()).isEqualTo(200);
        assertThat(send(post(PAYMENTS, key(), REQUEST, token(UUID.randomUUID()))).statusCode()).isEqualTo(201);
    }

    @Test
    void streamsCommittedUpdatesOnlyToTheOwningMerchant() throws Exception {
        String other = token(UUID.randomUUID());
        assertThat(send(HttpRequest.newBuilder(uri(PAYMENTS + "/stream")).GET().build()).statusCode()).isEqualTo(401);
        try (Stream<String> first = openEvents(bearer); Stream<String> second = openEvents(other)) {
            Iterator<String> firstEvents = first.iterator();
            Iterator<String> secondEvents = second.iterator();
            assertThat(nextRevision(firstEvents).get(8, TimeUnit.SECONDS)).isZero();
            assertThat(nextRevision(secondEvents).get(8, TimeUnit.SECONDS)).isZero();

            CompletableFuture<Long> firstChange = nextRevision(firstEvents);
            CompletableFuture<Long> secondChange = nextRevision(secondEvents);
            authorize();
            assertThat(firstChange.get(8, TimeUnit.SECONDS)).isEqualTo(1);
            assertThatThrownBy(() -> secondChange.get(1500, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            assertThat(send(post(PAYMENTS, key(), REQUEST, other)).statusCode()).isEqualTo(201);
            assertThat(secondChange.get(8, TimeUnit.SECONDS)).isEqualTo(1);
        }
    }

    @Test
    void retriesSignedWebhookAndDeduplicatesTheDemoStoreReceipt() throws Exception {
        String id = authorize();
        assertThat(send(post(PAYMENTS + "/" + id + "/capture", key(), "")).statusCode()).isEqualTo(200);
        long eventId = jdbc.sql("""
                SELECT d.event_id FROM webhook_deliveries d JOIN payment_events e ON e.id = d.event_id
                WHERE e.payment_id = ?
                """).param(UUID.fromString(id)).query(Long.class).single();
        jdbc.sql("UPDATE webhook_deliveries SET next_attempt_at = '2000-01-01T00:00:00Z' WHERE event_id = ?")
                .param(eventId).update();

        AtomicInteger requests = new AtomicInteger();
        AtomicReference<HttpRequest> lastSigned = new AtomicReference<>();
        HttpServer flaky = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        URI receiver = uri("/api/demo-store/webhooks");
        flaky.createContext("/retry", exchange -> {
            try (exchange) {
                if (requests.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }

                byte[] body = exchange.getRequestBody().readAllBytes();
                HttpRequest forwarded = HttpRequest.newBuilder(receiver).timeout(Duration.ofSeconds(3))
                        .header("Content-Type", "application/json")
                        .header("TrackwayPay-Timestamp", exchange.getRequestHeaders().getFirst("TrackwayPay-Timestamp"))
                        .header("TrackwayPay-Signature", exchange.getRequestHeaders().getFirst("TrackwayPay-Signature"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
                lastSigned.set(forwarded);
                exchange.sendResponseHeaders(http.send(forwarded, HttpResponse.BodyHandlers.discarding()).statusCode(), -1);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        flaky.start();
        try {
            WebhookDeliveryWorker worker = new WebhookDeliveryWorker(jdbc, json,
                    "http://127.0.0.1:" + flaky.getAddress().getPort() + "/retry", WEBHOOK_SECRET);
            worker.deliverNext();
            String notificationPath = PAYMENTS + "/" + id + "/notifications";
            String first = send(get(notificationPath, bearer)).body();
            assertThat(JsonPath.<String>read(first, "$[0].state")).isEqualTo("PENDING");
            assertThat(JsonPath.<Integer>read(first, "$[0].lastHttpStatus")).isEqualTo(503);
            assertThat(JsonPath.<Integer>read(first, "$[0].attempts")).isEqualTo(1);
            assertThat(jdbc.sql("SELECT next_attempt_at > now() FROM webhook_deliveries WHERE event_id = ?")
                    .param(eventId).query(Boolean.class).single()).isTrue();
            jdbc.sql("UPDATE webhook_deliveries SET next_attempt_at = '2000-01-01T00:00:00Z' WHERE event_id = ?")
                    .param(eventId).update();

            worker.deliverNext();
            String delivered = send(get(notificationPath, bearer)).body();
            assertThat(JsonPath.<String>read(delivered, "$[0].state")).isEqualTo("DELIVERED");
            assertThat(JsonPath.<Integer>read(delivered, "$[0].attempts")).isEqualTo(2);
            assertThat(JsonPath.<String>read(delivered, "$[0].receivedAt")).isNotBlank();
            assertThat(send(lastSigned.get()).statusCode()).isEqualTo(204);
            assertThat(jdbc.sql("SELECT count(*) FROM demo_webhook_receipts WHERE event_id = ?")
                    .param(eventId).query(Long.class).single()).isEqualTo(1);
            assertThat(send(get(notificationPath, token(UUID.randomUUID()))).statusCode()).isEqualTo(404);
            assertThat(send(HttpRequest.newBuilder(receiver).header("Content-Type", "application/json")
                    .header("TrackwayPay-Timestamp", Long.toString(Instant.now().getEpochSecond()))
                    .header("TrackwayPay-Signature", "0".repeat(64))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build()).statusCode()).isEqualTo(401);

            jdbc.sql("UPDATE webhook_deliveries SET state = 'FAILED' WHERE event_id = ?").param(eventId).update();
            String replay = notificationPath + "/" + eventId + "/replay";
            assertThat(send(post(replay, key(), "", token(UUID.randomUUID()))).statusCode()).isEqualTo(404);
            assertThat(send(post(replay, key(), "", bearer)).statusCode()).isEqualTo(202);
            String requeued = send(get(notificationPath, bearer)).body();
            assertThat(JsonPath.<String>read(requeued, "$[0].state")).isEqualTo("PENDING");
            assertThat(JsonPath.<Integer>read(requeued, "$[0].attempts")).isZero();
        } finally {
            flaky.stop(0);
        }
    }

    private Stream<String> openEvents(String accessToken) throws Exception {
        HttpResponse<Stream<String>> response = http.send(HttpRequest.newBuilder(uri(PAYMENTS + "/stream"))
                .timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + accessToken)
                .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private static CompletableFuture<Long> nextRevision(Iterator<String> lines) {
        return CompletableFuture.supplyAsync(() -> {
            while (lines.hasNext()) {
                String line = lines.next();
                if (line.startsWith("data:")) {
                    return Long.valueOf(line.substring(5).trim());
                }
            }
            throw new IllegalStateException("Payment stream closed");
        });
    }
    private void assertBalancedCapture(String id) throws Exception {
        HttpResponse<String> response = send(get(PAYMENTS + "/" + id, bearer));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(response.body(), "$.payment.status")).isEqualTo("CAPTURED");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.timeline[*].status"))
                .containsExactly("AUTHORIZED", "CAPTURED");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.ledger[*].side")).containsExactly("DEBIT", "CREDIT");
        assertThat(JsonPath.<List<Integer>>read(response.body(), "$.ledger[*].amountPaise"))
                .containsExactly(100000, 100000);
    }

    private String authorize() throws Exception {
        HttpResponse<String> response = send(post(PAYMENTS, key(), REQUEST));
        assertThat(response.statusCode()).isEqualTo(201);
        return JsonPath.read(response.body(), "$.id");
    }

    private HttpRequest get(String path, String accessToken) {
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + accessToken).GET().build();
    }

    private HttpRequest post(String path, String key, String body) {
        return post(path, key, body, bearer);
    }

    private HttpRequest post(String path, String key, String body, String accessToken) {
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + accessToken)
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
