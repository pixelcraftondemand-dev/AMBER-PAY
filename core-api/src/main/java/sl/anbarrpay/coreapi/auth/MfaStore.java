package sl.anbarrpay.coreapi.auth;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * MFA enrollment state (docs/authentication.md §4): TOTP primary with OTP
 * fallback. Enrollment is two-phase — generate (pending) then activate with
 * a verified code — so a half-enrolled account never locks itself out.
 * Disabling requires a fresh OTP (re-auth gate enforced by the controller).
 */
@Service
public class MfaStore {

    public record MfaEnrollment(String secretBase32, String provisioningUri, boolean activated) {}

    private record MfaRecord(String secretBase32, boolean enabled, String lastUsedCode) {}

    private final Map<String, MfaRecord> byUserId = new ConcurrentHashMap<>();
    private final Map<String, String> pendingByUserId = new ConcurrentHashMap<>();

    public boolean isEnabled(String userId) {
        MfaRecord record = byUserId.get(userId);
        return record != null && record.enabled();
    }

    /** Phase 1: generate a pending secret (not yet trusted). */
    public MfaEnrollment beginEnrollment(String userId, String accountName) {
        String secret = Totp.generateSecret();
        pendingByUserId.put(userId, secret);
        return new MfaEnrollment(secret, Totp.provisioningUri(secret, accountName, "AnbarrPay"), false);
    }

    /** Phase 2: activate with a verified code; enables MFA for the account. */
    public void activate(String userId, String code) {
        String secret = pendingByUserId.get(userId);
        if (secret == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Start MFA enrollment first.");
        }
        if (!Totp.verify(secret, code)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "That code didn't work. Check your authenticator.");
        }
        byUserId.put(userId, new MfaRecord(secret, true, null));
        pendingByUserId.remove(userId);
    }

    /** TOTP verification used by the login MFA step. Accepts the fallback OTP purpose too. */
    public boolean verifyTotp(String userId, String code) {
        MfaRecord record = byUserId.get(userId);
        if (record == null || !record.enabled()) {
            return false;
        }
        // Single-use per window: reject an immediately repeated code (replay).
        if (code != null && code.equals(record.lastUsedCode())) {
            return false;
        }
        if (Totp.verify(record.secretBase32(), code)) {
            byUserId.put(userId, new MfaRecord(record.secretBase32(), true, code));
            return true;
        }
        return false;
    }

    /** Disables MFA — the controller verifies OTP before calling this. */
    public void disable(String userId) {
        byUserId.remove(userId);
        pendingByUserId.remove(userId);
    }

    public List<String> purposes() {
        return OtpService.PURPOSES;
    }
}
