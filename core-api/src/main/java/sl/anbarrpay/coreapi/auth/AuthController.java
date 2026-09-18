package sl.anbarrpay.coreapi.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

@RestController
@RequestMapping("/v1/auth")
public class AuthController {

    private final AuthUserStore authUserStore;
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final LedgerWalletService ledgerWalletService;
    private final AuthSessionStore sessionStore;
    private final PinTokenStore pinTokenStore;

    public AuthController(AuthUserStore authUserStore, LedgerWalletService ledgerWalletService,
            AuthSessionStore sessionStore, PinTokenStore pinTokenStore) {
        this.authUserStore = authUserStore;
        this.ledgerWalletService = ledgerWalletService;
        this.sessionStore = sessionStore;
        this.pinTokenStore = pinTokenStore;
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@Valid @RequestBody LoginRequest request) {
        AuthUserStore.UserRecord user = authUserStore.findByEmail(request.email())
            .orElseThrow(() -> new IllegalArgumentException("Email or password is incorrect."));
        if (!passwordEncoder.matches(request.password(), user.passwordHash())) {
            throw new IllegalArgumentException("Email or password is incorrect.");
        }
        AuthSessionStore.SessionTokens tokens = sessionStore.createSession(user.id());
        return ResponseEntity.ok(Map.of(
            "access_token", tokens.accessToken(),
            "refresh_token", tokens.refreshToken(),
            "token_type", "Bearer",
            "expires_in", tokens.expiresIn()
        ));
    }

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refresh(@Valid @RequestBody RefreshRequest request) {
        AuthSessionStore.SessionTokens tokens = sessionStore.refreshSession(request.refresh_token());
        return ResponseEntity.ok(Map.of(
            "access_token", tokens.accessToken(),
            "refresh_token", tokens.refreshToken(),
            "token_type", "Bearer",
            "expires_in", tokens.expiresIn()
        ));
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(@Valid @RequestBody RegisterRequest request) {
        AuthUserStore.UserRecord user = authUserStore.register(
            request.email(),
            request.phone(),
            request.full_name(),
            request.password()
        );

        LedgerWalletService.WalletRecord wallet = ledgerWalletService.createWallet(
            user.id(),
            "SLE",
            request.full_name() + " wallet"
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
            "user", Map.of(
                "id", user.id(),
                "email", user.email(),
                "phone", user.phone(),
                "full_name", user.fullName()
            ),
            "wallet", Map.of(
                "id", wallet.id(),
                "currency", wallet.currency(),
                "available_minor", wallet.available_minor(),
                "held_minor", wallet.held_minor(),
                "total_minor", wallet.total_minor(),
                "status", wallet.status()
            )
        ));
    }

    @PostMapping("/pin/verify")
    public ResponseEntity<Map<String, String>> verifyPin(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody PinVerifyRequest request
    ) {
        String userId = sessionStore.requireUserId(authorization);
        String pinToken = pinTokenStore.issue(userId);
        return ResponseEntity.ok(Map.of("pin_token", pinToken));
    }

    public record LoginRequest(
        @NotBlank(message = "email is required") String email,
        @NotBlank(message = "password is required") String password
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
}
