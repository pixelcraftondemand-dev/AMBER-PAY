package sl.anbarrpay.coreapi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class TotpTest {

    @Test
    void base32RoundTrips() {
        String secret = Totp.generateSecret();
        assertThat(secret).matches("[A-Z2-7]+");
        // Decode → re-encode yields the same canonical form.
        byte[] decoded = Totp.base32Decode(secret);
        assertThat(Totp.base32Encode(decoded)).isEqualTo(secret);
    }

    @Test
    void generatedCodeVerifiesAtSameInstant() {
        String secret = Totp.generateSecret();
        Instant now = Instant.now();
        // Compute the code for the current step via the same algorithm.
        String code = codeFor(secret, now);
        assertThat(Totp.verify(secret, code, now)).isTrue();
    }

    @Test
    void adjacentStepCodeIsAcceptedWithinDrift() {
        String secret = Totp.generateSecret();
        Instant now = Instant.now();
        String previousStepCode = codeFor(secret, now.minusSeconds(30));
        // ±1 step drift is allowed (RFC 6238 §5.2).
        assertThat(Totp.verify(secret, previousStepCode, now)).isTrue();
    }

    @Test
    void wrongCodeFails() {
        String secret = Totp.generateSecret();
        Instant now = Instant.now();
        assertThat(Totp.verify(secret, "000000", now)).isFalse();
        assertThat(Totp.verify(secret, null, now)).isFalse();
        assertThat(Totp.verify(secret, "abc", now)).isFalse();
        assertThat(Totp.verify(secret, "12345", now)).isFalse(); // wrong length
        assertThat(Totp.verify(secret, "1234567", now)).isFalse();
    }

    @Test
    void provisioningUriCarriesStandardParameters() {
        String uri = Totp.provisioningUri("SECRET234", "user@example.com", "AnbarrPay");
        assertThat(uri).startsWith("otpauth://totp/AnbarrPay%3Auser%40example.com");
        assertThat(uri).contains("secret=SECRET234").contains("issuer=AnbarrPay")
            .contains("digits=6").contains("period=30").contains("algorithm=SHA1");
    }

    @Test
    void invalidBase32IsRejected() {
        assertThatThrownBy(() -> Totp.base32Decode("not!valid"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    // Reference implementation matching the RFC 4226 HOTP core used above.
    private String codeFor(String secret, Instant at) {
        long step = at.getEpochSecond() / 30;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(Totp.base32Decode(secret), "HmacSHA1"));
            byte[] hash = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(step).array());
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24) | ((hash[offset + 1] & 0xFF) << 16)
                | ((hash[offset + 2] & 0xFF) << 8) | (hash[offset + 3] & 0xFF);
            return String.format("%06d", binary % 1_000_000);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
