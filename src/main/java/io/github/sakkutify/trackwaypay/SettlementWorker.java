package io.github.sakkutify.trackwaypay;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "trackwaypay.settlement.enabled", havingValue = "true")
class SettlementWorker {
    static final String TOPIC = "trackwaypay.payment-captured.v1";

    @Bean
    @ConditionalOnProperty(name = "trackwaypay.settlement.create-topic", havingValue = "true", matchIfMissing = true)
    NewTopic settlementsTopic() {
        return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
    }

    @Bean
    OutboxPublisher outboxPublisher(JdbcClient jdbc, KafkaTemplate<String, String> kafka) {
        return new OutboxPublisher(jdbc, kafka);
    }

    @Bean
    CaptureListener captureListener(PaymentService payments) {
        return new CaptureListener(payments);
    }

    @Bean
    DefaultErrorHandler settlementErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }
    static class OutboxPublisher {
        private final JdbcClient jdbc;
        private final KafkaTemplate<String, String> kafka;

        OutboxPublisher(JdbcClient jdbc, KafkaTemplate<String, String> kafka) {
            this.jdbc = jdbc;
            this.kafka = kafka;
        }

        private record PendingCapture(UUID eventId, UUID paymentId) {}

        @Transactional
        @Scheduled(fixedDelayString = "${trackwaypay.settlement.poll-ms:250}")
        public void publishNext() {
            jdbc.sql("""
                    SELECT event_id, payment_id FROM settlement_outbox
                    WHERE published_at IS NULL ORDER BY created_at, event_id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                    """).query((row, index) -> new PendingCapture(
                    row.getObject("event_id", UUID.class), row.getObject("payment_id", UUID.class)))
                    .optional().ifPresent(this::publish);
        }

        private void publish(PendingCapture capture) {
            try {
                kafka.send(TOPIC, capture.paymentId().toString(), capture.eventId().toString())
                        .get(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Settlement publish interrupted", exception);
            } catch (ExecutionException | TimeoutException exception) {
                throw new IllegalStateException("Settlement publish failed; the outbox row will be retried", exception);
            }
            jdbc.sql("UPDATE settlement_outbox SET published_at = now() WHERE event_id = ?")
                    .param(capture.eventId()).update();
        }
    }

    static class CaptureListener {
        private final PaymentService payments;

        CaptureListener(PaymentService payments) {
            this.payments = payments;
        }

        @KafkaListener(id = "settlement-worker", topics = TOPIC, groupId = "trackwaypay-settlement")
        public void onCapture(ConsumerRecord<String, String> record) {
            payments.settle(UUID.fromString(record.value()), UUID.fromString(record.key()));
        }
    }
}