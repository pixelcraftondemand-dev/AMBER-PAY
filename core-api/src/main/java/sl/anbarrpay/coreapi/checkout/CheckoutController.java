package sl.anbarrpay.coreapi.checkout;

import sl.anbarrpay.coreapi.compliance.AuditLog;
import sl.anbarrpay.coreapi.compliance.KycService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.api.PaymentsProperties;
import sl.anbarrpay.coreapi.auth.AuthSessionStore;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.auth.PinTokenStore;
import sl.anbarrpay.coreapi.ledger.LedgerUnavailableException;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.merchant.MerchantApiKeyStore;
import sl.anbarrpay.coreapi.webhook.WebhookOutbox;

/**
 * Checkout lifecycle (docs/api.md §5) with the trust boundaries enforced:
 *
 * - CREATE is merchant-authenticated (X-API-Key) and binds the owning
 *   merchant to the record — merchants never see or touch each other's
 *   checkouts (BOLA closed). Idempotent per (merchant, Idempotency-Key).
 * - READ: the owning merchant or the checkout's own buyer. Any other session
 *   gets 404, so checkout ids cannot be probed.
 * - CONFIRM (wallet) is the BUYER's action: buyer session + consumed PIN
 *   token, and the payment posts a REAL checkout journal through the ledger.
 * - PAY-MOBILE-MONEY: owning merchant (server-to-server, the usual case for a
 *   marketplace) or the buyer asks the rail to collect; the checkout is
 *   processing until a SIGNED rail callback settles it
 *   ({@link MobileMoneyCollections}).
 * - CANCEL: owning merchant or the buyer, unpaid checkouts only.
 * - REFUND: OWNING MERCHANT ONLY, posting a REAL reversing journal. A wallet
 *   payment is returned to the buyer's wallet; a mobile-money payment is
 *   returned to the rail bridge and paid out to the phone that paid
 *   ({@link RefundPayouts}); a failed payout is retried, never re-refunded.
 *
 * Persistence: app.checkouts via {@link CheckoutStore}. Every change is a
 * conditional update; any webhook it triggers is written to the outbox in the
 * same database transaction.
 */
@RestController
@RequestMapping("/v1")
public class CheckoutController {

    private static final Set<String> CURRENCIES = Set.of("SLE", "USD");
    private static final Set<String> PAYMENT_METHODS = Set.of("wallet", "mobile_money", "card", "bank");
    private static final Pattern PHONE = Pattern.compile("^\\+?[0-9]{8,15}$");

    private final CheckoutStore store;
    private final RefundPayouts refundPayouts;
    private final MerchantApiKeyStore merchantApiKeys;
    private final AuthSessionStore sessionStore;
    private final AuthUserStore authUserStore;
    private final PinTokenStore pinTokenStore;
    private final LedgerWalletService ledgerWalletService;
    private final MerchantWallets merchantWallets;
    private final MobileMoneyCollections collections;
    private final WebhookOutbox outbox;
    private final PaymentsProperties payments;
    private final TransactionTemplate tx;
    private final KycService kyc;
    private final AuditLog audit;
    private final DealGuard dealGuard;

    public CheckoutController(CheckoutStore store,
            MerchantApiKeyStore merchantApiKeys,
            AuthSessionStore sessionStore,
            AuthUserStore authUserStore,
            PinTokenStore pinTokenStore,
            LedgerWalletService ledgerWalletService,
            MerchantWallets merchantWallets,
            MobileMoneyCollections collections,
            WebhookOutbox outbox,
            PaymentsProperties payments,
            TransactionTemplate tx,
            KycService kyc,
            AuditLog audit,
            DealGuard dealGuard,
            RefundPayouts refundPayouts) {
        this.dealGuard = dealGuard;
        this.refundPayouts = refundPayouts;
        this.kyc = kyc;
        this.audit = audit;
        this.store = store;
        this.merchantApiKeys = merchantApiKeys;
        this.sessionStore = sessionStore;
        this.authUserStore = authUserStore;
        this.pinTokenStore = pinTokenStore;
        this.ledgerWalletService = ledgerWalletService;
        this.merchantWallets = merchantWallets;
        this.collections = collections;
        this.outbox = outbox;
        this.payments = payments;
        this.tx = tx;
    }

    /** Creates a checkout — MERCHANT AUTHENTICATED, merchant-bound, idempotent. */
    @PostMapping("/checkouts")
    public ResponseEntity<Map<String, Object>> createCheckout(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @Valid @RequestBody CheckoutRequest request
    ) {
        MerchantApiKeyStore.MerchantPrincipal merchant = merchantApiKeys.requireMerchant(apiKey);

        String currency = request.currency().trim().toUpperCase();
        if (!CURRENCIES.contains(currency)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "currency must be SLE or USD.");
        }
        String paymentMethod = request.payment_method().trim().toLowerCase();
        if (!PAYMENT_METHODS.contains(paymentMethod)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "payment_method must be one of wallet, mobile_money, card, bank.");
        }
        String key = idempotencyKey == null || idempotencyKey.isBlank() ? null : idempotencyKey.trim();
        if (key != null) {
            Optional<CheckoutRecord> existing = store.findByIdempotencyKey(merchant.keyId(), key);
            if (existing.isPresent()) {
                return ResponseEntity.ok(replayBody(existing.get()));
            }
        }

        String id = "chk_" + UUID.randomUUID();
        Instant now = Instant.now();
        CheckoutRecord checkout = store.insert(new CheckoutRecord(
            id, merchant.keyId(), key, "created", request.amount_minor(), currency, paymentMethod,
            request.buyer().email().trim(), request.buyer().phone().trim(), null,
            request.payment_code(), request.return_url(), "https://checkout.anbarrpay.sl/" + id,
            request.metadata() == null ? Map.of() : request.metadata(),
            null, 0L, List.of(), null, null, null, null, null,
            now.plus(payments.getCheckoutTtlMinutes(), ChronoUnit.MINUTES), null, now,
            Boolean.TRUE.equals(request.escrow()), null, null));
        audit.record("merchant:" + merchant.keyId(), "checkout.created", "checkout", id,
            Map.of("amount_minor", request.amount_minor(), "currency", currency));
        return ResponseEntity.ok(replayBody(checkout));
    }

    /** Readable by the owning merchant (API key) or the checkout's buyer only. */
    @GetMapping("/checkouts/{id}")
    public ResponseEntity<Map<String, Object>> checkoutById(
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
            allowed = boundBuyerId(checkout, sessionStore.requireUserId(authorization)).isPresent();
        }
        if (!allowed) {
            throw notFound();
        }
        return ResponseEntity.ok(body(checkout));
    }

    /**
     * Buyer confirms and PAYS from their Anbarr wallet. Real journal or loud
     * failure — the confirm never fabricates a succeeded state.
     */
    @PostMapping("/checkouts/{id}/confirm")
    public ResponseEntity<Map<String, Object>> confirmCheckout(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id,
        @Valid @RequestBody ConfirmRequest request
    ) {
        String buyerId = sessionStore.requireUserId(authorization);
        CheckoutRecord checkout = requireCheckout(id);
        requirePayable(checkout);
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
        String merchantWalletId = merchantWallets.walletFor(checkout.merchantKey())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Merchant wallet is not provisioned."));

        // Deterministic per checkout: the ledger replays this key on retry,
        // so a retried confirm can never double-charge the buyer.
        // Wallet payments count against the buyer's KYC tier limits, like transfers.
        kyc.reserve(buyerId, checkout.amountMinor(), checkout.currency());
        String journalId;
        try {
            journalId = ledgerWalletService.postCheckoutPayment(
                buyerWalletId, merchantWalletId, checkout.amountMinor(), checkout.currency(),
                "checkout-" + checkout.id(), checkout.paymentCode());
        } catch (LedgerUnavailableException ex) {
            kyc.release(buyerId, checkout.amountMinor(), checkout.currency());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        } catch (RuntimeException ex) {
            kyc.release(buyerId, checkout.amountMinor(), checkout.currency());
            throw ex;
        }
        // DealGuard: hold before marking paid; a retry replays both ledger keys.
        String holdId;
        try {
            holdId = dealGuard.holdFor(checkout, merchantWalletId);
        } catch (LedgerUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }

        CheckoutRecord updated = tx.execute(s -> store.markPaidFromWallet(id, boundBuyerId, journalId)
            .map(paidNow -> dealGuard.recordHold(paidNow, holdId))
            .map(paid -> {
                outbox.enqueue("checkout.succeeded", paid);
                return paid;
            })
            .orElse(null));
        if (updated == null) {
            // Another request settled it first; the ledger key made this post a replay.
            kyc.release(buyerId, checkout.amountMinor(), checkout.currency());
            return ResponseEntity.ok(body(requireCheckout(id)));
        }
        audit.record(buyerId, "checkout.paid", "checkout", id, Map.of("method", "wallet",
            "amount_minor", checkout.amountMinor(), "currency", checkout.currency(), "journal", journalId));
        return ResponseEntity.ok(body(updated));
    }

    /**
     * Starts a mobile-money payment: the rail prompts the subscriber's phone.
     * Returns 202 with status 'processing'; the merchant learns the outcome
     * from the checkout.succeeded / checkout.failed webhook (or by polling).
     */
    @PostMapping("/checkouts/{id}/pay-mobile-money")
    public ResponseEntity<Map<String, Object>> payWithMobileMoney(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String id,
        @Valid @RequestBody MobileMoneyRequest request
    ) {
        CheckoutRecord checkout = requireCheckout(id);
        boolean allowed = false;
        if (apiKey != null && !apiKey.isBlank()) {
            allowed = merchantApiKeys.requireMerchant(apiKey).keyId().equals(checkout.merchantKey());
        }
        if (!allowed && authorization != null && !authorization.isBlank()) {
            allowed = boundBuyerId(checkout, sessionStore.requireUserId(authorization)).isPresent();
        }
        if (!allowed) {
            throw notFound();
        }
        requirePayable(checkout);

        String phone = request.phone() == null || request.phone().isBlank()
            ? checkout.buyerPhone() : request.phone();
        phone = phone.replaceAll("[\\s-]", "");
        if (!PHONE.matcher(phone).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "phone must be a mobile number in E.164 form.");
        }

        CheckoutRecord started = collections.initiate(checkout, request.rail(), phone);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body(started));
    }

    /**
     * DealGuard release — OWNING MERCHANT ONLY. The buyer has the goods (or the marketplace's
     * protection window has passed), so the held payment becomes spendable for the merchant.
     */
    @PostMapping("/checkouts/{id}/release")
    public ResponseEntity<Map<String, Object>> releaseCheckout(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @PathVariable String id
    ) {
        MerchantApiKeyStore.MerchantPrincipal merchant = merchantApiKeys.requireMerchant(apiKey);
        CheckoutRecord checkout = requireCheckout(id);
        if (!merchant.keyId().equals(checkout.merchantKey())) {
            throw notFound();
        }
        return ResponseEntity.ok(body(dealGuard.release(checkout, "merchant:" + merchant.keyId())));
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
        CheckoutRecord updated = store.markCancelled(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                "Only unpaid checkouts can be cancelled."));
        audit.record(apiKey != null && !apiKey.isBlank() ? "merchant:" + checkout.merchantKey() : "buyer",
            "checkout.cancelled", "checkout", id, null);
        return ResponseEntity.ok(body(updated));
    }

    /**
     * Refund — OWNING MERCHANT ONLY, paid checkouts only, REAL reversing
     * journal via the ledger. Partial refunds accumulate under the ledger's
     * RefundExceedsPrincipal guard plus a conditional app-side update; a
     * retried refund replays the same deterministic ledger key.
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
        if (!Set.of("succeeded", "partially_refunded").contains(checkout.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only paid checkouts can be refunded.");
        }
        long remaining = checkout.amountMinor() - checkout.refundedMinor();
        long refundAmount = request.amount_minor() == null ? remaining : request.amount_minor();
        if (refundAmount <= 0 || refundAmount > remaining) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Refund amount must be positive and at most the unrefunded remainder.");
        }

        // The refund needs the ORIGINAL payment journal and both legs. If they
        // are missing that is a server fault, never an invented refund.
        if (checkout.journalId() == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Checkout payment record is incomplete; refund requires operator review.");
        }
        String refundToAccountId = refundDestination(checkout);
        String merchantWalletId = merchantWallets.walletFor(checkout.merchantKey())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Merchant wallet reference is missing; refund requires operator review."));

        // DealGuard: the reversal comes out of the merchant wallet, so lift the hold first.
        dealGuard.releaseForRefund(checkout, "merchant:" + merchant.keyId());

        String ledgerKey = "refund-" + checkout.id() + "-" + checkout.refundedMinor();
        String refundJournalId;
        try {
            refundJournalId = ledgerWalletService.postRefund(
                checkout.journalId(), merchantWalletId, refundToAccountId, refundAmount,
                checkout.currency(), ledgerKey);
        } catch (LedgerUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }

        CheckoutRecord updated = tx.execute(s -> store.recordRefund(
                id, checkout.refundedMinor(), refundAmount, refundJournalId)
            .map(refunded -> {
                outbox.enqueue("checkout.refunded", refunded);
                return refunded;
            })
            .orElse(null));
        if (updated == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The checkout changed while refunding; read it again before retrying.");
        }
        if (checkout.escrow()) {
            store.settleEscrowAfterRefund(id);
            updated = store.find(id).orElse(updated);
        }
        audit.record("merchant:" + merchant.keyId(), "checkout.refunded", "checkout", id,
            Map.of("amount_minor", refundAmount, "currency", checkout.currency(), "journal", refundJournalId));
        // A mobile-money payment goes back to the phone that paid. A failed payout never undoes
        // the refund; it is reported in refund_payout and retried with /refund-payouts/retry.
        if (checkout.paidByRail()) {
            refundPayouts.start(updated, refundAmount, ledgerKey, refundJournalId);
        }
        return ResponseEntity.ok(body(updated));
    }

    /** Retries a refund payout the rail refused or could not take. OWNING MERCHANT ONLY. */
    @PostMapping("/checkouts/{id}/refund-payouts/retry")
    public ResponseEntity<Map<String, Object>> retryRefundPayouts(
        @RequestHeader(value = "X-API-Key", required = false) String apiKey,
        @PathVariable String id
    ) {
        MerchantApiKeyStore.MerchantPrincipal merchant = merchantApiKeys.requireMerchant(apiKey);
        CheckoutRecord checkout = requireCheckout(id);
        if (!merchant.keyId().equals(checkout.merchantKey())) {
            // Same answer as an unknown id, so other merchants' checkouts cannot be probed.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Checkout not found.");
        }
        int retried = refundPayouts.retryFailed(id, "merchant:" + merchant.keyId());
        if (retried == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No failed refund payout to retry.");
        }
        return ResponseEntity.ok(body(store.find(id).orElse(checkout)));
    }

    // ---- helpers ---------------------------------------------------------

    /** Wallet payments go back to the buyer's wallet; rail payments go back to the rail bridge. */
    private String refundDestination(CheckoutRecord checkout) {
        if (checkout.paidByRail()) {
            String bridge = collections.bridgeAccount(checkout.currency());
            if (bridge == null) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Rail bridge account is not configured; refund requires operator review.");
            }
            return bridge;
        }
        if (checkout.buyerUserId() == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Checkout payment record is incomplete; refund requires operator review.");
        }
        return ledgerWalletService.findWalletForUser(checkout.buyerUserId())
            .map(LedgerWalletService.WalletRecord::id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Buyer wallet reference is missing; refund requires operator review."));
    }

    private static void requirePayable(CheckoutRecord checkout) {
        if (checkout.isExpired(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Checkout has expired.");
        }
        if (!"created".equals(checkout.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Checkout is not payable.");
        }
    }

    private CheckoutRecord requireCheckout(String id) {
        return store.find(id).orElseThrow(CheckoutController::notFound);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Checkout not found.");
    }

    /**
     * Matches the session user against the checkout's buyer identity
     * (email or phone). Returns the bound user id when this session IS the buyer.
     */
    private Optional<String> boundBuyerId(CheckoutRecord checkout, String userId) {
        return authUserStore.findById(userId)
            .filter(user ->
                (user.email() != null && user.email().equalsIgnoreCase(checkout.buyerEmail()))
                || (user.phone() != null && user.phone().equals(checkout.buyerPhone())))
            .map(AuthUserStore.UserRecord::id);
    }

    private Map<String, Object> replayBody(CheckoutRecord checkout) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", checkout.id());
        result.put("status", checkout.status());
        result.put("checkout_url", checkout.checkoutUrl());
        result.put("expires_at", checkout.expiresAt().toString());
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
        result.put("buyer", Map.of("email", checkout.buyerEmail(), "phone", checkout.buyerPhone()));
        result.put("return_url", checkout.returnUrl());
        result.put("metadata", checkout.metadata());
        result.put("checkout_url", checkout.checkoutUrl());
        result.put("expires_at", checkout.expiresAt().toString());
        if (checkout.escrow()) {
            result.put("escrow", true);
            result.put("escrow_status", checkout.escrowStatus() == null ? "pending_payment" : checkout.escrowStatus());
        }
        if (checkout.journalId() != null) {
            result.put("journal_id", checkout.journalId());
        }
        if (checkout.rail() != null) {
            result.put("rail", checkout.rail());
            result.put("rail_reference", checkout.railReference());
            if (checkout.payerInstruction() != null && "processing".equals(checkout.status())) {
                result.put("payer_instruction", checkout.payerInstruction());
            }
        }
        if (checkout.failureReason() != null) {
            result.put("failure_reason", checkout.failureReason());
        }
        if (checkout.refundedMinor() > 0) {
            result.put("refunded_minor", checkout.refundedMinor());
            if (checkout.paidByRail()) {
                // The ledger has taken the money back from the merchant; this is the
                // payout of it to the phone that paid.
                Map<String, Object> payout = refundPayouts.summary(checkout.id());
                result.put("refund_payout", payout == null ? Map.of("status", "pending") : payout);
            }
        }
        return result;
    }

    public record CheckoutRequest(
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency,
        @NotBlank(message = "payment_method is required") String payment_method,
        @NotNull(message = "buyer is required") @Valid Buyer buyer,
        @NotBlank(message = "payment_code is required") String payment_code,
        @NotBlank(message = "return_url is required") String return_url,
        Map<String, Object> metadata,
        /** DealGuard: hold the money until the merchant releases it. */
        Boolean escrow
    ) {}

    public record Buyer(
        @NotBlank(message = "buyer.email is required") String email,
        @NotBlank(message = "buyer.phone is required") String phone
    ) {}

    public record ConfirmRequest(
        @NotBlank(message = "pin_token is required") String pin_token
    ) {}

    public record MobileMoneyRequest(
        @NotBlank(message = "rail is required") String rail,
        String phone
    ) {}

    public record RefundRequest(
        @Min(value = 1, message = "amount_minor must be positive") Long amount_minor
    ) {}
}
