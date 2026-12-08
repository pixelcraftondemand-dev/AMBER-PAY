package sl.anbarrpay.coreapi.rails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Monime mode end to end against a stand-in Monime server on localhost: the payment code
 * request Anbarr sends, the USSD instruction the buyer gets back, and the signed webhooks that
 * are the only way a Monime collection is credited.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.merchant-api-keys.mer-mon=monime-merchant-key-0123456789ab",
    "anbarr.security.merchant-webhooks.mer-mon.url=https://merchant.example.com/anbarr/webhooks",
    "anbarr.security.merchant-webhooks.mer-mon.secret=merchant-webhook-secret-mon-0123456789ab",
    "anbarr.payments.mobile-money-mode=monime",
    "anbarr.payments.monime.access-token=mon_test_abcdefghijklmnop",
    "anbarr.payments.monime.space-id=spc-test-space",
    "anbarr.payments.monime.webhook-secret=" + MonimeRailTest.WEBHOOK_SECRET,
    "anbarr.payments.webhooks.dispatch-enabled=false"
})
class MonimeRailTest {

    static final String WEBHOOK_SECRET = "monime-webhook-secret-0123456789abcdef";
    private static final String MERCHANT_KEY = "monime-merchant-key-0123456789ab";

    /** Stand-in for api.monime.io. */
    private static final HttpServer MONIME;
    private static final AtomicReference<String> LAST_BODY = new AtomicReference<>();
    private static final AtomicReference<Map<String, String>> LAST_HEADERS = new AtomicReference<>();
    private static final AtomicInteger RESPONSE_STATUS = new AtomicInteger(200);
    private static final AtomicInteger CODE_COUNTER = new AtomicInteger();

    static {
        try {
            MONIME = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        MONIME.createContext(MonimeMobileMoneyRail.PAYMENT_CODES_PATH, exchange -> {
            LAST_BODY.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LAST_HEADERS.set(Map.of(
                "authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")),
                "space", String.valueOf(exchange.getRequestHeaders().getFirst("Monime-Space-Id")),
                "idempotency", String.valueOf(exchange.getRequestHeaders().getFirst("Idempotency-Key")),
                "version", String.valueOf(exchange.getRequestHeaders().getFirst("Monime-Version"))));
            int status = RESPONSE_STATUS.get();
            String body = status == 200
                ? "{\"success\":true,\"messages\":[],\"result\":{\"id\":\"pmc-" + CODE_COUNTER.incrementAndGet()
                    + "\",\"status\":\"pending\",\"ussdCode\":\"*715*123456#\"}}"
                : "{\"success\":false,\"error\":{\"reason\":\"internal\"}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        MONIME.start();
    }

    @DynamicPropertySource
    static void monimeUrl(DynamicPropertyRegistry registry) {
        registry.add("anbarr.payments.monime.base-url",
            () -> "http://127.0.0.1:" + MONIME.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        MONIME.stop(0);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private AuthUserStore authUserStore;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @MockBean private LedgerWalletService ledger;

    private final MonimeWebhookVerifier signer = new MonimeWebhookVerifier(WEBHOOK_SECRET, Clock.systemUTC());

    @BeforeEach
    void setUp() {
        RESPONSE_STATUS.set(200);
        authUserStore.findByEmail("mer-mon@merchant.anbarrpay.sl")
            .orElseGet(() -> authUserStore.register(
                "mer-mon@merchant.anbarrpay.sl", "+23235000088", "Monime Merchant", "merchant-password-123456"));
        when(ledger.findWalletForUser(any())).thenReturn(Optional.of(
            new LedgerWalletService.WalletRecord("w-merchant-mon", "SLE", 0L, 0L, 0L, "active")));
        when(ledger.postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("journal-monime-1");
    }

    // ---- helpers -----------------------------------------------------------

    private String createCheckout(long amount) throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", "abu-order-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":" + amount + ",\"currency\":\"SLE\",\"payment_method\":\"mobile_money\","
                    + "\"buyer\":{\"email\":\"shopper@example.com\",\"phone\":\"+23276123456\"},"
                    + "\"payment_code\":\"ABU-SL-7KQ4-M9TX\",\"return_url\":\"https://abumarketplace.shop/orders\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        return json.readTree(response).path("id").asText();
    }

    private JsonNode pay(String checkoutId, String rail) throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts/" + checkoutId + "/pay-mobile-money")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"" + rail + "\"}"))
            .andExpect(status().isAccepted())
            .andReturn().getResponse().getContentAsString();
        return json.readTree(response);
    }

    private ResultActions webhook(String eventId, String name, String codeId, String rail, long amount,
            Instant at) throws Exception {
        String body = "{\"apiVersion\":\"caph.2025-08-23\",\"event\":{\"id\":\"" + eventId + "\",\"name\":\"" + name
            + "\",\"timestamp\":\"" + at.getEpochSecond() + "\"},\"object\":{\"id\":\"" + codeId
            + "\",\"type\":\"payment_code\"},\"data\":{\"id\":\"" + codeId + "\",\"status\":\"completed\","
            + "\"metadata\":{\"rail\":\"" + rail + "\"},"
            + "\"processedPaymentData\":{\"amount\":{\"currency\":\"SLE\",\"value\":" + amount + "}}}}";
        String t = String.valueOf(at.getEpochSecond());
        String v1 = Base64.getEncoder().encodeToString(signer.sign(t, body));
        return mockMvc.perform(post("/v1/rails/monime/webhook")
            .header("monime-signature", "t=" + t + ",v1=" + v1)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
    }

    private String checkoutStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM app.checkouts WHERE id = ?", String.class, id);
    }

    // ---- tests -------------------------------------------------------------

    @Test
    void paymentCodeIsRequestedForTheBuyersPhoneAndNetworkAndTheUssdCodeIsReturned() throws Exception {
        String id = createCheckout(25_000);
        JsonNode started = pay(id, "orange-money");

        assertEquals("processing", started.path("status").asText());
        assertTrue(started.path("rail_reference").asText().startsWith("pmc-"));
        assertTrue(started.path("payer_instruction").asText().contains("*715*123456#"));

        Map<String, String> headers = LAST_HEADERS.get();
        assertEquals("Bearer mon_test_abcdefghijklmnop", headers.get("authorization"));
        assertEquals("spc-test-space", headers.get("space"));
        assertEquals("caph.2025-08-23", headers.get("version"));
        String idem = headers.get("idempotency");
        assertTrue(idem.length() >= 25 && idem.length() <= 64, idem);

        JsonNode sent = json.readTree(LAST_BODY.get());
        assertEquals("one_time", sent.path("mode").asText());
        assertEquals(25_000, sent.path("amount").path("value").asLong());
        assertEquals("SLE", sent.path("amount").path("currency").asText());
        assertEquals("m17", sent.path("authorizedProviders").get(0).asText());
        assertEquals("076123456", sent.path("authorizedPhoneNumber").asText());
        assertEquals(id, sent.path("reference").asText());
        assertEquals("orange-money", sent.path("metadata").path("rail").asText());
    }

    @Test
    void signedCompletedWebhookCreditsTheMerchantOnceEvenWhenRedelivered() throws Exception {
        String id = createCheckout(30_000);
        String code = pay(id, "afrimoney").path("rail_reference").asText();
        assertEquals("m18", json.readTree(LAST_BODY.get()).path("authorizedProviders").get(0).asText());

        String eventId = "wke-" + System.nanoTime();
        webhook(eventId, "payment_code.completed", code, "afrimoney", 30_000, Instant.now())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resolution").value("succeeded"));
        assertEquals("succeeded", checkoutStatus(id));

        webhook(eventId, "payment_code.completed", code, "afrimoney", 30_000, Instant.now())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resolution").value("duplicate"));
        verify(ledger, times(1)).postRailCollection(anyString(), eq("w-merchant-mon"), eq(30_000L), eq("SLE"),
            anyString(), anyString());

        Integer events = jdbc.queryForObject(
            "SELECT count(*) FROM app.webhook_deliveries WHERE checkout_id = ? AND event_type = 'checkout.succeeded'",
            Integer.class, id);
        assertEquals(1, events);
    }

    @Test
    void forgedStaleOrUnsignedWebhooksAreRefusedAndChangeNothing() throws Exception {
        String id = createCheckout(12_000);
        String code = pay(id, "orange-money").path("rail_reference").asText();

        // Stale: signed correctly but 10 minutes old.
        webhook("wke-stale-" + System.nanoTime(), "payment_code.completed", code, "orange-money", 12_000,
            Instant.now().minusSeconds(600))
            .andExpect(status().isUnauthorized());

        // Forged: a signature made with the wrong secret.
        MonimeWebhookVerifier forger = new MonimeWebhookVerifier("not-the-real-secret-0123456789abcdef",
            Clock.systemUTC());
        String body = "{\"event\":{\"id\":\"wke-forged\",\"name\":\"payment_code.completed\"},\"data\":{\"id\":\""
            + code + "\",\"metadata\":{\"rail\":\"orange-money\"},\"amount\":{\"currency\":\"SLE\",\"value\":12000}}}";
        String t = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(post("/v1/rails/monime/webhook")
                .header("monime-signature", "t=" + t + ",v1=" + Base64.getEncoder().encodeToString(forger.sign(t, body)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isUnauthorized());

        // Unsigned.
        mockMvc.perform(post("/v1/rails/monime/webhook").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isUnauthorized());

        assertEquals("processing", checkoutStatus(id));
        verify(ledger, never()).postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(),
            anyString());
    }

    @Test
    void aWrongAmountIsNeverCreditedAndAnExpiredCodeFailsTheCheckout() throws Exception {
        String short1 = createCheckout(50_000);
        String code1 = pay(short1, "orange-money").path("rail_reference").asText();
        webhook("wke-short-" + System.nanoTime(), "payment_code.completed", code1, "orange-money", 5_000, Instant.now())
            .andExpect(jsonPath("$.resolution").value("amount_mismatch"));
        assertEquals("processing", checkoutStatus(short1));

        String expiring = createCheckout(8_000);
        String code2 = pay(expiring, "orange-money").path("rail_reference").asText();
        webhook("wke-exp-" + System.nanoTime(), "payment_code.expired", code2, "orange-money", 8_000, Instant.now())
            .andExpect(jsonPath("$.resolution").value("failed"));
        assertEquals("failed", checkoutStatus(expiring));

        verify(ledger, never()).postRailCollection(anyString(), anyString(), anyLong(), anyString(), anyString(),
            anyString());
    }

    @Test
    void whenMonimeRefusesTheRequestTheBuyerCanTryAgain() throws Exception {
        String id = createCheckout(9_000);
        RESPONSE_STATUS.set(500);
        mockMvc.perform(post("/v1/checkouts/" + id + "/pay-mobile-money")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rail\":\"orange-money\"}"))
            .andExpect(status().isBadGateway());
        assertEquals("created", checkoutStatus(id));

        RESPONSE_STATUS.set(200);
        assertEquals("processing", pay(id, "orange-money").path("status").asText());
    }

    @Test
    void nationalNumberFormatAndMisconfigurationAreHandled() {
        assertEquals("076123456", MonimeMobileMoneyRail.localNumber("+23276123456"));
        assertEquals("076123456", MonimeMobileMoneyRail.localNumber("232 76 123 456"));
        assertFalse(new MonimeWebhookVerifier(WEBHOOK_SECRET, Clock.systemUTC()).verify("t=1,v1=AAAA", "{}"));
        assertThrows(IllegalStateException.class, () -> new MonimeWebhookVerifier("short", Clock.systemUTC()));
    }
}
