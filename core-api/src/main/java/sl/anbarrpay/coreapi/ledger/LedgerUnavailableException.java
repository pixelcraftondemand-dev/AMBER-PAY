package sl.anbarrpay.coreapi.ledger;

/**
 * The ledger could not be reached for an operation whose outcome must be
 * known NOW (e.g. a refund, which must not be invented in memory). Mapped to
 * 503 by the API layer: the caller should retry; no financial state was
 * changed.
 */
public class LedgerUnavailableException extends RuntimeException {
    public LedgerUnavailableException(String message) {
        super(message);
    }
}
