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

    enum Gateway { RAZORPAY, CASHFREE }

    enum State {
        LINK_PENDING, AWAITING_PAYMENT, FAILED, PAID, EXPIRED, CANCELLED, REFUND_PENDING, REFUNDED, REFUND_FAILED,
        REFUND_UNAVAILABLE, SIMULATED_REFUND;

        boolean unpaid() {
            return this == LINK_PENDING || this == AWAITING_PAYMENT || this == FAILED;
        }
    }

    record Order(UUID id, UUID merchantId, String orderReference, long amountPaise, State state, Gateway gateway,
                 String providerLinkId, String providerOrderId, String providerPaymentId, String providerRefundId,
                 String checkoutUrl, OffsetDateTime createdAt, OffsetDateTime paidAt, OffsetDateTime refundedAt,
                 OffsetDateTime simulatedSettlementAt) {
        Summary summary() {
            return new Summary(id, orderReference, amountPaise, state, gateway, state.unpaid() ? checkoutUrl : null,
                    createdAt, paidAt, refundedAt, simulatedSettlementAt);
        }
    }

    record Summary(UUID id, String orderReference, long amountPaise, State state, Gateway gateway, String checkoutUrl,
                   OffsetDateTime createdAt, OffsetDateTime paidAt, OffsetDateTime refundedAt,
                   OffsetDateTime simulatedSettlementAt) {}
    record Event(String eventType, OffsetDateTime occurredAt) {}
    record Journal(String journalKind, String debitAccount, String creditAccount, long amountPaise,
                   OffsetDateTime postedAt) {}
    enum RefundState { SUBMITTING, PENDING, PROCESSED, FAILED, REJECTED, SIMULATED }
    record Refund(UUID id, UUID requestKey, long amountPaise, RefundState state, String providerId,
                  OffsetDateTime createdAt, OffsetDateTime completedAt) {
        boolean reservesFunds() {
            return state == RefundState.SUBMITTING || state == RefundState.PENDING
                    || state == RefundState.PROCESSED || state == RefundState.SIMULATED;
        }
    }
    record Details(Summary order, List<Event> timeline, List<Journal> ledger, String receiptNumber,
                   String whatsappShareUrl, List<Refund> refunds, long refundablePaise, String providerPaymentId) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RazorpayGateway gateway;
    private final CashfreeGateway cashfree;

    DemoLinkOrders(JdbcClient jdbc, PlatformTransactionManager manager, RazorpayGateway gateway, CashfreeGateway cashfree) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.gateway = gateway;
        this.cashfree = cashfree;
    }

    List<Summary> list(UUID merchant) {
        gateway.requireMerchant(merchant);
        return jdbc.sql("""
                SELECT * FROM demo_link_orders WHERE merchant_id = ? AND mode = ?
                ORDER BY created_at DESC, id DESC LIMIT 100
                """).params(merchant, gateway.mode().name()).query(Order.class).list().stream().map(Order::summary).toList();
    }

    Details details(UUID merchant, UUID id) {
        return tx.execute(status -> {
            Order order = owned(merchant, id, true);
            var events = jdbc.sql("""
                    SELECT event_type, occurred_at FROM demo_link_events WHERE order_id = ? ORDER BY id
                    """).param(id).query(Event.class).list();
            var journals = jdbc.sql("""
                    SELECT journal_kind, debit_account, credit_account, amount_paise, posted_at
                    FROM demo_link_journals WHERE order_id = ?
                    UNION ALL
                    SELECT CASE WHEN r.state = 'SIMULATED' THEN 'SIMULATED_PARTIAL_REFUND' ELSE 'PARTIAL_REFUND' END,
                           j.debit_account, j.credit_account, j.amount_paise, j.posted_at
                    FROM demo_link_refund_journals j JOIN demo_link_refunds r ON r.id = j.refund_id
                    WHERE r.order_id = ? ORDER BY posted_at, journal_kind
                    """).params(id, id).query(Journal.class).list();
            var refunds = partialRefunds(id);
            var displayRefunds = order.gateway() == Gateway.CASHFREE ? refunds.stream()
                    .map(refund -> new Refund(refund.id(), refund.requestKey(), refund.amountPaise(), refund.state(),
                            displayProviderId(order, refund.providerId()), refund.createdAt(), refund.completedAt()))
                    .toList() : refunds;
            String receipt = order.paidAt() == null ? null : (gateway.testMode() ? "TW-TEST-" : "TW-") + id.toString().substring(0, 8);
            return new Details(order.summary(), events, journals, receipt, null, displayRefunds, remaining(order, refunds), displayProviderId(order, order.providerPaymentId()));
        });
    }

    Details create(UUID merchant, UUID key, String reference, long amount, PaymentLinkWhatsApp.Recipient recipient) {
        return create(merchant, key, reference, amount, recipient, Gateway.RAZORPAY);
    }

    Details create(UUID merchant, UUID key, String reference, long amount, PaymentLinkWhatsApp.Recipient recipient, Gateway provider) {
        gateway.requireMerchant(merchant);
        requireEnabled(provider);
        if (reference == null || reference.isBlank() || reference.strip().length() > 100
                || reference.codePoints().anyMatch(Character::isISOControl) || amount < 100 || amount > 10_000_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter an order reference and an amount from ₹1 to ₹1,00,000");
        }
        String normalized = reference.strip();

        UUID id = tx.execute(status -> {
            UUID newId = UUID.randomUUID();
            if (jdbc.sql("""
                    INSERT INTO demo_link_orders (id, merchant_id, idempotency_key, order_reference, amount_paise, mode, gateway, state)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'LINK_PENDING') ON CONFLICT DO NOTHING
                    """).params(newId, merchant, key, normalized, amount, gateway.mode().name(), provider.name()).update() == 1) {
                event(newId, "ORDER_CREATED");
                return newId;
            }
            Order existing = jdbc.sql("""
                    SELECT * FROM demo_link_orders WHERE merchant_id = ? AND mode = ? AND (idempotency_key = ? OR order_reference = ?)
                    ORDER BY CASE WHEN idempotency_key = ? THEN 0 ELSE 1 END LIMIT 1
                    """).params(merchant, gateway.mode().name(), key, normalized, key).query(Order.class).single();
            if (!existing.orderReference().equals(normalized) || existing.amountPaise() != amount || existing.gateway() != provider) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "This request or order reference already has different details");
            }
            return existing.id();
        });
        ensureLink(owned(merchant, id, false));
        Details order = details(merchant, id);
        if (recipient == null || order.order().checkoutUrl() == null) return order;
        return new Details(order.order(), order.timeline(), order.ledger(), order.receiptNumber(), recipient.shareUrl(order.order()), order.refunds(), order.refundablePaise(), order.providerPaymentId());
    }

    Details synchronize(UUID merchant, UUID id) {
        Order order = owned(merchant, id, false);
        requireEnabled(order.gateway());
        refreshFromProvider(order);
        for (Refund refund : partialRefunds(id)) {
            if (refund.state() == RefundState.PENDING) {
                JsonNode update = order.gateway() == Gateway.CASHFREE
                        ? cashfree.getRefund(order.providerOrderId(), refund.id())
                        : gateway.refund(order.providerPaymentId(), refund.providerId());
                tx.executeWithoutResult(status -> applyPartialRefund(owned(merchant, id, true), update));
            }
        }
        return details(merchant, id);
    }

    private void refreshFromProvider(Order order) {
        if (order.providerLinkId() == null) {
            ensureLink(order);
        } else if (order.state().unpaid()) {
            if (order.gateway() == Gateway.CASHFREE) {
                var snapshot = cashfree.observe(providerReference(order.id()));
                tx.executeWithoutResult(status -> applyLink(owned(order.merchantId(), order.id(), true),
                        snapshot.link(), snapshot.payment()));
                return;
            }
            JsonNode link = gateway.link(order.providerLinkId());
            String providerOrderId = link.path("order_id").asText("");
            JsonNode payment = null;
            if (!providerOrderId.isBlank()) {
                JsonNode payments = gateway.payments(providerOrderId);
                if (!payments.isArray()) throw RazorpayGateway.providerUnavailable();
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
        if (!gateway.enabled() && !cashfreeEnabled()) return;
        List<Order> candidates = jdbc.sql("""
                SELECT * FROM demo_link_orders WHERE mode = ? AND provider_link_id IS NOT NULL
                  AND ((gateway = 'RAZORPAY' AND ?) OR (gateway = 'CASHFREE' AND ?))
                  AND created_at > now() - interval '1 day'
                  AND (state IN ('AWAITING_PAYMENT', 'FAILED')
                       OR (state = 'REFUND_PENDING' AND provider_refund_id IS NOT NULL))
                  AND (last_provider_check_at IS NULL OR last_provider_check_at < now() - interval '45 seconds')
                ORDER BY last_provider_check_at NULLS FIRST, created_at LIMIT 2
                """).params(gateway.mode().name(), gateway.enabled(), cashfreeEnabled()).query(Order.class).list();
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
                LOG.warn("Gateway status refresh for order {} returned {}", order.id(), failure.getStatusCode());
            }
        }
    }

    Details refund(UUID merchant, UUID id) {
        Order requested = owned(merchant, id, false);
        if (requested.gateway() == Gateway.CASHFREE) {
            return partialRefund(merchant, id, id, requested.amountPaise());
        }
        gateway.requireEnabled();
        Order order = tx.execute(status -> {
            Order locked = owned(merchant, id, true);
            return switch (locked.state()) {
                case REFUNDED, REFUND_FAILED, REFUND_UNAVAILABLE, SIMULATED_REFUND -> null;
                case REFUND_PENDING -> locked.providerRefundId() == null ? locked : null;
                case PAID -> {
                    if (remaining(locked, partialRefunds(id)) != locked.amountPaise()) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Use the remaining refundable amount");
                    }
                    transition(locked, State.REFUND_PENDING);
                    yield locked;
                }
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a paid order can be refunded");
            };
        });
        if (order == null) return details(merchant, id);
        try {
            JsonNode result = gateway.refund(order.providerPaymentId(), order.amountPaise(), order.id().toString());
            tx.executeWithoutResult(status -> applyRefund(owned(merchant, id, true), result));
        } catch (RazorpayGateway.RefundRejected rejected) {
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
        requireTestMode();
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
        requireTestMode();
        tx.executeWithoutResult(status -> {
            Order order = owned(merchant, id, true);
            if (order.state() != State.PAID || remaining(order, partialRefunds(id)) != order.amountPaise()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a paid test order with its full balance can simulate settlement");
            }
            if (order.simulatedSettlementAt() != null) return;
            jdbc.sql("UPDATE demo_link_orders SET simulated_settlement_at = now() WHERE id = ?").param(id).update();
            journal(order, "SIMULATED_SETTLEMENT", "Demo cash", clearingAccount(order));
            event(id, "SIMULATED_SETTLEMENT");
        });
        return details(merchant, id);
    }

    private void requireTestMode() {
        if (!gateway.testMode()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Simulations are available only in Test Mode");
        }
    }

    void acceptEvent(String eventId, JsonNode body) {
        tx.executeWithoutResult(status -> {
            if (jdbc.sql("INSERT INTO demo_link_webhook_inbox (mode, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING")
                    .params(gateway.mode().name(), eventId).update() == 0) return;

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
                    jdbc.sql("SELECT * FROM demo_link_orders WHERE id = ? AND mode = ? AND gateway = 'RAZORPAY' FOR UPDATE").params(id, gateway.mode().name())
                            .query(Order.class).optional().ifPresent(order -> applyLink(order, link, payment));
                }
                case "payment.failed" -> {
                    String orderId = payment.path("order_id").asText("");
                    if (orderId.isBlank()) return;
                    jdbc.sql("SELECT * FROM demo_link_orders WHERE provider_order_id = ? AND mode = ? AND gateway = 'RAZORPAY' FOR UPDATE").params(orderId, gateway.mode().name())
                            .query(Order.class).optional().ifPresent(order -> failedAttempt(order, payment));
                }
                case "refund.created", "refund.processed", "refund.failed" -> {
                    jdbc.sql("SELECT * FROM demo_link_orders WHERE provider_payment_id = ? AND mode = ? AND gateway = 'RAZORPAY' FOR UPDATE")
                            .params(refund.path("payment_id").asText(), gateway.mode().name())
                            .query(Order.class).optional().ifPresent(order -> {
                                if (!applyPartialRefund(order, refund) && partialRefunds(order.id()).stream().noneMatch(Refund::reservesFunds)) {
                                    applyRefund(order, refund);
                                }
                            });
                }
                default -> { }
            }
        });
    }

    void acceptCashfreeEvent(String eventId, JsonNode body) {
        JsonNode data = body.path("data");
        switch (body.path("type").asText()) {
            case "PAYMENT_LINK_EVENT" -> {
                String reference = data.path("link_id").asText("");
                if (!reference.matches("tw_[0-9a-f]{32}")) return;
                UUID id = UUID.fromString(reference.substring(3).replaceFirst(
                        "(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
                var existing = jdbc.sql("SELECT * FROM demo_link_orders WHERE id = ? AND mode = 'TEST' AND gateway = 'CASHFREE'")
                        .param(id).query(Order.class).optional();
                if (existing.isEmpty() || !existing.get().state().unpaid() || cashfreeEventReceived(eventId)) return;
                var snapshot = cashfree.observe(reference);
                tx.executeWithoutResult(transaction -> {
                    if (!recordCashfreeEvent(eventId)) return;
                    applyLink(owned(existing.get().merchantId(), id, true), snapshot.link(), snapshot.payment());
                });
            }
            case "REFUND_STATUS_WEBHOOK" -> {
                JsonNode refund = data.path("refund");
                if (!refund.isObject()) return;
                tx.executeWithoutResult(transaction -> {
                    if (!recordCashfreeEvent(eventId)) return;
                    jdbc.sql("""
                            SELECT * FROM demo_link_orders WHERE provider_order_id = ? AND mode = 'TEST'
                              AND gateway = 'CASHFREE' FOR UPDATE
                            """).param(cashfree.orderKey(refund)).query(Order.class).optional()
                            .ifPresent(order -> applyPartialRefund(order, cashfree.normalizeRefund(refund)));
                });
            }
            default -> { }
        }
    }

    private boolean cashfreeEventReceived(String eventId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM demo_link_webhook_inbox
                               WHERE mode = 'TEST' AND gateway = 'CASHFREE' AND event_id = ?)
                """).param(eventId).query(Boolean.class).single();
    }

    private boolean recordCashfreeEvent(String eventId) {
        return jdbc.sql("""
                INSERT INTO demo_link_webhook_inbox(mode, gateway, event_id) VALUES ('TEST', 'CASHFREE', ?)
                ON CONFLICT DO NOTHING
                """).param(eventId).update() == 1;
    }

    private void ensureLink(Order order) {
        if (order.providerLinkId() != null) return;
        String reference = providerReference(order.id());
        JsonNode existing = findLink(order, reference);
        if (existing == null) {
            try {
                existing = order.gateway() == Gateway.CASHFREE
                        ? cashfree.createLink(reference, order.orderReference(), order.amountPaise(), order.id())
                        : gateway.createLink(reference, order.orderReference(), order.amountPaise());
            } catch (ResponseStatusException ambiguous) {
                existing = findLink(order, reference);
                if (existing == null) throw ambiguous;
            }
        }
        JsonNode link = existing;
        tx.executeWithoutResult(status -> applyLink(owned(order.merchantId(), order.id(), true), link, null));
    }

    private void applyLink(Order order, JsonNode link, JsonNode payment) {
        String linkId = validateProviderId(order, link.path("id").asText(), "plink_");
        if (!providerReference(order.id()).equals(link.path("reference_id").asText())
                || order.amountPaise() != link.path("amount").asLong(-1)
                || !"INR".equals(link.path("currency").asText())
                || (order.providerLinkId() != null && !linkId.equals(order.providerLinkId()))) {
            throw RazorpayGateway.providerUnavailable();
        }
        String checkout = link.path("short_url").asText(order.checkoutUrl());
        requireCheckoutUrl(order, checkout);
        String providerOrderId = link.path("order_id").asText("");
        if (providerOrderId.isBlank() && payment != null) providerOrderId = payment.path("order_id").asText("");
        if (!providerOrderId.isBlank()) {
            validateProviderId(order, providerOrderId, "order_");
            if (order.providerOrderId() != null && !providerOrderId.equals(order.providerOrderId())) {
                throw RazorpayGateway.providerUnavailable();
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
        String paymentId = validateProviderId(order, payment.path("id").asText(), "pay_");
        if (providerOrderId.isBlank() || !providerOrderId.equals(payment.path("order_id").asText())
                || payment.path("amount").asLong(-1) != order.amountPaise()
                || !"INR".equals(payment.path("currency").asText())) {
            throw RazorpayGateway.providerUnavailable();
        }
        if (order.paidAt() != null) {
            if (!paymentId.equals(order.providerPaymentId())) throw RazorpayGateway.providerUnavailable();
            return;
        }
        jdbc.sql("UPDATE demo_link_orders SET provider_payment_id = ?, paid_at = now() WHERE id = ?")
                .params(paymentId, order.id()).update();
        transition(order, State.PAID);
        journal(order, "PAYMENT", clearingAccount(order), proceedsAccount());
    }

    private void failedAttempt(Order order, JsonNode payment) {
        if (order.state().unpaid() && payment.path("amount").asLong(-1) == order.amountPaise()
                && "INR".equals(payment.path("currency").asText())) {
            transition(order, State.FAILED);
        }
    }

    private List<Refund> partialRefunds(UUID orderId) {
        return jdbc.sql("SELECT * FROM demo_link_refunds WHERE order_id = ? ORDER BY created_at, id")
                .param(orderId).query(Refund.class).list();
    }

    private long remaining(Order order, List<Refund> refunds) {
        if (order.state() != State.PAID) return 0;
        return order.amountPaise() - refunds.stream().filter(Refund::reservesFunds).mapToLong(Refund::amountPaise).sum();
    }

    Details partialRefund(UUID merchant, UUID orderId, UUID key, long amount) {
        requireEnabled(owned(merchant, orderId, false).gateway());
        if (amount < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a refund amount in paise");
        Refund refund = tx.execute(status -> {
            Order order = owned(merchant, orderId, true);
            var refunds = partialRefunds(orderId);
            var existing = refunds.stream().filter(row -> row.requestKey().equals(key)).findFirst();
            if (existing.isPresent()) {
                if (existing.get().amountPaise() != amount) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Use the same amount when retrying a refund");
                }
                return existing.get();
            }
            if (amount > remaining(order, refunds)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Refund exceeds the available balance");
            }
            UUID id = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO demo_link_refunds(id, order_id, request_key, amount_paise, state)
                    VALUES (?, ?, ?, ?, 'SUBMITTING')
                    """).params(id, orderId, key, amount).update();
            event(orderId, "PARTIAL_REFUND_REQUESTED");
            return new Refund(id, key, amount, RefundState.SUBMITTING, null, null, null);
        });
        if (refund.state() == RefundState.SUBMITTING) {
            try {
                var order = owned(merchant, orderId, false);
                JsonNode update = order.gateway() == Gateway.CASHFREE
                        ? cashfree.createRefund(order.providerOrderId(), amount, refund.id())
                        : gateway.partialRefund(order.providerPaymentId(), amount, refund.id());
                tx.executeWithoutResult(status -> {
                    if (!applyPartialRefund(owned(merchant, orderId, true), update)) throw RazorpayGateway.providerUnavailable();
                });
            } catch (RazorpayGateway.RefundRejected | CashfreeGateway.RefundRejected rejected) {
                tx.executeWithoutResult(status -> {
                    owned(merchant, orderId, true);
                    jdbc.sql("""
                            UPDATE demo_link_refunds SET state = 'REJECTED', completed_at = now()
                            WHERE id = ? AND state = 'SUBMITTING'
                            """).param(refund.id()).update();
                });
            }
        }
        return details(merchant, orderId);
    }

    Details simulatePartialRefund(UUID merchant, UUID orderId, UUID refundId) {
        requireTestMode();
        tx.executeWithoutResult(status -> {
            Order order = owned(merchant, orderId, true);
            var refunds = partialRefunds(orderId);
            Refund refund = refunds.stream().filter(row -> row.id().equals(refundId)).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Refund not found"));
            if (refund.state() == RefundState.SIMULATED) return;
            if (refund.state() != RefundState.REJECTED || refund.amountPaise() > remaining(order, refunds)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "This refund cannot be simulated");
            }
            completePartialRefund(order, refund, null, RefundState.SIMULATED);
        });
        return details(merchant, orderId);
    }

    private boolean applyPartialRefund(Order order, JsonNode update) {
        String id = update.path("id").asText("");
        String receipt = update.path("receipt").asText("");
        Refund match = partialRefunds(order.id()).stream()
                .filter(row -> id.equals(row.providerId()) || receipt.equals(row.id().toString())).findFirst().orElse(null);
        if (match == null) return false;
        if (!order.providerPaymentId().equals(update.path("payment_id").asText())
                || (order.gateway() == Gateway.CASHFREE && !order.providerOrderId().equals(update.path("order_id").asText()))
                || update.path("amount").asLong(-1) != match.amountPaise()
                || !"INR".equals(update.path("currency").asText())
                || (match.providerId() != null && !match.providerId().equals(id))) {
            throw RazorpayGateway.providerUnavailable();
        }
        validateProviderId(order, id, "rfnd_");
        if (match.state() != RefundState.SUBMITTING && match.state() != RefundState.PENDING) return true;
        var next = switch (update.path("status").asText()) {
            case "processed" -> RefundState.PROCESSED;
            case "pending" -> RefundState.PENDING;
            case "failed" -> RefundState.FAILED;
            default -> throw RazorpayGateway.providerUnavailable();
        };
        completePartialRefund(order, match, id, next);
        return true;
    }

    private void completePartialRefund(Order order, Refund refund, String providerId, RefundState state) {
        jdbc.sql("""
                UPDATE demo_link_refunds SET provider_id = ?, state = ?,
                    completed_at = CASE WHEN ? = 'PENDING' THEN NULL ELSE now() END
                WHERE id = ?
                """).params(providerId, state.name(), state.name(), refund.id()).update();
        if (state != RefundState.PROCESSED && state != RefundState.SIMULATED) return;
        jdbc.sql("""
                INSERT INTO demo_link_refund_journals(refund_id, amount_paise, debit_account, credit_account)
                VALUES (?, ?, ?, ?)
                """).params(refund.id(), refund.amountPaise(), proceedsAccount(),
                    order.simulatedSettlementAt() == null ? clearingAccount(order) : "Demo cash").update();
        event(order.id(), state == RefundState.SIMULATED ? "PARTIAL_REFUND_SIMULATED" : "PARTIAL_REFUND_PROCESSED");
        long confirmed = partialRefunds(order.id()).stream().filter(row -> row.state() == RefundState.PROCESSED)
                .mapToLong(Refund::amountPaise).sum();
        if (confirmed == order.amountPaise()) {
            jdbc.sql("UPDATE demo_link_orders SET refunded_at = now() WHERE id = ?").param(order.id()).update();
            transition(order, State.REFUNDED);
        }
    }

    private void applyRefund(Order order, JsonNode refund) {
        if (order.paidAt() == null || order.state() == State.REFUNDED || order.state() == State.REFUND_FAILED) return;
        if (!order.providerPaymentId().equals(refund.path("payment_id").asText())
                || order.amountPaise() != refund.path("amount").asLong(-1)) return;
        String refundId = RazorpayGateway.providerId(refund.path("id").asText(), "rfnd_");
        if (order.providerRefundId() != null && !order.providerRefundId().equals(refundId)) return;
        State next = switch (refund.path("status").asText()) {
            case "processed" -> State.REFUNDED;
            case "failed" -> State.REFUND_FAILED;
            case "pending" -> State.REFUND_PENDING;
            default -> throw RazorpayGateway.providerUnavailable();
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
        journal(order, "REFUND", proceedsAccount(),
                order.simulatedSettlementAt() == null ? clearingAccount(order) : "Demo cash");
    }

    boolean cashfreeEnabled() {
        return gateway.testMode() && cashfree.enabled();
    }

    void requireCashfree() {
        requireEnabled(Gateway.CASHFREE);
    }

    private void requireEnabled(Gateway provider) {
        if (provider == Gateway.RAZORPAY) {
            gateway.requireEnabled();
        } else {
            requireTestMode();
            cashfree.requireEnabled();
        }
    }

    private JsonNode findLink(Order order, String reference) {
        return order.gateway() == Gateway.CASHFREE ? cashfree.findLink(reference) : gateway.findLink(reference);
    }

    private static String validateProviderId(Order order, String value, String prefix) {
        return order.gateway() == Gateway.CASHFREE
                ? CashfreeGateway.validateProviderId(value, prefix) : RazorpayGateway.providerId(value, prefix);
    }

    private static String displayProviderId(Order order, String id) {
        return id != null && order.gateway() == Gateway.CASHFREE ? id.substring(4) : id;
    }

    private String clearingAccount(Order order) {
        if (order.gateway() == Gateway.CASHFREE) return "Cashfree test clearing";
        return gateway.testMode() ? "Test gateway clearing" : "Razorpay clearing";
    }

    private String proceedsAccount() {
        return gateway.testMode() ? "Demo merchant proceeds" : "Merchant proceeds";
    }

    private Order owned(UUID merchant, UUID id, boolean lock) {
        gateway.requireMerchant(merchant);
        return jdbc.sql("SELECT * FROM demo_link_orders WHERE id = ? AND merchant_id = ? AND mode = ?" + (lock ? " FOR UPDATE" : ""))
                .params(id, merchant, gateway.mode().name()).query(Order.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment link order not found"));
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

    private static void requireCheckoutUrl(Order order, String value) {
        URI url;
        try {
            url = URI.create(value == null ? "" : value);
        } catch (IllegalArgumentException invalid) {
            throw RazorpayGateway.providerUnavailable();
        }
        String host = url.getHost();
        boolean allowed = order.gateway() == Gateway.CASHFREE ? "payments-test.cashfree.com".equals(host)
                : host != null && (host.equals("rzp.io") || host.endsWith(".razorpay.com"));
        if (!"https".equals(url.getScheme()) || url.getUserInfo() != null || url.getPort() != -1 || !allowed) {
            throw RazorpayGateway.providerUnavailable();
        }
    }
}
