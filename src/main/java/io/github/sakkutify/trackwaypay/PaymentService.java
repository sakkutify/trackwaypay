package io.github.sakkutify.trackwaypay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class PaymentService {
    private final JdbcClient jdbc;

    PaymentService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    enum Status { AUTHORIZED, DECLINED, CAPTURED, CANCELLED, SETTLED, REFUNDED }
    enum Outcome { APPROVE, DECLINE, TIMEOUT_AFTER_AUTHORIZATION }

    record Payment(UUID id, String orderReference, long amountPaise, Status status) {}
    record PaymentSummary(UUID id, String orderReference, long amountPaise, Status status, OffsetDateTime createdAt) {}
    record Event(Status status, OffsetDateTime at) {}
    record Posting(String account, String side, long amountPaise, String journalKind) {}
    record PaymentDetails(Payment payment, List<Event> timeline, List<Posting> ledger) {}
    record WriteResult(Payment payment, boolean replayed) {}
    private record SavedRequest(String fingerprint, UUID paymentId, Status status) {}

    @Transactional
    public WriteResult authorize(UUID merchantId, String key, String orderReference, long amountPaise, Outcome outcome) {
        String fingerprint = fingerprint(amountPaise + "\n" + outcome.name() + "\n" + orderReference);
        return idempotently(merchantId, "authorize", key, fingerprint, () -> {
            UUID id = UUID.randomUUID();
            Status status = outcome == Outcome.DECLINE ? Status.DECLINED : Status.AUTHORIZED;
            jdbc.sql("""
                    INSERT INTO payments (id, merchant_id, order_reference, amount_paise, status)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(id, merchantId, orderReference, amountPaise, status.name()).update();
            recordEvent(id, status);
            return new Payment(id, orderReference, amountPaise, status);
        });
    }

    @Transactional
    public WriteResult capture(UUID merchantId, String key, UUID paymentId) {
        return idempotently(merchantId, "capture", key, fingerprint(paymentId.toString()), () -> {
            Payment payment = loadPayment(merchantId, paymentId, true);
            if (payment.status() != Status.AUTHORIZED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Payment must be authorized to capture");
            }
            postJournal(payment, "CAPTURE", "PROCESSOR_RECEIVABLE", "MERCHANT_PAYABLE");
            jdbc.sql("INSERT INTO settlement_outbox (event_id, payment_id) VALUES (?, ?)")
                    .params(UUID.randomUUID(), paymentId).update();
            return transition(payment, Status.CAPTURED);
        });
    }

    @Transactional
    public WriteResult cancel(UUID merchantId, String key, UUID paymentId) {
        return idempotently(merchantId, "cancel", key, fingerprint(paymentId.toString()), () -> {
            Payment payment = loadPayment(merchantId, paymentId, true);
            if (payment.status() != Status.AUTHORIZED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Only an authorization can be cancelled");
            }
            return transition(payment, Status.CANCELLED);
        });
    }

    @Transactional
    public WriteResult refund(UUID merchantId, String key, UUID paymentId) {
        return idempotently(merchantId, "refund", key, fingerprint(paymentId.toString()), () -> {
            Payment payment = loadPayment(merchantId, paymentId, true);
            switch (payment.status()) {
                case CAPTURED -> postJournal(payment, "REFUND", "MERCHANT_PAYABLE", "PROCESSOR_RECEIVABLE");
                case SETTLED -> postJournal(payment, "REFUND", "MERCHANT_RECOVERY_RECEIVABLE", "REFUND_DISBURSEMENT");
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Payment must be captured or settled to refund");
            }
            return transition(payment, Status.REFUNDED);
        });
    }

    @Transactional
    public void settle(UUID eventId, UUID paymentId) {
        int claimed = jdbc.sql("""
                INSERT INTO processed_settlement_events (event_id) VALUES (?)
                ON CONFLICT (event_id) DO NOTHING
                """).param(eventId).update();
        if (claimed == 0) {
            return;
        }
        Payment payment = loadPayment(null, paymentId, true);
        if (payment.status() == Status.CAPTURED) {
            postJournal(payment, "SETTLEMENT", "MERCHANT_PAYABLE", "PROCESSOR_RECEIVABLE");
            transition(payment, Status.SETTLED);
        }
    }

    private Payment transition(Payment payment, Status status) {
        jdbc.sql("UPDATE payments SET status = ? WHERE id = ?").params(status.name(), payment.id()).update();
        recordEvent(payment.id(), status);
        return new Payment(payment.id(), payment.orderReference(), payment.amountPaise(), status);
    }

    private void postJournal(Payment payment, String kind, String debit, String credit) {
        jdbc.sql("""
                INSERT INTO ledger_journals (payment_id, kind, amount_paise, debit_account, credit_account)
                VALUES (?, ?, ?, ?, ?)
                """).params(payment.id(), kind, payment.amountPaise(), debit, credit).update();
    }

    @Transactional(readOnly = true)
    public List<PaymentSummary> list(UUID merchantId) {
        return jdbc.sql("""
                SELECT id, order_reference, amount_paise, status, created_at
                FROM payments WHERE merchant_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 100
                """).param(merchantId).query((row, index) -> new PaymentSummary(
                row.getObject("id", UUID.class), row.getString("order_reference"), row.getLong("amount_paise"),
                Status.valueOf(row.getString("status")), row.getObject("created_at", OffsetDateTime.class)))
                .list();
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaymentDetails details(UUID merchantId, UUID paymentId) {
        Payment payment = loadPayment(merchantId, paymentId, false);
        List<Event> events = jdbc.sql("""
                SELECT status, created_at FROM payment_events WHERE payment_id = ? ORDER BY id
                """).param(paymentId).query((row, index) ->
                new Event(Status.valueOf(row.getString("status")),
                        row.getObject("created_at", OffsetDateTime.class))).list();
        List<Posting> ledger = jdbc.sql("""
                SELECT debit_account, credit_account, amount_paise, kind
                FROM ledger_journals WHERE payment_id = ?
                ORDER BY CASE kind WHEN 'CAPTURE' THEN 1 WHEN 'SETTLEMENT' THEN 2 ELSE 3 END
                """).param(paymentId).query((row, index) -> {
            long amount = row.getLong("amount_paise");
            String kind = row.getString("kind");
            return List.of(new Posting(row.getString("debit_account"), "DEBIT", amount, kind),
                    new Posting(row.getString("credit_account"), "CREDIT", amount, kind));
        }).list().stream().flatMap(List::stream).toList();
        return new PaymentDetails(payment, events, ledger);
    }

    private WriteResult idempotently(UUID merchantId, String operation, String key, String fingerprint, Supplier<Payment> apply) {
        int inserted = jdbc.sql("""
                INSERT INTO idempotency_requests (merchant_id, operation, request_key, fingerprint) VALUES (?, ?, ?, ?)
                ON CONFLICT (merchant_id, operation, request_key) DO NOTHING
                """).params(merchantId, operation, key, fingerprint).update();
        if (inserted == 0) {
            SavedRequest saved = jdbc.sql("""
                    SELECT fingerprint, payment_id, result_status FROM idempotency_requests
                    WHERE merchant_id = ? AND operation = ? AND request_key = ?
                    """).params(merchantId, operation, key).query((row, index) ->
                    new SavedRequest(row.getString("fingerprint"), row.getObject("payment_id", UUID.class),
                            Status.valueOf(row.getString("result_status")))).single();
            if (!saved.fingerprint().equals(fingerprint)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key already used for another request");
            }
            Payment payment = loadPayment(merchantId, saved.paymentId(), false);
            return new WriteResult(new Payment(payment.id(), payment.orderReference(), payment.amountPaise(),
                    saved.status()), true);
        }

        Payment payment = apply.get();
        jdbc.sql("""
                UPDATE idempotency_requests SET payment_id = ?, result_status = ?
                WHERE merchant_id = ? AND operation = ? AND request_key = ?
                """).params(payment.id(), payment.status().name(), merchantId, operation, key).update();
        return new WriteResult(payment, false);
    }

    private Payment loadPayment(UUID merchantId, UUID id, boolean lock) {
        String sql = "SELECT id, order_reference, amount_paise, status FROM payments WHERE id = ?";
        if (merchantId != null) {
            sql += " AND merchant_id = ?";
        }
        if (lock) {
            sql += " FOR UPDATE";
        }
        JdbcClient.StatementSpec query = jdbc.sql(sql).param(id);
        if (merchantId != null) {
            query.param(merchantId);
        }
        return query.query((row, index) ->
                new Payment(row.getObject("id", UUID.class), row.getString("order_reference"),
                        row.getLong("amount_paise"), Status.valueOf(row.getString("status")))).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found"));
    }

    private void recordEvent(UUID id, Status status) {
        jdbc.sql("INSERT INTO payment_events (payment_id, status) VALUES (?, ?)")
                .params(id, status.name()).update();
    }

    private static String fingerprint(String request) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(request.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
