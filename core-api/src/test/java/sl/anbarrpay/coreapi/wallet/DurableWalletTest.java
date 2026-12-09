package sl.anbarrpay.coreapi.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import sl.anbarrpay.coreapi.FakeLedger;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Wallets are the ledger's accounts: the balance a user sees is the ledger's, the activity is
 * the ledger's entries, and the user→wallet link survives a restart (a fresh service with no
 * memory finds the same account instead of opening a new, empty one).
 */
@SpringBootTest
@AutoConfigureMockMvc
class DurableWalletTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private JsonNode registerAndLogin(String email, String phone) throws Exception {
        String registered = mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"phone\":\"" + phone
                    + "\",\"full_name\":\"Durable Tester\",\"password\":\"Durable-pass-123\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        String login = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"Durable-pass-123\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        JsonNode out = json.readTree(registered);
        ((com.fasterxml.jackson.databind.node.ObjectNode) out).put("token",
            json.readTree(login).path("access_token").asText());
        return out;
    }

    @Test
    void balanceAndActivityComeFromTheLedgerAndTheWalletSurvivesARestart() throws Exception {
        String suffix = String.valueOf(System.nanoTime() % 1_000_000);
        JsonNode user = registerAndLogin("durable-" + suffix + "@example.com", "+232771" + String.format("%05d", Long.parseLong(suffix) % 100_000));
        String token = user.path("token").asText();
        String userId = user.path("user").path("id").asText();
        String walletId = user.path("wallet").path("id").asText();

        FakeLedger.INSTANCE.credit(walletId, 12_500);

        mockMvc.perform(get("/v1/wallets").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.wallets[0].id").value(walletId))
            .andExpect(jsonPath("$.wallets[0].available_minor").value(12_500));
        mockMvc.perform(get("/v1/wallets/" + walletId + "/transactions?limit=10").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries[0].direction").value("credit"))
            .andExpect(jsonPath("$.entries[0].amount_minor").value(12_500));
        mockMvc.perform(get("/v1/me").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.full_name").value("Durable Tester"))
            .andExpect(jsonPath("$.kyc_status").value("unverified"))
            .andExpect(jsonPath("$.frozen").value(false));

        // A brand-new service (as after a restart) remembers nothing in memory.
        LedgerWalletService restarted = new LedgerWalletService(FakeLedger.address(), "test-token");
        restarted.setJdbc(jdbc);
        assertEquals(walletId, restarted.findWalletForUser(userId).orElseThrow().id());
        assertEquals(12_500, restarted.walletsForUser(userId).get(0).available_minor());
    }
}
