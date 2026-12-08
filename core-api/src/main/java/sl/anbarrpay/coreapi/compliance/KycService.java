package sl.anbarrpay.coreapi.compliance;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * KYC (audit GAP-004; docs/kyc-aml.md §1): submission, compliance review, and the tier that
 * gates how much money an account may move.
 *
 * Statuses: unverified → pending → verified | rejected (resubmission allowed). Tiers:
 * 0 unverified, 1 verified identity (NIN + government ID), 2 enhanced (set by compliance).
 * Every decision is audited. Document FILES are not stored here: a submission references
 * object-store keys produced by the upload service.
 *
 * LIMITS ARE A REGULATORY DECISION (docs/kyc-aml.md A3). The defaults below are conservative
 * placeholders that keep unverified accounts small; set the real values from Bank of Sierra
 * Leone guidance via {@code anbarr.kyc.limits.<currency>.<tier>.*} before launch.
 */
@Service
public class KycService {

    static final Set<String> ID_TYPES = Set.of("national_id", "passport", "driver_license", "voter_card");
    static final Set<String> DOCUMENT_TYPES = Set.of("id_front", "id_back", "passport_page", "selfie",
        "proof_of_address", "business_registration");
    /** Sierra Leone NIN: 8 alphanumeric characters (validated loosely; the registry is authoritative). */
    private static final Pattern NIN = Pattern.compile("^[A-Z0-9]{6,12}$");
    private static final Pattern FILE_KEY = Pattern.compile("^[A-Za-z0-9/_.-]{8,200}$");

    public record Limits(long perTransactionMinor, long dailyMinor) {}

    private final JdbcTemplate jdbc;
    private final AuditLog audit;
    /** currency -> tier -> limits. */
    private final Map<String, Map<Integer, Limits>> limits;

    /**
     * Placeholder limits in minor units, pending Bank of Sierra Leone guidance:
     * SLE tier 0: 500 per payment / 1,000 a day; tier 1: 20,000 / 50,000; tier 2: 200,000 / 500,000.
     * USD tier 0: not allowed; tier 1: $1,000 / $2,500; tier 2: $10,000 / $25,000.
     */
    public KycService(JdbcTemplate jdbc, AuditLog audit,
            @Value("${anbarr.kyc.limits.sle.0.per-transaction-minor:50000}") long s0Tx,
            @Value("${anbarr.kyc.limits.sle.0.daily-minor:100000}") long s0Day,
            @Value("${anbarr.kyc.limits.sle.1.per-transaction-minor:2000000}") long s1Tx,
            @Value("${anbarr.kyc.limits.sle.1.daily-minor:5000000}") long s1Day,
            @Value("${anbarr.kyc.limits.sle.2.per-transaction-minor:20000000}") long s2Tx,
            @Value("${anbarr.kyc.limits.sle.2.daily-minor:50000000}") long s2Day,
            @Value("${anbarr.kyc.limits.usd.0.per-transaction-minor:0}") long u0Tx,
            @Value("${anbarr.kyc.limits.usd.0.daily-minor:0}") long u0Day,
            @Value("${anbarr.kyc.limits.usd.1.per-transaction-minor:100000}") long u1Tx,
            @Value("${anbarr.kyc.limits.usd.1.daily-minor:250000}") long u1Day,
            @Value("${anbarr.kyc.limits.usd.2.per-transaction-minor:1000000}") long u2Tx,
            @Value("${anbarr.kyc.limits.usd.2.daily-minor:2500000}") long u2Day) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.limits = Map.of(
            "SLE", Map.of(0, new Limits(s0Tx, s0Day), 1, new Limits(s1Tx, s1Day), 2, new Limits(s2Tx, s2Day)),
            "USD", Map.of(0, new Limits(u0Tx, u0Day), 1, new Limits(u1Tx, u1Day), 2, new Limits(u2Tx, u2Day)));
    }

    public record SubmittedDocument(String documentType, String fileKey) {}

    @Transactional
    public Map<String, Object> submit(String userId, String nin, String idType, String idNumber,
            List<SubmittedDocument> documents) {
        String normalizedNin = nin == null ? "" : nin.trim().toUpperCase();
        if (!NIN.matcher(normalizedNin).matches()) {
            throw bad("nin must be your National Identification Number.");
        }
        if (idType == null || !ID_TYPES.contains(idType)) {
            throw bad("id_type must be one of " + ID_TYPES + ".");
        }
        if (idNumber == null || idNumber.isBlank() || idNumber.length() > 40) {
            throw bad("id_number is required.");
        }
        if (documents == null || documents.isEmpty() || documents.size() > 6) {
            throw bad("Attach between 1 and 6 documents.");
        }
        for (SubmittedDocument doc : documents) {
            if (doc == null || !DOCUMENT_TYPES.contains(doc.documentType())) {
                throw bad("document_type must be one of " + DOCUMENT_TYPES + ".");
            }
            if (doc.fileKey() == null || !FILE_KEY.matcher(doc.fileKey()).matches()) {
                throw bad("file_key must be the upload service's key for the document.");
            }
        }

        String status = statusOf(userId);
        if ("pending".equals(status) || "review_required".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Your documents are already being reviewed.");
        }
        if ("verified".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Your identity is already verified.");
        }

        jdbc.update("""
            UPDATE app.users SET nin = ?, id_type = ?, id_number = ?, kyc_status = 'pending',
              kyc_rejection_reason = NULL, kyc_submitted_at = now()
            WHERE id = ?::uuid
            """, normalizedNin, idType, idNumber.trim(), userId);
        for (SubmittedDocument doc : documents) {
            jdbc.update("INSERT INTO app.kyc_documents (user_id, document_type, file_key) VALUES (?::uuid, ?, ?)",
                userId, doc.documentType(), doc.fileKey());
        }
        // Never audit the NIN or ID number themselves.
        audit.record(userId, "kyc.submitted", "user", userId,
            Map.of("id_type", idType, "documents", documents.size()));
        return status(userId);
    }

    public Map<String, Object> status(String userId) {
        Map<String, Object> row = jdbc.queryForMap("""
            SELECT kyc_status, kyc_tier, kyc_rejection_reason, kyc_submitted_at, id_verified_at
            FROM app.users WHERE id = ?::uuid
            """, userId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", row.get("kyc_status"));
        body.put("tier", ((Number) row.get("kyc_tier")).intValue());
        body.put("rejection_reason", row.get("kyc_rejection_reason"));
        body.put("submitted_at", row.get("kyc_submitted_at"));
        body.put("verified_at", row.get("id_verified_at"));
        int tier = ((Number) row.get("kyc_tier")).intValue();
        Map<String, Object> byCurrency = new LinkedHashMap<>();
        for (String currency : List.of("SLE", "USD")) {
            Limits l = limitsFor(currency, tier);
            byCurrency.put(currency, Map.of("per_transaction_minor", l.perTransactionMinor(),
                "daily_minor", l.dailyMinor()));
        }
        body.put("limits", byCurrency);
        return body;
    }

    /** Compliance queue: oldest first, with document references but never the ID number. */
    public List<Map<String, Object>> pending() {
        return jdbc.queryForList("""
            SELECT u.id AS user_id, u.full_name, u.kyc_status, u.id_type, u.kyc_submitted_at,
                   (SELECT json_agg(json_build_object('id', d.id, 'document_type', d.document_type,
                                                      'file_key', d.file_key))::text
                    FROM app.kyc_documents d WHERE d.user_id = u.id AND d.status = 'pending') AS documents
            FROM app.users u
            WHERE u.kyc_status IN ('pending', 'review_required')
            ORDER BY u.kyc_submitted_at ASC NULLS LAST
            LIMIT 200
            """);
    }

    @Transactional
    public Map<String, Object> approve(String reviewerId, String userId, int tier) {
        if (tier < 1 || tier > 2) {
            throw bad("tier must be 1 or 2.");
        }
        requireReviewable(reviewerId, userId);
        jdbc.update("""
            UPDATE app.users SET kyc_status = 'verified', kyc_tier = ?, id_verified_at = now(),
              kyc_rejection_reason = NULL WHERE id = ?::uuid
            """, tier, userId);
        jdbc.update("""
            UPDATE app.kyc_documents SET status = 'approved', reviewed_by = ?::uuid, reviewed_at = now()
            WHERE user_id = ?::uuid AND status = 'pending'
            """, reviewerId, userId);
        audit.record(reviewerId, "kyc.approved", "user", userId, Map.of("tier", tier));
        return status(userId);
    }

    @Transactional
    public Map<String, Object> reject(String reviewerId, String userId, String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw bad("A rejection needs a reason the customer can act on.");
        }
        requireReviewable(reviewerId, userId);
        jdbc.update("""
            UPDATE app.users SET kyc_status = 'rejected', kyc_tier = 0, kyc_rejection_reason = ?
            WHERE id = ?::uuid
            """, reason.trim(), userId);
        jdbc.update("""
            UPDATE app.kyc_documents SET status = 'rejected', reviewed_by = ?::uuid, reviewed_at = now(),
              rejection_reason = ? WHERE user_id = ?::uuid AND status = 'pending'
            """, reviewerId, reason.trim(), userId);
        audit.record(reviewerId, "kyc.rejected", "user", userId, Map.of("reason", reason.trim()));
        return status(userId);
    }

    public Limits limitsFor(String currency, int tier) {
        Map<Integer, Limits> byTier = limits.get(currency == null ? "" : currency.toUpperCase());
        if (byTier == null) {
            return new Limits(0, 0); // unknown currency: nothing allowed
        }
        return byTier.getOrDefault(tier, byTier.get(0));
    }

    /**
     * Reserves {@code amountMinor} against the payer's tier limits, or refuses with 403. The
     * daily check and the increment are one atomic statement, so parallel payments cannot both
     * pass. Call {@link #release} if the payment then fails. Blocks are audited.
     */
    public void reserve(String userId, long amountMinor, String currency) {
        String cur = currency == null ? "" : currency.trim().toUpperCase();
        int tier = Roles.isUuid(userId)
            ? jdbc.queryForList("SELECT kyc_tier FROM app.users WHERE id = ?::uuid", Integer.class, userId)
                .stream().findFirst().orElse(0)
            : 0;
        Limits l = limitsFor(cur, tier);
        String breach = null;
        if (amountMinor > l.perTransactionMinor()) {
            breach = "per_transaction";
        } else {
            LocalDate day = LocalDate.now(ZoneOffset.UTC);
            jdbc.update("""
                INSERT INTO app.limit_usage (user_id, day, currency, sent_minor) VALUES (?, ?, ?, 0)
                ON CONFLICT DO NOTHING
                """, userId, day, cur);
            int reserved = jdbc.update("""
                UPDATE app.limit_usage SET sent_minor = sent_minor + ?
                WHERE user_id = ? AND day = ? AND currency = ? AND sent_minor + ? <= ?
                """, amountMinor, userId, day, cur, amountMinor, l.dailyMinor());
            if (reserved == 0) {
                breach = "daily";
            }
        }
        if (breach != null) {
            audit.record(userId, "limit.blocked", "user", userId,
                Map.of("tier", tier, "limit", breach, "amount_minor", amountMinor, "currency", cur));
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, tier == 0
                ? "This is over the limit for unverified accounts. Verify your identity to send more."
                : "This is over your account's " + ("daily".equals(breach) ? "daily" : "per-payment") + " limit.");
        }
    }

    /** Gives back a reservation for a payment that did not go through. */
    public void release(String userId, long amountMinor, String currency) {
        jdbc.update("""
            UPDATE app.limit_usage SET sent_minor = GREATEST(0, sent_minor - ?)
            WHERE user_id = ? AND day = ? AND currency = ?
            """, amountMinor, userId, LocalDate.now(ZoneOffset.UTC),
            currency == null ? "" : currency.trim().toUpperCase());
    }

    private String statusOf(String userId) {
        if (!Roles.isUuid(userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found.");
        }
        return jdbc.queryForList("SELECT kyc_status FROM app.users WHERE id = ?::uuid", String.class, userId)
            .stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found."));
    }

    private void requireReviewable(String reviewerId, String userId) {
        if (reviewerId.equals(userId)) {
            // Four-eyes: nobody verifies their own identity.
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot review your own KYC.");
        }
        String status = statusOf(userId);
        if (!"pending".equals(status) && !"review_required".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "There is no submission waiting for review.");
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
