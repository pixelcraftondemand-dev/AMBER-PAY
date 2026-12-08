package sl.anbarrpay.coreapi.checkout;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.compliance.AuditLog;
import sl.anbarrpay.coreapi.ledger.LedgerUnavailableException;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.webhook.WebhookOutbox;

/**
 * DealGuard: escrow for marketplace checkouts.
 *
 * A checkout created with {@code "escrow": true} is paid exactly like any other (the ledger
 * credits the merchant's wallet), and in the same request the amount is put on a ledger
 * hold, so it sits in the platform hold_escrow account: visible to the merchant as held,
 * impossible to spend or withdraw. The merchant's marketplace releases the hold once the
 * buyer has the goods ({@code POST /v1/checkouts/{id}/release}); a refund releases the hold
 * first and then reverses the payment, so the buyer is paid back from money that never left.
 *
 * Every ledger call carries a key derived from the checkout, so a retried payment, release
 * or refund replays the same journal instead of moving money twice.
 */
@Service
public class DealGuard {

    private final LedgerWalletService ledger;
    private final CheckoutStore store;
    private final WebhookOutbox outbox;
    private final AuditLog audit;
    private final TransactionTemplate tx;
    private final Duration maxHold;

    public DealGuard(LedgerWalletService ledger, CheckoutStore store, WebhookOutbox outbox, AuditLog audit,
            TransactionTemplate tx, @Value("${anbarr.payments.dealguard.max-hold-days:180}") long maxHoldDays) {
        this.ledger = ledger;
        this.store = store;
        this.outbox = outbox;
        this.audit = audit;
        this.tx = tx;
        this.maxHold = Duration.ofDays(Math.max(1, maxHoldDays));
    }

    static String holdKey(String checkoutId) {
        return "escrow-" + checkoutId;
    }

    static String releaseKey(String checkoutId) {
        return "escrow-release-" + checkoutId;
    }

    /**
     * Places the hold for an escrowed checkout whose payment journal has just posted. Call it
     * BEFORE marking the checkout paid: if the ledger is down the whole payment step fails
     * and is retried (both ledger keys replay), so a checkout is never "paid" without its hold.
     *
     * @return the hold id, or null when the checkout is not escrowed
     */
    public String holdFor(CheckoutRecord checkout, String merchantWalletId) {
        if (!checkout.escrow()) {
            return null;
        }
        return ledger.holdFunds(merchantWalletId, checkout.amountMinor(), checkout.currency(),
            holdKey(checkout.id()), Instant.now().plus(maxHold), checkout.paymentCode());
    }

    /** Records the hold on the paid checkout (inside the caller's transaction). */
    public CheckoutRecord recordHold(CheckoutRecord paid, String holdId) {
        if (holdId == null) {
            return paid;
        }
        CheckoutRecord held = store.markEscrowHeld(paid.id(), holdId).orElse(paid);
        audit.record("system", "escrow.held", "checkout", paid.id(),
            Map.of("amount_minor", paid.amountMinor(), "currency", paid.currency(), "hold", holdId));
        return held;
    }

    /** The deal is done: the merchant may now use the money. Repeating it is harmless. */
    public CheckoutRecord release(CheckoutRecord checkout, String actor) {
        if (!checkout.escrow()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This checkout is not protected by DealGuard.");
        }
        if ("released".equals(checkout.escrowStatus())) {
            return checkout;
        }
        if (!"held".equals(checkout.escrowStatus()) || checkout.escrowHoldId() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "refunded".equals(checkout.escrowStatus())
                    ? "This checkout was refunded; there is nothing to release."
                    : "Nothing is held for this checkout yet.");
        }
        try {
            ledger.releaseHold(checkout.escrowHoldId(), releaseKey(checkout.id()));
        } catch (LedgerUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
        CheckoutRecord released = tx.execute(s -> store.markEscrowReleased(checkout.id(), "released")
            .map(r -> {
                outbox.enqueue("checkout.released", r);
                return r;
            })
            .orElse(null));
        if (released == null) {
            // A concurrent release or refund won; the ledger key made this call a replay.
            return store.find(checkout.id()).orElse(checkout);
        }
        audit.record(actor, "escrow.released", "checkout", checkout.id(),
            Map.of("amount_minor", checkout.amountMinor(), "currency", checkout.currency()));
        return released;
    }

    /**
     * Ahead of a refund: the payment can only be reversed out of the merchant's wallet once
     * the hold is lifted. After the refund, {@link CheckoutStore#settleEscrowAfterRefund}
     * records whether it ended refunded (full) or released (the merchant keeps the rest).
     */
    public void releaseForRefund(CheckoutRecord checkout, String actor) {
        if (!checkout.escrow() || !"held".equals(checkout.escrowStatus()) || checkout.escrowHoldId() == null) {
            return;
        }
        try {
            ledger.releaseHold(checkout.escrowHoldId(), releaseKey(checkout.id()));
        } catch (LedgerUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
        store.markEscrowReleased(checkout.id(), "released");
        audit.record(actor, "escrow.released_for_refund", "checkout", checkout.id(), null);
    }
}
