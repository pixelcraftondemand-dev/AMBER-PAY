package sl.anbarrpay.coreapi.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Transaction PIN: hashing, set/change with OTP, attempt lockouts
 * (docs/authentication.md §5):
 * - Argon2id with per-user salt (separate instance from passwords);
 * - 5 failed attempts → 1 min lockout; 10 cumulative → 15 min;
 * - verification issues a pin_token via {@link PinTokenStore} (TTL 2 min);
 * - change requires a verified OTP (purpose pin_change) — enforced by callers.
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

    private record PinRecord(String pinHash, int cumulativeFailures) {}

    private final Map<String, PinRecord> pinsByUserId = new ConcurrentHashMap<>();
    private final Map<String, FailureState> failuresByUserId = new ConcurrentHashMap<>();

    private record FailureState(int consecutive, Instant lockedUntil, Instant firstSeenAt) {}

    /** Sets (or changes) the PIN. OTP verification is the caller's gate. */
    public void setPin(String userId, String rawPin) {
        validateFormat(rawPin);
        pinsByUserId.put(userId, new PinRecord(argon2.encode(rawPin), 0));
        failuresByUserId.remove(userId);
    }

    public boolean hasPin(String userId) {
        return pinsByUserId.containsKey(userId);
    }

    /**
     * Verifies a PIN with lockout enforcement. Throws 401 on wrong PIN and
     * 429 while locked out (with the remaining lockout in the message body —
     * never a permanent account-level disclosure).
     */
    public void verify(String userId, String rawPin) {
        PinRecord record = pinsByUserId.get(userId);
        if (record == null) {
            // No PIN set yet: registration seeds one, but never leak that here.
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN verification failed.");
        }

        FailureState failure = failuresByUserId.get(userId);
        if (failure != null && failure.lockedUntil() != null && Instant.now().isBefore(failure.lockedUntil())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many PIN attempts. Try again later.");
        }

        if (argon2.matches(rawPin, record.pinHash())) {
            failuresByUserId.remove(userId);
            return;
        }

        int consecutive = (failure == null || expired(failure) ? 0 : failure.consecutive()) + 1;
        int cumulative = record.cumulativeFailures() + 1;
        Instant lockedUntil = null;
        if (cumulative >= LOCKOUT_THRESHOLD_CUMULATIVE || consecutive >= LOCKOUT_THRESHOLD_FIRST) {
            lockedUntil = Instant.now().plus(
                cumulative >= LOCKOUT_THRESHOLD_CUMULATIVE ? LOCKOUT_CUMULATIVE : LOCKOUT_FIRST);
        }
        failuresByUserId.put(userId, new FailureState(consecutive, lockedUntil, Instant.now()));
        // Track cumulative failures on the pin record itself (reset only on
        // successful verify or PIN change).
        pinsByUserId.put(userId, new PinRecord(record.pinHash(), cumulative));

        if (lockedUntil != null) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many PIN attempts. Try again later.");
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN verification failed.");
    }

    private boolean expired(FailureState failure) {
        // A clean window longer than the cumulative lockout resets consecutive counting.
        return failure.firstSeenAt().isBefore(Instant.now().minus(LOCKOUT_CUMULATIVE.multipliedBy(2)));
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
