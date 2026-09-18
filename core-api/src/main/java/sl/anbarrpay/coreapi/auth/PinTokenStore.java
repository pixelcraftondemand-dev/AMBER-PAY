package sl.anbarrpay.coreapi.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Issues short-lived, single-use pin_tokens consumed by transaction-confirm
 * endpoints. Mirrors docs/authentication.md §5: TTL 2 min, consumed on use.
 */
@Service
public class PinTokenStore {

    static final Duration PIN_TOKEN_TTL = Duration.ofMinutes(2);

    private final Map<String, PinToken> tokensByValue = new ConcurrentHashMap<>();

    private record PinToken(String userId, Instant expiresAt) {
        boolean expired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    public String issue(String userId) {
        String token = "pin-" + UUID.randomUUID();
        tokensByValue.put(token, new PinToken(userId, Instant.now().plus(PIN_TOKEN_TTL)));
        return token;
    }

    /**
     * Validates and consumes the pin_token for the given user. Throws 401 for
     * missing/unknown tokens and 403 when the token belongs to another user.
     */
    public void consume(String userId, String token) {
        if (token == null || token.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN verification is required to send funds.");
        }
        PinToken pinToken = tokensByValue.remove(token);
        if (pinToken == null || pinToken.expired()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN token is invalid or expired.");
        }
        if (!pinToken.userId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "PIN token does not belong to the authenticated user.");
        }
    }
}
