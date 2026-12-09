package sl.anbarrpay.coreapi.auth;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Opaque access/refresh sessions (docs/authentication.md §3).
 *
 * Sessions are durable ({@link AuthState}, table app.auth_state): a restart or a second
 * instance no longer logs everyone out (audit C-1). Only SHA-256 hashes of tokens are stored,
 * so a database read does not yield a usable session. Every token row is owned by its user, so
 * revoking a user's sessions removes all of them, including access tokens left behind by
 * refresh rotation (audit C-12). Tokens are 256 bits from SecureRandom rather than UUIDs.
 */
@Service
public class AuthSessionStore {

    static final Duration ACCESS_TOKEN_TTL = Duration.ofSeconds(900);
    static final Duration REFRESH_TOKEN_TTL = Duration.ofDays(14);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AuthState.Entries<AccessToken> accessTokens;
    private final AuthState.Entries<RefreshToken> refreshTokens;
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    public record SessionTokens(String accessToken, String refreshToken, long expiresIn) {}

    record AccessToken(String userId, Instant expiresAt) {}

    /** {@code parentAccessHash}: the access token issued alongside, revoked on rotation. */
    record RefreshToken(String userId, String parentAccessHash, Instant expiresAt) {}

    /** Unit tests: state in process memory. */
    public AuthSessionStore() {
        this(new InMemoryAuthState());
    }

    @Autowired
    public AuthSessionStore(AuthState state) {
        this.accessTokens = state.entries("session.access", AccessToken.class);
        this.refreshTokens = state.entries("session.refresh", RefreshToken.class);
    }

    public SessionTokens createSession(String userId) {
        Instant now = Instant.now();
        String accessToken = newToken();
        String accessHash = AuthState.hashKey(accessToken);
        Instant accessExpiry = now.plus(ACCESS_TOKEN_TTL);
        accessTokens.put(accessHash, userId, new AccessToken(userId, accessExpiry), accessExpiry);

        String refreshToken = newToken();
        Instant refreshExpiry = now.plus(REFRESH_TOKEN_TTL);
        refreshTokens.put(AuthState.hashKey(refreshToken), userId,
            new RefreshToken(userId, accessHash, refreshExpiry), refreshExpiry);
        return new SessionTokens(accessToken, refreshToken, ACCESS_TOKEN_TTL.toSeconds());
    }

    /** Password check helper (kept here so tests and the controller share one path). */
    public boolean passwordMatches(AuthUserStore.UserRecord user, String rawPassword) {
        return passwordEncoder.matches(rawPassword, user.passwordHash());
    }

    /** Revokes every session for the user (password reset, §8). */
    public void revokeAllSessions(String userId) {
        accessTokens.removeByOwner(userId);
        refreshTokens.removeByOwner(userId);
    }

    /**
     * Logout: ends the session this device holds. The refresh token and the access token issued
     * with it are removed, and so is the access token the request was made with. Unknown or
     * already-ended tokens are ignored, so logging out twice is harmless.
     */
    public void endSession(String authorizationHeader, String refreshToken) {
        if (refreshToken != null && !refreshToken.isBlank()) {
            refreshTokens.take(AuthState.hashKey(refreshToken))
                .ifPresent(refresh -> accessTokens.take(refresh.parentAccessHash()));
        }
        if (authorizationHeader != null && !authorizationHeader.isBlank()) {
            String token = authorizationHeader.startsWith("Bearer ")
                ? authorizationHeader.substring("Bearer ".length()).trim()
                : authorizationHeader.trim();
            if (!token.isBlank()) {
                accessTokens.take(AuthState.hashKey(token));
            }
        }
    }

    public SessionTokens refreshSession(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new UnauthorizedException("Authentication required.");
        }
        // Take first: a replayed refresh token finds nothing on its second use.
        RefreshToken refresh = refreshTokens.take(AuthState.hashKey(refreshToken))
            .orElseThrow(() -> new UnauthorizedException("Authentication required."));
        // Revoke the parent access token so a rotated session family is fully dead.
        accessTokens.take(refresh.parentAccessHash());
        return createSession(refresh.userId());
    }

    public String requireUserId(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new UnauthorizedException("Authentication required.");
        }
        String token = authorizationHeader.startsWith("Bearer ")
            ? authorizationHeader.substring("Bearer ".length()).trim()
            : authorizationHeader.trim();
        if (token.isBlank()) {
            throw new UnauthorizedException("Authentication required.");
        }
        // Expired rows are invisible to get(), so an expired token reads as unknown.
        return accessTokens.get(AuthState.hashKey(token))
            .map(AccessToken::userId)
            .orElseThrow(() -> new UnauthorizedException("Authentication required."));
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static class UnauthorizedException extends RuntimeException {
        public UnauthorizedException(String message) {
            super(message);
        }
    }
}
