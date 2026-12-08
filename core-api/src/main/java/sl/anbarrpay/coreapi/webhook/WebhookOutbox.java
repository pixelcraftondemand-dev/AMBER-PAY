package sl.anbarrpay.coreapi.webhook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import sl.anbarrpay.coreapi.api.PaymentsProperties;
import sl.anbarrpay.coreapi.api.SecurityProperties;
import sl.anbarrpay.coreapi.checkout.CheckoutRecord;

/**
 * Writes outbound merchant webhook events (docs/api.md §11) to the
 * {@code app.webhook_deliveries} outbox.
 *
 * Call {@link #enqueue} inside the same transaction as the state change the
 * event reports: the event then exists if and only if the change committed.
 * {@link WebhookDispatcher} delivers it afterwards, with retries.
 *
 * The body is serialized and signed once, here, and stored verbatim, so every
 * retry sends byte-identical content under the same signature:
 * {@code X-Anbarr-Signature: sha256=<hex HMAC-SHA256(secret, raw body)>}.
 *
 * Endpoint configuration is validated at startup: an endpoint must be https
 * and must have a secret of at least 32 characters, or the service refuses to
 * start — a misconfigured merchant never silently receives unsigned or
 * plaintext events.
 */
@Service
public class WebhookOutbox {

    private static final Logger log = LoggerFactory.getLogger(WebhookOutbox.class);
    private static final int MIN_SECRET_LENGTH = 32;
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Map<String, SecurityProperties.MerchantWebhook> endpoints;

    public WebhookOutbox(JdbcTemplate jdbc, ObjectMapper json, SecurityProperties security,
            PaymentsProperties payments) {
        this.jdbc = jdbc;
        this.json = json;
        this.endpoints = security.getMerchantWebhooks() == null ? Map.of() : security.getMerchantWebhooks();
        boolean allowLocal = payments.getWebhooks().isAllowInsecureLocalhost();
        endpoints.forEach((merchant, endpoint) -> validate(merchant, endpoint, allowLocal));
    }

    /**
     * Records a checkout event for the owning merchant. A merchant with no
     * configured endpoint gets nothing (logged), which never affects the
     * checkout itself.
     */
    public void enqueue(String eventType, CheckoutRecord checkout) {
        SecurityProperties.MerchantWebhook endpoint = endpoints.get(checkout.merchantKey());
        if (endpoint == null) {
            log.info("[webhook] merchant {} has no webhook endpoint; {} for {} not sent",
                checkout.merchantKey(), eventType, checkout.id());
            return;
        }
        String eventId = "evt_" + UUID.randomUUID();
        String body = serialize(eventId, eventType, checkout);
        jdbc.update("""
            INSERT INTO app.webhook_deliveries (event_id, merchant_key, event_type, checkout_id, url, body, signature)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            eventId, checkout.merchantKey(), eventType, checkout.id(), endpoint.getUrl(), body,
            sign(endpoint.getSecret(), body));
    }

    /** {@code sha256=<hex>} over the exact body bytes. Public so merchants' verification can be tested. */
    public static String sign(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("JVM without HmacSHA256", e);
        }
    }

    private String serialize(String eventId, String eventType, CheckoutRecord c) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("checkout_id", c.id());
        data.put("status", c.status());
        data.put("journal_id", c.journalId());
        data.put("amount_minor", c.amountMinor());
        data.put("refunded_minor", c.refundedMinor());
        data.put("currency", c.currency());
        data.put("payment_method", c.paymentMethod());
        data.put("payment_code", c.paymentCode());
        data.put("rail", c.rail());
        data.put("rail_reference", c.railReference());
        data.put("failure_reason", c.failureReason());
        data.put("metadata", c.metadata());
        if (c.escrow()) {
            data.put("escrow", true);
            data.put("escrow_status", c.escrowStatus());
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", eventId);
        event.put("type", eventType);
        event.put("created_at", Instant.now().toString());
        event.put("data", data);
        try {
            return json.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("webhook event is not serializable", e);
        }
    }

    private static void validate(String merchant, SecurityProperties.MerchantWebhook endpoint, boolean allowLocal) {
        if (endpoint.getSecret() == null || endpoint.getSecret().length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException("Webhook secret for merchant " + merchant
                + " must be at least " + MIN_SECRET_LENGTH + " characters.");
        }
        URI uri;
        try {
            uri = URI.create(endpoint.getUrl() == null ? "" : endpoint.getUrl());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Webhook URL for merchant " + merchant + " is not a valid URL.");
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        boolean localHttp = allowLocal && "http".equalsIgnoreCase(uri.getScheme())
            && uri.getHost() != null && LOCAL_HOSTS.contains(uri.getHost().toLowerCase());
        if (uri.getHost() == null || !(https || localHttp)) {
            throw new IllegalStateException("Webhook URL for merchant " + merchant + " must be https.");
        }
    }
}
