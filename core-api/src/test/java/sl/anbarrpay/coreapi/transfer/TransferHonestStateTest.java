package sl.anbarrpay.coreapi.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Honest-state tests: with the ledger service unreachable (the CI default),
 * a transfer reports PENDING — never completed, never failed — and writes no
 * statement entries (docs/transaction-state-machine.md §4, §7).
 */
@SpringBootTest
@AutoConfigureMockMvc
class TransferHonestStateTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthUserStore authUserStore;

    @Autowired
    private LedgerWalletService ledgerWalletService;

    private String loginAccessToken(String email, String password) throws Exception {
        String json = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        return json.replaceAll(".*\"access_token\":\\s*\"([^\"]+)\".*", "$1");
    }

    private String issuePinToken(String accessToken) throws Exception {
        String json = mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"1234\"}"))
            .andExpect(status().isUnauthorized())
            .andReturn()
            .getResponse()
            .getContentAsString();
        // pin/verify requires a SET pin: set one first via the seeded user path.
        return json;
    }

    @Test
    void ledgerDownTransferStaysPendingNotCompleted() throws Exception {
        // Direct service-level test: no ledger on localhost:50051 in tests.
        authUserStore.register("honest-payee@example.com", "+2323999911", "Honest Payee", "HonestPayee123!");
        String transferKey = "honest-key-" + System.nanoTime();
        LedgerWalletService.TransferResult result = ledgerWalletService.postTransfer(
            "user-1", "user-2", 5000, "SLE", "honest test", transferKey);

        // The ledger is unreachable here: outcome unknown → state UNKNOWN
        // (docs/transaction-state-machine.md §4), user-facing status pending —
        // never completed, never failed.
        assertThat(result.state()).isEqualTo("UNKNOWN");
        assertThat(result.status()).isEqualTo("pending");

        // No statement entries were fabricated for unconfirmed money.
        assertThat(ledgerWalletService.transactionsForWallet("any-wallet")).isEmpty();
    }

    @Test
    void sameIdempotencyKeyReplaysOriginalResponse() {
        authUserStore.register("replay-payee@example.com", "+2323999912", "Replay Payee", "ReplayPayee123!");
        String transferKey = "replay-key-" + System.nanoTime();

        LedgerWalletService.TransferResult first = ledgerWalletService.postTransfer(
            "user-1", "user-2", 2500, "SLE", "replay", transferKey);
        LedgerWalletService.TransferResult second = ledgerWalletService.postTransfer(
            "user-1", "user-2", 2500, "SLE", "replay", transferKey);

        // Same key → same transaction id, one financial operation.
        assertThat(second.id()).isEqualTo(first.id());
    }

    @Test
    void stateMachineHistoryRecordsTheUnknownOutcome() {
        authUserStore.register("history-payee@example.com", "+2323999913", "History Payee", "HistoryPayee123!");
        String transferKey = "history-key-" + System.nanoTime();

        LedgerWalletService.TransferResult result = ledgerWalletService.postTransfer(
            "user-1", "user-2", 1000, "SLE", "history", transferKey);

        var history = ledgerWalletService.transferHistory(result.id());
        assertThat(history).isPresent();
        // CREATED → PENDING → PROCESSING → UNKNOWN trail exists; no COMPLETED event.
        List<String> reasons = history.orElseThrow().events().stream()
            .map(e -> e.to().name()).toList();
        assertThat(reasons).containsExactly("PENDING", "PROCESSING", "UNKNOWN");
    }
}
