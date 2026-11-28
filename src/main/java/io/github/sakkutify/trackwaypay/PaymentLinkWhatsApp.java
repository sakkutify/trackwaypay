package io.github.sakkutify.trackwaypay;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class PaymentLinkWhatsApp {
    record Request(String mobile, String customerName, boolean consent) {}
    record Recipient(String mobile, String customerName) {
        String shareUrl(DemoLinkOrders.Summary order) {
            String message = """
                    Hello %s,

                    Your payment link for order %s is ready.
                    Amount due: ₹%s
                    Pay securely: %s

                    Thank you,
                    TrackwayPay""".formatted(customerName, order.orderReference(),
                    BigDecimal.valueOf(order.amountPaise(), 2).toPlainString(), order.checkoutUrl());
            return "https://wa.me/" + mobile.substring(1) + "?text="
                    + URLEncoder.encode(message, StandardCharsets.UTF_8).replace("+", "%20");
        }
    }

    private final RazorpayGateway razorpay;
    private final Set<String> testRecipients;

    PaymentLinkWhatsApp(RazorpayGateway razorpay, @Value("${trackwaypay.whatsapp.test-recipients:}") String testRecipients) {
        this.razorpay = razorpay;
        this.testRecipients = Arrays.stream(testRecipients.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .map(PaymentLinkWhatsApp::normalizeMobile).collect(Collectors.toUnmodifiableSet());
    }

    boolean available() {
        return !razorpay.testMode() || !testRecipients.isEmpty();
    }

    Recipient validate(Request request) {
        if (request == null) return null;
        if (!request.consent()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Customer consent is required");
        }
        String mobile = normalizeMobile(request.mobile());
        if (razorpay.testMode() && !testRecipients.contains(mobile)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This number is not authorized for Test Mode sharing");
        }
        String name = request.customerName() == null ? "" : request.customerName().strip();
        if (name.length() > 80 || name.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a customer name of up to 80 characters on one line");
        }
        return new Recipient(mobile, name.isEmpty() ? "there" : name);
    }

    private static String normalizeMobile(String value) {
        String mobile = value == null ? "" : value.strip().replace(" ", "").replace("-", "");
        if (!mobile.matches("[+][1-9][0-9]{6,14}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use an international mobile number such as +919876543210");
        }
        return mobile;
    }
}
