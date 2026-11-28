package io.github.sakkutify.trackwaypay;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.JsonNode;

@Service
final class DemoLinkOrders {
    private static final Logger LOG = LoggerFactory.getLogger(DemoLinkOrders.class);

    enum State {
        LINK_PENDING, AWAITING_PAYMENT, FAILED, PAID, EXPIRED, CANCELLED, REFUND_PENDING, REFUNDED, REFUND_FAILED,
        REFUND_UNAVAILABLE, SIMULATED_REFUND;

        boolean unpaid() {
            return this == LINK_PENDING || this == AWAITING_PAYMENT || this == FAILED;
        }
    }

    record Order(UUID id, UUID merchantId, String orderReference, long amountPaise, State state,
                 String providerLinkId, String providerOrderId, String providerPaymentId, String providerRefundId,
                 String checkoutUrl, OffsetDateTime createdAt, OffsetDateTime paidAt, OffsetDateTime refundedAt,
                 OffsetDateTime simulatedSettlementAt) {
        Summary summary() {
            return new Summary(id, orderReference, amountPaise, state, state.unpaid() ? checkoutUrl : null,
                    createdAt, paidAt, refundedAt, simulatedSettlementAt);
        }
    }

    record Summary(UUID id, String orderReference, long amountPaise, State state, String checkoutUrl,
                   OffsetDateTime createdAt, OffsetDateTime paidAt, OffsetDateTime refundedAt,
                   OffsetDateTime simulatedSettlementAt) {}
    record Event(String eventType, OffsetDateTime occurredAt) {}
    record Journal(String journalKind, String debitAccount, String creditAccount, long amountPaise,
                   OffsetDateTime postedAt) {}
    record Details(Summary order, List<Event> timeline, List<Journal> ledger, String receiptNumber) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RazorpayTestGateway gateway;

    DemoLinkOrders(JdbcClient jdbc, PlatformTransactionManager manager, RazorpayTestGateway gateway) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.gateway = gateway;
    }

    List<Summary> list(UUID merchant) {
        return jdbc.sql("""
                SELECT * FROM demo_link_orders WHERE merchant_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 100
                """).param(merchant).query(Order.class).list().stream().map(Order::summary).toList();
    }

    Details details(UUID merchant, UUID id) {
        return tx.execute(status -> {
            Order order = owned(merchant, id, true);
            var events = jdbc.sql("""
                    SELECT event_type, occurred_at FROM demo_link_events WHERE order_id = ? ORDER BY id
                    """).param(id).query(Event.class).list();
            var journals = jdbc.sql("""
                    SELECT journal_kind, debit_account, credit_account, amount_paise, posted_at
                    FROM demo_link_journals WHERE order_id = ? ORDER BY posted_at, journal_kind
                    """).param(id).query(Journal.class).list();
            String receipt = order.paidAt() == null ? null : "TW-TEST-" + id.toString().substring(0, 8);
            return new Details(order.summary(), events, journals, receipt);
        });
    }

    Details create(UUID merchant, UUID key, String reference, long amount) {
        gateway.requireEnabled();
        if (reference == null || reference.isBlank() || reference.strip().length() > 100
                || reference.codePoints().anyMatch(Character::isISOControl) || amount < 100 || amount > 10_000_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter an order reference and an amount from ₹1 to ₹1,00,000");
        }
        String normalized = reference.strip();
        UUID id = tx.execute(status -> {
            UUID newId = UUID.randomUUID();
            if (jdbc.sql("""
                    INSERT INTO demo_link_orders (id, merchant_id, idempotency_key, order_reference, amount_paise, state)
                    VALUES (?, ?, ?, ?, ?, 'LINK_PENDING') ON CONFLICT DO NOTHING
                    """).params(newId, merchant, key, normalized, amount).update() == 1) {
                event(newId, "ORDER_CREATED");
                return newId;
            }
            Order existing = jdbc.sql("""
                    SELECT * FROM demo_link_orders WHERE merchant_id = ? AND (idempotency_key = ? OR order_reference = ?)
                    ORDER BY CASE WHEN idempotency_key = ? THEN 0 ELSE 1 END LIMIT 1
                    """).params(merchant, key, normalized, key).query(Order.class).single();
            if (!existing.orderReference().equals(normalized) || existing.amountPaise() != amount) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "This request or order reference already has different details");
            }
            return existing.id();
        });
        ensureLink(owned(merchant, id, false));
        return details(merchant, id);
    }

    Details synchronize(UUID merchant, UUID id) {
        gateway.requireEnabled();
        refreshFromProvider(owned(merchant, id, false));
        return details(merchant, id);
    }

    private void refreshFromProvider(Order order) {
        if (order.providerLinkId() == null) {
            ensureLink(order);
        } else if (order.state().unpaid()) {
            JsonNode link = gateway.link(order.providerLinkId());
            String providerOrderId = link.path("order_id").asText("");
            JsonNode payment = null;
            if (!providerOrderId.isBlank()) {
                JsonNode payments = gateway.payments(providerOrderId);
                if (!payments.isArray()) throw RazorpayTestGateway.providerUnavailable();
                for (JsonNode candidate : payments) {
                    String status = candidate.path("status").asText();
                    if ("captured".equals(status) || ("paid".equals(link.path("status").asText()) && "refunded".equals(status))) {
                        payment = candidate;
                        break;
                    }
                    if ("failed".equals(status)) payment = candidate;
                }
            }
            JsonNode observedPayment = payment;
            tx.executeWithoutResult(status -> applyLink(owned(order.merchantId(), order.id(), true), link, observedPayment));
        } else if (order.state() == State.REFUND_PENDING && order.providerRefundId() != null) {
            JsonNode result = gateway.refund(order.providerPaymentId(), order.providerRefundId());
            tx.executeWithoutResult(status -> applyRefund(owned(order.merchantId(), order.id(), true), result));
        }
    }

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT20S")
    void reconcileRecentOrders() {
        if (!gateway.enabled()) return;
        List<Order> candidates = jdbc.sql("""
                SELECT * FROM demo_link_orders WHERE provider_link_id IS NOT NULL
                  AND created_at > now() - interval '1 day'
                  AND (state IN ('AWAITING_PAYMENT', 'FAILED')
                       OR (state = 'REFUND_PENDING' AND provider_refund_id IS NOT NULL))
                  AND (last_provider_check_at IS NULL OR last_provider_check_at < now() - interval '45 seconds')
                ORDER BY last_provider_check_at NULLS FIRST, created_at LIMIT 2
                """).query(Order.class).list();
        for (Order order : candidates) {
            int claimed = jdbc.sql("""
                    UPDATE demo_link_orders SET last_provider_check_at = now() WHERE id = ?
                    AND state = ? AND (last_provider_check_at IS NULL
                         OR last_provider_check_at < now() - interval '45 seconds')
                    """).params(order.id(), order.state().name()).update();
            if (claimed == 0) continue;
            try {
                refreshFromProvider(order);
            } catch (ResponseStatusException failure) {
                LOG.warn("Razorpay test status refresh for order {} returned {}", order.id(), failure.getStatusCode());
            }
        }
    }

    Details refund(UUID merchant, UUID id) {
        gateway.requireEnabled();
        Order order = owned(merchant, id, false);
        if (order.state() == State.REFUNDED || order.state() == State.REFUND_FAILED
                || order.state() == State.REFUND_UNAVAILABLE || order.state() == State.SIMULATED_REFUND
                || (order.state() == State.REFUND_PENDING && order.providerRefundId() != null)) {
            return details(merchant, id);
        }
        if (order.state() != State.PAID && order.state() != State.REFUND_PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a paid test order can be refunded");
        }
        tx.executeWithoutResult(status -> {
            Order locked = owned(merchant, id, true);
            if (locked.state() == State.PAID) transition(locked, State.REFUND_PENDING);
        });
        try {
            JsonNode result = gateway.refund(order.providerPaymentId(), order.amountPaise(), order.id().toString());
            tx.executeWithoutResult(status -> applyRefund(owned(merchant, id, true), result));
        } catch (RazorpayTestGateway.RefundRejected rejected) {
            tx.executeWithoutResult(status -> {
                Order locked = owned(merchant, id, true);
                if (locked.state() == State.REFUND_PENDING && locked.providerRefundId() == null) {
                    transition(locked, State.REFUND_UNAVAILABLE);
                }
            });
        }
        return details(merchant, id);
    }

    Details simulateRefund(UUID merchant, UUID id) {
        tx.executeWithoutResult(status -> {
            Order order = owned(merchant, id, true);
            if (order.state() == State.SIMULATED_REFUND) return;
            if (order.state() != State.REFUND_UNAVAILABLE) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Razorpay must reject the test refund first");
            }
            refundJournal(order);
            transition(order, State.SIMULATED_REFUND);
        });
        return details(merchant, id);
    }

    Details simulateSettlement(UUID merchant, UUID id) {
        tx.executeWithoutResult(status -> {
            Order order = owned(merchant, id, true);
            if (order.state() != State.PAID) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a paid test order can simulate settlement");
            }
            if (order.simulatedSettlementAt() != null) return;
            jdbc.sql("UPDATE demo_link_orders SET simulated_settlement_at = now() WHERE id = ?").param(id).update();
            journal(order, "SIMULATED_SETTLEMENT", "Demo cash", "Test gateway clearing");
            event(id, "SIMULATED_SETTLEMENT");
        });
        return details(merchant, id);
    }

    void acceptEvent(String eventId, JsonNode body) {
        tx.executeWithoutResult(status -> {
            if (jdbc.sql("INSERT INTO demo_link_webhook_inbox (event_id) VALUES (?) ON CONFLICT DO NOTHING")
                    .param(eventId).update() == 0) return;

            JsonNode payload = body.path("payload");
            JsonNode link = payload.path("payment_link").path("entity");
            JsonNode payment = payload.path("payment").path("entity");
            JsonNode refund = payload.path("refund").path("entity");
            switch (body.path("event").asText()) {
                case "payment_link.paid", "payment_link.expired", "payment_link.cancelled" -> {
                    String providerReference = link.path("reference_id").asText();
                    if (!providerReference.matches("tw_[0-9a-f]{32}")) return;
                    UUID id = UUID.fromString(providerReference.substring(3).replaceFirst(
                            "(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
                    jdbc.sql("SELECT * FROM demo_link_orders WHERE id = ? FOR UPDATE").param(id)
                            .query(Order.class).optional().ifPresent(order -> applyLink(order, link, payment));
                }
                case "payment.failed" -> {
                    String orderId = payment.path("order_id").asText("");
                    if (orderId.isBlank()) return;
                    jdbc.sql("SELECT * FROM demo_link_orders WHERE provider_order_id = ? FOR UPDATE").param(orderId)
                            .query(Order.class).optional().ifPresent(order -> failedAttempt(order, payment));
                }
                case "refund.created", "refund.processed", "refund.failed" -> {
                    jdbc.sql("SELECT * FROM demo_link_orders WHERE provider_payment_id = ? FOR UPDATE")
                            .param(refund.path("payment_id").asText())
                            .query(Order.class).optional().ifPresent(order -> applyRefund(order, refund));
                }
                default -> { }
            }
        });
    }

    private void ensureLink(Order order) {
        if (order.providerLinkId() != null) return;
        String reference = providerReference(order.id());
        JsonNode existing = gateway.findLink(reference);
        if (existing == null) {
            try {
                existing = gateway.createLink(reference, order.orderReference(), order.amountPaise());
            } catch (ResponseStatusException ambiguous) {
                existing = gateway.findLink(reference);
                if (existing == null) throw ambiguous;
            }
        }
        JsonNode link = existing;
        tx.executeWithoutResult(status -> applyLink(owned(order.merchantId(), order.id(), true), link, null));
    }

    private void applyLink(Order order, JsonNode link, JsonNode payment) {
        String linkId = RazorpayTestGateway.providerId(link.path("id").asText(), "plink_");
        if (!providerReference(order.id()).equals(link.path("reference_id").asText())
                || order.amountPaise() != link.path("amount").asLong(-1)
                || !"INR".equals(link.path("currency").asText())
                || (order.providerLinkId() != null && !linkId.equals(order.providerLinkId()))) {
            throw RazorpayTestGateway.providerUnavailable();
        }
        String checkout = link.path("short_url").asText(order.checkoutUrl());
        requireCheckoutUrl(checkout);
        String providerOrderId = link.path("order_id").asText("");
        if (providerOrderId.isBlank() && payment != null) providerOrderId = payment.path("order_id").asText("");
        if (!providerOrderId.isBlank()) {
            RazorpayTestGateway.providerId(providerOrderId, "order_");
            if (order.providerOrderId() != null && !providerOrderId.equals(order.providerOrderId())) {
                throw RazorpayTestGateway.providerUnavailable();
            }
        }
        jdbc.sql("""
                UPDATE demo_link_orders SET provider_link_id = ?, checkout_url = ?,
                       provider_order_id = coalesce(provider_order_id, nullif(?, '')) WHERE id = ?
                """).params(linkId, checkout, providerOrderId, order.id()).update();
        if (order.providerLinkId() == null) event(order.id(), "LINK_CREATED");

        String status = link.path("status").asText();
        if ("paid".equals(status) && link.path("amount_paid").asLong(-1) == order.amountPaise()
                && payment != null && ("captured".equals(payment.path("status").asText())
                    || "refunded".equals(payment.path("status").asText()))) {
            paid(order, payment, providerOrderId);
        } else if (order.state().unpaid()) {
            switch (status) {
                case "expired" -> transition(order, State.EXPIRED);
                case "cancelled" -> transition(order, State.CANCELLED);
                default -> {
                    if (payment != null && "failed".equals(payment.path("status").asText())) failedAttempt(order, payment);
                    else if (order.state() == State.LINK_PENDING) transition(order, State.AWAITING_PAYMENT);
                }
            }
        }
    }

    private void paid(Order order, JsonNode payment, String providerOrderId) {
        String paymentId = RazorpayTestGateway.providerId(payment.path("id").asText(), "pay_");
        if (providerOrderId.isBlank() || !providerOrderId.equals(payment.path("order_id").asText())
                || payment.path("amount").asLong(-1) != order.amountPaise()
                || !"INR".equals(payment.path("currency").asText())) {
            throw RazorpayTestGateway.providerUnavailable();
        }
        if (order.paidAt() != null) {
            if (!paymentId.equals(order.providerPaymentId())) throw RazorpayTestGateway.providerUnavailable();
            return;
        }
        jdbc.sql("UPDATE demo_link_orders SET provider_payment_id = ?, paid_at = now() WHERE id = ?")
                .params(paymentId, order.id()).update();
        transition(order, State.PAID);
        journal(order, "PAYMENT", "Test gateway clearing", "Demo merchant proceeds");
    }

    private void failedAttempt(Order order, JsonNode payment) {
        if (order.state().unpaid() && payment.path("amount").asLong(-1) == order.amountPaise()
                && "INR".equals(payment.path("currency").asText())) {
            transition(order, State.FAILED);
        }
    }

    private void applyRefund(Order order, JsonNode refund) {
        if (order.paidAt() == null || order.state() == State.REFUNDED || order.state() == State.REFUND_FAILED) return;
        if (!order.providerPaymentId().equals(refund.path("payment_id").asText())
                || order.amountPaise() != refund.path("amount").asLong(-1)) return;
        String refundId = RazorpayTestGateway.providerId(refund.path("id").asText(), "rfnd_");
        if (order.providerRefundId() != null && !order.providerRefundId().equals(refundId)) return;
        State next = switch (refund.path("status").asText()) {
            case "processed" -> State.REFUNDED;
            case "failed" -> State.REFUND_FAILED;
            case "pending" -> State.REFUND_PENDING;
            default -> throw RazorpayTestGateway.providerUnavailable();
        };
        if (order.state() == State.SIMULATED_REFUND && next != State.REFUNDED) return;
        jdbc.sql("UPDATE demo_link_orders SET provider_refund_id = ? WHERE id = ?").params(refundId, order.id()).update();
        if (next == State.REFUNDED) {
            jdbc.sql("UPDATE demo_link_orders SET refunded_at = now() WHERE id = ?").param(order.id()).update();
            if (order.state() != State.SIMULATED_REFUND) refundJournal(order);
        }
        transition(order, next);
    }

    private void refundJournal(Order order) {
        journal(order, "REFUND", "Demo merchant proceeds",
                order.simulatedSettlementAt() == null ? "Test gateway clearing" : "Demo cash");
    }

    private Order owned(UUID merchant, UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM demo_link_orders WHERE id = ? AND merchant_id = ?" + (lock ? " FOR UPDATE" : ""))
                .params(id, merchant).query(Order.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Demo order not found"));
    }

    private void transition(Order order, State next) {
        if (order.state() == next) return;
        jdbc.sql("UPDATE demo_link_orders SET state = ? WHERE id = ?").params(next.name(), order.id()).update();
        event(order.id(), next.name());
    }

    private void event(UUID id, String type) {
        jdbc.sql("INSERT INTO demo_link_events (order_id, event_type) VALUES (?, ?)").params(id, type).update();
    }

    private void journal(Order order, String kind, String debit, String credit) {
        jdbc.sql("""
                INSERT INTO demo_link_journals (order_id, journal_kind, debit_account, credit_account, amount_paise)
                VALUES (?, ?, ?, ?, ?)
                """).params(order.id(), kind, debit, credit, order.amountPaise()).update();
    }

    private static String providerReference(UUID id) {
        return "tw_" + id.toString().replace("-", "");
    }

    private static void requireCheckoutUrl(String value) {
        URI url;
        try {
            url = URI.create(value == null ? "" : value);
        } catch (IllegalArgumentException invalid) {
            throw RazorpayTestGateway.providerUnavailable();
        }
        String host = url.getHost();
        if (!"https".equals(url.getScheme()) || url.getUserInfo() != null || url.getPort() != -1
                || host == null || !(host.equals("rzp.io") || host.endsWith(".razorpay.com"))) {
            throw RazorpayTestGateway.providerUnavailable();
        }
    }
}
