package io.github.sakkutify.trackwaypay;

import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class PaymentUpdates {
    private final JdbcClient jdbc;
    private final Map<SseEmitter, Subscription> streams = new ConcurrentHashMap<>();

    PaymentUpdates(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    synchronized SseEmitter open(UUID merchantId, Instant expiresAt) {
        if (streams.size() >= 128) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many payment streams");
        }
        SseEmitter emitter = new SseEmitter(55_000L);
        Runnable remove = () -> streams.remove(emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(error -> remove.run());
        streams.put(emitter, new Subscription(merchantId, expiresAt));
        return emitter;
    }

    @Scheduled(fixedDelayString = "${trackwaypay.updates.interval-ms:1000}")
    void publish() {
        Instant now = Instant.now();
        Map<UUID, Long> revisions = new HashMap<>();
        streams.forEach((emitter, subscription) -> {
            if (subscription.expiresAt != null && !now.isBefore(subscription.expiresAt)) {
                streams.remove(emitter);
                emitter.complete();
                return;
            }
            long revision = revisions.computeIfAbsent(subscription.merchantId, this::revision);
            try {
                if (subscription.revision != revision) {
                    emitter.send(SseEmitter.event().name("payments-changed").data(Long.toString(revision)));
                    subscription.revision = revision;
                    subscription.lastSent = now;
                } else if (now.isAfter(subscription.lastSent.plusSeconds(12))) {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                    subscription.lastSent = now;
                }
            } catch (IOException | IllegalStateException disconnected) {
                streams.remove(emitter);
                emitter.complete();
            }
        });
    }

    @EventListener(ContextClosedEvent.class)
    void closeStreams() {
        streams.keySet().forEach(SseEmitter::complete);
        streams.clear();
    }
    private long revision(UUID merchantId) {
        return jdbc.sql("SELECT revision FROM merchant_payment_revisions WHERE merchant_id = ?")
                .param(merchantId).query(Long.class).optional().orElse(0L);
    }

    private static class Subscription {
        private final UUID merchantId;
        private final Instant expiresAt;
        private long revision = -1;
        private Instant lastSent = Instant.EPOCH;

        Subscription(UUID merchantId, Instant expiresAt) {
            this.merchantId = merchantId;
            this.expiresAt = expiresAt;
        }
    }
}