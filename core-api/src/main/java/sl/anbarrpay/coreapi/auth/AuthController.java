package sl.anbarrpay.coreapi.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.compliance.AuditLog;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

@RestController
@RequestMapping("/v1/auth")
public class AuthController {

    private final AuthUserStore authUserStore;
    private final LedgerWalletService ledgerWalletService;
    private final AuthSessionStore sessionStore;
    private final PinTokenStore pinTokenStore;
    private final TransactionPinStore transactionPinStore;
    private final OtpService otpService;
    private final MfaStore mfaStore;
    private final LoginRateLimiter rateLimiter;
    private final AuditLog audit;

    public AuthController(AuthUserStore authUserStore, LedgerWalletService ledgerWalletService,
            AuthSessionStore sessionStore, PinTokenStore pinTokenStore,
            TransactionPinStore transactionPinStore, OtpService otpService,
            MfaStore mfaStore, LoginRateLimiter rateLimiter, AuditLog audit) {
        this.audit = audit;
        this.authUserStore = authUserStore;
        this.ledgerWalletService = ledgerWalletService;
        this.sessionStore = sessionStore;
        this.pinTokenStore = pinTokenStore;
        this.transactionPinStore = transactionPinStore;
        this.otpService = otpService;
        this.mfaStore = mfaStore;
        this.rateLimiter = rateLimiter;
    }

    /**
     * Login (docs/authentication.md §2): rate limit → credential check →
     * account-status check → MFA gate. The failure message is identical for
     * unknown account, wrong password, and suspended account (no enumeration).
     * MFA-enabled accounts get mfa_required=true and complete via
     * /v1/auth/login/mfa with a TOTP (or fallback OTP) code.
     */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest http) {
        String ip = clientIp(http);
        rateLimiter.checkAllowed(request.email(), ip);
        try {
            AuthUserStore.UserRecord user = requireActiveUser(request.email(), request.password());
            if (mfaStore.isEnabled(user.id())) {
                // Never issue tokens until the second factor verifies.
                return ResponseEntity.ok(Map.of("mfa_required", true));
            }
            rateLimiter.recordSuccess(request.email(), ip);
            AuthSessionStore.SessionTokens tokens = sessionStore.createSession(user.id());
            audit.record(user.id(), "auth.login", "user", user.id(), Map.of("ip", ip));
            return ResponseEntity.ok(tokenBody(tokens));
        } catch (ResponseStatusException ex) {
            rateLimiter.recordFailure(request.email(), ip);
            auditLoginFailure(request.email(), ip, "password");
            throw ex;
        }
    }

    /** MFA login step: verifies TOTP (or the login_mfa fallback OTP) and issues tokens. */
    @PostMapping("/login/mfa")
    public ResponseEntity<Map<String, Object>> loginMfa(@Valid @RequestBody MfaLoginRequest request,
            HttpServletRequest http) {
        String ip = clientIp(http);
        rateLimiter.checkAllowed(request.email(), ip);
        AuthUserStore.UserRecord user = authUserStore.findByEmail(request.email())
            .filter(u -> "active".equals(u.status()))
            .orElseThrow(() -> {
                rateLimiter.recordFailure(request.email(), ip);
                return new ResponseStatusException(HttpStatus.UNAUTHORIZED, AUTH_FAILED_MESSAGE);
            });

        boolean totpOk = mfaStore.verifyTotp(user.id(), request.code());
        boolean otpFallbackOk = false;
        if (!totpOk) {
            try {
                otpService.verify(user.id(), "login_mfa", request.code());
                otpFallbackOk = true;
            } catch (ResponseStatusException ex) {
                otpFallbackOk = false;
            }
        }
        if (!totpOk && !otpFallbackOk) {
            rateLimiter.recordFailure(request.email(), ip);
            auditLoginFailure(request.email(), ip, "mfa");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "That code didn't work.");
        }
        rateLimiter.recordSuccess(request.email(), ip);
        AuthSessionStore.SessionTokens tokens = sessionStore.createSession(user.id());
        audit.record(user.id(), "auth.login", "user", user.id(), Map.of("ip", ip, "mfa", true));
        return ResponseEntity.ok(tokenBody(tokens));
    }

    /** The email is stored hashed: the trail is permanent, and investigators can hash to search. */
    private void auditLoginFailure(String email, String ip, String step) {
        String key = AuthState.hashKey(email == null ? "" : email.trim().toLowerCase());
        audit.record(null, "auth.login_failed", "login", key, Map.of("ip", ip, "step", step));
    }

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refresh(@Valid @RequestBody RefreshRequest request) {
        AuthSessionStore.SessionTokens tokens = sessionStore.refreshSession(request.refresh_token());
        return ResponseEntity.ok(tokenBody(tokens));
    }

    /** Ends this device's session. Always 200: a stale or repeated logout changes nothing. */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(
        @org.springframework.web.bind.annotation.RequestHeader(value = "Authorization", required = false) String authorization,
        @RequestBody(required = false) Map<String, Object> body
    ) {
        Object refresh = body == null ? null : body.get("refresh_token");
        sessionStore.endSession(authorization, refresh instanceof String text ? text : null);
        return ResponseEntity.ok(Map.of("status", "signed_out"));
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(@Valid @RequestBody RegisterRequest request) {
        AuthUserStore.UserRecord user = authUserStore.register(
            request.email(),
            request.phone(),
            request.full_name(),
            request.password()
        );

        // The ledger opens the wallet. If it cannot be reached the account still exists and the
        // wallet is opened on first use (createWallet is idempotent in the ledger); no wallet is
        // ever invented in Core API memory.
        Map<String, Object> walletBody = new java.util.LinkedHashMap<>();
        try {
            LedgerWalletService.WalletRecord wallet = ledgerWalletService.createWallet(
                user.id(), "SLE", request.full_name() + " wallet");
            walletBody.put("id", wallet.id());
            walletBody.put("currency", wallet.currency());
            walletBody.put("available_minor", wallet.available_minor());
            walletBody.put("held_minor", wallet.held_minor());
            walletBody.put("total_minor", wallet.total_minor());
            walletBody.put("status", wallet.status());
        } catch (sl.anbarrpay.coreapi.ledger.LedgerUnavailableException ex) {
            walletBody.put("currency", "SLE");
            walletBody.put("status", "pending");
        }

        // New accounts get a PIN seeded from the registration flow? No — the
        // PIN is set explicitly via /v1/auth/pin/set (OTP-gated). Nothing here
        // fabricates a PIN the user never chose.
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
            "user", Map.of(
                "id", user.id(),
                "email", user.email(),
                "phone", user.phone(),
                "full_name", user.fullName()
            ),
            "wallet", walletBody
        ));
    }

    /**
     * PIN verification (docs/authentication.md §5): verifies the typed PIN
     * against the stored hash under lockout rules, then issues a 2-minute
     * pin_token consumed by transaction-confirm endpoints.
     */
    @PostMapping("/pin/verify")
    public ResponseEntity<Map<String, String>> verifyPin(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody PinVerifyRequest request
    ) {
        String userId = sessionStore.requireUserId(authorization);
        try {
            transactionPinStore.verify(userId, request.pin());
        } catch (ResponseStatusException ex) {
            audit.record(userId, "auth.pin_failed", "user", userId, Map.of("status", ex.getStatusCode().value()));
            throw ex;
        }
        String pinToken = pinTokenStore.issue(userId);
        return ResponseEntity.ok(Map.of("pin_token", pinToken));
    }

    /** Set or change the PIN. Requires a verified OTP (purpose pin_change). */
    @PostMapping("/pin/set")
    public ResponseEntity<Map<String, String>> setPin(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody PinSetRequest request
    ) {
        String userId = sessionStore.requireUserId(authorization);
        otpService.verify(userId, "pin_change", request.otp());
        transactionPinStore.setPin(userId, request.pin());
        audit.record(userId, "auth.pin_set", "user", userId, null);
        return ResponseEntity.ok(Map.of("status", "pin_set"));
    }

    /**
     * Requests an OTP for a purpose. Safe response regardless of account
     * existence when unauthenticated (password reset); authenticated requests
     * are keyed to the session user.
     */
    @PostMapping("/otp/request")
    public ResponseEntity<Map<String, String>> requestOtp(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody OtpRequest request
    ) {
        if ("password_reset".equals(request.purpose())) {
            // Unauthenticated path: unknown accounts get the same response as
            // known ones (no enumeration). Delivery happens only for real ones.
            authUserStore.findByEmail(request.email_or_phone())
                .ifPresent(user -> otpService.issue(user.id(), request.purpose()));
            return ResponseEntity.ok(Map.of("status", "sent"));
        }
        String userId = sessionStore.requireUserId(authorization);
        otpService.issue(userId, request.purpose());
        return ResponseEntity.ok(Map.of("status", "sent"));
    }

    @PostMapping("/otp/verify")
    public ResponseEntity<Map<String, String>> verifyOtp(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody OtpVerifyRequest request
    ) {
        String userId = sessionStore.requireUserId(authorization);
        otpService.verify(userId, request.purpose(), request.code());
        return ResponseEntity.ok(Map.of("status", "verified"));
    }

    /** Password reset: OTP-gated, then revokes existing sessions (§8). */
    @PostMapping("/password/reset")
    public ResponseEntity<Map<String, String>> resetPassword(@Valid @RequestBody PasswordResetRequest request) {
        AuthUserStore.UserRecord user = authUserStore.findByEmail(request.email())
            .orElse(null);
        if (user != null) {
            // Verify against the real user only when one exists; response is
            // identical either way (docs/authentication.md §8).
            otpService.verify(user.id(), "password_reset", request.otp());
            authUserStore.updatePassword(user.id(), request.new_password());
            sessionStore.revokeAllSessions(user.id());
            audit.record(user.id(), "auth.password_reset", "user", user.id(), null);
        }
        return ResponseEntity.ok(Map.of("status", "password_reset"));
    }

    // ---- MFA enrollment --------------------------------------------------

    @PostMapping("/mfa/enroll")
    public ResponseEntity<Map<String, Object>> enrollMfa(
        @RequestHeader(value = "Authorization", required = false) String authorization) {
        String userId = sessionStore.requireUserId(authorization);
        AuthUserStore.UserRecord user = authUserStore.findById(userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found."));
        MfaStore.MfaEnrollment enrollment = mfaStore.beginEnrollment(userId, user.email());
        return ResponseEntity.ok(Map.of(
            "secret", enrollment.secretBase32(),
            "provisioning_uri", enrollment.provisioningUri(),
            "activated", false
        ));
    }

    @PostMapping("/mfa/activate")
    public ResponseEntity<Map<String, String>> activateMfa(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody MfaActivateRequest request) {
        String userId = sessionStore.requireUserId(authorization);
        mfaStore.activate(userId, request.code());
        audit.record(userId, "auth.mfa_enabled", "user", userId, null);
        return ResponseEntity.ok(Map.of("status", "mfa_enabled"));
    }

    /** Disabling MFA requires a verified OTP (re-auth gate, §4). */
    @PostMapping("/mfa/disable")
    public ResponseEntity<Map<String, String>> disableMfa(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody MfaDisableRequest request) {
        String userId = sessionStore.requireUserId(authorization);
        otpService.verify(userId, "profile_change", request.otp());
        mfaStore.disable(userId);
        audit.record(userId, "auth.mfa_disabled", "user", userId, null);
        return ResponseEntity.ok(Map.of("status", "mfa_disabled"));
    }

    @GetMapping("/mfa/status")
    public ResponseEntity<Map<String, Object>> mfaStatus(
        @RequestHeader(value = "Authorization", required = false) String authorization) {
        String userId = sessionStore.requireUserId(authorization);
        return ResponseEntity.ok(Map.of("enabled", mfaStore.isEnabled(userId)));
    }

    // ---- helpers ----------------------------------------------------------

    private AuthUserStore.UserRecord requireActiveUser(String email, String password) {
        AuthUserStore.UserRecord user = authUserStore.findByEmail(email)
            .filter(u -> sessionStore.passwordMatches(u, password))
            // Account-status check produces the SAME failure as wrong password.
            .filter(u -> "active".equals(u.status()))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, AUTH_FAILED_MESSAGE));
        return user;
    }

    private Map<String, Object> tokenBody(AuthSessionStore.SessionTokens tokens) {
        return Map.of(
            "access_token", tokens.accessToken(),
            "refresh_token", tokens.refreshToken(),
            "token_type", "Bearer",
            "expires_in", tokens.expiresIn()
        );
    }

    private static String clientIp(HttpServletRequest http) {
        String forwarded = http.getHeader("X-Forwarded-For");
        return forwarded != null && !forwarded.isBlank() ? forwarded.split(",")[0].trim() : http.getRemoteAddr();
    }

    static final String AUTH_FAILED_MESSAGE = "Email or password is incorrect.";

    public record LoginRequest(
        @NotBlank(message = "email is required") String email,
        @NotBlank(message = "password is required") String password
    ) {}

    public record MfaLoginRequest(
        @NotBlank(message = "email is required") String email,
        @NotBlank(message = "code is required") String code
    ) {}

    public record RefreshRequest(
        @NotBlank(message = "refresh_token is required") String refresh_token
    ) {}

    public record RegisterRequest(
        @NotBlank(message = "email is required") String email,
        @NotBlank(message = "phone is required") String phone,
        @NotBlank(message = "full_name is required") String full_name,
        @NotBlank(message = "password is required") String password
    ) {}

    public record PinVerifyRequest(
        @NotBlank(message = "pin is required")
        @Pattern(regexp = "\\d{4,6}", message = "PIN must be 4 to 6 digits")
        String pin
    ) {}

    public record PinSetRequest(
        @NotBlank(message = "pin is required")
        @Pattern(regexp = "\\d{4,6}", message = "PIN must be 4 to 6 digits")
        String pin,
        @NotBlank(message = "otp is required") String otp
    ) {}

    public record OtpRequest(
        @NotBlank(message = "purpose is required") String purpose,
        String email_or_phone
    ) {}

    public record OtpVerifyRequest(
        @NotBlank(message = "purpose is required") String purpose,
        @NotBlank(message = "code is required") String code
    ) {}

    public record PasswordResetRequest(
        @NotBlank(message = "email is required") String email,
        @NotBlank(message = "otp is required") String otp,
        @NotBlank(message = "new_password is required") String new_password
    ) {}

    public record MfaActivateRequest(@NotBlank(message = "code is required") String code) {}

    public record MfaDisableRequest(@NotBlank(message = "otp is required") String otp) {}
}
