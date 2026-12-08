package sl.anbarrpay.coreapi.auth;

import java.time.Instant;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Durable state behind the auth stores (sessions, PIN tokens, PIN lockouts, OTP challenges,
 * MFA secrets). Audit finding C-1: these lived in process memory, so a restart logged every
 * user out and wiped lockouts, and two instances could not share them.
 *
 * Production uses {@link JdbcAuthState} (table {@code app.auth_state}); unit tests use
 * {@link InMemoryAuthState}. Keys must never be raw secrets: callers pass a hash of a token.
 */
public interface AuthState {

    <V> Entries<V> entries(String namespace, Class<V> type);

    interface Entries<V> {
        Optional<V> get(String key);

        /**
         * Stores a value. {@code owner} (usually a user id) lets every entry of one user be
         * revoked together; {@code expiresAt} null means no expiry.
         */
        void put(String key, String owner, V value, Instant expiresAt);

        /** Atomically removes and returns the value: a single-use token can be taken once. */
        Optional<V> take(String key);

        void removeByOwner(String owner);

        /**
         * Atomic read-modify-write under a row lock: concurrent attempts on the same key
         * (parallel PIN or OTP guesses) are serialized, so lockout counters cannot be raced.
         * The function receives the current value or null and returns the new value, or null
         * to delete.
         */
        V update(String key, String owner, Instant expiresAt, UnaryOperator<V> change);
    }

    /** Hash used for token keys, so the store never holds a usable credential. */
    static String hashKey(String token) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                digest.digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
