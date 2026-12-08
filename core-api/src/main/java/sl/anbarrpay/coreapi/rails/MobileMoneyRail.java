package sl.anbarrpay.coreapi.rails;

import java.util.Set;

/**
 * Outbound side of a mobile-money rail: ask the provider to collect money
 * from a subscriber's wallet (the USSD/push prompt the buyer approves on their
 * phone). The OUTCOME never comes back from this call — it arrives later as a
 * signed rail callback ({@link RailController}), which is the only thing that
 * can mark a collection paid.
 *
 * Implementations: {@link SandboxMobileMoneyRail} (no money moves), and the
 * disabled rail (the default) which refuses everything. Live Orange Money and
 * Afrimoney adapters implement this same interface once provider agreements
 * and credentials exist.
 */
public interface MobileMoneyRail {

    /** Rail ids this deployment can collect on, e.g. {@code orange-money}, {@code afrimoney}. */
    Set<String> supportedRails();

    /**
     * Sends the collection request. Returns the rail's reference for it.
     * Throws {@link RailUnavailableException} when the rail did not accept the
     * request — nothing was collected and the checkout may be retried.
     */
    String requestCollection(CollectionRequest request);

    record CollectionRequest(String rail, String phone, long amountMinor, String currency,
                             String checkoutId, String idempotencyKey) {}

    class RailUnavailableException extends RuntimeException {
        public RailUnavailableException(String message) {
            super(message);
        }
    }
}
