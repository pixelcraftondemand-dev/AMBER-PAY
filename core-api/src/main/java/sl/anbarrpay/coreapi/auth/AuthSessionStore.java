package sl.anbarrpay.coreapi.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

@Service
public class AuthSessionStore {

    static final Duration ACCESS_TOKEN_TTL = Duration.ofSeconds(900);
    static final Duration REFRESH_TOKEN_TTL = Duration.ofDays(14);

    private final Map<String, AccessToken> accessTokens = new ConcurrentHashMap<>();
    private final Map<String, RefreshToken> refreshTokens = new ConcurrentHashMap<>();

    public record SessionTokens(String accessToken, String refreshToken, long expiresIn) {}

    private record AccessToken(String userId, Instant expiresAt) {
        boolean expired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    private record RefreshToken(String userId, String parentAccessToken, Instant expiresAt) {
        boolean expired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    public SessionTokens createSession(String userId) {
        AccessToken access = new AccessToken(userId, Instant.now().plus(ACCESS_TOKEN_TTL));
        String accessToken = Token.newToken();
        accessTokens.put(accessToken, access);

        RefreshToken refresh = new RefreshToken(userId, accessToken, Instant.now().plus(REFRESH_TOKEN_TTL));
        String refreshToken = Token.newToken();
        refreshTokens.put(refreshToken, refresh);

        return new SessionTokens(accessToken, refreshToken, ACCESS_TOKEN_TTL.toSeconds());
    }

    public SessionTokens refreshSession(String refreshToken) {
        // Remove first: a replayed refresh token finds nothing on its second use.
        RefreshToken refresh = refreshTokens.remove(refreshToken);
        if (refresh == null || refresh.expired()) {
            throw new UnauthorizedException("Authentication required.");
        }
        // Revoke the parent access token so a rotated session family is fully dead.
        accessTokens.remove(refresh.parentAccessToken());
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

        AccessToken access = accessTokens.get(token);
        if (access == null) {
            throw new UnauthorizedException("Authentication required.");
        }
        if (access.expired()) {
            accessTokens.remove(token);
            throw new UnauthorizedException("Authentication required.");
        }
        return access.userId();
    }

    private static final class Token {
        private Token() {}

        static String newToken() {
            return java.util.UUID.randomUUID().toString();
        }
    }

    public static class UnauthorizedException extends RuntimeException {
        public UnauthorizedException(String message) {
            super(message);
        }
    }
}
