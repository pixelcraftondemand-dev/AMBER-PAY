package sl.anbarrpay.coreapi.transfer;

import sl.anbarrpay.coreapi.compliance.AuditLog;
import sl.anbarrpay.coreapi.compliance.KycService;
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
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.auth.PinTokenStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

@RestController
@RequestMapping("/v1")
public class TransferController {

    private final AuthUserStore authUserStore;
    private final LedgerWalletService ledgerWalletService;
    private final AuthSessionStore sessionStore;
    private final PinTokenStore pinTokenStore;
    private final KycService kyc;
    private final AuditLog audit;

    public TransferController(AuthUserStore authUserStore, LedgerWalletService ledgerWalletService,
            AuthSessionStore sessionStore, PinTokenStore pinTokenStore, KycService kyc, AuditLog audit) {
        this.authUserStore = authUserStore;
        this.ledgerWalletService = ledgerWalletService;
        this.sessionStore = sessionStore;
        this.pinTokenStore = pinTokenStore;
        this.kyc = kyc;
        this.audit = audit;
    }

    @PostMapping("/transfers")
    public ResponseEntity<Map<String, Object>> transfer(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @RequestHeader(value = "Pin-Token", required = false) String pinToken,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @Valid @RequestBody TransferRequest request
    ) {
        String payerUserId = sessionStore.requireUserId(authorization);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required.");
        }
        // Consumes the token: a stolen or replayed pin_token fails the second call.
        pinTokenStore.consume(payerUserId, pinToken);

        AuthUserStore.UserRecord recipient = authUserStore.findByEmailOrPhone(request.recipient_email_or_phone())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Recipient not found."));

        // KYC tier limits (docs/kyc-aml.md): reserved before posting, given back on failure.
        kyc.reserve(payerUserId, request.amount_minor(), request.currency());
        LedgerWalletService.TransferResult result;
        try {
            result = ledgerWalletService.postTransfer(
                payerUserId,
                recipient.id(),
                request.amount_minor(),
                request.currency(),
                request.note(),
                idempotencyKey.trim()
            );
        } catch (RuntimeException e) {
            kyc.release(payerUserId, request.amount_minor(), request.currency());
            throw e;
        }
        if ("failed".equalsIgnoreCase(String.valueOf(result.status()))) {
            kyc.release(payerUserId, request.amount_minor(), request.currency());
        }
        audit.record(payerUserId, "transfer.created", "transfer", result.id(), Map.of(
            "amount_minor", request.amount_minor(), "currency", request.currency(),
            "recipient", recipient.id(), "status", String.valueOf(result.status())));

        // journal_id is present ONLY when the ledger confirmed the posting;
        // for pending/unknown transfers the field is omitted (never null in a
        // response body, never a fabricated value).
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("id", result.id());
        body.put("status", result.status());
        body.put("state", result.state());
        if (result.journalId() != null) {
            body.put("journal_id", result.journalId());
        }
        body.put("fee_minor", result.feeMinor());
        body.put("tax_minor", result.taxMinor());
        body.put("total_minor", result.totalMinor());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/transfers/{id}")
    public ResponseEntity<Map<String, Object>> transferById(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id
    ) {
        String userId = sessionStore.requireUserId(authorization);
        LedgerWalletService.TransferResult result = ledgerWalletService.getTransfer(id)
            // 404 for unknown OR not-owned: never confirm existence to another user.
            .filter(transfer -> userId.equals(transfer.payerUserId()) || userId.equals(transfer.payeeUserId()))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transfer not found."));

        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("id", result.id());
        body.put("status", result.status());
        body.put("state", result.state());
        if (result.journalId() != null) {
            body.put("journal_id", result.journalId());
        }
        body.put("fee_minor", result.feeMinor());
        body.put("tax_minor", result.taxMinor());
        body.put("total_minor", result.totalMinor());
        return ResponseEntity.ok(body);
    }

    public record TransferRequest(
        @NotBlank(message = "recipient_email_or_phone is required") String recipient_email_or_phone,
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency,
        String note
    ) {}
}
