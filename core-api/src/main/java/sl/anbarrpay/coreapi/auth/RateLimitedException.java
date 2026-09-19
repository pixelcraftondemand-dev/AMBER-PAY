package sl.anbarrpay.coreapi.auth;

import org.springframework.http.HttpStatus;

/**
 * Thrown when a rate limit (login, OTP re-issue, PIN attempts) is exceeded.
 * Carries the Retry-After seconds so the exception handler can attach the
 * standard header (docs/api.md §1: 429 with Retry-After).
 */
public class RateLimitedException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitedException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public HttpStatus status() {
        return HttpStatus.TOO_MANY_REQUESTS;
    }
}
