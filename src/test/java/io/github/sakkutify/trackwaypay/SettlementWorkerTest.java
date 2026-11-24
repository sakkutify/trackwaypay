package io.github.sakkutify.trackwaypay;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "TRACKWAYPAY_DB_URL", matches = "jdbc:postgresql:.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "trackwaypay.settlement.enabled=true")
@DirtiesContext
@EmbeddedKafka(partitions = 3, topics = SettlementWorker.TOPIC)
class SettlementWorkerTest {
    private static final UUID MERCHANT = UUID.randomUUID();
    @Autowired private PaymentService payments;
    @Autowired private JdbcClient jdbc;
    @Autowired private KafkaTemplate<String, String> kafka;
    @Autowired private KafkaListenerEndpointRegistry listeners;

    @Test
    void resumesAfterListenerRestartAndAcknowledgesRedeliveryWithoutPostingTwice() throws Exception {
        MessageListenerContainer listener = listeners.getListenerContainer("settlement-worker");
        assertThat(listener).isNotNull();
        listener.stop();
        UUID paymentId;
        UUID eventId;
        try {
            paymentId = payments.authorize(MERCHANT, key(), "worker-restart", 100000,
                    PaymentService.Outcome.APPROVE).payment().id();
            payments.capture(MERCHANT, key(), paymentId);
            eventId = jdbc.sql("SELECT event_id FROM settlement_outbox WHERE payment_id = ?")
                    .param(paymentId).query(UUID.class).single();

            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(jdbc.sql("""
                    SELECT published_at IS NOT NULL FROM settlement_outbox WHERE event_id = ?
                    """).param(eventId).query(Boolean.class).single()).isTrue());
            assertThat(payments.details(MERCHANT, paymentId).payment().status()).isEqualTo(PaymentService.Status.CAPTURED);
        } finally {
            listener.start();
        }

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(
                payments.details(MERCHANT, paymentId).payment().status()).isEqualTo(PaymentService.Status.SETTLED));

        var duplicate = kafka.send(SettlementWorker.TOPIC, paymentId.toString(), eventId.toString())
                .get(10, TimeUnit.SECONDS).getRecordMetadata();
        TopicPartition partition = new TopicPartition(duplicate.topic(), duplicate.partition());
        try (Admin admin = Admin.create(kafka.getProducerFactory().getConfigurationProperties())) {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                Map<TopicPartition, OffsetAndMetadata> offsets = admin
                        .listConsumerGroupOffsets("trackwaypay-settlement")
                        .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                assertThat(offsets.get(partition)).isNotNull();
                assertThat(offsets.get(partition).offset()).isGreaterThan(duplicate.offset());
            });
        }

        String refundKey = key();
        assertThat(payments.refund(MERCHANT, refundKey, paymentId).payment().status()).isEqualTo(PaymentService.Status.REFUNDED);
        assertThat(payments.refund(MERCHANT, refundKey, paymentId).replayed()).isTrue();
        PaymentService.PaymentDetails details = payments.details(MERCHANT, paymentId);
        assertThat(details.timeline()).extracting(PaymentService.Event::status)
                .containsExactly(PaymentService.Status.AUTHORIZED, PaymentService.Status.CAPTURED,
                        PaymentService.Status.SETTLED, PaymentService.Status.REFUNDED);
        assertThat(details.ledger()).extracting(PaymentService.Posting::journalKind)
                .containsExactly("CAPTURE", "CAPTURE", "SETTLEMENT", "SETTLEMENT", "REFUND", "REFUND");
        assertThat(details.ledger()).extracting(PaymentService.Posting::account)
                .contains("MERCHANT_RECOVERY_RECEIVABLE", "REFUND_DISBURSEMENT");
    }

    @Test
    void ignoresSettlementDeliveryAfterPreSettlementRefund() {
        MessageListenerContainer listener = listeners.getListenerContainer("settlement-worker");
        assertThat(listener).isNotNull();
        listener.stop();
        UUID paymentId;
        UUID eventId;
        try {
            paymentId = payments.authorize(MERCHANT, key(), "refunded-before-settlement", 100000,
                    PaymentService.Outcome.APPROVE).payment().id();
            payments.capture(MERCHANT, key(), paymentId);
            payments.refund(MERCHANT, key(), paymentId);
            eventId = jdbc.sql("SELECT event_id FROM settlement_outbox WHERE payment_id = ?")
                    .param(paymentId).query(UUID.class).single();
        } finally {
            listener.start();
        }

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM processed_settlement_events WHERE event_id = ?)
                """).param(eventId).query(Boolean.class).single()).isTrue());

        PaymentService.PaymentDetails details = payments.details(MERCHANT, paymentId);
        assertThat(details.timeline()).extracting(PaymentService.Event::status)
                .containsExactly(PaymentService.Status.AUTHORIZED, PaymentService.Status.CAPTURED,
                        PaymentService.Status.REFUNDED);
        assertThat(details.ledger()).extracting(PaymentService.Posting::journalKind)
                .containsExactly("CAPTURE", "CAPTURE", "REFUND", "REFUND");
    }
    private static String key() {
        return UUID.randomUUID().toString();
    }
}