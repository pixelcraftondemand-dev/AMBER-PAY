package sl.anbarrpay.coreapi.rails;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

/**
 * Sandbox mobile-money rail. Accepts every collection request and returns a
 * {@code SANDBOX-} reference (the same labelling the ledger's sandbox rail
 * uses, so test money can never be mistaken for real movement). It never
 * resolves a payment itself: the outcome must be delivered as a signed
 * callback to {@code POST /v1/rails/{rail}/callbacks}, exactly as a live rail
 * would, so integrators exercise the real resolution path.
 *
 * The reference is derived from the idempotency key, so a retried request
 * for the same attempt gets the same reference.
 */
public class SandboxMobileMoneyRail implements MobileMoneyRail {

    private static final Set<String> RAILS = Set.of("orange-money", "afrimoney");

    @Override
    public Set<String> supportedRails() {
        return RAILS;
    }

    @Override
    public Collection requestCollection(CollectionRequest request) {
        return new Collection("SANDBOX-" + UUID.nameUUIDFromBytes(
            ("collect:" + request.idempotencyKey()).getBytes(StandardCharsets.UTF_8)), null);
    }

    /** Sandbox payouts complete at once and move nothing; the reference says so. */
    @Override
    public Payout requestPayout(PayoutRequest request) {
        return new Payout("SANDBOX-PAYOUT-" + UUID.nameUUIDFromBytes(
            ("payout:" + request.idempotencyKey()).getBytes(StandardCharsets.UTF_8)), "completed", null);
    }
}
