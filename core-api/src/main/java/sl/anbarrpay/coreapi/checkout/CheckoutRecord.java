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
    Instant createdAt
) {
    public boolean isExpired(Instant now) {
        return "created".equals(status) && expiresAt.isBefore(now);
    }

    /** True for a checkout collected over a mobile-money rail rather than from an Anbarr wallet. */
    public boolean paidByRail() {
        return rail != null && buyerUserId == null;
    }
}
