package io.github.sakkutify.trackwaypay;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/payments")
class PaymentController {
    private final PaymentService payments;

    private final MerchantRateLimiter rateLimiter;
    private final PaymentUpdates updates;

    PaymentController(PaymentService payments, MerchantRateLimiter rateLimiter, PaymentUpdates updates) {
        this.payments = payments;
        this.rateLimiter = rateLimiter;
        this.updates = updates;
    }

    record AuthorizeRequest(String orderReference, long amountPaise, PaymentService.Outcome outcome) {}

    @PostMapping
    ResponseEntity<PaymentService.Payment> authorize(@AuthenticationPrincipal Jwt jwt,
                                                    @RequestHeader("Idempotency-Key") String key,
                                                    @RequestBody AuthorizeRequest request) {
        if (request.orderReference() == null || request.orderReference().isBlank()
                || request.orderReference().length() > 100 || request.amountPaise() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide an order reference and a positive amount in paise");
        }

        PaymentService.Outcome outcome = request.outcome() == null ? PaymentService.Outcome.APPROVE : request.outcome();
        PaymentService.WriteResult result = payments.authorize(reserveWrite(jwt), validKey(key), request.orderReference(),
                request.amountPaise(), outcome);
        if (!result.replayed() && outcome == PaymentService.Outcome.TIMEOUT_AFTER_AUTHORIZATION) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Simulated timeout. Retry with the same key and body");
        }
        return ResponseEntity.created(URI.create("/api/payments/" + result.payment().id())).body(result.payment());
    }

    @PostMapping("/{id}/capture")
    PaymentService.Payment capture(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                   @RequestHeader("Idempotency-Key") String key) {
        return payments.capture(reserveWrite(jwt), validKey(key), id).payment();
    }

    @PostMapping("/{id}/cancel")
    PaymentService.Payment cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                   @RequestHeader("Idempotency-Key") String key) {
        return payments.cancel(reserveWrite(jwt), validKey(key), id).payment();
    }

    @PostMapping("/{id}/refund")
    PaymentService.Payment refund(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                   @RequestHeader("Idempotency-Key") String key) {
        return payments.refund(reserveWrite(jwt), validKey(key), id).payment();
    }

    @GetMapping
    List<PaymentService.PaymentSummary> list(@AuthenticationPrincipal Jwt jwt) {
        return payments.list(merchantId(jwt));
    }
    @GetMapping("/{id}")
    PaymentService.PaymentDetails details(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return payments.details(merchantId(jwt), id);
    }

    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> stream(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().header("Cache-Control", "no-cache").header("X-Accel-Buffering", "no")
                .body(updates.open(merchantId(jwt), jwt.getExpiresAt()));
    }
    private UUID reserveWrite(Jwt jwt) {
        UUID merchantId = merchantId(jwt);
        rateLimiter.reserve(merchantId);
        return merchantId;
    }

    static UUID merchantId(Jwt jwt) {
        String subject = jwt.getSubject();
        if (subject != null) {
            try {
                UUID id = UUID.fromString(subject);
                if (id.toString().equals(subject)) {
                    return id;
                }
            } catch (IllegalArgumentException ignored) {
                // Reject tokens that cannot identify a merchant.
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Unknown merchant identity");
    }

    private static String validKey(String key) {
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid idempotency key");
        }
        return key;
    }
}
