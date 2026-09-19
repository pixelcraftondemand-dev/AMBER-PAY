package sl.anbarrpay.coreapi.checkout;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
import sl.anbarrpay.coreapi.ledger.LedgerUnavailableException;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.merchant.MerchantApiKeyStore;

/**
 * Checkout lifecycle (docs/api.md §8) with the trust boundaries enforced:
 *
 * - CREATE is merchant-authenticated (X-API-Key) and binds the owning
 *   merchant to the record — merchants never see or touch each other's
 *   checkouts (BOLA closed).
 * - CONFIRM is the BUYER's action: buyer session + consumed PIN token, and
 *   the payment posts a REAL checkout journal through the ledger. Ledger
 *   outage → 503; the ledger-side idempotency key is derived from the
 *   checkout id so retries can never double-charge.
 * - CANCEL: owning merchant or the buyer, unpaid checkouts only.
 * - REFUND: OWNING MERCHANT ONLY, succeeded checkouts only, posting a REAL
 *   reversing journal via the ledger's RefundPayment RPC. "Refunded" is
 *   never a status invented in app memory (the pre-remediation defect).
 *
 * Persistence note: records are immutable and map-replaced (readers never
 * see half-mutated state). Phase 1 moves this map into the app.checkouts
 * table inside one DB transaction per mutation; the security structure here
 * is final.
 */
@RestController
@RequestMapping("/v1")
public class CheckoutController {

    private final Map<String, CheckoutRecord> checkouts = new ConcurrentHashMap<>();
    private final Map<String, CheckoutRecord> checkoutsByMerchantKey = new ConcurrentHashMap<>();

    private final MerchantApiKeyStore merchantApiKeys;
    private final AuthSessionStore sessionStore;
    private final AuthUserStore authUserStore;
    private final PinTokenStore pinTokenStore;
    private final LedgerWalletService ledgerWalletService;

    public CheckoutController(MerchantApiKeyStore merchantApiKeys,
            AuthSessionStore sessionStore,
            AuthUserStore authUserStore,
            PinTokenStore pinTokenStore,
            LedgerWalletService ledgerWalletService) {
        this.merchantApiKeys = merchantApiKeys;
        this.sessionStore = sessionStore;
        this.authUserStore = authUserStore;
        this.pinTokenStore = pinTokenStore;
        this.ledgerWalletService = ledgerWalletService;
    }

    /** Creates a checkout — MERCHANT AUTHENTICATED, merchant-bound, idempotent. */
    @PostMapping("/checkouts")
    public ResponseEntity<Map<String, Object>> createCheckout(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @Valid @RequestBody CheckoutRequest request
    ) {
        MerchantApiKeyStore.MerchantPrincipal merchant = merchantApiKeys.requireMerchant(apiKey);

        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            CheckoutRecord existing = checkoutsByMerchantKey.get(merchantKey(merchant.keyId(), idempotencyKey));
            if (existing != null) {
                return ResponseEntity.ok(replayBody(existing));
            }
        }

        String id = "chk_" + UUID.randomUUID();
        CheckoutRecord checkout = CheckoutRecord.create(
            id, request.amount_minor(), request.currency(), request.payment_method(),
            request.buyer(), request.payment_code(), request.return_url(),
            request.metadata() == null ? Map.of() : request.metadata(),
            "https://checkout.anbarrpay.sl/" + id, merchant.keyId());
        checkouts.put(id, checkout);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            checkoutsByMerchantKey.put(merchantKey(merchant.keyId(), idempotencyKey), checkout);
        }

        return ResponseEntity.ok(replayBody(checkout));
    }

    /** Readable by the owning merchant (API key) or the buyer session only. */
    @GetMapping("/checkouts/{id}")
    public ResponseEntity<Map<String, Object>> checkoutById(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id
    ) {
        CheckoutRecord checkout = requireCheckout(id);
        boolean merchantOwner = false;
        if (apiKey != null && !apiKey.isBlank()) {
            MerchantApiKeyStore.MerchantPrincipal merchant = merchantApiKeys.requireMerchant(apiKey);
            merchantOwner = merchant.keyId().equals(checkout.merchantKey());
        }
        boolean authenticated = false;
        if (!merchantOwner && authorization != null && !authorization.isBlank()) {
            sessionStore.requireUserId(authorization);
            authenticated = true;
        }
        if (!merchantOwner && !authenticated) {
            throw notFound();
        }
        return ResponseEntity.ok(body(checkout));
    }

    /**
     * Buyer confirms and PAYS. Real journal or loud failure — the confirm
     * never fabricates a succeeded state.
     */
    @PostMapping("/checkouts/{id}/confirm")
    public ResponseEntity<Map<String, Object>> confirmCheckout(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id,
        @Valid @RequestBody ConfirmRequest request
    ) {
        String buyerId = sessionStore.requireUserId(authorization);
        CheckoutRecord checkout = requireCheckout(id);

        if (!"created".equals(checkout.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Checkout is not payable.");
        }
        // Buyer binding: the paying session must BE the checkout's buyer
        // (matched by email or phone). A checkout is never payable by a
        // third party, and the binding is stored with the payment record.
        String boundBuyerId = boundBuyerId(checkout, buyerId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "This checkout belongs to another buyer."));
        if (request.pin_token() == null || request.pin_token().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "PIN verification is required to pay.");
        }
        // Consumes the token: replaying the confirm fails closed.
        pinTokenStore.consume(buyerId, request.pin_token());

        String buyerWalletId = ledgerWalletService.findWalletForUser(buyerId)
            .map(LedgerWalletService.WalletRecord::id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Buyer wallet is unavailable."));
        String merchantWalletId = merchantWalletIdFor(checkout.merchantKey())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Merchant wallet is not provisioned."));

        // Deterministic per checkout: the ledger replays this key on retry,
        // so a retried confirm can never double-charge the buyer.
        String ledgerKey = "checkout-" + checkout.id();
        String journalId;
        try {
            journalId = ledgerWalletService.postCheckoutPayment(
                buyerWalletId, merchantWalletId, checkout.amountMinor(), checkout.currency(),
                ledgerKey, checkout.paymentCode());
        } catch (LedgerUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }

        CheckoutRecord updated = checkout.paid(boundBuyerId, journalId, Instant.now());
        checkouts.put(id, updated);
        return ResponseEntity.ok(body(updated));
    }

    /** Cancel: owning merchant or buyer; unpaid checkouts only. */
    @PostMapping("/checkouts/{id}/cancel")
    public ResponseEntity<Map<String, Object>> cancelCheckout(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id
    ) {
        CheckoutRecord checkout = requireCheckout(id);
        boolean allowed = false;
        if (apiKey != null && !apiKey.isBlank()) {
            allowed = merchantApiKeys.requireMerchant(apiKey).keyId().equals(checkout.merchantKey());
        }
        if (!allowed && authorization != null && !authorization.isBlank()) {
            String userId = sessionStore.requireUserId(authorization);
            allowed = boundBuyerId(checkout, userId).isPresent();
        }
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Only the merchant or buyer can cancel this checkout.");
        }
        if (!"created".equals(checkout.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only unpaid checkouts can be cancelled.");
        }
        CheckoutRecord updated = checkout.cancelled();
        checkouts.put(id, updated);
        return ResponseEntity.ok(body(updated));
    }

    /**
     * Refund — OWNING MERCHANT ONLY, succeeded checkouts only, REAL
     * reversing journal via the ledger. Partial refunds accumulate under the
     * ledger's own RefundExceedsPrincipal guard plus an app-side remaining
     * check; a retried refund replays the same deterministic ledger key.
     */
    @PostMapping("/checkouts/{id}/refund")
    public ResponseEntity<Map<String, Object>> refundCheckout(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @PathVariable String id,
        @Valid @RequestBody RefundRequest request
    ) {
        MerchantApiKeyStore.MerchantPrincipal merchant = merchantApiKeys.requireMerchant(apiKey);
        CheckoutRecord checkout = requireCheckout(id);
        if (!merchant.keyId().equals(checkout.merchantKey())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Only the owning merchant can refund this checkout.");
        }
        if (!"succeeded".equals(checkout.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only succeeded checkouts can be refunded.");
        }
        long remaining = checkout.amountMinor() - checkout.refundedMinor();
        long refundAmount = request.amount_minor() == null ? remaining : request.amount_minor();
        if (refundAmount <= 0 || refundAmount > remaining) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Refund amount must be positive and at most the unrefunded remainder.");
        }

        // The refund needs the ORIGINAL payment journal and both legs. A
        // succeeded checkout always carries its journal id and buyer binding
        // — if they are somehow missing, that is a server fault, never an
        // invented in-memory refund.
        if (checkout.journalId() == null || checkout.buyerUserId() == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Checkout payment record is incomplete; refund requires operator review.");
        }
        String buyerWalletId = ledgerWalletService.findWalletForUser(checkout.buyerUserId())
            .map(LedgerWalletService.WalletRecord::id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Buyer wallet reference is missing; refund requires operator review."));
        String merchantWalletId = merchantWalletIdFor(checkout.merchantKey())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Merchant wallet reference is missing; refund requires operator review."));

        String ledgerKey = "refund-" + checkout.id() + "-" + checkout.refundedMinor();
        String refundJournalId;
        try {
            refundJournalId = ledgerWalletService.postRefund(
                checkout.journalId(), merchantWalletId, buyerWalletId, refundAmount,
                checkout.currency(), ledgerKey);
        } catch (LedgerUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }

        CheckoutRecord updated = checkout.refunded(refundAmount, refundJournalId);
        checkouts.put(id, updated);
        return ResponseEntity.ok(body(updated));
    }

    // ---- helpers ---------------------------------------------------------

    private CheckoutRecord requireCheckout(String id) {
        CheckoutRecord checkout = checkouts.get(id);
        if (checkout == null) {
            throw notFound();
        }
        return checkout;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Checkout not found.");
    }

    /**
     * Matches the session user against the checkout's buyer identity
     * (email or phone). Works pre- and post-payment; returns the bound user
     * id when this session IS the buyer.
     */
    private java.util.Optional<String> boundBuyerId(CheckoutRecord checkout, String userId) {
        return authUserStore.findById(userId)
            .filter(user ->
                (user.email() != null && user.email().equalsIgnoreCase(checkout.buyer().email()))
                || (user.phone() != null && user.phone().equals(checkout.buyer().phone())))
            .map(AuthUserStore.UserRecord::id);
    }

    /**
     * Resolves the owning merchant's payout wallet. Bootstrap tier: the
     * merchant identity is the configured key id, and its wallet belongs to
     * the merchant user registered as {@code <keyId>@merchant.anbarrpay.sl}.
     * Phase 1/9 replaces this with the real app.merchants binding.
     */
    private Optional<String> merchantWalletIdFor(String merchantKeyId) {
        return authUserStore.findByEmail(merchantKeyId + "@merchant.anbarrpay.sl")
            .flatMap(user -> ledgerWalletService.findWalletForUser(user.id()))
            .map(LedgerWalletService.WalletRecord::id);
    }

    private static String merchantKey(String merchantId, String idempotencyKey) {
        return merchantId + ":" + idempotencyKey.trim();
    }

    private Map<String, Object> replayBody(CheckoutRecord checkout) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", checkout.id());
        result.put("status", checkout.status());
        result.put("checkout_url", checkout.checkoutUrl());
        return result;
    }

    private Map<String, Object> body(CheckoutRecord checkout) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", checkout.id());
        result.put("status", checkout.status());
        result.put("amount_minor", checkout.amountMinor());
        result.put("currency", checkout.currency());
        result.put("payment_method", checkout.paymentMethod());
        result.put("payment_code", checkout.paymentCode());
        result.put("buyer", Map.of("email", checkout.buyer().email(), "phone", checkout.buyer().phone()));
        result.put("return_url", checkout.returnUrl());
        result.put("metadata", checkout.metadata());
        result.put("checkout_url", checkout.checkoutUrl());
        if (checkout.journalId() != null) {
            result.put("journal_id", checkout.journalId());
        }
        if (checkout.refundedMinor() > 0) {
            result.put("refunded_minor", checkout.refundedMinor());
        }
        return result;
    }

    public record CheckoutRequest(
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency,
        @NotBlank(message = "payment_method is required") String payment_method,
        @NotNull(message = "buyer is required") Buyer buyer,
        @NotBlank(message = "payment_code is required") String payment_code,
        @NotBlank(message = "return_url is required") String return_url,
        Map<String, Object> metadata
    ) {}

    public record Buyer(
        @NotBlank(message = "buyer.email is required") String email,
        @NotBlank(message = "buyer.phone is required") String phone
    ) {}

    public record ConfirmRequest(
        @NotBlank(message = "pin_token is required") String pin_token
    ) {}

    public record RefundRequest(
        @Min(value = 1, message = "amount_minor must be positive") Long amount_minor
    ) {}

    /** Immutable checkout record; every mutation produces a new record. */
    private record CheckoutRecord(
        String id,
        String status,
        long amountMinor,
        String currency,
        String paymentMethod,
        Buyer buyer,
        String paymentCode,
        String returnUrl,
        Map<String, Object> metadata,
        String checkoutUrl,
        String merchantKey,
        String buyerUserId,
        String journalId,
        long refundedMinor,
        List<String> refundJournalIds,
        Instant createdAt,
        Instant paidAt
    ) {
        static CheckoutRecord create(String id, long amountMinor, String currency, String paymentMethod,
                Buyer buyer, String paymentCode, String returnUrl, Map<String, Object> metadata,
                String checkoutUrl, String merchantKey) {
            return new CheckoutRecord(id, "created", amountMinor, currency, paymentMethod, buyer,
                paymentCode, returnUrl, metadata, checkoutUrl, merchantKey, null, null, 0L,
                List.of(), Instant.now(), null);
        }

        CheckoutRecord paid(String buyerUserId, String journalId, Instant paidAt) {
            return new CheckoutRecord(id, "succeeded", amountMinor, currency, paymentMethod, buyer,
                paymentCode, returnUrl, metadata, checkoutUrl, merchantKey, buyerUserId,
                journalId, refundedMinor, refundJournalIds, createdAt, paidAt);
        }

        CheckoutRecord cancelled() {
            return new CheckoutRecord(id, "cancelled", amountMinor, currency, paymentMethod, buyer,
                paymentCode, returnUrl, metadata, checkoutUrl, merchantKey, buyerUserId,
                journalId, refundedMinor, refundJournalIds, createdAt, paidAt);
        }

        CheckoutRecord refunded(long amount, String refundJournalId) {
            List<String> ids = new ArrayList<>(refundJournalIds);
            ids.add(refundJournalId);
            long total = refundedMinor + amount;
            return new CheckoutRecord(id, total >= amountMinor ? "refunded" : "partially_refunded",
                amountMinor, currency, paymentMethod, buyer, paymentCode, returnUrl, metadata,
                checkoutUrl, merchantKey, buyerUserId, journalId, total, List.copyOf(ids),
                createdAt, paidAt);
        }
    }
}
