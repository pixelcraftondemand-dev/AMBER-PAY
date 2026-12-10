package sl.anbarrpay.coreapi.topup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import sl.anbarrpay.coreapi.FakeLedger;
import sl.anbarrpay.coreapi.auth.TransactionPinStore;
import sl.anbarrpay.coreapi.checkout.MobileMoneyCollections;
import sl.anbarrpay.coreapi.rails.MobileMoneyRail;

/**
 * Top-up and withdrawal against the stateful fake ledger and a scripted rail: a top-up credits
 * only on a confirmed callback for the exact amount; a withdrawal debits first, is reversed when
 * the rail says the payout failed, and is never reversed when the rail simply did not answer.
 */
@SpringBootTest
@AutoConfigureMockMvc
class WalletRailsTest {

    private static final String PIN = "975310";
    private static final AtomicInteger REF = new AtomicInteger();

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private TransactionPinStore pins;
    @Autowired private MobileMoneyCollections collections;
    @Autowired private WalletRails walletRails;
    @MockBean private MobileMoneyRail rail;

    private String token;
    private String walletId;

    @BeforeEach
    void setUp() throws Exception {
        when(rail.supportedRails()).thenReturn(Set.of("orange-money", "afrimoney"));
        when(rail.requestCollection(any())).thenAnswer(inv -> new MobileMoneyRail.Collection(
            "pmc-" + REF.incrementAndGet(), "Dial *715*1# and approve"));
        when(rail.requestPayout(any())).thenAnswer(inv -> new MobileMoneyRail.Payout(
            "pyt-" + REF.incrementAndGet(), "processing", null));

        long n = java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000, 10_000_000);
        String email = "rails-" + java.util.UUID.randomUUID() + "@example.com";
        String registered = mockMvc.perform(post("/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"phone\":\"+2327" + n
                    + "\",\"full_name\":\"Rail Tester\",\"password\":\"Rail-pass-12345\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode reg = json.readTree(registered);
        walletId = reg.path("wallet").path("id").asText();
        pins.setPin(reg.path("user").path("id").asText(), PIN);
        String login = mockMvc.perform(post("/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"Rail-pass-12345\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        token = json.readTree(login).path("access_token").asText();
    }

    private String pinToken() throws Exception {
        String out = mockMvc.perform(post("/v1/auth/pin/verify").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"pin\":\"" + PIN + "\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(out).path("pin_token").asText();
    }

    private ResultActions send(String path, String key, String pinToken, String body) throws Exception {
        return mockMvc.perform(post(path).header("Authorization", "Bearer " + token)
            .header("Idempotency-Key", key).header("Pin-Token", pinToken)
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void topUpCreditsTheWalletOnlyWhenTheRailConfirmsTheExactAmount() throws Exception {
        String key = "top-" + System.nanoTime();
        String pin = pinToken();
        String body = "{\"rail\":\"orange_money\",\"destination_phone\":\"076123456\",\"amount_minor\":4000,\"currency\":\"SLE\"}";
        JsonNode started = json.readTree(send("/v1/topups", key, pin, body)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PROCESSING"))
            .andExpect(jsonPath("$.payer_instruction").value("Dial *715*1# and approve"))
            .andReturn().getResponse().getContentAsString());
        // A retry with the same key and the same (now spent) PIN token replays the answer.
        send("/v1/topups", key, pin, body).andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(started.path("id").asText()));

        String ref = started.path("rail_reference").asText();
        assertEquals(MobileMoneyCollections.Resolution.AMOUNT_MISMATCH,
            collections.resolve("orange-money", ref, "completed", 400, "SLE"));
        assertEquals(0, FakeLedger.INSTANCE.balanceOf(walletId));
        assertEquals(MobileMoneyCollections.Resolution.SUCCEEDED,
            collections.resolve("orange-money", ref, "completed", 4000, "SLE"));
        assertEquals(MobileMoneyCollections.Resolution.ALREADY_FINAL,
            collections.resolve("orange-money", ref, "completed", 4000, "SLE"));
        assertEquals(4000, FakeLedger.INSTANCE.balanceOf(walletId));

        mockMvc.perform(get("/v1/topups/" + started.path("id").asText()).header("Authorization", "Bearer " + token))
            .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void withdrawalDebitsFirstAndIsReversedOnlyWhenThePayoutFails() throws Exception {
        FakeLedger.INSTANCE.credit(walletId, 6000);
        // No rail given: 076 is Orange Money.
        JsonNode w = json.readTree(send("/v1/withdrawals", "wd-" + System.nanoTime(), pinToken(),
                "{\"destination_phone\":\"076123456\",\"amount_minor\":2500,\"currency\":\"SLE\"}")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PROCESSING"))
            .andExpect(jsonPath("$.rail").value("orange-money"))
            .andReturn().getResponse().getContentAsString());
        assertEquals(3500, FakeLedger.INSTANCE.balanceOf(walletId));

        // The rail reports the payout failed: the money comes back, once.
        String ref = w.path("rail_reference").asText();
        walletRails.resolvePayout(ref, "failed", "provider_account_blocked");
        walletRails.resolvePayout(ref, "failed", "provider_account_blocked");
        assertEquals(6000, FakeLedger.INSTANCE.balanceOf(walletId));
        mockMvc.perform(get("/v1/withdrawals/" + w.path("id").asText()).header("Authorization", "Bearer " + token))
            .andExpect(jsonPath("$.status").value("FAILED"))
            .andExpect(jsonPath("$.failure_reason").value("provider_account_blocked"));

        // A second withdrawal that the rail completes stays debited.
        JsonNode w2 = json.readTree(send("/v1/withdrawals", "wd2-" + System.nanoTime(), pinToken(),
                "{\"destination_phone\":\"077123456\",\"amount_minor\":1000,\"currency\":\"SLE\"}")
            .andExpect(jsonPath("$.rail").value("afrimoney"))
            .andReturn().getResponse().getContentAsString());
        walletRails.resolvePayout(w2.path("rail_reference").asText(), "completed", null);
        assertEquals(5000, FakeLedger.INSTANCE.balanceOf(walletId));
    }

    @Test
    void anUnansweredPayoutIsResentWithTheSameKeyAndNeverRefundedBlind() throws Exception {
        FakeLedger.INSTANCE.credit(walletId, 3000);
        when(rail.requestPayout(any())).thenThrow(new MobileMoneyRail.RailUnavailableException("timeout"));
        JsonNode w = json.readTree(send("/v1/withdrawals", "wd3-" + System.nanoTime(), pinToken(),
                "{\"destination_phone\":\"076123456\",\"amount_minor\":2000,\"currency\":\"SLE\"}")
            .andExpect(jsonPath("$.status").value("PROCESSING"))
            .andReturn().getResponse().getContentAsString());
        assertEquals(1000, FakeLedger.INSTANCE.balanceOf(walletId), "debited, not refunded");

        org.mockito.Mockito.reset(rail);
        when(rail.supportedRails()).thenReturn(Set.of("orange-money", "afrimoney"));
        when(rail.requestPayout(any())).thenReturn(new MobileMoneyRail.Payout("pyt-sweep", "completed", null));
        // Make the row old enough for the sweep, then run it.
        jdbcTemplate.update("UPDATE app.wallet_rail_movements SET updated_at = now() - interval '5 minutes' WHERE id = ?",
            w.path("id").asText());
        walletRails.sweepUnsentWithdrawals();
        org.mockito.ArgumentCaptor<MobileMoneyRail.PayoutRequest> sent =
            org.mockito.ArgumentCaptor.forClass(MobileMoneyRail.PayoutRequest.class);
        verify(rail, times(1)).requestPayout(sent.capture());
        assertEquals("withdraw-payout-" + w.path("id").asText(), sent.getValue().idempotencyKey());
        mockMvc.perform(get("/v1/withdrawals/" + w.path("id").asText()).header("Authorization", "Bearer " + token))
            .andExpect(jsonPath("$.status").value("COMPLETED"));
        assertEquals(1000, FakeLedger.INSTANCE.balanceOf(walletId));
    }

    @Test
    void aWithdrawalLargerThanTheBalanceIsRefusedAndMovesNothing() throws Exception {
        FakeLedger.INSTANCE.credit(walletId, 500);
        send("/v1/withdrawals", "wd4-" + System.nanoTime(), pinToken(),
                "{\"destination_phone\":\"076123456\",\"amount_minor\":2000,\"currency\":\"SLE\"}")
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("insufficient_funds"));
        assertEquals(500, FakeLedger.INSTANCE.balanceOf(walletId));
    }

    @Test
    void anotherUserCannotSeeMyTopUpOrWithdrawal() throws Exception {
        JsonNode mine = json.readTree(send("/v1/topups", "own-" + System.nanoTime(), pinToken(),
                "{\"rail\":\"afrimoney\",\"destination_phone\":\"077123456\",\"amount_minor\":1000,\"currency\":\"SLE\"}")
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String myToken = token;
        setUp(); // a second, unrelated user
        mockMvc.perform(get("/v1/topups/" + mine.path("id").asText()).header("Authorization", "Bearer " + token))
            .andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/topups/" + mine.path("id").asText()).header("Authorization", "Bearer " + myToken))
            .andExpect(status().isOk());
    }

    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
}
