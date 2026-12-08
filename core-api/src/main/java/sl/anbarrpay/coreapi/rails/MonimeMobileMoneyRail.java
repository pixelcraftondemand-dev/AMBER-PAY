package sl.anbarrpay.coreapi.rails;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sl.anbarrpay.coreapi.api.PaymentsProperties;

/**
 * Live mobile-money rail through Monime (docs.monime.io, API release caph.2025-08-23), the
 * Sierra Leone aggregator that fronts Orange Money and Afrimoney behind one API.
 *
 * Monime collects with a one-time PAYMENT CODE: Anbarr creates it for the checkout's exact
 * amount, restricted to the buyer's phone number and chosen network, and the buyer dials the
 * returned USSD code to approve in their own wallet. There is no documented call that pushes a
 * prompt straight to a phone, so the USSD code is returned to the buyer as the payer
 * instruction.
 *
 * As with every rail, this call never marks anything paid. The outcome arrives later as a
 * signed Monime webhook ({@link MonimeWebhookController}), which is verified and then applied
 * through the same {@code MobileMoneyCollections.resolve} path as any other rail callback.
 *
 * Test and live are chosen by the access token Monime issues ({@code mon_test_...} vs
 * {@code mon_...}); the base URL is the same.
 */
public class MonimeMobileMoneyRail implements MobileMoneyRail {

    private static final Logger log = LoggerFactory.getLogger(MonimeMobileMoneyRail.class);
    static final String PAYMENT_CODES_PATH = "/v1/payment-codes";
    static final String PAYOUTS_PATH = "/v1/payouts";

    private final PaymentsProperties.Monime config;
    private final HttpClient http;
    private final ObjectMapper json;

    public MonimeMobileMoneyRail(PaymentsProperties.Monime config, HttpClient http, ObjectMapper json) {
        this.config = config;
        this.http = http;
        this.json = json;
        config.validate();
        if (config.isTestToken()) {
            log.warn("[rails] Monime is using a TEST access token (mon_test_): no real money is collected.");
        } else {
            log.info("[rails] Monime live mobile money enabled for {}", config.getProviderIds().keySet());
        }
    }

    @Override
    public Set<String> supportedRails() {
        return config.getProviderIds().keySet();
    }

    @Override
    public Collection requestCollection(CollectionRequest request) {
        String providerId = config.getProviderIds().get(request.rail());
        if (providerId == null) {
            throw new RailUnavailableException("Rail " + request.rail() + " is not configured for Monime.");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "Anbarr Pay " + request.checkoutId());
        body.put("mode", "one_time");
        body.put("amount", Map.of("currency", request.currency(), "value", request.amountMinor()));
        body.put("duration", config.getCodeDuration());
        body.put("authorizedProviders", List.of(providerId));
        body.put("authorizedPhoneNumber", localNumber(request.phone()));
        body.put("reference", request.checkoutId());
        // Echoed back on the webhook: tells the resolver which rail and checkout this was.
        body.put("metadata", Map.of("checkoutId", request.checkoutId(), "rail", request.rail()));

        HttpResponse<String> response;
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(config.getBaseUrl() + PAYMENT_CODES_PATH))
                .timeout(Duration.ofSeconds(config.getTimeoutSeconds()))
                .header("Authorization", "Bearer " + config.getAccessToken())
                .header("Monime-Space-Id", config.getSpaceId())
                .header("Monime-Version", config.getApiVersion())
                // Monime keeps idempotency keys for 24 h per space; a retried attempt replays.
                .header("Idempotency-Key", idempotencyKey(request.idempotencyKey()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.error("[rails] Monime payment code request failed for {}: {}", request.checkoutId(), e.getMessage());
            throw new RailUnavailableException("Monime could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RailUnavailableException("Monime request was interrupted.");
        }

        if (response.statusCode() / 100 != 2) {
            // Never log the request headers: they carry the access token.
            log.error("[rails] Monime refused payment code for {}: HTTP {} {}", request.checkoutId(),
                response.statusCode(), truncate(response.body()));
            throw new RailUnavailableException("Monime did not accept the collection (HTTP "
                + response.statusCode() + ").");
        }

        try {
            JsonNode result = json.readTree(response.body()).path("result");
            String id = result.path("id").asText("");
            if (id.isBlank()) {
                throw new RailUnavailableException("Monime returned no payment code id.");
            }
            String ussd = result.path("ussdCode").asText("");
            String instruction = ussd.isBlank()
                ? null
                : "Dial " + ussd + " on " + request.phone() + " and approve the payment in your wallet.";
            return new Collection(id, instruction);
        } catch (IOException e) {
            throw new RailUnavailableException("Monime returned an unreadable response.");
        }
    }

    /**
     * Pays a refund out to the buyer's wallet with Monime's Create Payout
     * ({@code POST /v1/payouts}, destination {@code momo} on the rail's provider). Monime
     * replies {@code pending} or {@code processing} for most payouts and settles them with a
     * {@code payout.completed} or {@code payout.failed} webhook.
     */
    @Override
    public Payout requestPayout(PayoutRequest request) {
        String providerId = config.getProviderIds().get(request.rail());
        if (providerId == null) {
            throw new RailUnavailableException("Rail " + request.rail() + " is not configured for Monime.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", Map.of("currency", request.currency(), "value", request.amountMinor()));
        String sourceAccount = config.getPayoutFinancialAccountId();
        if (sourceAccount != null && !sourceAccount.isBlank()) {
            body.put("source", Map.of("financialAccountId", sourceAccount));
        }
        body.put("destination", Map.of(
            "type", "momo",
            "providerId", providerId,
            "phoneNumber", localNumber(request.phone())));
        body.put("metadata", Map.of(
            "payoutId", request.payoutId(),
            "checkoutId", request.checkoutId(),
            "rail", request.rail()));

        HttpResponse<String> response;
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(config.getBaseUrl() + PAYOUTS_PATH))
                .timeout(Duration.ofSeconds(config.getTimeoutSeconds()))
                .header("Authorization", "Bearer " + config.getAccessToken())
                .header("Monime-Space-Id", config.getSpaceId())
                .header("Monime-Version", config.getApiVersion())
                .header("Idempotency-Key", idempotencyKey(request.idempotencyKey()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.error("[rails] Monime payout request failed for {}: {}", request.payoutId(), e.getMessage());
            throw new RailUnavailableException("Monime could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RailUnavailableException("Monime request was interrupted.");
        }
        if (response.statusCode() / 100 != 2) {
            log.error("[rails] Monime refused payout {}: HTTP {} {}", request.payoutId(),
                response.statusCode(), truncate(response.body()));
            throw new RailUnavailableException("Monime did not accept the payout (HTTP "
                + response.statusCode() + ").");
        }
        try {
            JsonNode result = json.readTree(response.body()).path("result");
            String id = result.path("id").asText("");
            if (id.isBlank()) {
                throw new RailUnavailableException("Monime returned no payout id.");
            }
            String status = switch (result.path("status").asText("")) {
                case "completed" -> "completed";
                case "failed" -> "failed";
                default -> "processing";
            };
            String failure = status.equals("failed") ? failureText(result.path("failureDetail")) : null;
            return new Payout(id, status, failure);
        } catch (IOException e) {
            throw new RailUnavailableException("Monime returned an unreadable response.");
        }
    }

    /** "fund_insufficient: Not enough balance" from Monime's failureDetail, or a generic note. */
    public static String failureText(JsonNode detail) {
        if (detail == null || detail.isMissingNode() || detail.isNull()) return "Monime reported the payout failed.";
        String code = detail.path("code").asText("");
        String message = detail.path("message").asText("");
        String text = (code + (message.isBlank() ? "" : ": " + message)).trim();
        return text.isBlank() ? "Monime reported the payout failed." : truncate(text);
    }

    /**
     * Monime's examples use Sierra Leone's national format (e.g. 078000111). Anbarr stores
     * E.164 (+23278000111), so the country prefix becomes the trunk 0.
     */
    static String localNumber(String e164) {
        String digits = e164 == null ? "" : e164.replaceAll("[^0-9]", "");
        if (digits.startsWith("232") && digits.length() == 11) {
            return "0" + digits.substring(3);
        }
        return digits;
    }

    /** Monime wants 25–64 characters; a UUIDv5 of our key is stable and fits. */
    static String idempotencyKey(String ours) {
        return "anbarr-" + UUID.nameUUIDFromBytes(ours.getBytes(StandardCharsets.UTF_8));
    }

    private static String truncate(String text) {
        if (text == null) return "";
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }
}
