package sl.anbarrpay.coreapi.checkout;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

/**
 * Persistent checkouts: {@code app.checkouts} via JDBC (replaces the former
 * in-memory map, audit finding C-1 for checkouts).
 *
 * Every state change is ONE conditional UPDATE that names the status it
 * expects to leave ({@code WHERE status = ...}) and returns the new row. Two
 * instances racing on the same checkout therefore cannot both win: the loser
 * gets an empty result and reports a conflict instead of overwriting. Callers
 * that must also write a webhook run the update inside their transaction.
 */
@Service
public class CheckoutStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RowMapper<CheckoutRecord> mapper;

    public CheckoutStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.mapper = this::map;
    }

    /**
     * Inserts a new checkout. If the merchant's Idempotency-Key was already
     * used (including by a concurrent request on another instance) the
     * original checkout is returned instead.
     */
    public CheckoutRecord insert(CheckoutRecord c) {
        try {
            jdbc.update("""
                INSERT INTO app.checkouts (id, merchant_key, idempotency_key, amount_minor, currency,
                  payment_method, status, buyer_email, buyer_phone, payment_code, return_url,
                  checkout_url, metadata, expires_at, escrow)
                VALUES (?, ?, ?, ?, ?, ?, 'created', ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """,
                c.id(), c.merchantKey(), c.idempotencyKey(), c.amountMinor(), c.currency(),
                c.paymentMethod(), c.buyerEmail(), c.buyerPhone(), c.paymentCode(), c.returnUrl(),
                c.checkoutUrl(), toJson(c.metadata()), Timestamp.from(c.expiresAt()), c.escrow());
        } catch (DuplicateKeyException e) {
            if (c.idempotencyKey() != null) {
                Optional<CheckoutRecord> existing = findByIdempotencyKey(c.merchantKey(), c.idempotencyKey());
                if (existing.isPresent()) {
                    return existing.get();
                }
            }
            throw e;
        }
        return find(c.id()).orElseThrow();
    }

    public Optional<CheckoutRecord> find(String id) {
        return one(jdbc.query("SELECT * FROM app.checkouts WHERE id = ?", mapper, id));
    }

    public Optional<CheckoutRecord> findByIdempotencyKey(String merchantKey, String idempotencyKey) {
        return one(jdbc.query(
            "SELECT * FROM app.checkouts WHERE merchant_key = ? AND idempotency_key = ?",
            mapper, merchantKey, idempotencyKey));
    }

    public Optional<CheckoutRecord> findByRailReference(String rail, String railReference) {
        return one(jdbc.query(
            "SELECT * FROM app.checkouts WHERE rail = ? AND rail_reference = ?",
            mapper, rail, railReference));
    }

    /** Wallet payment posted: created → succeeded. */
    public Optional<CheckoutRecord> markPaidFromWallet(String id, String buyerUserId, String journalId) {
        return update("""
            UPDATE app.checkouts SET status = 'succeeded', buyer_user_id = ?, journal_id = ?, paid_at = now(),
              failure_reason = NULL
            WHERE id = ? AND status = 'created' RETURNING *
            """, buyerUserId, journalId, id);
    }

    /** Rail confirmed the collection and the ledger posted it: processing → succeeded. */
    public Optional<CheckoutRecord> markPaidByRail(String id, String journalId) {
        return update("""
            UPDATE app.checkouts SET status = 'succeeded', journal_id = ?, paid_at = now(), failure_reason = NULL
            WHERE id = ? AND status = 'processing' RETURNING *
            """, journalId, id);
    }

    /** DealGuard: the paid amount is now on a ledger hold. */
    public Optional<CheckoutRecord> markEscrowHeld(String id, String holdId) {
        return update("""
            UPDATE app.checkouts SET escrow_status = 'held', escrow_hold_id = ?
            WHERE id = ? AND escrow AND escrow_status IS NULL RETURNING *
            """, holdId, id);
    }

    /** DealGuard: the hold was released to the merchant (or ahead of a refund). */
    public Optional<CheckoutRecord> markEscrowReleased(String id, String outcome) {
        return update("""
            UPDATE app.checkouts SET escrow_status = ?, escrow_released_at = now()
            WHERE id = ? AND escrow_status = 'held' RETURNING *
            """, outcome, id);
    }

    /** After a refund of an escrowed checkout: a full refund ends 'refunded'. */
    public void settleEscrowAfterRefund(String id) {
        jdbc.update("""
            UPDATE app.checkouts SET escrow_status = CASE WHEN refunded_minor >= amount_minor
              THEN 'refunded' ELSE 'released' END
            WHERE id = ? AND escrow AND escrow_status IN ('held', 'released')
            """, id);
    }

    public Optional<CheckoutRecord> markCancelled(String id) {
        return update("""
            UPDATE app.checkouts SET status = 'cancelled'
            WHERE id = ? AND status = 'created' RETURNING *
            """, id);
    }

    /** Claims an unpaid, unexpired checkout for a mobile-money attempt: created → processing. */
    public Optional<CheckoutRecord> startRailCollection(String id, String rail, String phone) {
        return update("""
            UPDATE app.checkouts SET status = 'processing', rail = ?, rail_phone = ?, rail_reference = NULL,
              failure_reason = NULL
            WHERE id = ? AND status = 'created' AND expires_at > now() RETURNING *
            """, rail, phone, id);
    }

    public Optional<CheckoutRecord> attachRailReference(String id, String railReference, String payerInstruction) {
        return update("""
            UPDATE app.checkouts SET rail_reference = ?, payer_instruction = ?
            WHERE id = ? AND status = 'processing' AND rail_reference IS NULL RETURNING *
            """, railReference, payerInstruction, id);
    }

    /** The rail never accepted the request: processing → created, so the buyer can try again. */
    public Optional<CheckoutRecord> abandonRailCollection(String id, String reason) {
        return update("""
            UPDATE app.checkouts SET status = 'created', rail = NULL, rail_phone = NULL, rail_reference = NULL,
              payer_instruction = NULL, failure_reason = ?
            WHERE id = ? AND status = 'processing' RETURNING *
            """, reason, id);
    }

    /** The rail reported the collection failed: processing → failed. */
    public Optional<CheckoutRecord> markFailed(String id, String reason) {
        return update("""
            UPDATE app.checkouts SET status = 'failed', failure_reason = ?
            WHERE id = ? AND status = 'processing' RETURNING *
            """, reason, id);
    }

    /** Records a problem for operator review without changing status. */
    public void flag(String id, String reason) {
        jdbc.update("UPDATE app.checkouts SET failure_reason = ? WHERE id = ?", reason, id);
    }

    /**
     * Adds a posted refund. Conditional on the refunded total the caller
     * read, so two concurrent partial refunds cannot both be recorded against
     * the same remainder.
     */
    public Optional<CheckoutRecord> recordRefund(String id, long expectedRefundedMinor, long amountMinor,
            String refundJournalId) {
        return update("""
            UPDATE app.checkouts SET
              refunded_minor = refunded_minor + ?,
              refund_journal_ids = array_append(refund_journal_ids, ?),
              status = CASE WHEN refunded_minor + ? >= amount_minor THEN 'refunded' ELSE 'partially_refunded' END
            WHERE id = ? AND refunded_minor = ? AND status IN ('succeeded','partially_refunded')
            RETURNING *
            """, amountMinor, refundJournalId, amountMinor, id, expectedRefundedMinor);
    }

    /** Expires up to {@code limit} unpaid checkouts whose time ran out: created → expired. */
    public List<CheckoutRecord> expireDue(int limit) {
        return jdbc.query("""
            UPDATE app.checkouts SET status = 'expired'
            WHERE id IN (
              SELECT id FROM app.checkouts
              WHERE status = 'created' AND expires_at <= now()
              ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)
            RETURNING *
            """, mapper, limit);
    }

    // ---- mapping -----------------------------------------------------------

    private Optional<CheckoutRecord> update(String sql, Object... args) {
        return one(jdbc.query(sql, mapper, args));
    }

    private static Optional<CheckoutRecord> one(List<CheckoutRecord> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private CheckoutRecord map(ResultSet rs, int row) throws SQLException {
        Array refunds = rs.getArray("refund_journal_ids");
        List<String> refundIds = refunds == null ? List.of() : Arrays.asList((String[]) refunds.getArray());
        return new CheckoutRecord(
            rs.getString("id"),
            rs.getString("merchant_key"),
            rs.getString("idempotency_key"),
            rs.getString("status"),
            rs.getLong("amount_minor"),
            rs.getString("currency"),
            rs.getString("payment_method"),
            rs.getString("buyer_email"),
            rs.getString("buyer_phone"),
            rs.getString("buyer_user_id"),
            rs.getString("payment_code"),
            rs.getString("return_url"),
            rs.getString("checkout_url"),
            fromJson(rs.getString("metadata")),
            rs.getString("journal_id"),
            rs.getLong("refunded_minor"),
            List.copyOf(refundIds),
            rs.getString("rail"),
            rs.getString("rail_phone"),
            rs.getString("rail_reference"),
            rs.getString("payer_instruction"),
            rs.getString("failure_reason"),
            instant(rs, "expires_at"),
            instant(rs, "paid_at"),
            instant(rs, "created_at"),
            rs.getBoolean("escrow"),
            rs.getString("escrow_status"),
            rs.getString("escrow_hold_id"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private String toJson(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value == null ? Map.of() : value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("metadata is not serializable", e);
        }
    }

    private Map<String, Object> fromJson(String value) {
        if (value == null || value.isBlank()) {
            return Map.of();
        }
        try {
            return json.readValue(value, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored checkout metadata is not valid JSON", e);
        }
    }
}
