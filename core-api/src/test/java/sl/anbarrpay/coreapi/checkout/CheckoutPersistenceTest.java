package sl.anbarrpay.coreapi.checkout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Checkouts live in app.checkouts: they survive a restart (a fresh store over
 * the same database reads them), idempotency holds in the database, unpaid
 * checkouts expire with a checkout.expired event, and only the owning
 * merchant or the checkout's buyer can read one.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.merchant-api-keys.mer-p=persist-merchant-key-0123456789",
    "anbarr.security.merchant-webhooks.mer-p.url=https://merchant.example.com/hooks",
    "anbarr.security.merchant-webhooks.mer-p.secret=persist-webhook-secret-0123456789abcdef",
    "anbarr.payments.mobile-money-mode=sandbox",
    "anbarr.payments.webhooks.dispatch-enabled=false"
})
class CheckoutPersistenceTest {

    private static final String MERCHANT_KEY = "persist-merchant-key-0123456789";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CheckoutStore store;
    @Autowired private CheckoutExpiryJob expiryJob;
    @Autowired private AuthUserStore authUserStore;
    @MockBean private LedgerWalletService ledger;

    private String create(String idempotencyKey, String currency) throws Exception {
        return mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":1200,\"currency\":\"" + currency + "\",\"payment_method\":\"wallet\","
                    + "\"buyer\":{\"email\":\"persist-buyer@example.com\",\"phone\":\"+23276555000\"},"
                    + "\"payment_code\":\"P-1\",\"return_url\":\"https://merchant.example.com/r\","
                    + "\"metadata\":{\"cart\":[1,2,3]}}"))
            .andReturn().getResponse().getContentAsString();
    }

    private static String idOf(String json) {
        return json.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    }

    @Test
    void checkoutSurvivesRestartWithMetadataIntact() throws Exception {
        String id = idOf(create("persist-" + System.nanoTime(), "SLE"));

        CheckoutStore afterRestart = new CheckoutStore(jdbc, objectMapper);
        CheckoutRecord reloaded = afterRestart.find(id).orElseThrow();
        assertEquals("created", reloaded.status());
        assertEquals(1200L, reloaded.amountMinor());
        assertEquals("mer-p", reloaded.merchantKey());
        assertEquals(List.of(1, 2, 3), reloaded.metadata().get("cart"));
        assertTrue(reloaded.expiresAt().isAfter(Instant.now()));
    }

    @Test
    void idempotencyKeyReplaysTheSameCheckout() throws Exception {
        String key = "same-key-" + System.nanoTime();
        String first = idOf(create(key, "SLE"));
        String second = idOf(create(key, "SLE"));
        assertEquals(first, second);
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM app.checkouts WHERE idempotency_key = ?", Integer.class, key));
    }

    @Test
    void unsupportedCurrencyIsRejected() throws Exception {
        mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":1200,\"currency\":\"EUR\",\"payment_method\":\"wallet\","
                    + "\"buyer\":{\"email\":\"b@example.com\",\"phone\":\"+23276555001\"},"
                    + "\"payment_code\":\"P-2\",\"return_url\":\"https://merchant.example.com/r\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void unpaidCheckoutExpiresWithEventAndCannotBePaid() throws Exception {
        String id = "chk_expiring_" + System.nanoTime();
        Instant past = Instant.now().minus(5, ChronoUnit.MINUTES);
        store.insert(new CheckoutRecord(id, "mer-p", null, "created", 800, "SLE", "mobile_money",
            "late@example.com", "+23276555002", null, "P-3", "https://merchant.example.com/r",
            "https://checkout.anbarrpay.sl/" + id, Map.of(), null, 0L, List.of(), null, null, null, null, null,
            past, null, past));

        mockMvc.perform(post("/v1/checkouts/" + id + "/pay-mobile-money")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange-money\"}"))
            .andExpect(status().isConflict());

        assertTrue(expiryJob.expireDue() >= 1);
        assertEquals("expired", store.find(id).orElseThrow().status());
        assertEquals("checkout.expired", jdbc.queryForObject(
            "SELECT event_type FROM app.webhook_deliveries WHERE checkout_id = ?", String.class, id));
    }

    @Test
    void anotherSignedInUserCannotReadSomeoneElsesCheckout() throws Exception {
        String id = idOf(create("bola-" + System.nanoTime(), "SLE"));
        String email = "stranger" + System.nanoTime() + "@example.com";
        authUserStore.register(email, "+2327799" + String.format("%04d", System.nanoTime() % 10000),
            "Stranger", "stranger-password-123456");
        String login = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"stranger-password-123456\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        String token = login.replaceAll(".*\"access_token\":\\s*\"([^\"]+)\".*", "$1");

        mockMvc.perform(get("/v1/checkouts/" + id).header("Authorization", "Bearer " + token))
            .andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("created"));
    }
}
