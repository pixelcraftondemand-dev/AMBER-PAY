package sl.anbarrpay.coreapi.checkout;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import sl.anbarrpay.coreapi.compliance.AuditLog;
import sl.anbarrpay.coreapi.rails.MobileMoneyRail;

/**
 * Pays mobile-money refunds back to the phone that paid.
 *
 * A refund first posts the reversing ledger journal (merchant wallet → rail bridge). Only then
 * is a payout row written and the rail asked to send the money. The row is the record of what
 * the buyer is owed on their phone:
 *
 * - {@code completed}: the rail paid it (sandbox payouts complete at once);
 * - {@code processing}: accepted, settled later by the rail's signed webhook ({@link #resolve});
 * - {@code failed}: either the rail said so ({@code failure_confirmed}, a retry uses a new
 *   idempotency key) or the rail could not be reached (a retry reuses the same key, so a payout
 *   the rail actually accepted is never sent twice).
 *
 * Failures never undo the refund: the money is already off the merchant's wallet, and the
 * merchant (or an operator) retries the payout with {@code POST /v1/checkouts/{id}/refund-payouts/retry}.
 */
@Service
public class RefundPayouts {

    private static final Logger log = LoggerFactory.getLogger(RefundPayouts.class);

    private final JdbcTemplate jdbc;
    private final MobileMoneyRail rail;
    private final AuditLog audit;

    public RefundPayouts(JdbcTemplate jdbc, MobileMoneyRail rail, AuditLog audit) {
        this.jdbc = jdbc;
        this.rail = rail;
        this.audit = audit;
    }

    public record PayoutRow(String id, String checkoutId, String refundKey, long amountMinor, String currency,
                            String rail, String phone, String status, boolean failureConfirmed, int attempt,
                            String railReference, String failureReason) {}

    /** Starts the payout for one refund. Repeating it for the same refund key does nothing. */
    public void start(CheckoutRecord checkout, long amountMinor, String refundKey, String refundJournal) {
        if (checkout.rail() == null || checkout.railPhone() == null) {
            log.error("[payouts] checkout {} was paid by rail but has no rail or phone; needs operator review",
                checkout.id());
            return;
        }
        String id = "rpo_" + UUID.randomUUID().toString().replace("-", "");
        int inserted = jdbc.update("""
            INSERT INTO app.refund_payouts (id, checkout_id, refund_key, refund_journal, amount_minor, currency, rail,
                                            phone, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending')
            ON CONFLICT (refund_key) DO NOTHING
            """, id, checkout.id(), refundKey, refundJournal, amountMinor, checkout.currency(), checkout.rail(),
            checkout.railPhone());
        if (inserted == 0) return;
        send(find(id));
    }

    /** Retries every failed payout of a checkout. Returns how many were sent again. */
    public int retryFailed(String checkoutId, String actor) {
        int retried = 0;
        for (PayoutRow row : forCheckout(checkoutId)) {
            if (!"failed".equals(row.status())) continue;
            int attempt = row.failureConfirmed() ? row.attempt() + 1 : row.attempt();
            int claimed = jdbc.update("""
                UPDATE app.refund_payouts
                   SET status = 'pending', attempt = ?, failure_confirmed = false, failure_reason = NULL,
                       rail_reference = NULL, updated_at = now()
                 WHERE id = ? AND status = 'failed'
                """, attempt, row.id());
            if (claimed == 0) continue;
            audit.record(actor, "refund_payout.retried", "checkout", checkoutId,
                Map.of("payout", row.id(), "attempt", attempt));
            send(find(row.id()));
            retried++;
        }
        return retried;
    }

    /**
     * Applies a rail webhook for a payout. {@code status} is {@code completed} or {@code failed}.
     * Returns false when the reference is not one of ours.
     */
    public boolean resolve(String railReference, String status, String failureReason) {
        if (railReference == null || railReference.isBlank()) return false;
        List<PayoutRow> rows = jdbc.query(
            "SELECT * FROM app.refund_payouts WHERE rail_reference = ?", this::map, railReference);
        if (rows.isEmpty()) return false;
        PayoutRow row = rows.get(0);
        if ("completed".equals(status)) {
            jdbc.update("""
                UPDATE app.refund_payouts SET status = 'completed', failure_reason = NULL, updated_at = now()
                 WHERE id = ? AND status IN ('pending', 'processing', 'failed')
                """, row.id());
            audit.record("rail:" + row.rail(), "refund_payout.completed", "checkout", row.checkoutId(),
                Map.of("payout", row.id(), "amount_minor", row.amountMinor()));
        } else if ("failed".equals(status)) {
            jdbc.update("""
                UPDATE app.refund_payouts
                   SET status = 'failed', failure_confirmed = true, failure_reason = ?, updated_at = now()
                 WHERE id = ? AND status IN ('pending', 'processing')
                """, failureReason, row.id());
            log.warn("[payouts] payout {} for checkout {} failed at the rail: {}", row.id(), row.checkoutId(),
                failureReason);
            audit.record("rail:" + row.rail(), "refund_payout.failed", "checkout", row.checkoutId(),
                Map.of("payout", row.id(), "reason", failureReason == null ? "" : failureReason));
        }
        return true;
    }

    public List<PayoutRow> forCheckout(String checkoutId) {
        return jdbc.query("SELECT * FROM app.refund_payouts WHERE checkout_id = ? ORDER BY created_at",
            this::map, checkoutId);
    }

    /**
     * What a merchant sees about the payouts of one checkout, or null for none:
     * {@code status} is failed if any failed, processing if any is still under way, else completed.
     */
    public Map<String, Object> summary(String checkoutId) {
        List<PayoutRow> rows = forCheckout(checkoutId);
        if (rows.isEmpty()) return null;
        boolean failed = rows.stream().anyMatch(r -> "failed".equals(r.status()));
        boolean open = rows.stream().anyMatch(r -> "pending".equals(r.status()) || "processing".equals(r.status()));
        long paid = rows.stream().filter(r -> "completed".equals(r.status())).mapToLong(PayoutRow::amountMinor).sum();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", failed ? "failed" : open ? "processing" : "completed");
        out.put("paid_out_minor", paid);
        out.put("phone", rows.get(rows.size() - 1).phone());
        rows.stream().filter(r -> "failed".equals(r.status())).map(PayoutRow::failureReason)
            .filter(reason -> reason != null && !reason.isBlank()).findFirst()
            .ifPresent(reason -> out.put("failure_reason", reason));
        return out;
    }

    // ---- internals --------------------------------------------------------

    private void send(PayoutRow row) {
        String key = "payout-" + row.refundKey() + "-" + row.attempt();
        try {
            MobileMoneyRail.Payout payout = rail.requestPayout(new MobileMoneyRail.PayoutRequest(
                row.rail(), row.phone(), row.amountMinor(), row.currency(), row.id(), row.checkoutId(), key));
            jdbc.update("""
                UPDATE app.refund_payouts
                   SET status = ?, rail_reference = ?, failure_reason = ?, failure_confirmed = ?, updated_at = now()
                 WHERE id = ? AND status = 'pending'
                """, payout.status(), payout.reference(), payout.failureReason(), "failed".equals(payout.status()),
                row.id());
            audit.record("system", "refund_payout.sent", "checkout", row.checkoutId(),
                Map.of("payout", row.id(), "status", payout.status(), "amount_minor", row.amountMinor()));
        } catch (MobileMoneyRail.RailUnavailableException e) {
            jdbc.update("""
                UPDATE app.refund_payouts
                   SET status = 'failed', failure_confirmed = false, failure_reason = ?, updated_at = now()
                 WHERE id = ? AND status = 'pending'
                """, e.getMessage(), row.id());
            log.warn("[payouts] payout {} for checkout {} could not be sent: {}", row.id(), row.checkoutId(),
                e.getMessage());
        }
    }

    private PayoutRow find(String id) {
        return jdbc.queryForObject("SELECT * FROM app.refund_payouts WHERE id = ?", this::map, id);
    }

    private PayoutRow map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new PayoutRow(rs.getString("id"), rs.getString("checkout_id"), rs.getString("refund_key"),
            rs.getLong("amount_minor"), rs.getString("currency"), rs.getString("rail"), rs.getString("phone"),
            rs.getString("status"), rs.getBoolean("failure_confirmed"), rs.getInt("attempt"),
            rs.getString("rail_reference"), rs.getString("failure_reason"));
    }
}
