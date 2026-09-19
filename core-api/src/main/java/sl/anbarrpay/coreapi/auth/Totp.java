package sl.anbarrpay.coreapi.auth;

import java.nio.ByteBuffer;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * RFC 6238 TOTP (docs/authentication.md §4: 30 s window, SHA-1, 6 digits —
 * the defaults every authenticator app uses). Secrets are generated here and
 * stored encrypted at rest by the persistence layer when it lands; this class
 * is pure so verification logic is unit-testable.
 */
public final class Totp {

    private static final int SECRET_BYTES = 20; // 160-bit secret per RFC 4226
    private static final long STEP_SECONDS = 30;
    private static final int DIGITS = 6;
    private static final String BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private static final SecureRandom RANDOM = new SecureRandom();

    private Totp() {}

    /** Generates a random secret, Base32-encoded (authenticator-app format). */
    public static String generateSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        RANDOM.nextBytes(bytes);
        return base32Encode(bytes);
    }

    /**
     * Verifies a 6-digit code against the secret at the given time, allowing
     * ±1 time step of clock drift (RFC 6238 §5.2). Constant-time comparison.
     */
    public static boolean verify(String base32Secret, String code, Instant now) {
        if (code == null || !code.matches("\\d{6}") || base32Secret == null || base32Secret.isBlank()) {
            return false;
        }
        byte[] key = base32Decode(base32Secret);
        long step = now.getEpochSecond() / STEP_SECONDS;
        // ±1 step drift: previous, current, next window.
        for (long candidate = step - 1; candidate <= step + 1; candidate++) {
            if (constantTimeEquals(hotp(key, candidate), code)) {
                return true;
            }
        }
        return false;
    }

    public static boolean verify(String base32Secret, String code) {
        return verify(base32Secret, code, Instant.now());
    }

    /**
     * The otpauth:// URI users scan into their authenticator app. Label per
     * the KeyUriFormat convention: {@code otpauth://totp/Issuer:account} —
     * both the issuer prefix and the account name are percent-encoded, as
     * most authenticator clients re-decode the full label component.
     */
    public static String provisioningUri(String base32Secret, String accountName, String issuer) {
        return "otpauth://totp/" + urlEncode(issuer) + "%3A" + urlEncode(accountName)
            + "?secret=" + base32Secret
            + "&issuer=" + urlEncode(issuer)
            + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
    }

    // ---- RFC 4226 HOTP -----------------------------------------------------

    private static String hotp(byte[] key, long counter) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array());
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                | ((hash[offset + 1] & 0xFF) << 16)
                | ((hash[offset + 2] & 0xFF) << 8)
                | (hash[offset + 3] & 0xFF);
            int modulus = (int) Math.pow(10, DIGITS);
            return String.format("%0" + DIGITS + "d", binary % modulus);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("TOTP computation unavailable", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < a.length(); i++) {
            result |= a.charAt(i) ^ b.charAt(i);
        }
        return result == 0;
    }

    // ---- Base32 (RFC 4648, no padding) -------------------------------------

    static String base32Encode(byte[] data) {
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                out.append(BASE32_ALPHABET.charAt((buffer >> (bitsLeft - 5)) & 0x1F));
                bitsLeft -= 5;
            }
        }
        if (bitsLeft > 0) {
            out.append(BASE32_ALPHABET.charAt((buffer << (5 - bitsLeft)) & 0x1F));
        }
        return out.toString();
    }

    static byte[] base32Decode(String input) {
        String clean = input.trim().replace("=", "").toUpperCase();
        byte[] out = new byte[clean.length() * 5 / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int index = 0;
        for (char c : clean.toCharArray()) {
            int value = BASE32_ALPHABET.indexOf(c);
            if (value < 0) {
                throw new IllegalArgumentException("Invalid Base32 character");
            }
            buffer = (buffer << 5) | value;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out[index++] = (byte) (buffer >> (bitsLeft - 8));
                bitsLeft -= 8;
            }
        }
        return out;
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
