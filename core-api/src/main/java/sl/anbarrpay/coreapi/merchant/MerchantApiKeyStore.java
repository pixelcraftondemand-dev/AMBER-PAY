package sl.anbarrpay.coreapi.merchant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.api.SecurityProperties;

/**
 * Server-to-server merchant API key authentication (docs/authorization.md,
 * schema.md `app.merchants.api_key_hash`). Every merchant API request
 * (checkout creation today) must present `X-API-Key: <key>`; the key is
 * matched against the deployment-injected set by constant-time SHA-256
 * digest comparison, and the resulting merchant is bound to the checkout so
 * only the OWNING merchant can later confirm/cancel/refund it.
 *
 * HARD RULE — fail closed: with no keys configured, every merchant API
 * request is rejected (401). Configuration can never degrade into
 * "authentication disabled".
 *
 * Production boundary (Phase 3/9): keys live in `app.merchants` (hashed,
 * revocable, rotatable, audited, rate-limited); this static map is the
 * bootstrap tier and production injects it from the secrets manager.
 */
@Service
public class MerchantApiKeyStore {

    private static final int MIN_KEY_LENGTH = 16;

    private final Map<String, String> keysById;

    public record MerchantPrincipal(String keyId) {}

    public MerchantApiKeyStore(SecurityProperties security) {
        this.keysById = security.getMerchantApiKeys() == null ? Map.of() : security.getMerchantApiKeys();
    }

    /** True when at least one key is configured (startup sanity check). */
    public boolean anyConfigured() {
        return !keysById.isEmpty();
    }

    /**
     * Validates the presented API key. Throws 401 with an identical generic
     * message for missing, unknown, or malformed keys (no enumeration
     * oracle). Constant-time digest comparison; iterates all configured keys
     * so per-key timing is uniform.
     */
    public MerchantPrincipal requireMerchant(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.length() < MIN_KEY_LENGTH) {
            return reject();
        }
        byte[] presented = sha256(apiKey);
        for (Map.Entry<String, String> entry : keysById.entrySet()) {
            if (MessageDigest.isEqual(presented, sha256(entry.getValue()))) {
                return new MerchantPrincipal(entry.getKey());
            }
        }
        return reject();
    }

    private static MerchantPrincipal reject() {
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Valid API key is required.");
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM without SHA-256", e);
        }
    }
}
