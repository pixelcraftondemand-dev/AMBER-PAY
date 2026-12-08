package sl.anbarrpay.coreapi.auth;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Issues short-lived, single-use pin_tokens consumed by transaction-confirm
 * endpoints. Mirrors docs/authentication.md §5: TTL 2 min, consumed on use.
 * Durable and stored hashed ({@link AuthState}); consumption is an atomic take,
 * so a token cannot be spent twice even across instances.
 */
@Service
public class PinTokenStore {

    static final Duration PIN_TOKEN_TTL = Duration.ofMinutes(2);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AuthState.Entries<PinToken> tokens;

    record PinToken(String userId, Instant expiresAt) {}

    public PinTokenStore() {
        this(new InMemoryAuthState());
    }

    @Autowired
    public PinTokenStore(AuthState state) {
        this.tokens = state.entries("pin.token", PinToken.class);
    }

    public String issue(String userId) {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String token = "pin-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiresAt = Instant.now().plus(PIN_TOKEN_TTL);
        tokens.put(AuthState.hashKey(token), userId, new PinToken(userId, expiresAt), expiresAt);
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
        PinToken pinToken = tokens.take(AuthState.hashKey(token))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN token is invalid or expired."));
        if (!pinToken.userId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "PIN token does not belong to the authenticated user.");
        }
    }
}
