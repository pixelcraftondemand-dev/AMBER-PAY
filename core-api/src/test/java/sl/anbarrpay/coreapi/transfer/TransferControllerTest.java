package sl.anbarrpay.coreapi.transfer;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.auth.TransactionPinStore;

@SpringBootTest
@AutoConfigureMockMvc
class TransferControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthUserStore authUserStore;

    @Autowired
    private TransactionPinStore transactionPinStore;

    /** Must satisfy TransactionPinStore's format + weakness rules. */
    private static final String SEEDED_PIN = "975310";

    @org.junit.jupiter.api.BeforeEach
    void seedDemoUserPin() {
        // The seeded demo user has no PIN; transaction endpoints require one.
        authUserStore.findByEmail("user@example.com")
            .ifPresent(user -> {
                if (!transactionPinStore.hasPin(user.id())) {
                    transactionPinStore.setPin(user.id(), SEEDED_PIN);
                }
            });
    }

    private String loginAccessToken(String email, String password) throws Exception {
        String json = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
            .andReturn()
            .getResponse()
            .getContentAsString();
        return json.replaceAll(".*\"access_token\":\\s*\"([^\"]+)\".*", "$1");
    }

    private String issuePinToken(String accessToken) throws Exception {
        String json = mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"" + SEEDED_PIN + "\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        return json.replaceAll(".*\"pin_token\":\\s*\"([^\"]+)\".*", "$1");
    }

    @Test
    void transferRejectsUnknownRecipient() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);

        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "transfer-key-unknown-recipient")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"missing@example.com\",\"amount_minor\":5000,\"currency\":\"SLE\",\"note\":\"Test transfer\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error.code").value("invalid_request"));
    }

    @Test
    void transferRequiresPinToken() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");

        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Idempotency-Key", "transfer-key-no-pin")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"user@example.com\",\"amount_minor\":5000,\"currency\":\"SLE\",\"note\":\"no pin\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void transferRejectsReplayedPinToken() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);

        // First transfer consumes the pin token.
        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "transfer-key-replay-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"user@example.com\",\"amount_minor\":100,\"currency\":\"SLE\",\"note\":\"first\"}"))
            .andExpect(status().isOk());

        // The same pin token cannot authorize a second transfer.
        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "transfer-key-replay-2")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"user@example.com\",\"amount_minor\":100,\"currency\":\"SLE\",\"note\":\"replay\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void transferRequiresIdempotencyKey() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);

        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"user@example.com\",\"amount_minor\":100,\"currency\":\"SLE\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error.code").value("invalid_request"));
    }

    @Test
    void transferPostsWithoutLedgerReportsPendingUnknownNotCompleted() throws Exception {
        authUserStore.register("payee@example.com", "+23230000002", "Payee User", "PayeeSecret123!");
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);

        // The ledger is not running in tests: the outcome is genuinely
        // unknown, so the API must report pending/UNKNOWN — never completed,
        // never failed (docs/transaction-state-machine.md §4), and must NOT
        // expose a journal_id that was never confirmed.
        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "transfer-key-registered-user")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"payee@example.com\",\"amount_minor\":5000,\"currency\":\"SLE\",\"note\":\"Test transfer\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.journal_id").doesNotExist())
            .andExpect(jsonPath("$.status").value("pending"))
            .andExpect(jsonPath("$.state").value("UNKNOWN"));
    }

    @Test
    void getTransferByIdReturnsStoredTransfer() throws Exception {
        String email = "lookup-recipient@example.com";
        authUserStore.register(email, "+23230000003", "Lookup User", "LookupSecret123!");
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);
        String response = mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "transfer-key-detail")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"" + email + "\",\"amount_minor\":5000,\"currency\":\"SLE\",\"note\":\"Lookup transfer\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(response);
        if (!matcher.find()) {
            throw new IllegalStateException("Transfer response did not include an id: " + response);
        }
        String id = matcher.group(1);

        mockMvc.perform(get("/v1/transfers/" + id)
                .header("Authorization", "Bearer " + accessToken)
                .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void getTransferByIdHidesForeignTransfers() throws Exception {
        var payer = authUserStore.register("idor-payer@example.com", "+23230000012", "Idor Payer", "IdorPayerSecret123!");
        if (!transactionPinStore.hasPin(payer.id())) {
            transactionPinStore.setPin(payer.id(), SEEDED_PIN);
        }
        String payerToken = loginAccessToken("idor-payer@example.com", "IdorPayerSecret123!");
        String payerPin = issuePinToken(payerToken);

        String response = mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + payerToken)
                .header("Pin-Token", payerPin)
                .header("Idempotency-Key", "transfer-key-idor")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"user@example.com\",\"amount_minor\":1000,\"currency\":\"SLE\",\"note\":\"idor probe\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(response);
        if (!matcher.find()) {
            throw new IllegalStateException("Transfer response did not include an id: " + response);
        }
        String transferId = matcher.group(1);

        // An unrelated third user gets a 404 — not the payer, not the recipient.
        authUserStore.register("unrelated-attacker@example.com", "+23230000015", "Unrelated Attacker", "AttackerSecret123!");
        String attackerToken = loginAccessToken("unrelated-attacker@example.com", "AttackerSecret123!");
        mockMvc.perform(get("/v1/transfers/" + transferId)
                .header("Authorization", "Bearer " + attackerToken))
            .andExpect(status().isNotFound());
    }

    @Test
    void walletTransactionsEndpointReturnsEntriesForWallet() throws Exception {
        String email = "wallet-recipient@example.com";
        authUserStore.register(email, "+23230000004", "Wallet User", "WalletSecret123!");
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);
        mockMvc.perform(post("/v1/transfers")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "transfer-key-wallet-tx")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"recipient_email_or_phone\":\"" + email + "\",\"amount_minor\":4500,\"currency\":\"SLE\",\"note\":\"wallet entry\"}"))
            .andExpect(status().isOk());

        String walletsJson = mockMvc.perform(get("/v1/wallets")
                .header("Authorization", "Bearer " + accessToken)
                .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.wallets[0].id").exists())
            .andReturn()
            .getResponse()
            .getContentAsString();

        Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(walletsJson);
        if (!matcher.find()) {
            throw new IllegalStateException("Wallets response did not include an id: " + walletsJson);
        }
        String walletId = matcher.group(1);

        mockMvc.perform(get("/v1/wallets/" + walletId + "/transactions?limit=25")
                .header("Authorization", "Bearer " + accessToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries").isArray());
    }

    @Test
    void walletTransactionsRejectsOutOfRangeLimit() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");

        mockMvc.perform(get("/v1/wallets/some-wallet/transactions?limit=1000")
                .header("Authorization", "Bearer " + accessToken))
            .andExpect(status().isBadRequest());
    }

    @Test
    void walletTransactionsHidesForeignWallets() throws Exception {
        String registerJson = mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"foreign-owner@example.com\",\"phone\":\"+23230000013\",\"full_name\":\"Foreign Owner\",\"password\":\"ForeignSecret123!\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
        String ownerToken = loginAccessToken("foreign-owner@example.com", "ForeignSecret123!");

        String walletsJson = mockMvc.perform(get("/v1/wallets")
                .header("Authorization", "Bearer " + ownerToken))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(walletsJson);
        if (!matcher.find()) {
            throw new IllegalStateException("Wallets response did not include an id: " + walletsJson);
        }
        String foreignWalletId = matcher.group(1);

        String attackerToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        mockMvc.perform(get("/v1/wallets/" + foreignWalletId + "/transactions")
                .header("Authorization", "Bearer " + attackerToken))
            .andExpect(status().isNotFound());
    }

    @Test
    void topupCreatesAndLooksUpTransaction() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);
        String response = mockMvc.perform(post("/v1/topups")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "topup-key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange_money\",\"destination_phone\":\"+23276000000\",\"amount_minor\":2500,\"currency\":\"SLE\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(response);
        if (!matcher.find()) {
            throw new IllegalStateException("Topup response did not include an id: " + response);
        }
        String id = matcher.group(1);

        mockMvc.perform(get("/v1/topups/" + id)
                .header("Authorization", "Bearer " + accessToken)
                .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void topupHidesForeignTopups() throws Exception {
        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");
        String pinToken = issuePinToken(accessToken);
        String response = mockMvc.perform(post("/v1/topups")
                .header("Authorization", "Bearer " + accessToken)
                .header("Pin-Token", pinToken)
                .header("Idempotency-Key", "topup-key-foreign")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange_money\",\"destination_phone\":\"+23276000001\",\"amount_minor\":1500,\"currency\":\"SLE\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(response);
        if (!matcher.find()) {
            throw new IllegalStateException("Topup response did not include an id: " + response);
        }
        String id = matcher.group(1);

        authUserStore.register("topup-attacker@example.com", "+23230000014", "Topup Attacker", "Password123!");
        String attackerToken = loginAccessToken("topup-attacker@example.com", "Password123!");
        mockMvc.perform(get("/v1/topups/" + id)
                .header("Authorization", "Bearer " + attackerToken))
            .andExpect(status().isNotFound());
    }
}
