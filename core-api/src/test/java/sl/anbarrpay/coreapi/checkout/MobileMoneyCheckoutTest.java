package sl.anbarrpay.coreapi.checkout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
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
import sl.anbarrpay.coreapi.ledger.LedgerUnavailableException;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.webhook.WebhookOutbox;

/**
 * Mobile-money checkout end to end (sandbox rail): the merchant starts the
 * collection, and only a SIGNED rail callback settles it — crediting the
 * merchant from the ledger's rail bridge and writing a signed webhook event to
 * the outbox in the same transaction.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.merchant-api-keys.mer-mm=mm-merchant-key-0123456789abcdef",
    "anbarr.security.merchant-api-keys.mer-other=other-merchant-key-0123456789ab",
    "anbarr.security.rail-webhook-secrets.orange-money=" + MobileMoneyCheckoutTest.RAIL_SECRET,
    "anbarr.security.merchant-webhooks.mer-mm.url=https://merchant.example.com/anbarr/webhooks",
    "anbarr.security.merchant-webhooks.mer-mm.secret=" + MobileMoneyCheckoutTest.WEBHOOK_SECRET,
    "anbarr.payments.mobile-money-mode=sandbox",
    "anbarr.payments.webhooks.dispatch-enabled=false"
})
class MobileMoneyCheckoutTest {

    static final String RAIL_SECRET = "rail-callback-secret-mm-0123456789";
    static final String WEBHOOK_SECRET = "merchant-webhook-secret-0123456789abcdef";
    private static final String MERCHANT_KEY = "mm-merchant-key-0123456789abcdef";
    private static final String OTHER_MERCHANT_KEY = "other-merchant-key-0123456789ab";
    private static final String SLE_BRIDGE = "11111111-1111-4111-8111-111111111401";

    @Autowired private MockMvc mockMvc;
    @Autowired private AuthUserStore authUserStore;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private LedgerWalletService ledger;

    @BeforeEach
    void setUp() {
        authUserStore.findByEmail("mer-mm@merchant.anbarrpay.sl")
            .orElseGet(() -> authUserStore.register(
                "mer-mm@merchant.anbarrpay.sl", "+23235000077", "MM Merchant", "merchant-password-123456"));
        when(ledger.findWalletForUser(any())).thenReturn(Optional.of(
            new LedgerWalletService.WalletRecord("w-merchant", "SLE", 0L, 0L, 0L, "active")));
        when(ledger.postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("journal-collection-1");
        when(ledger.postRefund(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
            .thenReturn("journal-refund-mm");
    }

    // ---- helpers -----------------------------------------------------------

    private String createCheckout(long amount) throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", "abu-order-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":" + amount + ",\"currency\":\"SLE\",\"payment_method\":\"mobile_money\","
                    + "\"buyer\":{\"email\":\"shopper@example.com\",\"phone\":\"+23276123456\"},"
                    + "\"payment_code\":\"ABU-SL-48213\",\"return_url\":\"https://abumarketplace.shop/orders\","
                    + "\"metadata\":{\"order_id\":\"ord_42\"}}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        return response.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    }

    private String startCollection(String id) throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts/" + id + "/pay-mobile-money")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange-money\"}"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.status").value("processing"))
            .andExpect(jsonPath("$.rail").value("orange-money"))
            .andReturn().getResponse().getContentAsString();
        String reference = response.replaceAll(".*\"rail_reference\":\"([^\"]+)\".*", "$1");
        assertTrue(reference.startsWith("SANDBOX-"), reference);
        return reference;
    }

    private org.springframework.test.web.servlet.ResultActions callback(String eventId, String status,
            String reference, long amount, String currency) throws Exception {
        String body = "{\"status\":\"" + status + "\",\"reference\":\"" + reference + "\",\"amount_minor\":"
            + amount + ",\"currency\":\"" + currency + "\"}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(RAIL_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal((ts + "." + body).getBytes(StandardCharsets.UTF_8)));
        return mockMvc.perform(post("/v1/rails/orange-money/callbacks")
            .header("X-Anbarr-Rail", "orange-money")
            .header("X-Anbarr-Event-Id", eventId)
            .header("X-Anbarr-Timestamp", ts)
            .header("X-Anbarr-Signature", signature)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
    }

    private List<Map<String, Object>> events(String checkoutId) {
        return jdbc.queryForList(
            "SELECT event_type, url, body, signature, status FROM app.webhook_deliveries WHERE checkout_id = ? "
                + "ORDER BY created_at", checkoutId);
    }

    // ---- tests -------------------------------------------------------------

    @Test
    void successfulCallbackCreditsMerchantFromRailBridgeAndQueuesSignedWebhook() throws Exception {
        String id = createCheckout(25_000);
        String reference = startCollection(id);
        verify(ledger, never()).postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());

        callback("evt-ok-" + System.nanoTime(), "success", reference, 25_000, "SLE")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resolution").value("succeeded"));

        verify(ledger).postRailCollection(eq(SLE_BRIDGE), eq("w-merchant"), eq(25_000L), eq("SLE"),
            eq("collect-" + id), eq("ABU-SL-48213"));
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("succeeded"))
            .andExpect(jsonPath("$.journal_id").value("journal-collection-1"));

        List<Map<String, Object>> events = events(id);
        assertEquals(1, events.size());
        Map<String, Object> event = events.get(0);
        assertEquals("checkout.succeeded", event.get("event_type"));
        assertEquals("pending", event.get("status"));
        String body = (String) event.get("body");
        assertEquals(WebhookOutbox.sign(WEBHOOK_SECRET, body), event.get("signature"));
        assertTrue(body.contains("\"order_id\":\"ord_42\""), body);
        assertTrue(body.contains("\"checkout_id\":\"" + id + "\""), body);
    }

    @Test
    void redeliveredSuccessDoesNotCreditTwice() throws Exception {
        String id = createCheckout(5_000);
        String reference = startCollection(id);
        callback("evt-a-" + System.nanoTime(), "success", reference, 5_000, "SLE").andExpect(status().isOk());
        callback("evt-b-" + System.nanoTime(), "success", reference, 5_000, "SLE")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resolution").value("already_final"));
        verify(ledger, times(1)).postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());
        assertEquals(1, events(id).size());
    }

    @Test
    void failedCallbackFailsCheckoutAndQueuesFailureEvent() throws Exception {
        String id = createCheckout(7_000);
        String reference = startCollection(id);
        callback("evt-fail-" + System.nanoTime(), "declined", reference, 7_000, "SLE")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resolution").value("failed"));
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.status").value("failed"))
            .andExpect(jsonPath("$.failure_reason").value("rail_reported_declined"));
        assertEquals("checkout.failed", events(id).get(0).get("event_type"));
        verify(ledger, never()).postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void amountMismatchIsNeverCredited() throws Exception {
        String id = createCheckout(9_000);
        String reference = startCollection(id);
        callback("evt-mis-" + System.nanoTime(), "success", reference, 900, "SLE")
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.resolution").value("amount_mismatch"));
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.status").value("processing"));
        verify(ledger, never()).postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());
        assertTrue(events(id).isEmpty());
    }

    @Test
    void ledgerOutageAsksRailToRedeliverTheSameEvent() throws Exception {
        String id = createCheckout(4_000);
        String reference = startCollection(id);
        String eventId = "evt-retry-" + System.nanoTime();
        when(ledger.postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenThrow(new LedgerUnavailableException("ledger down"))
            .thenReturn("journal-collection-retry");

        callback(eventId, "success", reference, 4_000, "SLE").andExpect(status().isServiceUnavailable());
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.status").value("processing"));

        // Same event id, redelivered: processed, not refused as a replay.
        callback(eventId, "success", reference, 4_000, "SLE")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resolution").value("succeeded"));
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.journal_id").value("journal-collection-retry"));
    }

    @Test
    void anotherMerchantCannotStartOrReadTheCollection() throws Exception {
        String id = createCheckout(3_000);
        mockMvc.perform(post("/v1/checkouts/" + id + "/pay-mobile-money")
                .header("X-API-Key", OTHER_MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange-money\"}"))
            .andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", OTHER_MERCHANT_KEY))
            .andExpect(status().isNotFound());
    }

    @Test
    void unsupportedRailAndSecondAttemptAreRefused() throws Exception {
        String id = createCheckout(3_000);
        mockMvc.perform(post("/v1/checkouts/" + id + "/pay-mobile-money")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"carrier-pigeon\"}"))
            .andExpect(status().isBadRequest());
        startCollection(id);
        mockMvc.perform(post("/v1/checkouts/" + id + "/pay-mobile-money")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange-money\"}"))
            .andExpect(status().isConflict());
    }

    @Test
    void refundOfMobileMoneyPaymentReturnsFundsToRailBridgeAndPaysThePhoneBack() throws Exception {
        String id = createCheckout(6_000);
        String reference = startCollection(id);
        callback("evt-ref-" + System.nanoTime(), "success", reference, 6_000, "SLE").andExpect(status().isOk());

        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":2000}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("partially_refunded"))
            .andExpect(jsonPath("$.refunded_minor").value(2000))
            // Sandbox payouts complete at once, to the phone that paid.
            .andExpect(jsonPath("$.refund_payout.status").value("completed"))
            .andExpect(jsonPath("$.refund_payout.paid_out_minor").value(2000));
        verify(ledger).postRefund(eq("journal-collection-1"), eq("w-merchant"), eq(SLE_BRIDGE), eq(2000L),
            eq("SLE"), eq("refund-" + id + "-0"));

        // A second partial refund is allowed on a partially refunded checkout.
        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("refunded"))
            .andExpect(jsonPath("$.refunded_minor").value(6000));
        assertEquals(List.of("checkout.succeeded", "checkout.refunded", "checkout.refunded"),
            events(id).stream().map(e -> e.get("event_type")).toList());
    }
}
