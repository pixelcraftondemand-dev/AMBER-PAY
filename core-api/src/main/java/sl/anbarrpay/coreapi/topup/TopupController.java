package sl.anbarrpay.coreapi.topup;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.auth.AuthSessionStore;
import sl.anbarrpay.coreapi.auth.PinTokenStore;

/**
 * Top-ups (mobile money into the wallet) and withdrawals (wallet out to mobile money).
 * Both need a session, an Idempotency-Key and a fresh PIN token. A retry with the same key gets
 * the original answer (checked before the PIN token is spent, so a retry after a lost response
 * works with the same token). See {@link WalletRails} for how money moves.
 */
@RestController
@RequestMapping("/v1")
public class TopupController {

    private final WalletRails walletRails;
    private final AuthSessionStore sessionStore;
    private final PinTokenStore pinTokenStore;

    public TopupController(WalletRails walletRails, AuthSessionStore sessionStore, PinTokenStore pinTokenStore) {
        this.walletRails = walletRails;
        this.sessionStore = sessionStore;
        this.pinTokenStore = pinTokenStore;
    }

    @PostMapping("/topups")
    public ResponseEntity<Map<String, Object>> topup(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @RequestHeader(value = "Pin-Token", required = false) String pinToken,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @Valid @RequestBody TopupRequest request
    ) {
        String userId = sessionStore.requireUserId(authorization);
        String key = requireKey(idempotencyKey);
        var replay = walletRails.byKey(userId, "topup", key);
        if (replay.isPresent()) return ResponseEntity.ok(replay.get().body());
        pinTokenStore.consume(userId, pinToken);
        return ResponseEntity.ok(walletRails.startTopup(userId, request.rail(), request.destination_phone(),
            request.amount_minor(), currency(request.currency()), key).body());
    }

    @GetMapping("/topups/{id}")
    public ResponseEntity<Map<String, Object>> topupById(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id
    ) {
        String userId = sessionStore.requireUserId(authorization);
        return ResponseEntity.ok(walletRails.findOwned(userId, "topup", id)
            // 404 for unknown OR not-owned: never confirm existence to another user.
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Top-up not found."))
            .body());
    }

    @PostMapping("/withdrawals")
    public ResponseEntity<Map<String, Object>> withdraw(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @RequestHeader(value = "Pin-Token", required = false) String pinToken,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @Valid @RequestBody WithdrawalRequest request
    ) {
        String userId = sessionStore.requireUserId(authorization);
        String key = requireKey(idempotencyKey);
        var replay = walletRails.byKey(userId, "withdrawal", key);
        if (replay.isPresent()) return ResponseEntity.ok(replay.get().body());
        pinTokenStore.consume(userId, pinToken);
        return ResponseEntity.ok(walletRails.startWithdrawal(userId, request.rail(), request.destination_phone(),
            request.amount_minor(), currency(request.currency()), key).body());
    }

    @GetMapping("/withdrawals/{id}")
    public ResponseEntity<Map<String, Object>> withdrawalById(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id
    ) {
        String userId = sessionStore.requireUserId(authorization);
        return ResponseEntity.ok(walletRails.findOwned(userId, "withdrawal", id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Withdrawal not found."))
            .body());
    }

    private static String requireKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required.");
        }
        return idempotencyKey.trim();
    }

    private static String currency(String raw) {
        String c = raw == null ? "" : raw.trim().toUpperCase();
        if (!c.equals("SLE") && !c.equals("USD")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "currency must be SLE or USD.");
        }
        return c;
    }

    public record TopupRequest(
        @NotBlank(message = "rail is required") String rail,
        @NotBlank(message = "destination_phone is required") String destination_phone,
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency
    ) {}

    /** {@code rail} is optional: the network is read from the number when it is left out. */
    public record WithdrawalRequest(
        String rail,
        @NotBlank(message = "destination_phone is required") String destination_phone,
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency
    ) {}
}
