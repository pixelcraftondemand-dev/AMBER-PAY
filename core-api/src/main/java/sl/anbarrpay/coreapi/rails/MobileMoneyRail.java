package sl.anbarrpay.coreapi.rails;

import java.util.Set;

/**
 * Outbound side of a mobile-money rail: ask the provider to collect money
 * from a subscriber's wallet (the USSD/push prompt the buyer approves on their
 * phone). The OUTCOME never comes back from this call — it arrives later as a
 * signed rail callback ({@link RailController}), which is the only thing that
 * can mark a collection paid.
 *
 * Implementations: {@link SandboxMobileMoneyRail} (no money moves),
 * {@link MonimeMobileMoneyRail} (live Orange Money and Afrimoney through the
 * Monime aggregator), and the disabled rail (the default) which refuses
 * everything.
 */
public interface MobileMoneyRail {

    /** Rail ids this deployment can collect on, e.g. {@code orange-money}, {@code afrimoney}. */
    Set<String> supportedRails();

    /**
     * Sends the collection request. Returns the rail's reference for it and,
     * for rails where the buyer acts first (Monime's USSD payment codes), what
     * the buyer must do. Throws {@link RailUnavailableException} when the rail
     * did not accept the request — nothing was collected and the checkout may
     * be retried.
     */
    Collection requestCollection(CollectionRequest request);

    /** {@code payerInstruction} is null when the rail prompts the phone itself. */
    record Collection(String reference, String payerInstruction) {}

    record CollectionRequest(String rail, String phone, long amountMinor, String currency,
                             String checkoutId, String idempotencyKey) {}

    /**
     * Sends money from the platform's rail account to a subscriber's wallet (a refund paid
     * out to the buyer's phone). {@code status} is {@code completed}, {@code failed} or
     * {@code processing}; a processing payout is settled later by a signed rail webhook.
     * Throws {@link RailUnavailableException} when the rail could not be reached or refused the
     * request; the same idempotency key may then be retried safely.
     */
    default Payout requestPayout(PayoutRequest request) {
        throw new RailUnavailableException("Payouts are not available on this rail.");
    }

    record PayoutRequest(String rail, String phone, long amountMinor, String currency,
                         String payoutId, String checkoutId, String idempotencyKey) {}

    record Payout(String reference, String status, String failureReason) {}

    class RailUnavailableException extends RuntimeException {
        public RailUnavailableException(String message) {
            super(message);
        }
    }
}
