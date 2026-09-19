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
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

@RestController
@RequestMapping("/v1")
public class TopupController {

    private final LedgerWalletService ledgerWalletService;
    private final AuthSessionStore sessionStore;
    private final PinTokenStore pinTokenStore;

    public TopupController(LedgerWalletService ledgerWalletService, AuthSessionStore sessionStore,
            PinTokenStore pinTokenStore) {
        this.ledgerWalletService = ledgerWalletService;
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
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required.");
        }
        // Consumes the token: a stolen or replayed pin_token fails the second call.
        pinTokenStore.consume(userId, pinToken);

        LedgerWalletService.TopupResult result = ledgerWalletService.postTopup(
            userId,
            request.rail(),
            request.destination_phone(),
            request.amount_minor(),
            request.currency(),
            idempotencyKey.trim()
        );

        // LinkedHashMap, not Map.of: rail_reference is legitimately null while
        // the top-up awaits rail confirmation, and Map.of rejects null values.
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("id", result.id());
        body.put("status", result.status());
        body.put("state", result.state());
        body.put("rail", result.rail());
        body.put("destination_phone", result.destination_phone());
        body.put("amount_minor", result.amount_minor());
        body.put("currency", result.currency());
        body.put("rail_reference", result.rail_reference());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/topups/{id}")
    public ResponseEntity<Map<String, Object>> topupById(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id
    ) {
        String userId = sessionStore.requireUserId(authorization);
        LedgerWalletService.TopupResult result = ledgerWalletService.getTopup(id)
            // 404 for unknown OR not-owned: never confirm existence to another user.
            .filter(topup -> userId.equals(topup.ownerUserId()))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Top-up not found."));

        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("id", result.id());
        body.put("status", result.status());
        body.put("state", result.state());
        body.put("rail", result.rail());
        body.put("destination_phone", result.destination_phone());
        body.put("amount_minor", result.amount_minor());
        body.put("currency", result.currency());
        body.put("rail_reference", result.rail_reference());
        return ResponseEntity.ok(body);
    }

    public record TopupRequest(
        @NotBlank(message = "rail is required") String rail,
        @NotBlank(message = "destination_phone is required") String destination_phone,
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency
    ) {}
}
