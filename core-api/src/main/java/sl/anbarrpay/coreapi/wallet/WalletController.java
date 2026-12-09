package sl.anbarrpay.coreapi.wallet;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.auth.AuthSessionStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

@RestController
@RequestMapping("/v1")
public class WalletController {

    private static final int DEFAULT_LIMIT = 25;
    private static final int MAX_LIMIT = 100;

    private final LedgerWalletService ledgerWalletService;
    private final AuthSessionStore sessionStore;

    public WalletController(LedgerWalletService ledgerWalletService, AuthSessionStore sessionStore) {
        this.ledgerWalletService = ledgerWalletService;
        this.sessionStore = sessionStore;
    }

    @GetMapping("/wallets")
    public ResponseEntity<Map<String, Object>> wallets(@RequestHeader(value = "Authorization", required = false) String authorization) {
        String userId = sessionStore.requireUserId(authorization);
        List<Map<String, Object>> wallets = ledgerWalletService.walletsForUser(userId).stream()
            .map(WalletController::toWalletBody)
            .collect(Collectors.toList());
        return ResponseEntity.ok(Map.of("wallets", wallets));
    }

    @GetMapping("/wallets/{id}")
    public ResponseEntity<Map<String, Object>> wallet(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id) {
        String userId = sessionStore.requireUserId(authorization);
        // 404 for unknown OR not-owned wallets: existence of a foreign wallet is
        // not disclosed. The old "does not belong to you" 400 was an oracle.
        if (!ledgerWalletService.userOwnsWallet(userId, id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Wallet not found.");
        }
        LedgerWalletService.WalletRecord wallet = ledgerWalletService.getWallet(id);
        return ResponseEntity.ok(toWalletBody(wallet));
    }

    @GetMapping("/wallets/{id}/transactions")
    public ResponseEntity<Map<String, Object>> walletTransactions(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id,
        @RequestParam(defaultValue = "25") int limit,
        @RequestParam(required = false) String cursor
    ) {
        String userId = sessionStore.requireUserId(authorization);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and " + MAX_LIMIT + ".");
        }
        if (!ledgerWalletService.userOwnsWallet(userId, id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Wallet not found.");
        }

        LedgerWalletService.StatementPage page = ledgerWalletService.statement(id, limit, cursor);
        List<Map<String, Object>> entries = page.entries().stream()
            .map(entry -> {
                Map<String, Object> entryMap = new LinkedHashMap<>();
                entryMap.put("entry_id", entry.entry_id());
                entryMap.put("journal_id", entry.journal_id());
                entryMap.put("journal_type", entry.journal_type());
                entryMap.put("direction", entry.direction());
                entryMap.put("amount_minor", entry.amount_minor());
                entryMap.put("currency", entry.currency());
                entryMap.put("created_at", entry.created_at());
                return entryMap;
            })
            .collect(Collectors.toList());

        return ResponseEntity.ok(Map.of(
            "entries", entries,
            "next_page_token", page.nextPageToken() == null ? "" : page.nextPageToken()
        ));
    }

    private static Map<String, Object> toWalletBody(LedgerWalletService.WalletRecord wallet) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", wallet.id());
        body.put("currency", wallet.currency());
        body.put("available_minor", wallet.available_minor());
        body.put("held_minor", wallet.held_minor());
        body.put("total_minor", wallet.total_minor());
        body.put("status", wallet.status());
        return body;
    }
}
