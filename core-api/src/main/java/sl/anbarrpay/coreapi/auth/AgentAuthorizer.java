package sl.anbarrpay.coreapi.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.api.SecurityProperties;

/**
 * Authentication for the agent network endpoints (docs/authorization.md:
 * agents are a distinct principal from customers; cash-in/out move money and
 * were previously callable by ANYONE — closed here).
 *
 * Model: agent credentials are deployment-injected
 * (`anbarr.security.agents.<agent-id> = credential`). The presented
 * credential is compared as a SHA-256 digest in constant time; values are
 * never logged.
 *
 * HARD RULE — fail closed: with no agents configured, EVERY agent request is
 * rejected (401). An empty configuration can never silently become
 * "authentication disabled".
 *
 * Production boundary (Phase 3/12): agent rows move to the `app` schema with
 * hashes issued/rotated via the admin console; config-seeded agents remain a
 * bootstrap tier only.
 */
@Service
public class AgentAuthorizer {

    private static final int MIN_SECRET_LENGTH = 16;

    private final Map<String, String> agentSecrets;

    public record AgentPrincipal(String agentId) {}

    public AgentAuthorizer(SecurityProperties security) {
        this.agentSecrets = security.getAgents() == null ? Map.of() : security.getAgents();
    }

    /** True when at least one agent is configured (startup sanity check). */
    public boolean anyConfigured() {
        return !agentSecrets.isEmpty();
    }

    /**
     * Authenticates the `Authorization: Bearer <agent-id>.<credential>`
     * header. Throws 401 with an identical generic message for: missing
     * header, malformed header, unknown agent id, or wrong credential (no
     * oracle). Constant-time digest comparison throughout.
     */
    public AgentPrincipal requireAgent(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return reject();
        }
        String token = authorizationHeader.startsWith("Bearer ")
            ? authorizationHeader.substring("Bearer ".length()).trim()
            : authorizationHeader.trim();

        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) {
            return reject();
        }
        String agentId = token.substring(0, dot);
        String secret = token.substring(dot + 1);
        if (secret.length() < MIN_SECRET_LENGTH) {
            return reject();
        }

        String configured = agentSecrets.get(agentId);
        // Unknown agent and known agent compare against the same dummy
        // reference so timing does not reveal whether the id exists.
        String reference = configured != null ? configured : DUMMY_SECRET;
        boolean ok = MessageDigest.isEqual(sha256(secret), sha256(reference));
        if (!ok || configured == null) {
            return reject();
        }
        return new AgentPrincipal(agentId);
    }

    private static AgentPrincipal reject() {
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Agent authentication required.");
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM without SHA-256", e);
        }
    }

    private static final String DUMMY_SECRET = "timing-equalizer-agent-0123456789";
}
