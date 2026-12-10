package sl.anbarrpay.coreapi.checkout;

import sl.anbarrpay.coreapi.topup.WalletRails;

import java.util.Map;
import sl.anbarrpay.coreapi.compliance.AuditLog;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.api.PaymentsProperties;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.rails.MobileMoneyRail;
import sl.anbarrpay.coreapi.webhook.WebhookOutbox;

/**
 * Mobile-money checkout payments (docs/api.md §5 pay-mobile-money).
 *
 * 1. {@link #initiate}: the checkout moves created → processing and the rail
 *    is asked to prompt the subscriber. Nothing is paid yet.
 * 2. The rail later sends a SIGNED callback; {@link #resolve} is the only path
 *    that can turn processing into succeeded or failed:
 *    - success, amount and currency matching: the ledger posts
 *      rail_bridge → merchant wallet, then the checkout is marked succeeded
 *      and checkout.succeeded is written to the webhook outbox in the same
 *      DB transaction;
 *    - failure: processing → failed, plus checkout.failed;
 *    - an amount or currency that differs from the checkout is never credited:
 *      the checkout is flagged for operator review and stays processing.
 */
@Service
public class MobileMoneyCollections {

    private static final Logger log = LoggerFactory.getLogger(MobileMoneyCollections.class);
    private static final Set<String> SUCCESS = Set.of("succeeded", "success", "successful", "completed");
    private static final Set<String> FAILURE = Set.of("failed", "declined", "cancelled", "rejected", "expired",
        "timeout");

    public enum Resolution { SUCCEEDED, FAILED, PENDING, ALREADY_FINAL, UNKNOWN_REFERENCE, AMOUNT_MISMATCH }

    private final CheckoutStore store;
    private final MobileMoneyRail rail;
    private final LedgerWalletService ledger;
    private final MerchantWallets merchantWallets;
    private final WebhookOutbox outbox;
    private final PaymentsProperties payments;
    private final TransactionTemplate tx;
    private final AuditLog audit;
    private final DealGuard dealGuard;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<WalletRails> walletRailsProvider;

    public MobileMoneyCollections(CheckoutStore store, MobileMoneyRail rail, LedgerWalletService ledger,
            MerchantWallets merchantWallets, WebhookOutbox outbox, PaymentsProperties payments,
            TransactionTemplate tx, AuditLog audit, DealGuard dealGuard) {
        this.audit = audit;
        this.dealGuard = dealGuard;
        this.store = store;
        this.rail = rail;
        this.ledger = ledger;
        this.merchantWallets = merchantWallets;
        this.outbox = outbox;
        this.payments = payments;
        this.tx = tx;
    }

    public CheckoutRecord initiate(CheckoutRecord checkout, String railId, String phone) {
        Set<String> supported = rail.supportedRails();
        if (supported.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Mobile money is not available.");
        }
        String normalizedRail = railId.trim().toLowerCase();
        if (!supported.contains(normalizedRail)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "rail must be one of " + supported.stream().sorted().toList() + ".");
        }
        if (bridgeAccount(checkout.currency()) == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Mobile money is not available for " + checkout.currency() + ".");
        }

        CheckoutRecord claimed = store.startRailCollection(checkout.id(), normalizedRail, phone)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Checkout is not payable."));

        MobileMoneyRail.Collection collection;
        try {
            collection = rail.requestCollection(new MobileMoneyRail.CollectionRequest(
                normalizedRail, phone, claimed.amountMinor(), claimed.currency(), claimed.id(),
                "collect-" + claimed.id() + "-" + UUID.randomUUID()));
        } catch (MobileMoneyRail.RailUnavailableException e) {
            store.abandonRailCollection(claimed.id(), "rail_unavailable");
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "The mobile money provider did not accept the request; try again.");
        }
        return store.attachRailReference(claimed.id(), collection.reference(), collection.payerInstruction())
            .orElseGet(() -> store.find(claimed.id()).orElseThrow());
    }

    /**
     * Applies a VERIFIED rail callback. Throws when the outcome could not be
     * recorded (ledger down, merchant wallet missing) so the caller tells the
     * rail to redeliver.
     */
    public Resolution resolve(String railId, String reference, String reportedStatus, long amountMinor,
            String currency) {
        CheckoutRecord checkout = store.findByRailReference(railId, reference).orElse(null);
        if (checkout == null) {
            // Not a checkout: it may be a wallet top-up collected on the same rail.
            WalletRails walletRails = walletRailsProvider.getIfAvailable();
            if (walletRails == null) return Resolution.UNKNOWN_REFERENCE;
            return Resolution.valueOf(walletRails.resolveCollection(reference, reportedStatus, amountMinor, currency)
                .name());
        }
        if (!"processing".equals(checkout.status())) {
            return Resolution.ALREADY_FINAL;
        }
        String status = reportedStatus == null ? "" : reportedStatus.trim().toLowerCase();

        if (FAILURE.contains(status)) {
            return tx.execute(s -> store.markFailed(checkout.id(), "rail_reported_" + status)
                .map(failed -> {
                    outbox.enqueue("checkout.failed", failed);
                    return Resolution.FAILED;
                })
                .orElse(Resolution.ALREADY_FINAL));
        }
        if (!SUCCESS.contains(status)) {
            return Resolution.PENDING;
        }

        if (amountMinor != checkout.amountMinor() || currency == null
                || !currency.trim().equalsIgnoreCase(checkout.currency())) {
            store.flag(checkout.id(), "rail_amount_mismatch: reported " + amountMinor + " " + currency);
            audit.record("rail:" + railId, "collection.amount_mismatch", "checkout", checkout.id(),
                Map.of("reported_minor", amountMinor, "reported_currency", String.valueOf(currency),
                    "expected_minor", checkout.amountMinor(), "reference", reference));
            log.error("[collections] {} rail {} reported {} {} for a checkout of {} {}; not credited, needs review",
                checkout.id(), reference, amountMinor, currency, checkout.amountMinor(), checkout.currency());
            return Resolution.AMOUNT_MISMATCH;
        }

        String merchantWallet = merchantWallets.walletFor(checkout.merchantKey()).orElse(null);
        if (merchantWallet == null) {
            store.flag(checkout.id(), "merchant_wallet_missing");
            log.error("[collections] {} collected but merchant {} has no wallet; awaiting redelivery",
                checkout.id(), checkout.merchantKey());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Merchant wallet is not provisioned; redeliver later.");
        }

        // Deterministic key: a redelivered callback replays the same journal.
        String journalId = ledger.postRailCollection(bridgeAccount(checkout.currency()), merchantWallet,
            checkout.amountMinor(), checkout.currency(), "collect-" + checkout.id(), checkout.paymentCode());

        // DealGuard: hold before marking paid, so a paid escrow checkout always has its hold.
        String holdId = dealGuard.holdFor(checkout, merchantWallet);

        return tx.execute(s -> store.markPaidByRail(checkout.id(), journalId)
            .map(paidNow -> dealGuard.recordHold(paidNow, holdId))
            .map(paid -> {
                outbox.enqueue("checkout.succeeded", paid);
                audit.record("rail:" + railId, "checkout.paid", "checkout", checkout.id(), Map.of(
                    "method", "mobile_money", "amount_minor", checkout.amountMinor(),
                    "currency", checkout.currency(), "reference", reference, "journal", journalId));
                return Resolution.SUCCEEDED;
            })
            .orElse(Resolution.ALREADY_FINAL));
    }

    String bridgeAccount(String currency) {
        return payments.getRailBridgeAccounts().get(currency);
    }
}
