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
 * DealGuard: an escrow checkout is credited to the merchant and immediately held; only the
 * owning merchant's release (or a refund) moves the hold, and every ledger call replays.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.merchant-api-keys.mer-dg=dg-merchant-key-0123456789abcdef",
    "anbarr.security.merchant-api-keys.mer-other=other-merchant-key-0123456789ab",
    "anbarr.security.rail-webhook-secrets.orange-money=" + DealGuardTest.RAIL_SECRET,
    "anbarr.security.merchant-webhooks.mer-dg.url=https://merchant.example.com/anbarr/webhooks",
    "anbarr.security.merchant-webhooks.mer-dg.secret=" + DealGuardTest.WEBHOOK_SECRET,
    "anbarr.payments.mobile-money-mode=sandbox",
    "anbarr.payments.webhooks.dispatch-enabled=false"
})
class DealGuardTest {

    static final String RAIL_SECRET = "rail-callback-secret-mm-0123456789";
    static final String WEBHOOK_SECRET = "merchant-webhook-secret-0123456789abcdef";
    private static final String MERCHANT_KEY = "dg-merchant-key-0123456789abcdef";
    private static final String OTHER_MERCHANT_KEY = "other-merchant-key-0123456789ab";
    private static final String SLE_BRIDGE = "11111111-1111-4111-8111-111111111401";

    @Autowired private MockMvc mockMvc;
    @Autowired private AuthUserStore authUserStore;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private LedgerWalletService ledger;

    @BeforeEach
    void setUp() {
        authUserStore.findByEmail("mer-dg@merchant.anbarrpay.sl")
            .orElseGet(() -> authUserStore.register(
                "mer-dg@merchant.anbarrpay.sl", "+23235000088", "DG Merchant", "merchant-password-123456"));
        when(ledger.findWalletForUser(any())).thenReturn(Optional.of(
            new LedgerWalletService.WalletRecord("w-merchant", "SLE", 0L, 0L, 0L, "active")));
        when(ledger.postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("journal-collection-1");
        when(ledger.postRefund(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
            .thenReturn("journal-refund-dg");
        when(ledger.holdFunds(anyString(), anyLong(), anyString(), anyString(), any(), anyString()))
            .thenReturn("hold-dg-1");
        when(ledger.releaseHold(anyString(), anyString())).thenReturn("journal-release-dg");
    }

    // ---- helpers -----------------------------------------------------------

    private String createCheckout(long amount) throws Exception {
        return createCheckout(amount, true);
    }

    private String createCheckout(long amount, boolean escrow) throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", "abu-order-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":" + amount + ",\"currency\":\"SLE\",\"payment_method\":\"mobile_money\","
                    + "\"buyer\":{\"email\":\"shopper@example.com\",\"phone\":\"+23276123456\"},"
                    + "\"payment_code\":\"ABU-SL-48213\",\"return_url\":\"https://abumarketplace.shop/orders\","
                    + "\"metadata\":{\"order_id\":\"ord_42\"},\"escrow\":" + escrow + "}"))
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

    private String paidEscrowCheckout(long amount) throws Exception {
        String id = createCheckout(amount);
        String reference = startCollection(id);
        callback("evt-dg-" + System.nanoTime(), "success", reference, amount, "SLE").andExpect(status().isOk());
        return id;
    }

    @Test
    void escrowPaymentIsCreditedAndHeldUntilTheMerchantReleasesIt() throws Exception {
        String id = paidEscrowCheckout(40_000);

        verify(ledger).holdFunds(eq("w-merchant"), eq(40_000L), eq("SLE"), eq("escrow-" + id), any(), eq("ABU-SL-48213"));
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.status").value("succeeded"))
            .andExpect(jsonPath("$.escrow").value(true))
            .andExpect(jsonPath("$.escrow_status").value("held"));
        String succeeded = (String) events(id).get(0).get("body");
        assertTrue(succeeded.contains("\"escrow_status\":\"held\""), succeeded);

        // Another merchant cannot release it; the owner can, once.
        mockMvc.perform(post("/v1/checkouts/" + id + "/release").header("X-API-Key", OTHER_MERCHANT_KEY))
            .andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/checkouts/" + id + "/release").header("X-API-Key", MERCHANT_KEY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.escrow_status").value("released"));
        mockMvc.perform(post("/v1/checkouts/" + id + "/release").header("X-API-Key", MERCHANT_KEY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.escrow_status").value("released"));
        verify(ledger, times(1)).releaseHold("hold-dg-1", "escrow-release-" + id);

        List<Map<String, Object>> events = events(id);
        assertEquals("checkout.released", events.get(events.size() - 1).get("event_type"));
        Integer audited = jdbc.queryForObject(
            "SELECT count(*) FROM app.audit_events WHERE action = 'escrow.released' AND resource_id = ?", Integer.class, id);
        assertEquals(1, audited);
    }

    @Test
    void refundingAHeldPaymentLiftsTheHoldFirstAndEndsRefunded() throws Exception {
        String id = paidEscrowCheckout(12_000);

        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("refunded"))
            .andExpect(jsonPath("$.escrow_status").value("refunded"));

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(ledger);
        order.verify(ledger).releaseHold("hold-dg-1", "escrow-release-" + id);
        order.verify(ledger).postRefund(anyString(), eq("w-merchant"), anyString(), eq(12_000L), eq("SLE"), anyString());

        mockMvc.perform(post("/v1/checkouts/" + id + "/release").header("X-API-Key", MERCHANT_KEY))
            .andExpect(status().isConflict());
    }

    @Test
    void aPartialRefundReleasesTheRestToTheMerchant() throws Exception {
        String id = paidEscrowCheckout(10_000);
        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":4000}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("partially_refunded"))
            .andExpect(jsonPath("$.escrow_status").value("released"));
    }

    @Test
    void ordinaryCheckoutsAreNeverHeld() throws Exception {
        String id = createCheckout(3_000, false);
        String reference = startCollection(id);
        callback("evt-plain-" + System.nanoTime(), "success", reference, 3_000, "SLE").andExpect(status().isOk());
        verify(ledger, never()).holdFunds(anyString(), anyLong(), anyString(), eq("escrow-" + id), any(), anyString());
        mockMvc.perform(post("/v1/checkouts/" + id + "/release").header("X-API-Key", MERCHANT_KEY))
            .andExpect(status().isConflict());
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.escrow").doesNotExist());
    }

    @Test
    void aLedgerOutageDuringTheHoldLeavesTheCheckoutUnpaidForRedelivery() throws Exception {
        String id = createCheckout(8_000);
        String reference = startCollection(id);
        when(ledger.holdFunds(anyString(), anyLong(), anyString(), eq("escrow-" + id), any(), anyString()))
            .thenThrow(new LedgerUnavailableException("down"))
            .thenReturn("hold-dg-2");

        callback("evt-down-" + System.nanoTime(), "success", reference, 8_000, "SLE")
            .andExpect(status().isServiceUnavailable());
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.status").value("processing"));

        callback("evt-retry-" + System.nanoTime(), "success", reference, 8_000, "SLE").andExpect(status().isOk());
        mockMvc.perform(get("/v1/checkouts/" + id).header("X-API-Key", MERCHANT_KEY))
            .andExpect(jsonPath("$.status").value("succeeded"))
            .andExpect(jsonPath("$.escrow_status").value("held"));
    }
}
