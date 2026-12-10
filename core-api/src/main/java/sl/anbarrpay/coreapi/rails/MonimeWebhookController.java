package sl.anbarrpay.coreapi.rails;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sl.anbarrpay.coreapi.api.PaymentsProperties;
import sl.anbarrpay.coreapi.checkout.MobileMoneyCollections;
import sl.anbarrpay.coreapi.checkout.RefundPayouts;
import sl.anbarrpay.coreapi.ledger.LedgerUnavailableException;

/**
 * Receives Monime webhooks for payment codes created by {@link MonimeMobileMoneyRail}.
 *
 * Order of checks: Monime mode is on (otherwise 404, the endpoint does not exist); the
 * {@code monime-signature} verifies against the raw body (401 otherwise, per Monime's
 * guidance); the event id has not been handled before (Monime retries and may deliver out of
 * order, so a repeat is acknowledged without effect). Only then is the event applied:
 *
 * - {@code payment_code.completed}: the collected amount is passed to
 *   {@code MobileMoneyCollections.resolve}, which credits the merchant only when the amount
 *   and currency match the checkout exactly;
 * - {@code payment_code.expired} / {@code payment_code.cancelled}: the checkout fails;
 * - {@code payout.completed} / {@code payout.failed}: settles a refund payout to a buyer's phone;
 * - anything else (processed, created): acknowledged, no change.
 *
 * If applying the event fails (ledger down), the event id is released and a 503 asks Monime
 * to redeliver.
 */
@RestController
@RequestMapping("/v1")
public class MonimeWebhookController {

    private static final Logger log = LoggerFactory.getLogger(MonimeWebhookController.class);

    private final PaymentsProperties payments;
    private final MobileMoneyCollections collections;
    private final RefundPayouts refundPayouts;
    @org.springframework.beans.factory.annotation.Autowired
    private sl.anbarrpay.coreapi.topup.WalletRails walletRails;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private volatile MonimeWebhookVerifier verifier;

    @Autowired
    public MonimeWebhookController(PaymentsProperties payments, MobileMoneyCollections collections,
            RefundPayouts refundPayouts, JdbcTemplate jdbc, ObjectMapper json) {
        this(payments, collections, refundPayouts, jdbc, json, Clock.systemUTC());
    }

    MonimeWebhookController(PaymentsProperties payments, MobileMoneyCollections collections,
            RefundPayouts refundPayouts, JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.payments = payments;
        this.collections = collections;
        this.refundPayouts = refundPayouts;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    @PostMapping("/rails/monime/webhook")
    public ResponseEntity<Map<String, Object>> webhook(
        @RequestHeader(value = "monime-signature", required = false) String signature,
        @RequestBody String rawBody
    ) {
        if (!"monime".equalsIgnoreCase(String.valueOf(payments.getMobileMoneyMode()).trim())) {
            return ResponseEntity.notFound().build();
        }
        if (!verifier().verify(signature, rawBody)) {
            log.warn("[monime] webhook rejected: bad or stale signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid_signature"));
        }

        JsonNode root;
        try {
            root = json.readTree(rawBody);
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid_json"));
        }
        String eventId = root.path("event").path("id").asText("");
        String eventName = root.path("event").path("name").asText("");
        JsonNode data = root.path("data");
        if (eventId.isBlank() || eventName.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing_event"));
        }

        if (!claim(eventId)) {
            return ResponseEntity.ok(result(eventId, eventName, "duplicate"));
        }

        // Refund payouts to a buyer's phone (see RefundPayouts).
        if ("payout.completed".equals(eventName) || "payout.failed".equals(eventName)) {
            String payoutId = root.path("object").path("id").asText(data.path("id").asText(""));
            boolean completed = "payout.completed".equals(eventName);
            try {
                String reason = completed ? null : MonimeMobileMoneyRail.failureText(data.path("failureDetail"));
                boolean ours = refundPayouts.resolve(payoutId, completed ? "completed" : "failed", reason)
                    || walletRails.resolvePayout(payoutId, completed ? "completed" : "failed", reason);
                return ResponseEntity.ok(result(eventId, eventName, ours ? (completed ? "paid_out" : "payout_failed")
                    : "unknown_payout"));
            } catch (sl.anbarrpay.coreapi.ledger.LedgerUnavailableException e) {
                release(eventId);
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "ledger_unavailable"));
            } catch (RuntimeException e) {
                release(eventId);
                throw e;
            }
        }

        String status = switch (eventName) {
            case "payment_code.completed" -> "completed";
            case "payment_code.expired" -> "expired";
            case "payment_code.cancelled" -> "cancelled";
            default -> null;
        };
        if (status == null) {
            return ResponseEntity.ok(result(eventId, eventName, "ignored"));
        }

        String reference = data.path("id").asText("");
        String rail = data.path("metadata").path("rail").asText("");
        JsonNode amount = data.path("processedPaymentData").path("amount");
        if (amount.isMissingNode() || amount.isNull()) {
            amount = data.path("amount");
        }
        long value = amount.path("value").asLong(-1);
        String currency = amount.path("currency").asText(null);

        MobileMoneyCollections.Resolution resolution;
        try {
            resolution = collections.resolve(rail, reference, status, value, currency);
        } catch (LedgerUnavailableException e) {
            release(eventId);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "ledger_unavailable"));
        } catch (RuntimeException e) {
            release(eventId);
            throw e;
        }
        log.info("[monime] {} {} for {} → {}", eventName, eventId, reference, resolution);
        return ResponseEntity.ok(result(eventId, eventName, resolution.name().toLowerCase()));
    }

    private MonimeWebhookVerifier verifier() {
        MonimeWebhookVerifier v = verifier;
        if (v == null) {
            v = new MonimeWebhookVerifier(payments.getMonime().getWebhookSecret(), clock);
            verifier = v;
        }
        return v;
    }

    /** True the first time an event id is seen. */
    private boolean claim(String eventId) {
        return jdbc.update("""
            INSERT INTO app.rail_webhook_events (provider, event_id) VALUES ('monime', ?)
            ON CONFLICT DO NOTHING
            """, eventId) == 1;
    }

    private void release(String eventId) {
        jdbc.update("DELETE FROM app.rail_webhook_events WHERE provider = 'monime' AND event_id = ?", eventId);
    }

    private static Map<String, Object> result(String eventId, String eventName, String outcome) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "accepted");
        body.put("event_id", eventId);
        body.put("event", eventName);
        body.put("resolution", outcome);
        return body;
    }
}
