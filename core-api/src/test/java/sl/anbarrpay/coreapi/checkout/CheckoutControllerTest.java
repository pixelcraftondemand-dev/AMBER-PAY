package sl.anbarrpay.coreapi.checkout;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.auth.TransactionPinStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.merchant.MerchantApiKeyStore;

/**
 * Checkout lifecycle under the corrected (authenticated, money-true)
 * contract: merchant-key creation, buyer session+PIN confirm posting a real
 * journal, merchant-owned refunds. The pre-remediation test pinned the audit
 * C-5 behavior (any user refunds, no money movement) — that contract is gone
 * by design.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.merchant-api-keys.mer-001=merchant-key-0123456789abcdef"
})
class CheckoutControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private MerchantApiKeyStore merchantApiKeys;

    @MockBean
    private LedgerWalletService ledgerWalletService;

    @Autowired
    private AuthUserStore authUserStore;

    @Autowired
    private TransactionPinStore transactionPinStore;

    private static final String MERCHANT_KEY = "merchant-key-0123456789abcdef";
    private static final String BUYER_PIN = "975311";

    private String buyerToken;
    private String buyerEmail;

    @BeforeEach
    void setUp() throws Exception {
        when(merchantApiKeys.requireMerchant(MERCHANT_KEY))
            .thenReturn(new MerchantApiKeyStore.MerchantPrincipal("mer-001"));

        // Provision the synthetic merchant user THIS test depends on. Under
        // the old in-memory store this leaked in from another test class's
        // registration — a hidden ordering dependency that persistence
        // (correctly) removed; each class now owns its own fixtures.
        authUserStore.findByEmail("mer-001@merchant.anbarrpay.sl")
            .orElseGet(() -> authUserStore.register(
                "mer-001@merchant.anbarrpay.sl", "+23235000001", "Merchant One", "merchant-password-123456"));

        buyerEmail = "buyer" + System.nanoTime() + "@example.com";
        String buyerPhone = "+23276" + String.format("%06d", Math.floorMod(System.nanoTime(), 1_000_000));
        AuthUserStore.UserRecord buyer = authUserStore.register(
            buyerEmail, buyerPhone, "Buyer One", "buyer-password-123456");
        transactionPinStore.setPin(buyer.id(), BUYER_PIN);

        String login = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + buyerEmail + "\",\"password\":\"buyer-password-123456\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        buyerToken = login.replaceAll(".*\"access_token\":\\s*\"([^\"]+)\".*", "$1");

        when(ledgerWalletService.findWalletForUser(any()))
            .thenReturn(Optional.of(new LedgerWalletService.WalletRecord("w-1", "SLE", 1_000_000L, 0L, 1_000_000L, "active")));
        when(ledgerWalletService.postCheckoutPayment(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("journal-checkout-1");
        when(ledgerWalletService.postRefund(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
            .thenReturn("journal-refund-1");
    }

    private String createCheckout() throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", "chk-key-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":1500,\"currency\":\"SLE\",\"payment_method\":\"wallet\","
                    + "\"buyer\":{\"email\":\"" + buyerEmail + "\",\"phone\":\"+23276000000\"},"
                    + "\"payment_code\":\"CHK-1\",\"return_url\":\"https://merchant.example.com/return\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\"id\":\"([^\"]+)\"").matcher(response);
        if (!matcher.find()) {
            throw new IllegalStateException("No checkout id in: " + response);
        }
        return matcher.group(1);
    }

    private String pinToken() throws Exception {
        String json = mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + buyerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"" + BUYER_PIN + "\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        return json.replaceAll(".*\"pin_token\":\\s*\"([^\"]+)\".*", "$1");
    }

    @Test
    void createCheckoutReturnsIdAndUrl() throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", "chk-create-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":1500,\"currency\":\"SLE\",\"payment_method\":\"wallet\","
                    + "\"buyer\":{\"email\":\"" + buyerEmail + "\",\"phone\":\"+23276000000\"},"
                    + "\"payment_code\":\"CHK-CREATE\",\"return_url\":\"https://merchant.example.com/return\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").exists())
            .andExpect(jsonPath("$.checkout_url").exists())
            .andReturn().getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertTrue(response.contains("\"id\":\"chk_"));
    }

    @Test
    void confirmByBuyerPostsJournalAndSucceeds() throws Exception {
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/confirm")
                .header("Authorization", "Bearer " + buyerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin_token\":\"" + pinToken() + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("succeeded"))
            .andExpect(jsonPath("$.journal_id").value("journal-checkout-1"));
    }

    @Test
    void cancelByBuyerMarksCancelled() throws Exception {
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/cancel")
                .header("Authorization", "Bearer " + buyerToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("cancelled"));
    }

    @Test
    void refundByOwningMerchantPostsRealJournal() throws Exception {
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/confirm")
                .header("Authorization", "Bearer " + buyerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin_token\":\"" + pinToken() + "\"}"))
            .andExpect(status().isOk());

        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":1500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("refunded"))
            .andExpect(jsonPath("$.refunded_minor").value(1500));
    }
}
