package sl.anbarrpay.coreapi.checkout;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** One row of {@code app.checkouts}. Immutable; every change goes through {@link CheckoutStore}. */
public record CheckoutRecord(
    String id,
    String merchantKey,
    String idempotencyKey,
    String status,
    long amountMinor,
    String currency,
    String paymentMethod,
    String buyerEmail,
    String buyerPhone,
    String buyerUserId,
    String paymentCode,
    String returnUrl,
    String checkoutUrl,
    Map<String, Object> metadata,
    String journalId,
    long refundedMinor,
    List<String> refundJournalIds,
    String rail,
    String railPhone,
    String railReference,
    /** What the buyer must do to pay, e.g. the USSD code to dial; null when not needed. */
    String payerInstruction,
    String failureReason,
    Instant expiresAt,
    Instant paidAt,
    Instant createdAt,
    /** DealGuard: hold the money until the merchant releases it (V6). */
    boolean escrow,
    /** null (not escrowed or not paid yet) | held | released | refunded */
    String escrowStatus,
    String escrowHoldId
) {
    /** Compatibility constructor for callers that do not use DealGuard. */
    public CheckoutRecord(String id, String merchantKey, String idempotencyKey, String status, long amountMinor,
            String currency, String paymentMethod, String buyerEmail, String buyerPhone, String buyerUserId,
            String paymentCode, String returnUrl, String checkoutUrl, Map<String, Object> metadata, String journalId,
            long refundedMinor, List<String> refundJournalIds, String rail, String railPhone, String railReference,
            String payerInstruction, String failureReason, Instant expiresAt, Instant paidAt, Instant createdAt) {
        this(id, merchantKey, idempotencyKey, status, amountMinor, currency, paymentMethod, buyerEmail, buyerPhone,
            buyerUserId, paymentCode, returnUrl, checkoutUrl, metadata, journalId, refundedMinor, refundJournalIds,
            rail, railPhone, railReference, payerInstruction, failureReason, expiresAt, paidAt, createdAt,
            false, null, null);
    }

    public boolean isExpired(Instant now) {
        return "created".equals(status) && expiresAt.isBefore(now);
    }

    /** True for a checkout collected over a mobile-money rail rather than from an Anbarr wallet. */
    public boolean paidByRail() {
        return rail != null && buyerUserId == null;
    }
}
