package sl.anbarrpay.coreapi.api;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Deployment-injected security credentials (bootstrap tier).
 *
 * All three maps MUST be populated per environment (compose env / secrets
 * manager). Every consumer is FAIL-CLOSED: an empty map means every request
 * in that category is rejected, never silently allowed. Compose wires the
 * env vars; production injects them from the secrets manager. When real
 * credential lifecycle lands (Phase 3/9 — `app.merchants`, agent rows,
 * rotation, audit), these static maps become the bootstrap/allow-list tier
 * only.
 *
 * Values are stored as PLAINTEXT here (single source; hash-at-config is
 * meaningless when the process itself must verify them) but the verification
 * path compares SHA-256 digests in constant time and never logs values.
 */
@Component
@ConfigurationProperties(prefix = "anbarr.security")
public class SecurityProperties {

    /** agent-id → credential (min 16 chars). Empty = all agent calls 401. */
    private Map<String, String> agents = new LinkedHashMap<>();

    /** merchant key-id → API key (min 16 chars). Empty = all merchant calls 401. */
    private Map<String, String> merchantApiKeys = new LinkedHashMap<>();

    /** rail-id → webhook secret. Empty = all rail callbacks 401. */
    private Map<String, String> railWebhookSecrets = new LinkedHashMap<>();

    public Map<String, String> getAgents() {
        return agents;
    }

    public void setAgents(Map<String, String> agents) {
        this.agents = agents;
    }

    public Map<String, String> getMerchantApiKeys() {
        return merchantApiKeys;
    }

    public void setMerchantApiKeys(Map<String, String> merchantApiKeys) {
        this.merchantApiKeys = merchantApiKeys;
    }

    public Map<String, String> getRailWebhookSecrets() {
        return railWebhookSecrets;
    }

    public void setRailWebhookSecrets(Map<String, String> railWebhookSecrets) {
        this.railWebhookSecrets = railWebhookSecrets;
    }
}
