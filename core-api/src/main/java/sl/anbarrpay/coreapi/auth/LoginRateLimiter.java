package sl.anbarrpay.coreapi.auth;

import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Login rate limiting (docs/authentication.md §2 step 3): progressive
 * backoff after repeated failures per (identifier, IP) — 5 → 10 → 30 min
 * (capped). Every failure increments; success clears. Exceeded limits throw
 * 429 and the controller attaches the numeric Retry-After header; the message
 * never distinguishes per-account from generic throttling.
 *
 * Counters are durable ({@link AuthState}) and updated under a row lock, so a restart or a
 * second instance does not hand an attacker a fresh allowance.
 */
@Service
public class LoginRateLimiter {

    static final int ALLOWED_FAILURES = 5;
    static final Duration BASE_BACKOFF = Duration.ofMinutes(5);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(30);

    record FailureState(int count, Instant lockedUntil) {}

    /** Counters are kept for a day after the last failure. */
    private static final Duration RECORD_TTL = Duration.ofDays(1);

    private final AuthState.Entries<FailureState> failuresByKey;

    public LoginRateLimiter() {
        this(new InMemoryAuthState());
    }

    @Autowired
    public LoginRateLimiter(AuthState state) {
        this.failuresByKey = state.entries("login.failures", FailureState.class);
    }

    private static String key(String identifier, String ip) {
        return (identifier == null ? "?" : identifier.toLowerCase()) + "|" + (ip == null ? "?" : ip);
    }

    /** Throws 429 (RateLimitedException with Retry-After) when in backoff. */
    public void checkAllowed(String identifier, String ip) {
        FailureState state = failuresByKey.get(key(identifier, ip)).orElse(null);
        if (state != null && state.lockedUntil() != null && Instant.now().isBefore(state.lockedUntil())) {
            long retryAfterSeconds = Math.max(1, Duration.between(Instant.now(), state.lockedUntil()).toSeconds());
            throw new RateLimitedException("Too many attempts. Try again later.", retryAfterSeconds);
        }
    }

    public void recordFailure(String identifier, String ip) {
        failuresByKey.update(key(identifier, ip), null, Instant.now().plus(RECORD_TTL), state -> {
            int count = (state == null || expired(state)) ? 1 : state.count() + 1;
            Instant lockedUntil = null;
            if (count > ALLOWED_FAILURES) {
                int backoffSteps = Math.min(count - ALLOWED_FAILURES, 4); // 5→10→15→20→30 capped
                Duration backoff = BASE_BACKOFF.multipliedBy((long) Math.pow(2, backoffSteps - 1));
                lockedUntil = Instant.now().plus(backoff.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff);
            }
            return new FailureState(count, lockedUntil);
        });
    }

    public void recordSuccess(String identifier, String ip) {
        failuresByKey.take(key(identifier, ip));
    }

    private boolean expired(FailureState state) {
        return state.lockedUntil() != null && Instant.now().isAfter(state.lockedUntil())
            && state.lockedUntil().isBefore(Instant.now().minus(Duration.ofHours(1)));
    }
}
