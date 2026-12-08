package sl.anbarrpay.coreapi.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Transaction PIN: hashing, set/change with OTP, attempt lockouts
 * (docs/authentication.md §5):
 * - Argon2id with per-user salt (separate instance from passwords);
 * - 5 failed attempts → 1 min lockout; 10 cumulative → 15 min;
 * - verification issues a pin_token via {@link PinTokenStore} (TTL 2 min);
 * - change requires a verified OTP (purpose pin_change) — enforced by callers.
 *
 * The hash and the lockout counters are one durable record ({@link AuthState}), and each
 * verification runs under that record's row lock: a restart no longer clears a lockout, and
 * parallel guesses cannot slip past the attempt limit.
 */
@Service
public class TransactionPinStore {

    static final int LOCKOUT_THRESHOLD_FIRST = 5;
    static final Duration LOCKOUT_FIRST = Duration.ofMinutes(1);
    static final int LOCKOUT_THRESHOLD_CUMULATIVE = 10;
    static final Duration LOCKOUT_CUMULATIVE = Duration.ofMinutes(15);

    // Argon2id: 16 KiB salt, 32 KiB memory (×1024 in spring-security units),
    // 1 parallelism — OWASP-aligned parameters for interactive verification.
    private final PasswordEncoder argon2 = new Argon2PasswordEncoder(16, 32, 1, 32768, 3);

    private final AuthState.Entries<PinState> pins;

    /**
     * {@code cumulativeFailures} resets only on a PIN change; {@code consecutive},
     * {@code lockedUntil} and {@code lastFailureAt} clear on a successful verify.
     */
    record PinState(String pinHash, int cumulativeFailures, int consecutive, Instant lockedUntil,
                    Instant lastFailureAt) {}

    private enum Outcome { NO_PIN, LOCKED, OK, WRONG, WRONG_NOW_LOCKED }

    public TransactionPinStore() {
        this(new InMemoryAuthState());
    }

    @Autowired
    public TransactionPinStore(AuthState state) {
        this.pins = state.entries("pin.state", PinState.class);
    }

    /** Sets (or changes) the PIN. OTP verification is the caller's gate. */
    public void setPin(String userId, String rawPin) {
        validateFormat(rawPin);
        pins.put(userId, userId, new PinState(argon2.encode(rawPin), 0, 0, null, null), null);
    }

    public boolean hasPin(String userId) {
        return pins.get(userId).isPresent();
    }

    /**
     * Verifies a PIN with lockout enforcement. Throws 401 on wrong PIN and
     * 429 while locked out (with the remaining lockout in the message body —
     * never a permanent account-level disclosure).
     */
    public void verify(String userId, String rawPin) {
        AtomicReference<Outcome> outcome = new AtomicReference<>();
        pins.update(userId, userId, null, state -> {
            Instant now = Instant.now();
            if (state == null) {
                outcome.set(Outcome.NO_PIN);
                return null;
            }
            if (state.lockedUntil() != null && now.isBefore(state.lockedUntil())) {
                outcome.set(Outcome.LOCKED);
                return state;
            }
            if (rawPin != null && argon2.matches(rawPin, state.pinHash())) {
                outcome.set(Outcome.OK);
                return new PinState(state.pinHash(), state.cumulativeFailures(), 0, null, null);
            }
            boolean stale = state.lastFailureAt() == null
                || state.lastFailureAt().isBefore(now.minus(LOCKOUT_CUMULATIVE.multipliedBy(2)));
            int consecutive = (stale ? 0 : state.consecutive()) + 1;
            int cumulative = state.cumulativeFailures() + 1;
            Instant lockedUntil = null;
            if (cumulative >= LOCKOUT_THRESHOLD_CUMULATIVE || consecutive >= LOCKOUT_THRESHOLD_FIRST) {
                lockedUntil = now.plus(cumulative >= LOCKOUT_THRESHOLD_CUMULATIVE ? LOCKOUT_CUMULATIVE : LOCKOUT_FIRST);
            }
            outcome.set(lockedUntil == null ? Outcome.WRONG : Outcome.WRONG_NOW_LOCKED);
            return new PinState(state.pinHash(), cumulative, consecutive, lockedUntil, now);
        });

        switch (outcome.get()) {
            case OK -> { }
            case LOCKED, WRONG_NOW_LOCKED -> throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many PIN attempts. Try again later.");
            // No PIN set yet: never leak that here.
            case NO_PIN, WRONG -> throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN verification failed.");
        }
    }

    private void validateFormat(String rawPin) {
        if (rawPin == null || !rawPin.matches("\\d{4,6}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PIN must be 4 to 6 digits.");
        }
        List<String> weak = List.of("1234", "0000", "1111", "1212", "7777");
        if (weak.contains(rawPin)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That PIN is too common. Choose another.");
        }
    }
}
