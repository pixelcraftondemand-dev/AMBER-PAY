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
     * callbacks; no real money moves. A live mode arrives with the first real
     * Orange Money / Afrimoney adapter.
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
    public void setWebhooks(Webhooks v) { this.webhooks = v; }
}
