package io.github.sakkutify.trackwaypay;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class SettlementReconciliation {
    enum Source { RAZORPAY, CASHFREE, SIMULATOR }
    enum Kind { PAYMENT, REFUND }
    enum Status { MATCHED, AMOUNT_MISMATCH, AWAITING_SETTLEMENT, MISSING_IN_REPORT, MISSING_IN_LEDGER }

    record Report(Source source, LocalDate from, LocalDate until, List<Line> lines) {}
    record Line(Kind kind, String reference, long amountPaise) {}
    record Expected(Kind kind, String reference, long amountPaise, OffsetDateTime bookedAt) {}
    record Finding(Kind kind, String reference, Long ledgerPaise, Long reportPaise, Status status) {}
    private record Key(Kind kind, String reference) {}
    private static final int MAX_LINES = 1000;

    private final JdbcClient jdbc;
    private final RazorpayGateway gateway;

    SettlementReconciliation(JdbcClient jdbc, RazorpayGateway gateway) {
        this.jdbc = jdbc;
        this.gateway = gateway;
    }

    List<Finding> compare(UUID merchant, Report report) {
        gateway.requireMerchant(merchant);
        if (report.source() == null || report.from() == null || report.until() == null || report.lines() == null
                || report.lines().size() > MAX_LINES || !report.from().isBefore(report.until())
                || ChronoUnit.DAYS.between(report.from(), report.until()) > 31
                || report.until().isAfter(LocalDate.now(ZoneOffset.UTC).plusDays(1))) {
            throw invalid("Use a report window of up to 31 days and at most 1,000 rows");
        }
        Map<Key, Line> imported = new LinkedHashMap<>();
        for (Line line : report.lines()) {
            if (line == null || line.kind() == null || line.reference() == null
                    || !line.reference().matches("[A-Za-z0-9_-]{1,80}") || line.amountPaise() < 1) {
                throw invalid("Every row needs a valid kind, reference and positive amount in paise");
            }
            if (imported.putIfAbsent(new Key(line.kind(), line.reference()), line) != null) {
                throw invalid("Duplicate reference and kind in the same report");
            }
        }
        var start = report.from().atStartOfDay().atOffset(ZoneOffset.UTC);
        var cutoff = report.until().atStartOfDay().atOffset(ZoneOffset.UTC);
        var references = imported.isEmpty() ? List.of("") : imported.keySet().stream().map(Key::reference).distinct().toList();
        List<Expected> entries = jdbc.sql("""
                SELECT kind, reference, amount_paise, booked_at FROM (
                """ + (report.source() == Source.SIMULATOR ? SIMULATOR_LEDGER : GATEWAY_LEDGER) + """
                ) entries
                WHERE reference IS NOT NULL AND booked_at < :until
                  AND (booked_at >= :start OR reference IN (:references))
                ORDER BY booked_at, kind, reference LIMIT 1001
                """).param("merchant", merchant).param("mode", gateway.mode().name()).param("gateway", report.source().name()).param("start", start)
                .param("until", cutoff).param("references", references).query(Expected.class).list();
        if (entries.size() > MAX_LINES) throw invalid("Use a shorter window with fewer ledger entries");

        var findings = new ArrayList<Finding>();
        for (Expected entry : entries) {
            Line line = imported.remove(new Key(entry.kind(), entry.reference()));
            if (line == null && entry.bookedAt().isBefore(start)) continue;
            Status status = line == null
                    ? (entry.bookedAt().isAfter(cutoff.minusDays(2)) ? Status.AWAITING_SETTLEMENT : Status.MISSING_IN_REPORT)
                    : (line.amountPaise() == entry.amountPaise() ? Status.MATCHED : Status.AMOUNT_MISMATCH);
            findings.add(new Finding(entry.kind(), entry.reference(), entry.amountPaise(),
                    line == null ? null : line.amountPaise(), status));
        }
        for (Line line : imported.values()) {
            findings.add(new Finding(line.kind(), line.reference(), null, line.amountPaise(), Status.MISSING_IN_LEDGER));
        }
        return findings;
    }

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static final String GATEWAY_LEDGER = """
            SELECT CASE WHEN j.journal_kind = 'PAYMENT' THEN 'PAYMENT' ELSE 'REFUND' END AS kind,
                   CASE WHEN o.gateway = 'CASHFREE' THEN substring(o.provider_payment_id FROM 5)
                        WHEN j.journal_kind = 'PAYMENT' THEN o.provider_payment_id ELSE o.provider_refund_id END AS reference,
                   j.amount_paise, CASE WHEN j.journal_kind = 'REFUND' THEN o.refunded_at ELSE j.posted_at END AS booked_at
            FROM demo_link_journals j JOIN demo_link_orders o ON o.id = j.order_id
            WHERE o.merchant_id = :merchant AND o.mode = :mode AND o.gateway = :gateway
              AND (j.journal_kind = 'PAYMENT' OR (j.journal_kind = 'REFUND' AND o.refunded_at IS NOT NULL))
            UNION ALL
            SELECT 'REFUND', CASE WHEN o.gateway = 'CASHFREE' THEN substring(r.provider_id FROM 5) ELSE r.provider_id END, j.amount_paise, j.posted_at
            FROM demo_link_refund_journals j JOIN demo_link_refunds r ON r.id = j.refund_id
                JOIN demo_link_orders o ON o.id = r.order_id
            WHERE o.merchant_id = :merchant AND o.mode = :mode AND o.gateway = :gateway AND r.state = 'PROCESSED'
            """;

    private static final String SIMULATOR_LEDGER = """
            SELECT CASE WHEN j.kind = 'SETTLEMENT' THEN 'PAYMENT' ELSE 'REFUND' END AS kind,
                   p.id::text AS reference, j.amount_paise, j.created_at AS booked_at
            FROM ledger_journals j JOIN payments p ON p.id = j.payment_id
            WHERE p.merchant_id = :merchant AND :mode = 'TEST' AND j.kind IN ('SETTLEMENT', 'REFUND')
            """;
}
