package sl.anbarrpay.coreapi.topup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.api.PaymentsProperties;
import sl.anbarrpay.coreapi.compliance.AuditLog;
import sl.anbarrpay.coreapi.compliance.KycService;
import sl.anbarrpay.coreapi.ledger.LedgerUnavailableException;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.rails.MobileMoneyRail;

/**
 * Money between a wallet and a mobile-money phone, through the configured rail (Monime live).
 *
 * <b>Top-up</b> (phone → wallet): the rail is asked to collect (with Monime, a USSD payment code
 * the user dials). Nothing is credited until a signed rail callback confirms the collection for
 * the exact amount; then the rail bridge pays the wallet in one ledger journal.
 *
 * <b>Withdrawal</b> (wallet → phone): the wallet is debited to the rail bridge FIRST, so the ledger
 * refuses an overdraft and the money cannot be spent twice. Then the rail pays the phone.
 * - The rail says the payout failed: the debit is reversed back to the wallet.
 * - The rail never answered: nothing is reversed (it may have paid). A sweep resends the payout
 *   with the SAME idempotency key, which the rail replays instead of paying twice.
 *
 * Every ledger call is keyed by the movement id, so retries and redelivered callbacks replay.
 */
@Service
public class WalletRails {

    private static final Logger log = LoggerFactory.getLogger(WalletRails.class);
    private static final Set<String> SUCCESS = Set.of("success", "succeeded", "completed", "paid");
    private static final Set<String> FAILURE = Set.of("failed", "failure", "expired", "cancelled", "canceled",
        "declined", "rejected");

    private final JdbcTemplate jdbc;
    private final MobileMoneyRail rail;
    private final LedgerWalletService ledger;
    private final PaymentsProperties payments;
    private final KycService kyc;
    private final AuditLog audit;

    public WalletRails(JdbcTemplate jdbc, MobileMoneyRail rail, LedgerWalletService ledger,
            PaymentsProperties payments, KycService kyc, AuditLog audit) {
        this.jdbc = jdbc;
        this.rail = rail;
        this.ledger = ledger;
        this.payments = payments;
        this.kyc = kyc;
        this.audit = audit;
    }

    public enum Outcome { SUCCEEDED, FAILED, PENDING, ALREADY_FINAL, UNKNOWN_REFERENCE, AMOUNT_MISMATCH }

    public record Movement(String id, String kind, String userId, String walletId, String rail, String phone,
                           long amountMinor, String currency, String status, String idempotencyKey,
                           String railReference, String payerInstruction, String journalId,
                           String reversalJournal, String failureReason) {

        /** The API's view: upper-case status as the app expects (PENDING/PROCESSING/COMPLETED/FAILED). */
        public Map<String, Object> body() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("status", status.toUpperCase());
            out.put("state", status.toUpperCase());
            out.put("rail", rail);
            out.put("destination_phone", phone);
            out.put("amount_minor", amountMinor);
            out.put("currency", currency);
            out.put("rail_reference", railReference);
            if (payerInstruction != null && !"completed".equals(status) && !"failed".equals(status)) {
                out.put("payer_instruction", payerInstruction);
            }
            if (failureReason != null && "failed".equals(status)) {
                out.put("failure_reason", failureReason);
            }
            return out;
        }
    }

    // ---- top-up ------------------------------------------------------------

    public Movement startTopup(String userId, String railId, String phone, long amountMinor, String currency,
            String idempotencyKey) {
        String normalizedRail = normalizeRail(railId, phone);
        String e164 = sierraLeonePhone(phone);
        String bridge = bridge(currency);
        Optional<Movement> replay = byKey(userId, "topup", idempotencyKey);
        if (replay.isPresent()) return replay.get();

        String walletId = ledger.findWalletForUser(userId)
            .orElseGet(() -> ledger.createWallet(userId, currency, "Wallet")).id();
        String id = "top_" + UUID.randomUUID().toString().replace("-", "");
        if (!insert(id, "topup", userId, walletId, normalizedRail, e164, amountMinor, currency, idempotencyKey)) {
            return byKey(userId, "topup", idempotencyKey).orElseThrow();
        }
        try {
            MobileMoneyRail.Collection collection = rail.requestCollection(new MobileMoneyRail.CollectionRequest(
                normalizedRail, e164, amountMinor, currency, id, "topup-" + id));
            jdbc.update("""
                UPDATE app.wallet_rail_movements
                   SET status = 'processing', rail_reference = ?, payer_instruction = ?, updated_at = now()
                 WHERE id = ? AND status = 'pending'
                """, collection.reference(), collection.payerInstruction(), id);
        } catch (MobileMoneyRail.RailUnavailableException e) {
            // Nothing was collected; the user starts again (a new request, a new key).
            jdbc.update("""
                UPDATE app.wallet_rail_movements SET status = 'failed', failure_reason = ?, updated_at = now()
                 WHERE id = ? AND status = 'pending'
                """, "The mobile-money network did not accept the request. Try again.", id);
        }
        audit.record(userId, "topup.started", "topup", id,
            Map.of("rail", normalizedRail, "amount_minor", amountMinor, "currency", currency));
        return find(id).orElseThrow();
    }

    /**
     * Applies a VERIFIED rail callback for a top-up. Throws {@link LedgerUnavailableException}
     * when the credit could not be posted, so the caller asks the rail to redeliver.
     */
    public Outcome resolveCollection(String reference, String reportedStatus, long amountMinor, String currency) {
        Movement topup = byReference(reference).filter(m -> "topup".equals(m.kind())).orElse(null);
        if (topup == null) return Outcome.UNKNOWN_REFERENCE;
        if (!"processing".equals(topup.status())) return Outcome.ALREADY_FINAL;
        String status = reportedStatus == null ? "" : reportedStatus.trim().toLowerCase();
        if (FAILURE.contains(status)) {
            jdbc.update("""
                UPDATE app.wallet_rail_movements SET status = 'failed', failure_reason = ?, updated_at = now()
                 WHERE id = ? AND status = 'processing'
                """, "The payment was not approved on the phone (" + status + ").", topup.id());
            return Outcome.FAILED;
        }
        if (!SUCCESS.contains(status)) return Outcome.PENDING;
        if (amountMinor != topup.amountMinor() || currency == null
                || !currency.trim().equalsIgnoreCase(topup.currency())) {
            jdbc.update("UPDATE app.wallet_rail_movements SET failure_reason = ?, updated_at = now() WHERE id = ?",
                "rail_amount_mismatch: reported " + amountMinor + " " + currency, topup.id());
            log.error("[topups] {} rail {} reported {} {} for a top-up of {} {}; not credited, needs review",
                topup.id(), reference, amountMinor, currency, topup.amountMinor(), topup.currency());
            return Outcome.AMOUNT_MISMATCH;
        }
        String journal = ledger.postJournal(bridge(topup.currency()), topup.walletId(), topup.amountMinor(),
            topup.currency(), "topup", "topup-" + topup.id(), "rail", "topup");
        int updated = jdbc.update("""
            UPDATE app.wallet_rail_movements SET status = 'completed', journal_id = ?, failure_reason = NULL,
                   updated_at = now()
             WHERE id = ? AND status = 'processing'
            """, journal, topup.id());
        if (updated == 1) {
            audit.record("rail:" + topup.rail(), "topup.completed", "topup", topup.id(),
                Map.of("amount_minor", topup.amountMinor(), "journal", journal));
        }
        return updated == 1 ? Outcome.SUCCEEDED : Outcome.ALREADY_FINAL;
    }

    // ---- withdrawal --------------------------------------------------------

    public Movement startWithdrawal(String userId, String railId, String phone, long amountMinor, String currency,
            String idempotencyKey) {
        String normalizedRail = normalizeRail(railId, phone);
        String e164 = sierraLeonePhone(phone);
        bridge(currency);
        Optional<Movement> replay = byKey(userId, "withdrawal", idempotencyKey);
        if (replay.isPresent()) return replay.get();

        String walletId = ledger.findWalletForUser(userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "You have no money to withdraw yet."))
            .id();
        // KYC limits are reserved before any money moves and released if it does not.
        kyc.reserve(userId, amountMinor, currency);
        String id = "wdr_" + UUID.randomUUID().toString().replace("-", "");
        if (!insert(id, "withdrawal", userId, walletId, normalizedRail, e164, amountMinor, currency, idempotencyKey)) {
            kyc.release(userId, amountMinor, currency);
            return byKey(userId, "withdrawal", idempotencyKey).orElseThrow();
        }
        audit.record(userId, "withdrawal.started", "withdrawal", id,
            Map.of("rail", normalizedRail, "amount_minor", amountMinor, "currency", currency));
        try {
            advance(find(id).orElseThrow());
        } catch (LedgerWalletService.InsufficientFundsException e) {
            jdbc.update("""
                UPDATE app.wallet_rail_movements SET status = 'failed', failure_reason = ?, updated_at = now()
                 WHERE id = ? AND journal_id IS NULL
                """, "Not enough money in your wallet.", id);
            kyc.release(userId, amountMinor, currency);
            throw e;
        } catch (LedgerUnavailableException e) {
            // The debit may or may not have posted; the sweep finishes it with the same key.
            log.warn("[withdrawals] {} left for the sweep: {}", id, e.getMessage());
        }
        return find(id).orElseThrow();
    }

    /** Debit (if not yet confirmed), then ask the rail to pay. Every step is idempotent. */
    private void advance(Movement w) {
        String journal = w.journalId();
        if (journal == null) {
            journal = ledger.postJournal(w.walletId(), bridge(w.currency()), w.amountMinor(), w.currency(),
                "cash_out", "withdraw-" + w.id(), "rail", "withdrawal");
            jdbc.update("""
                UPDATE app.wallet_rail_movements SET journal_id = ?, status = 'processing', updated_at = now()
                 WHERE id = ? AND journal_id IS NULL
                """, journal, w.id());
        }
        MobileMoneyRail.Payout payout;
        try {
            payout = rail.requestPayout(new MobileMoneyRail.PayoutRequest(w.rail(), w.phone(), w.amountMinor(),
                w.currency(), w.id(), w.id(), "withdraw-payout-" + w.id()));
        } catch (MobileMoneyRail.RailUnavailableException e) {
            jdbc.update("UPDATE app.wallet_rail_movements SET updated_at = now() WHERE id = ?", w.id());
            log.warn("[withdrawals] payout for {} not sent yet: {}", w.id(), e.getMessage());
            return;
        }
        jdbc.update("""
            UPDATE app.wallet_rail_movements SET rail_reference = ?, updated_at = now()
             WHERE id = ? AND rail_reference IS NULL
            """, payout.reference(), w.id());
        if ("completed".equals(payout.status()) || "failed".equals(payout.status())) {
            settlePayout(find(w.id()).orElseThrow(), payout.status(), payout.failureReason());
        }
    }

    /**
     * Applies a VERIFIED payout callback. Returns false when the reference is not a withdrawal.
     * Throws {@link LedgerUnavailableException} if a failed payout could not be reversed yet.
     */
    public boolean resolvePayout(String reference, String status, String failureReason) {
        Movement w = byReference(reference).filter(m -> "withdrawal".equals(m.kind())).orElse(null);
        if (w == null) return false;
        settlePayout(w, status, failureReason);
        return true;
    }

    private void settlePayout(Movement w, String status, String failureReason) {
        if (!"processing".equals(w.status())) return;
        if ("completed".equals(status)) {
            if (jdbc.update("""
                    UPDATE app.wallet_rail_movements SET status = 'completed', updated_at = now()
                     WHERE id = ? AND status = 'processing'
                    """, w.id()) == 1) {
                audit.record("rail:" + w.rail(), "withdrawal.completed", "withdrawal", w.id(),
                    Map.of("amount_minor", w.amountMinor()));
            }
        } else if ("failed".equals(status)) {
            // The phone was not paid: the money goes back to the wallet.
            String reversal = ledger.postRefund(w.journalId(), bridge(w.currency()), w.walletId(), w.amountMinor(),
                w.currency(), "withdraw-reversal-" + w.id());
            if (jdbc.update("""
                    UPDATE app.wallet_rail_movements
                       SET status = 'failed', reversal_journal = ?, failure_reason = ?, updated_at = now()
                     WHERE id = ? AND status = 'processing'
                    """, reversal, failureReason == null ? "The mobile-money network refused the payout." : failureReason,
                    w.id()) == 1) {
                kyc.release(w.userId(), w.amountMinor(), w.currency());
                audit.record("rail:" + w.rail(), "withdrawal.reversed", "withdrawal", w.id(),
                    Map.of("amount_minor", w.amountMinor(), "reason", String.valueOf(failureReason)));
            }
        }
    }

    /** Finishes withdrawals whose debit or payout request did not get an answer. */
    @Scheduled(fixedDelayString = "${anbarr.payments.withdrawal-sweep-ms:60000}", initialDelay = 60000)
    public void sweepUnsentWithdrawals() {
        List<Movement> stuck = jdbc.query("""
            SELECT * FROM app.wallet_rail_movements
             WHERE kind = 'withdrawal' AND status IN ('pending', 'processing') AND rail_reference IS NULL
               AND updated_at < now() - interval '30 seconds'
             ORDER BY created_at LIMIT 50
            """, this::map);
        for (Movement w : stuck) {
            try {
                advance(w);
            } catch (RuntimeException e) {
                log.warn("[withdrawals] sweep could not advance {}: {}", w.id(), e.getMessage());
            }
        }
    }

    // ---- lookups -----------------------------------------------------------

    public Optional<Movement> find(String id) {
        return jdbc.query("SELECT * FROM app.wallet_rail_movements WHERE id = ?", this::map, id).stream().findFirst();
    }

    /** A movement the user owns, or empty (so other users' ids are never confirmed). */
    public Optional<Movement> findOwned(String userId, String kind, String id) {
        return find(id).filter(m -> m.userId().equals(userId) && m.kind().equals(kind));
    }

    public Optional<Movement> byKey(String userId, String kind, String key) {
        return jdbc.query("""
            SELECT * FROM app.wallet_rail_movements WHERE user_id = CAST(? AS uuid) AND kind = ? AND idempotency_key = ?
            """, this::map, userId, kind, key).stream().findFirst();
    }

    private Optional<Movement> byReference(String reference) {
        if (reference == null || reference.isBlank()) return Optional.empty();
        return jdbc.query("SELECT * FROM app.wallet_rail_movements WHERE rail_reference = ?", this::map, reference)
            .stream().findFirst();
    }

    private boolean insert(String id, String kind, String userId, String walletId, String railId, String phone,
            long amountMinor, String currency, String key) {
        return jdbc.update("""
            INSERT INTO app.wallet_rail_movements
                (id, kind, user_id, wallet_id, rail, phone, amount_minor, currency, status, idempotency_key)
            VALUES (?, ?, CAST(? AS uuid), CAST(? AS uuid), ?, ?, ?, ?, 'pending', ?)
            ON CONFLICT (user_id, kind, idempotency_key) DO NOTHING
            """, id, kind, userId, walletId, railId, phone, amountMinor, currency, key) == 1;
    }

    private Movement map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Movement(rs.getString("id"), rs.getString("kind"), rs.getString("user_id"),
            rs.getString("wallet_id"), rs.getString("rail"), rs.getString("phone"), rs.getLong("amount_minor"),
            rs.getString("currency").trim(), rs.getString("status"), rs.getString("idempotency_key"),
            rs.getString("rail_reference"), rs.getString("payer_instruction"), rs.getString("journal_id"),
            rs.getString("reversal_journal"), rs.getString("failure_reason"));
    }

    // ---- helpers -----------------------------------------------------------

    private String bridge(String currency) {
        String bridge = payments.getRailBridgeAccounts().get(currency);
        if (bridge == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Mobile money is not available for " + currency + ".");
        }
        return bridge;
    }

    /** "+23276123456", "076123456" or "76123456" → "+23276123456". */
    static String sierraLeonePhone(String raw) {
        String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
        if (digits.startsWith("232") && digits.length() == 11) return "+" + digits;
        if (digits.startsWith("0") && digits.length() == 9) return "+232" + digits.substring(1);
        if (digits.length() == 8) return "+232" + digits;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a Sierra Leone mobile number, e.g. 076 123456.");
    }

    /**
     * The app's rail id ("orange_money"), the API's ("orange-money"), or none: then the network is
     * read from the number (Orange 072–076, 078, 079; Africell 030, 033, 034, 077, 080, 088, 099).
     */
    String normalizeRail(String railId, String phone) {
        String chosen = railId == null ? "" : railId.trim().toLowerCase().replace('_', '-');
        if (chosen.isBlank()) {
            String local = sierraLeonePhone(phone).substring(4, 6);
            if (Set.of("72", "73", "74", "75", "76", "78", "79").contains(local)) chosen = "orange-money";
            else if (Set.of("30", "33", "34", "77", "80", "88", "99").contains(local)) chosen = "afrimoney";
            else throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "That number is not on Orange Money or Afrimoney. Choose the network.");
        }
        if (!rail.supportedRails().contains(chosen)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Mobile money (" + chosen + ") is not available right now.");
        }
        return chosen;
    }
}
