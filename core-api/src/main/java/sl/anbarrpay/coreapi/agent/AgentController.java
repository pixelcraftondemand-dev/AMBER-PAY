package sl.anbarrpay.coreapi.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sl.anbarrpay.coreapi.auth.AgentAuthorizer;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Agent network endpoints (docs/authorization.md). EVERY route requires
 * agent authentication — these endpoints move money and were previously
 * callable by anyone (audit finding C-4, now closed). The agent principal
 * is identified from the verified credential and echoed in responses for
 * auditability.
 *
 * The float ledger here is the bootstrap-tier counter; Phase 1 moves agent
 * float into a real ledger float account so balances survive restarts and
 * instances share state.
 */
@RestController
@RequestMapping("/v1")
public class AgentController {

    private final AuthUserStore authUserStore;
    private final LedgerWalletService ledgerWalletService;
    private final AgentAuthorizer agentAuthorizer;

    public AgentController(AuthUserStore authUserStore, LedgerWalletService ledgerWalletService,
            AgentAuthorizer agentAuthorizer) {
        this.authUserStore = authUserStore;
        this.ledgerWalletService = ledgerWalletService;
        this.agentAuthorizer = agentAuthorizer;
    }

    /**
     * Cash-in: the customer hands the agent cash and the agent's float pays the customer's
     * wallet, as one real ledger journal. Idempotent per Idempotency-Key, so a retried request
     * never credits twice; "completed" is reported only once the ledger has posted it.
     */
    @PostMapping("/agents/cash-in")
    public ResponseEntity<Map<String, Object>> cashIn(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CashMovementRequest request) {
        AgentAuthorizer.AgentPrincipal agent = agentAuthorizer.requireAgent(authorization);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Idempotency-Key header is required.");
        }
        AuthUserStore.UserRecord user = resolveUser(request.user_phone());
        LedgerWalletService.WalletRecord wallet = ledgerWalletService.findWalletForUser(user.id())
            .orElseGet(() -> ledgerWalletService.createWallet(user.id(), request.currency(), user.fullName() + " wallet"));
        String floatAccount = ledgerWalletService.agentFloatAccount(agent.agentId(), request.currency());
        String journalId = ledgerWalletService.postJournal(floatAccount, wallet.id(), request.amount_minor(),
            request.currency(), "cash_in", "cash-in-" + agent.agentId() + "-" + idempotencyKey.trim(), "agent",
            "cash-in");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", UUID.nameUUIDFromBytes(("cash-in:" + agent.agentId() + ":" + idempotencyKey.trim())
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        body.put("status", "completed");
        body.put("journal_id", journalId);
        body.put("agent_id", agent.agentId());
        body.put("user_phone", request.user_phone());
        body.put("customer_wallet_id", wallet.id());
        body.put("amount_minor", request.amount_minor());
        body.put("currency", request.currency());
        return ResponseEntity.ok(body);
    }

    /**
     * Cash-out is switched off. Taking money out of a customer's wallet needs the customer's own
     * approval (their PIN or a one-time code on their phone); an agent knowing a phone number is
     * not enough. Until that approval step exists this refuses instead of reporting a payout that
     * never happened.
     */
    @PostMapping("/agents/cash-out")
    public ResponseEntity<Map<String, Object>> cashOut(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody CashMovementRequest request) {
        agentAuthorizer.requireAgent(authorization);
        throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.NOT_IMPLEMENTED,
            "Agent cash-out needs the customer's approval and is not available yet. "
                + "The customer can withdraw to mobile money from the app.");
    }

    @GetMapping("/agents/float")
    public ResponseEntity<Map<String, Object>> floatSummary(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        AgentAuthorizer.AgentPrincipal agent = agentAuthorizer.requireAgent(authorization);
        return ResponseEntity.ok(Map.of(
            "agent_id", agent.agentId(),
            "currency", "SLE"
        // Float/volume reporting moves to the ledger-backed float account in
        // Phase 1; reporting an in-memory counter to an authenticated agent
        // would present fabricated financial state, so it is withheld.
        ));
    }

    private AuthUserStore.UserRecord resolveUser(String userPhone) {
        return authUserStore.findByEmailOrPhone(userPhone)
            .orElseGet(() -> authUserStore.register(
                userPhone.replace("+", "") + "@example.com",
                userPhone,
                "Agent customer",
                // Agent-created customers get a random placeholder password they
                // must reset via the normal flow; they never authenticate by it here.
                UUID.randomUUID() + "-placeholder"
            ));
    }

    public record CashMovementRequest(
        @NotBlank(message = "user_phone is required") String user_phone,
        @Min(value = 1, message = "amount_minor must be positive") long amount_minor,
        @NotBlank(message = "currency is required") String currency
    ) {}
}
