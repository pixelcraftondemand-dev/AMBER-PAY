package sl.anbarrpay.coreapi.rails;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies Monime's {@code monime-signature} header (docs.monime.io, webhook HMAC
 * verification): {@code t=<unix seconds>,v1=<base64>} where v1 is
 * HMAC-SHA256(secret, t + "_" + rawBody), base64-encoded. A delivery is rejected when it is
 * more than 5 minutes old or more than 1 minute in the future, so a captured request cannot be
 * replayed later. Comparison is constant-time.
 */
public final class MonimeWebhookVerifier {

    static final long MAX_AGE_SECONDS = 300;
    static final long MAX_SKEW_SECONDS = 60;

    private final byte[] secret;
    private final Clock clock;

    public MonimeWebhookVerifier(String secret, Clock clock) {
        if (secret == null || secret.length() < 32) {
            throw new IllegalStateException("Monime webhook secret must be at least 32 characters.");
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
    }

    public boolean verify(String signatureHeader, String rawBody) {
        if (signatureHeader == null || rawBody == null) return false;
        String timestamp = null;
        String provided = null;
        for (String part : signatureHeader.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if ("t".equals(kv[0])) timestamp = kv[1];
            if ("v1".equals(kv[0])) provided = kv[1];
        }
        if (timestamp == null || provided == null) return false;

        long t;
        try {
            t = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            return false;
        }
        long now = clock.instant().getEpochSecond();
        if (now - t > MAX_AGE_SECONDS || t - now > MAX_SKEW_SECONDS) return false;

        byte[] expected = sign(timestamp, rawBody);
        byte[] actual;
        try {
            actual = Base64.getDecoder().decode(provided);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(expected, actual);
    }

    /** Exposed for tests that need to produce a genuine signature. */
    public byte[] sign(String timestamp, String rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal((timestamp + "_" + rawBody).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}
