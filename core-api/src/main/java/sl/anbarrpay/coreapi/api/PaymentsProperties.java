package sl.anbarrpay.coreapi.api;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Payment-flow settings ({@code anbarr.payments.*}): checkout lifetime, the
 * mobile-money rail mode, the ledger's rail bridge accounts, and outbound
 * webhook delivery. Secrets (merchant webhook signing keys, rail callback
 * secrets) live in {@link SecurityProperties}, not here.
 */
@Component
@ConfigurationProperties(prefix = "anbarr.payments")
public class PaymentsProperties {

    /** How long an unpaid checkout stays payable before it expires. */
    private int checkoutTtlMinutes = 30;

    /**
     * Mobile-money rail mode. {@code disabled} (default) refuses every
     * mobile-money payment — fail closed. {@code sandbox} accepts requests
     * with SANDBOX- references and resolves them only through signed rail
     * callbacks; no real money moves. {@code monime} collects real Orange Money
     * and Afrimoney through Monime (see {@link Monime}); with a mon_test_ token it
     * runs against Monime's test environment.
     */
    private String mobileMoneyMode = "disabled";

    /**
     * Ledger rail_bridge account per currency: the payer of a mobile-money
     * collection journal. Defaults are the singletons seeded by the ledger's
     * migration 0002.
     */
    private Map<String, String> railBridgeAccounts = new LinkedHashMap<>(Map.of(
        "SLE", "11111111-1111-4111-8111-111111111401",
        "USD", "11111111-1111-4111-8111-111111111402"));

    private Webhooks webhooks = new Webhooks();

    private Monime monime = new Monime();

    /**
     * Monime (docs.monime.io): the Sierra Leone aggregator for Orange Money and Afrimoney,
     * used when {@code mobile-money-mode} is {@code monime}. The access token and webhook
     * secret are secrets: set them from the environment, never in a committed file.
     */
    public static class Monime {
        private String baseUrl = "https://api.monime.io";
        private String apiVersion = "caph.2025-08-23";
        /** {@code mon_test_...} for Monime's test environment, {@code mon_...} for live. */
        private String accessToken = "";
        /** The Monime space ({@code spc-...}) that receives the money. */
        private String spaceId = "";
        /** HMAC secret from the webhook configured in the Monime dashboard (32–100 chars). */
        private String webhookSecret = "";
        /** How long a buyer has to dial the payment code. */
        private String codeDuration = "30m";
        private int timeoutSeconds = 20;
        /**
         * Monime financial account ({@code fac-...}) that refund payouts are paid from. Blank
         * uses the space's default "main" account, which is where payment codes collect.
         */
        private String payoutFinancialAccountId = "";
        /**
         * Anbarr rail id → Monime provider id. The defaults follow Monime's examples
         * (m17, m18); confirm them against your Monime dashboard before going live.
         */
        private Map<String, String> providerIds = new LinkedHashMap<>(Map.of(
            "orange-money", "m17",
            "afrimoney", "m18"));

        /** Refuses to start Monime mode half-configured. */
        public void validate() {
            if (accessToken == null || !accessToken.startsWith("mon_")) {
                throw new IllegalStateException("anbarr.payments.monime.access-token must be a Monime token (mon_...).");
            }
            if (spaceId == null || !spaceId.startsWith("spc-")) {
                throw new IllegalStateException("anbarr.payments.monime.space-id must be a Monime space id (spc-...).");
            }
            if (webhookSecret == null || webhookSecret.length() < 32) {
                throw new IllegalStateException("anbarr.payments.monime.webhook-secret must be at least 32 characters.");
            }
            // Plain http is accepted only for a stand-in server on this machine (tests).
            boolean local = baseUrl != null
                && (baseUrl.startsWith("http://127.0.0.1:") || baseUrl.startsWith("http://localhost:"));
            if (baseUrl == null || !(baseUrl.startsWith("https://") || local)) {
                throw new IllegalStateException("anbarr.payments.monime.base-url must be https.");
            }
            if (providerIds == null || providerIds.isEmpty()) {
                throw new IllegalStateException("anbarr.payments.monime.provider-ids must map at least one rail.");
            }
        }

        public boolean isTestToken() { return accessToken != null && accessToken.startsWith("mon_test_"); }

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String v) { this.baseUrl = v == null ? null : v.replaceAll("/+$", ""); }
        public String getApiVersion() { return apiVersion; }
        public void setApiVersion(String v) { this.apiVersion = v; }
        public String getAccessToken() { return accessToken; }
        public void setAccessToken(String v) { this.accessToken = v == null ? "" : v.trim(); }
        public String getSpaceId() { return spaceId; }
        public void setSpaceId(String v) { this.spaceId = v == null ? "" : v.trim(); }
        public String getWebhookSecret() { return webhookSecret; }
        public void setWebhookSecret(String v) { this.webhookSecret = v == null ? "" : v.trim(); }
        public String getCodeDuration() { return codeDuration; }
        public void setCodeDuration(String v) { this.codeDuration = v; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int v) { this.timeoutSeconds = v; }
        public String getPayoutFinancialAccountId() { return payoutFinancialAccountId; }
        public void setPayoutFinancialAccountId(String v) { this.payoutFinancialAccountId = v == null ? "" : v.trim(); }
        public Map<String, String> getProviderIds() { return providerIds; }
        public void setProviderIds(Map<String, String> v) { this.providerIds = v; }
    }

    public static class Webhooks {
        /** Runs the background dispatcher. Tests turn it off and drive it directly. */
        private boolean dispatchEnabled = true;
        private long pollIntervalMs = 5000;
        private int batchSize = 50;
        private int maxAttempts = 10;
        /** First retry delay; doubles per attempt (docs/api.md §11: 1m → 2m → 4m …). */
        private long baseBackoffSeconds = 60;
        private long maxBackoffSeconds = 6 * 60 * 60;
        /** Permits http:// to localhost endpoints. Never enable outside development. */
        private boolean allowInsecureLocalhost = false;

        public boolean isDispatchEnabled() { return dispatchEnabled; }
        public void setDispatchEnabled(boolean v) { this.dispatchEnabled = v; }
        public long getPollIntervalMs() { return pollIntervalMs; }
        public void setPollIntervalMs(long v) { this.pollIntervalMs = v; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int v) { this.batchSize = v; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int v) { this.maxAttempts = v; }
        public long getBaseBackoffSeconds() { return baseBackoffSeconds; }
        public void setBaseBackoffSeconds(long v) { this.baseBackoffSeconds = v; }
        public long getMaxBackoffSeconds() { return maxBackoffSeconds; }
        public void setMaxBackoffSeconds(long v) { this.maxBackoffSeconds = v; }
        public boolean isAllowInsecureLocalhost() { return allowInsecureLocalhost; }
        public void setAllowInsecureLocalhost(boolean v) { this.allowInsecureLocalhost = v; }
    }

    public int getCheckoutTtlMinutes() { return checkoutTtlMinutes; }
    public void setCheckoutTtlMinutes(int v) { this.checkoutTtlMinutes = v; }
    public String getMobileMoneyMode() { return mobileMoneyMode; }
    public void setMobileMoneyMode(String v) { this.mobileMoneyMode = v; }
    public Map<String, String> getRailBridgeAccounts() { return railBridgeAccounts; }
    public void setRailBridgeAccounts(Map<String, String> v) { this.railBridgeAccounts = v; }
    public Webhooks getWebhooks() { return webhooks; }
    public Monime getMonime() { return monime; }
    public void setMonime(Monime v) { this.monime = v; }
    public void setWebhooks(Webhooks v) { this.webhooks = v; }
}
