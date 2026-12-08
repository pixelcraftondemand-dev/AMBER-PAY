package sl.anbarrpay.coreapi.rails;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.api.SecurityProperties;

/**
 * Inbound rail callback authentication (docs/providers-webhooks.md §2.1 —
 * the same HMAC-SHA256 scheme the sandbox provider implements, so test
 * consumers and production consumers share one verification path).
 *
 * Scheme: every callback must present
 *   X-Anbarr-Rail:      <rail id>
 *   X-Anbarr-Event-Id:  <provider event id>
 *   X-Anbarr-Timestamp: unix seconds
 *   X-Anbarr-Signature: hex(HMAC-SHA256(secret, "<timestamp>.<raw body>"))
 * The timestamp is folded into the signature (prevents body/timestamp
 * recombination); freshness is enforced and event ids are replay-cached.
 *
 * HARD RULE — fail closed: a rail with no configured secret has NO valid
 * signature, so every callback for it is rejected (401). An empty secret map
 * can never degrade into "callbacks unauthenticated".
 */
@Service
public class RailCallbackVerifier {

    static final Duration MAX_SKEW = Duration.ofMinutes(5);
    private static final int REPLAY_CACHE_LIMIT = 100_000;

    private final Map<String, String> railSecrets;
    private final Set<String> seenEventIds = ConcurrentHashMap.newKeySet();
    private final Clock clock;

    public RailCallbackVerifier(SecurityProperties security,
            @Value("#{T(java.time.Clock).systemUTC()}") Clock clock) {
        this.railSecrets = security.getRailWebhookSecrets() == null ? Map.of() : security.getRailWebhookSecrets();
        this.clock = clock;
    }

    public record VerifiedCallback(String railId, String eventId) {}

    /**
     * Verifies rail id, signature, timestamp freshness, and replay. Throws
     * 401 with an identical generic message for every failure mode — missing
     * headers, unknown rail, stale timestamp, bad signature, replayed event.
     * Returns 409 on a replayed event id once the signature is proven valid.
     */
    public VerifiedCallback requireVerifiedCallback(
            String railId, String eventId, String timestampHeader, String signatureHeader, String rawBody) {
        if (railId == null || railId.isBlank()
                || eventId == null || eventId.isBlank()
                || timestampHeader == null || timestampHeader.isBlank()
                || signatureHeader == null || signatureHeader.isBlank()
                || rawBody == null) {
            throw reject();
        }
        String normalizedRail = railId.trim().toLowerCase();
        String secret = railSecrets.get(normalizedRail);
        if (secret == null) {
            throw reject();
        }

        Instant timestamp;
        try {
            timestamp = Instant.ofEpochSecond(Long.parseLong(timestampHeader.trim()));
        } catch (NumberFormatException e) {
            throw reject();
        }
        Instant now = clock.instant();
        if (timestamp.isBefore(now.minus(MAX_SKEW)) || timestamp.isAfter(now.plus(MAX_SKEW))) {
            throw reject();
        }

        byte[] expected = hmacSha256(secret, timestampHeader.trim() + "." + rawBody);
        byte[] presented;
        try {
            presented = HexFormat.of().parseHex(signatureHeader.trim().toLowerCase());
        } catch (IllegalArgumentException e) {
            throw reject();
        }
        if (!MessageDigest.isEqual(expected, presented)) {
            throw reject();
        }

        if (!seenEventIds.add(eventId.trim())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Duplicate callback event.");
        }
        if (seenEventIds.size() > REPLAY_CACHE_LIMIT) {
            // Bound memory: in-memory dedupe is the bootstrap tier; Phase 4's
            // persistent event store replaces this set entirely.
            seenEventIds.clear();
        }
        return new VerifiedCallback(normalizedRail, eventId.trim());
    }

    /**
     * Releases an event id whose processing failed with a retryable error
     * (ledger down, wallet not provisioned), so the rail's redelivery of the
     * SAME signed event is processed instead of being refused as a replay.
     */
    public void forget(String eventId) {
        if (eventId != null) {
            seenEventIds.remove(eventId.trim());
        }
    }

    private static ResponseStatusException reject() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Callback verification failed.");
    }

    private static byte[] hmacSha256(String secret, String payload) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            throw new IllegalStateException("JVM without HmacSHA256", e);
        }
    }
}
