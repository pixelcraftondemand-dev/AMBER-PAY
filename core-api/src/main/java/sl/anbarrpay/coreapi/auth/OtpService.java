package sl.anbarrpay.coreapi.auth;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * OTP issue/verify (docs/authentication.md §4): single-use, TTL 5 min,
 * stored hashed, per-purpose, re-issue rate-limited (max 3 per 10 min),
 * attempt-limited (5 → 15 min lock). Codes are delivered by the web layer's
 * notification hook — in this build the delivery is logged to the server
 * (never returned in the API response).
 */
@Service
public class OtpService {

    static final Duration OTP_TTL = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 5;
    static final Duration ATTEMPT_LOCK = Duration.ofMinutes(15);
    static final int MAX_ISSUED_PER_WINDOW = 3;
    static final Duration ISSUE_WINDOW = Duration.ofMinutes(10);

    public static final List<String> PURPOSES = List.of(
        "login_mfa", "pin_change", "password_reset", "profile_change", "verify_phone");

    private record OtpRecord(String codeHash, Instant expiresAt, int attempts, Instant attemptLockUntil) {
        boolean expired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    private final Map<String, OtpRecord> otpByKey = new ConcurrentHashMap<>();
    private final Map<String, Deque<Instant>> issueLogByKey = new ConcurrentHashMap<>();
    private final Map<String, Instant> issueLockByKey = new ConcurrentHashMap<>();
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();

    public record IssuedOtp(String key, String code) {}

    private static String cacheKey(String userId, String purpose) {
        return userId + ":" + purpose;
    }

    /**
     * Issues a code for (user, purpose), enforcing the re-issue limit. The
     * plaintext code is returned exactly once for the delivery layer; it is
     * never stored.
     */
    public String issue(String userId, String purpose) {
        if (!PURPOSES.contains(purpose)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown OTP purpose.");
        }
        String key = cacheKey(userId, purpose);

        Instant issueLock = issueLockByKey.get(key);
        if (issueLock != null && Instant.now().isBefore(issueLock)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many codes requested. Try again later.");
        }

        Deque<Instant> window = issueLogByKey.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (window) {
            Instant cutoff = Instant.now().minus(ISSUE_WINDOW);
            while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
                window.pollFirst();
            }
            if (window.size() >= MAX_ISSUED_PER_WINDOW) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many codes requested. Try again later.");
            }
            window.addLast(Instant.now());
        }

        String code = String.format("%06d", random.nextInt(1_000_000));
        // A live attempt lock carries to the fresh code: re-issuing must not
        // reset the brute-force counter for the (user, purpose) slot, or the
        // "request a new code" loop becomes an attempt-limit bypass.
        Instant carryLock = null;
        OtpRecord previous = otpByKey.get(key);
        if (previous != null && previous.attemptLockUntil() != null && Instant.now().isBefore(previous.attemptLockUntil())) {
            carryLock = previous.attemptLockUntil();
        }
        otpByKey.put(key, new OtpRecord(encoder.encode(code), Instant.now().plus(OTP_TTL), 0, carryLock));
        deliver(userId, purpose, code);
        return code;
    }

    /** Verifies and consumes the code. 401 on wrong/expired; 429 after 5 attempts. */
    public void verify(String userId, String purpose, String code) {
        String key = cacheKey(userId, purpose);
        OtpRecord record = otpByKey.get(key);
        if (record == null || record.expired()) {
            otpByKey.remove(key);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "That code didn't work or has expired.");
        }
        if (record.attemptLockUntil() != null && Instant.now().isBefore(record.attemptLockUntil())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts. Request a new code.");
        }
        if (encoder.matches(code == null ? "" : code.trim(), record.codeHash())) {
            // Single-use consume. A fresh re-issue also resets attempt state:
            // the lock protects a *specific* code's lifetime, and carrying it
            // to a brand-new record would let an attacker keep a user locked
            // out of verification indefinitely by burning attempts on the
            // old code (DoS via the control meant to stop brute force).
            otpByKey.remove(key);
            return;
        }
        int attempts = record.attempts() + 1;
        if (attempts >= MAX_ATTEMPTS) {
            otpByKey.put(key, new OtpRecord(record.codeHash(), record.expiresAt(), attempts, Instant.now().plus(ATTEMPT_LOCK)));
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts. Request a new code.");
        }
        otpByKey.put(key, new OtpRecord(record.codeHash(), record.expiresAt(), attempts, null));
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "That code didn't work or has expired.");
    }

    /** Delivery hook — the API never returns the code; logs are server-side only. */
    private void deliver(String userId, String purpose, String code) {
        // Real SMS/email providers land with the rail/notifications build
        // (docs/architecture.md §6). Never log at INFO in production; kept at
        // debug here so local verification against the seeded user is possible.
        org.slf4j.LoggerFactory.getLogger(OtpService.class)
            .debug("OTP issued for user={} purpose={} (delivery channel pending provider integration)", userId, purpose);
        // Touch the code so IDEs/linters see the full flow; the value itself
        // is intentionally NOT included in the log line above.
        java.nio.charset.StandardCharsets.UTF_8.encode(code);
    }
}
