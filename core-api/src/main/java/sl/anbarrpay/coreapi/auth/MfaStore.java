package sl.anbarrpay.coreapi.auth;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * MFA enrollment state (docs/authentication.md §4): TOTP primary with OTP
 * fallback. Enrollment is two-phase — generate (pending) then activate with
 * a verified code — so a half-enrolled account never locks itself out.
 * Disabling requires a fresh OTP (re-auth gate enforced by the controller).
 *
 * Durable ({@link AuthState}): a restart no longer silently switches MFA off for every
 * account. The TOTP replay check runs under the record's row lock.
 */
@Service
public class MfaStore {

    public record MfaEnrollment(String secretBase32, String provisioningUri, boolean activated) {}

    record MfaRecord(String secretBase32, boolean enabled, String lastUsedCode) {}

    record PendingSecret(String secretBase32) {}

    private final AuthState.Entries<MfaRecord> active;
    private final AuthState.Entries<PendingSecret> pending;

    public MfaStore() {
        this(new InMemoryAuthState());
    }

    @Autowired
    public MfaStore(AuthState state) {
        this.active = state.entries("mfa.active", MfaRecord.class);
        this.pending = state.entries("mfa.pending", PendingSecret.class);
    }

    public boolean isEnabled(String userId) {
        return active.get(userId).map(MfaRecord::enabled).orElse(false);
    }

    /** Phase 1: generate a pending secret (not yet trusted). */
    public MfaEnrollment beginEnrollment(String userId, String accountName) {
        String secret = Totp.generateSecret();
        pending.put(userId, userId, new PendingSecret(secret), java.time.Instant.now().plus(java.time.Duration.ofHours(1)));
        return new MfaEnrollment(secret, Totp.provisioningUri(secret, accountName, "AnbarrPay"), false);
    }

    /** Phase 2: activate with a verified code; enables MFA for the account. */
    public void activate(String userId, String code) {
        PendingSecret secret = pending.get(userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Start MFA enrollment first."));
        if (!Totp.verify(secret.secretBase32(), code)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "That code didn't work. Check your authenticator.");
        }
        active.put(userId, userId, new MfaRecord(secret.secretBase32(), true, null), null);
        pending.take(userId);
    }

    /** TOTP verification used by the login MFA step. Accepts the fallback OTP purpose too. */
    public boolean verifyTotp(String userId, String code) {
        AtomicBoolean ok = new AtomicBoolean(false);
        active.update(userId, userId, null, record -> {
            if (record == null || !record.enabled()) {
                return record;
            }
            // Single-use per window: reject an immediately repeated code (replay).
            if (code != null && code.equals(record.lastUsedCode())) {
                return record;
            }
            if (Totp.verify(record.secretBase32(), code)) {
                ok.set(true);
                return new MfaRecord(record.secretBase32(), true, code);
            }
            return record;
        });
        return ok.get();
    }

    /** Disables MFA — the controller verifies OTP before calling this. */
    public void disable(String userId) {
        active.take(userId);
        pending.take(userId);
    }

    public List<String> purposes() {
        return OtpService.PURPOSES;
    }
}
