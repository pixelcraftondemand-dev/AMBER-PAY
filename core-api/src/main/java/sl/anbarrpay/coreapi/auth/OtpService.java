package sl.anbarrpay.coreapi.auth;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * OTP issue/verify (docs/authentication.md §4): single-use, TTL 5 min,
 * stored hashed, per-purpose, re-issue rate-limited (max 3 per 10 min),
 * attempt-limited (5 → 15 min lock).
 *
 * State is one durable record per (user, purpose) in {@link AuthState}, updated under a row
 * lock, so limits survive restarts and cannot be raced. Codes are delivered by {@link OtpSender}
 * (SMS in production); the plaintext code is never stored or logged.
 */
@Service
public class OtpService {

    static final Duration OTP_TTL = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 5;
    static final Duration ATTEMPT_LOCK = Duration.ofMinutes(15);
    static final int MAX_ISSUED_PER_WINDOW = 3;
    static final Duration ISSUE_WINDOW = Duration.ofMinutes(10);
    /** Long enough to outlive the code, the attempt lock and the issue window. */
    private static final Duration RECORD_TTL = Duration.ofMinutes(30);

    public static final List<String> PURPOSES = List.of(
        "login_mfa", "pin_change", "password_reset", "profile_change", "verify_phone");

    /** {@code codeHash} is null once consumed or expired; {@code issuedAt} drives the re-issue limit. */
    record OtpChallenge(String codeHash, Instant expiresAt, int attempts, Instant attemptLockUntil,
                        List<Instant> issuedAt) {}

    private enum Outcome { OK, TOO_MANY_ISSUED, EXPIRED, LOCKED, WRONG, WRONG_NOW_LOCKED }

    private final AuthState.Entries<OtpChallenge> challenges;
    private final OtpSender sender;
    private final Function<String, Optional<String>> phoneLookup;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();

    /** Unit tests: memory state, no delivery. */
    public OtpService() {
        this(new InMemoryAuthState(), null, userId -> Optional.empty());
    }

    @Autowired
    public OtpService(AuthState state, OtpSender sender, AuthUserStore users) {
        this(state, sender, userId -> users.findById(userId).map(AuthUserStore.UserRecord::phone));
    }

    OtpService(AuthState state, OtpSender sender, Function<String, Optional<String>> phoneLookup) {
        this.challenges = state.entries("otp.challenge", OtpChallenge.class);
        this.sender = sender;
        this.phoneLookup = phoneLookup;
    }

    private static String key(String userId, String purpose) {
        return userId + ":" + purpose;
    }

    /**
     * Issues a code for (user, purpose), enforcing the re-issue limit, and sends it. The
     * plaintext code is returned once for callers that need it (tests); it is never stored.
     */
    public String issue(String userId, String purpose) {
        if (!PURPOSES.contains(purpose)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown OTP purpose.");
        }
        String code = String.format("%06d", random.nextInt(1_000_000));
        String codeHash = encoder.encode(code);
        AtomicReference<Outcome> outcome = new AtomicReference<>(Outcome.OK);
        Instant now = Instant.now();

        challenges.update(key(userId, purpose), userId, now.plus(RECORD_TTL), current -> {
            List<Instant> window = new ArrayList<>();
            if (current != null && current.issuedAt() != null) {
                Instant cutoff = now.minus(ISSUE_WINDOW);
                current.issuedAt().stream().filter(t -> t.isAfter(cutoff)).forEach(window::add);
            }
            if (window.size() >= MAX_ISSUED_PER_WINDOW) {
                outcome.set(Outcome.TOO_MANY_ISSUED);
                return current;
            }
            window.add(now);
            // A live attempt lock carries to the fresh code: re-issuing must not reset the
            // brute-force counter, or "request a new code" becomes an attempt-limit bypass.
            Instant carryLock = current != null && current.attemptLockUntil() != null
                && now.isBefore(current.attemptLockUntil()) ? current.attemptLockUntil() : null;
            return new OtpChallenge(codeHash, now.plus(OTP_TTL), 0, carryLock, window);
        });

        if (outcome.get() == Outcome.TOO_MANY_ISSUED) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many codes requested. Try again later.");
        }
        deliver(userId, purpose, code);
        return code;
    }

    /** Verifies and consumes the code. 401 on wrong/expired; 429 after 5 attempts. */
    public void verify(String userId, String purpose, String code) {
        AtomicReference<Outcome> outcome = new AtomicReference<>();
        Instant now = Instant.now();
        challenges.update(key(userId, purpose), userId, now.plus(RECORD_TTL), current -> {
            if (current == null || current.codeHash() == null || now.isAfter(current.expiresAt())) {
                outcome.set(Outcome.EXPIRED);
                return current == null ? null
                    : new OtpChallenge(null, current.expiresAt(), 0, current.attemptLockUntil(), current.issuedAt());
            }
            if (current.attemptLockUntil() != null && now.isBefore(current.attemptLockUntil())) {
                outcome.set(Outcome.LOCKED);
                return current;
            }
            if (encoder.matches(code == null ? "" : code.trim(), current.codeHash())) {
                // Single-use consume. The lock protects one code's lifetime, so it clears too:
                // carrying it would let an attacker keep a user locked out indefinitely.
                outcome.set(Outcome.OK);
                return new OtpChallenge(null, current.expiresAt(), 0, null, current.issuedAt());
            }
            int attempts = current.attempts() + 1;
            if (attempts >= MAX_ATTEMPTS) {
                outcome.set(Outcome.WRONG_NOW_LOCKED);
                return new OtpChallenge(current.codeHash(), current.expiresAt(), attempts, now.plus(ATTEMPT_LOCK),
                    current.issuedAt());
            }
            outcome.set(Outcome.WRONG);
            return new OtpChallenge(current.codeHash(), current.expiresAt(), attempts, null, current.issuedAt());
        });

        switch (outcome.get()) {
            case OK -> { }
            case LOCKED, WRONG_NOW_LOCKED -> throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many attempts. Request a new code.");
            default -> throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "That code didn't work or has expired.");
        }
    }

    private void deliver(String userId, String purpose, String code) {
        if (sender == null) {
            return;
        }
        String phone = phoneLookup.apply(userId).orElse(null);
        if (phone == null || phone.isBlank()) {
            if (sender.delivers()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "No phone number on file to send the code to.");
            }
            return;
        }
        try {
            sender.send(phone, purpose, code);
        } catch (OtpSender.DeliveryFailedException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "We couldn't send the code. Try again.");
        }
    }
}
