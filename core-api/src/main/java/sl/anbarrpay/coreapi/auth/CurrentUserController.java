package sl.anbarrpay.coreapi.auth;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Serves GET /v1/me. This is the single /me handler; the duplicated copy that
 * previously lived in AuthController under /v1/auth/me was removed.
 */
@RestController
@RequestMapping("/v1")
public class CurrentUserController {

    private final AuthUserStore authUserStore;
    private final LedgerWalletService ledgerWalletService;
    private final AuthSessionStore sessionStore;

    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public CurrentUserController(AuthUserStore authUserStore, LedgerWalletService ledgerWalletService,
            AuthSessionStore sessionStore, org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.authUserStore = authUserStore;
        this.ledgerWalletService = ledgerWalletService;
        this.sessionStore = sessionStore;
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(@RequestHeader(value = "Authorization", required = false) String authorization) {
        String userId = sessionStore.requireUserId(authorization);
        AuthUserStore.UserRecord user = authUserStore.findById(userId)
            .orElseThrow(() -> new IllegalArgumentException("User not found."));

        // Balances come from the ledger; if it cannot answer, the profile still loads.
        List<Map<String, Object>> wallets;
        boolean walletsUnavailable = false;
        try {
            wallets = ledgerWalletService.walletsForUser(userId).stream()
                .map(wallet -> {
                    Map<String, Object> walletBody = new java.util.LinkedHashMap<>();
                    walletBody.put("id", wallet.id());
                    walletBody.put("currency", wallet.currency());
                    walletBody.put("available_minor", wallet.available_minor());
                    walletBody.put("held_minor", wallet.held_minor());
                    walletBody.put("total_minor", wallet.total_minor());
                    walletBody.put("status", wallet.status());
                    return walletBody;
                })
                .collect(Collectors.toList());
        } catch (sl.anbarrpay.coreapi.ledger.LedgerUnavailableException ex) {
            wallets = List.of();
            walletsUnavailable = true;
        }
        Map<String, Object> account = jdbc.query("""
            SELECT kyc_status, status, frozen_at IS NOT NULL AS frozen FROM app.users WHERE id = CAST(? AS uuid)
            """, (rs, i) -> {
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("kyc_status", rs.getString("kyc_status"));
                row.put("account_status", rs.getString("status"));
                row.put("frozen", rs.getBoolean("frozen"));
                return row;
            }, userId).stream().findFirst()
            .orElse(Map.of("kyc_status", "unverified", "account_status", "active", "frozen", false));

        Map<String, Object> userBody = new java.util.LinkedHashMap<>();
        userBody.put("id", user.id());
        userBody.put("email", user.email());
        userBody.put("phone", user.phone());
        userBody.put("full_name", user.fullName());

        Map<String, Object> body = new java.util.LinkedHashMap<>();
        // Flat fields are what the app reads (docs/api.md §23); user/wallets are kept for
        // existing integrations.
        body.put("id", user.id());
        body.put("email", user.email());
        body.put("phone", user.phone());
        body.put("full_name", user.fullName());
        body.putAll(account);
        body.put("user", userBody);
        body.put("wallets", wallets);
        if (walletsUnavailable) body.put("wallets_unavailable", true);
        return ResponseEntity.ok(body);
    }
}
