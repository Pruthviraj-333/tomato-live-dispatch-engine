package com.tomato.live.payment;

import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Verifies {@code X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}
 * using the exact raw request bytes, a replay-protection timestamp window, and
 * constant-time digest comparison.
 */
@Component
public class WebhookSignatureVerifier {

    public static final String SIGNATURE_HEADER = "X-Signature";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final long DEFAULT_TOLERANCE_SECONDS = 300L;

    private final String webhookSecret;
    private final long toleranceSeconds;
    private final Clock clock;

    public WebhookSignatureVerifier(AppProperties properties, Clock clock) {
        AppProperties.Payment payment = properties.payment();
        this.webhookSecret = payment != null && payment.webhookSecret() != null
                ? payment.webhookSecret().trim()
                : "";
        this.toleranceSeconds = (payment != null && payment.toleranceSeconds() > 0)
                ? payment.toleranceSeconds()
                : DEFAULT_TOLERANCE_SECONDS;
        this.clock = clock;
    }

    public long verify(String signatureHeader, byte[] rawBody) {
        if (webhookSecret.isEmpty()) {
            throw new AppException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "WEBHOOK_SECRET_NOT_CONFIGURED",
                    "Payment webhook secret is not configured"
            );
        }

        ParsedSignature parsed = parseHeader(signatureHeader);
        long nowSeconds = clock.instant().getEpochSecond();
        if (Math.abs(nowSeconds - parsed.timestampSeconds()) > toleranceSeconds) {
            throw AppException.unauthorized(
                    "WEBHOOK_TIMESTAMP_EXPIRED",
                    "Webhook signature timestamp is outside the allowed replay window"
            );
        }

        byte[] safeBody = rawBody != null ? rawBody : new byte[0];
        byte[] expectedDigest = computeHmacSha256(webhookSecret, parsed.timestampRaw(), safeBody);

        boolean matched = false;
        for (byte[] candidate : parsed.v1Digests()) {
            if (MessageDigest.isEqual(expectedDigest, candidate)) {
                matched = true;
            }
        }
        if (!matched) {
            throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid webhook signature");
        }
        return parsed.timestampSeconds();
    }

    public static String sign(String secret, long timestampSeconds, byte[] rawBody) {
        String tsRaw = Long.toString(timestampSeconds);
        byte[] digest = computeHmacSha256(secret, tsRaw, rawBody != null ? rawBody : new byte[0]);
        return "t=" + tsRaw + ",v1=" + HexFormat.of().formatHex(digest);
    }

    static byte[] computeHmacSha256(String secret, String timestampRaw, byte[] rawBody) {
        byte[] prefix = (timestampRaw + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signedPayload = new byte[prefix.length + rawBody.length];
        System.arraycopy(prefix, 0, signedPayload, 0, prefix.length);
        System.arraycopy(rawBody, 0, signedPayload, prefix.length, rawBody.length);
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return mac.doFinal(signedPayload);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    static ParsedSignature parseHeader(String header) {
        if (header == null || header.isBlank()) {
            throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Missing X-Signature header");
        }

        String timestampRaw = null;
        long timestampSeconds = 0L;
        boolean hasTimestamp = false;
        List<byte[]> v1Digests = new ArrayList<>();

        String[] parts = header.split(",");
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eqIdx = trimmed.indexOf('=');
            if (eqIdx <= 0 || eqIdx == trimmed.length() - 1) {
                throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Malformed X-Signature header");
            }
            String key = trimmed.substring(0, eqIdx).trim();
            String value = trimmed.substring(eqIdx + 1).trim();

            if ("t".equals(key)) {
                try {
                    timestampSeconds = Long.parseLong(value);
                } catch (NumberFormatException ex) {
                    throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid timestamp in X-Signature");
                }
                if (timestampSeconds <= 0) {
                    throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid timestamp in X-Signature");
                }
                timestampRaw = value;
                hasTimestamp = true;
            } else if ("v1".equals(key)) {
                byte[] digest = decodeHexStrict(value);
                if (digest.length != 32) {
                    throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid v1 digest length");
                }
                v1Digests.add(digest);
            }
        }

        if (!hasTimestamp || v1Digests.isEmpty()) {
            throw AppException.unauthorized(
                    "INVALID_WEBHOOK_SIGNATURE",
                    "X-Signature must contain both t and v1 components"
            );
        }
        return new ParsedSignature(timestampRaw, timestampSeconds, v1Digests);
    }

    private static byte[] decodeHexStrict(String hex) {
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException ex) {
            throw AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid hex encoding in v1 signature");
        }
    }

    record ParsedSignature(String timestampRaw, long timestampSeconds, List<byte[]> v1Digests) {}
}
