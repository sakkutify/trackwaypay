package io.github.sakkutify.trackwaypay;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class WebhookSignature {
    private WebhookSignature() {}

    static String sign(String secret, long timestamp, byte[] body) {
        return HexFormat.of().formatHex(hmac(secret, (timestamp + ".").getBytes(StandardCharsets.US_ASCII), body));
    }

    static boolean matchesRaw(String secret, byte[] body, String signature) {
        return MessageDigest.isEqual(HexFormat.of().formatHex(hmac(secret, new byte[0], body)).getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII));
    }

    static boolean matchesCashfree(String secret, String timestamp, byte[] body, String signature) {
        return MessageDigest.isEqual(
                Base64.getEncoder().encode(hmac(secret, timestamp.getBytes(StandardCharsets.US_ASCII), body)),
                signature.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] hmac(String secret, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(prefix);
            return mac.doFinal(body);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Webhook signing unavailable", failure);
        }
    }

    static boolean matches(String secret, long timestamp, byte[] body, String signature) {
        return MessageDigest.isEqual(sign(secret, timestamp, body).getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII));
    }
}
