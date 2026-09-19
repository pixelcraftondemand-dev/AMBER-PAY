package sl.anbarrpay.coreapi.checkout;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.auth.TransactionPinStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;
import sl.anbarrpay.coreapi.merchant.MerchantApiKeyStore;

/**
 * Checkout trust boundaries (audit C-5): merchant-bound creation, buyer-only
 * payment with a consumed PIN token, merchant-owned refunds — and refunds
 * that post REAL journals or fail loudly, never invent money movement.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.merchant-api-keys.mer-001=merchant-key-0123456789abcdef"
})
class CheckoutControllerSecurityTest {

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
    private static final String OTHER_KEY = "merchant-key-fedcba9876543210";
    private static final String BUYER_PIN = "975310";

    private String buyerToken;
    private String attackerToken;
    private String buyerEmail;

    @BeforeEach
    void setUp() throws Exception {
        when(merchantApiKeys.requireMerchant(MERCHANT_KEY))
            .thenReturn(new MerchantApiKeyStore.MerchantPrincipal("mer-001"));
        when(merchantApiKeys.requireMerchant(OTHER_KEY))
            .thenReturn(new MerchantApiKeyStore.MerchantPrincipal("mer-002"));
        when(merchantApiKeys.requireMerchant(isNull())).thenThrow(
            new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Valid API key is required."));

        String buyerEmail = "buyer" + System.nanoTime() + "@example.com";
        String attackerEmail = "attacker" + System.nanoTime() + "@example.com";
        String merchantEmail = "mer-001@merchant.anbarrpay.sl";
        String buyerPhone = "+23276" + String.format("%08d", Math.abs(System.nanoTime() % 100_000_000L));
        String attackerPhone = "+23277" + String.format("%08d", Math.abs(System.nanoTime() % 100_000_000L));

        AuthUserStore.UserRecord buyer = authUserStore.register(
            buyerEmail, buyerPhone, "Buyer One", "buyer-password-123456");
        AuthUserStore.UserRecord attacker = authUserStore.register(
            attackerEmail, attackerPhone, "Attacker", "attacker-password-123456");
        if (authUserStore.findByEmail(merchantEmail).isEmpty()) {
            authUserStore.register(merchantEmail, "+23276009999", "Merchant One", "merchant-password-123456");
        }
        // Buyer needs a real PIN for the payment path.
        transactionPinStore.setPin(buyer.id(), BUYER_PIN);
        this.buyerEmail = buyerEmail;

        buyerToken = login(buyerEmail, "buyer-password-123456");
        attackerToken = login(attackerEmail, "attacker-password-123456");
    }

    private String login(String email, String password) throws Exception {
        String json = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        return json.replaceAll(".*\"access_token\":\\s*\"([^\"]+)\".*", "$1");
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

    private String createCheckout() throws Exception {
        String response = mockMvc.perform(post("/v1/checkouts")
                .header("X-API-Key", MERCHANT_KEY)
                .header("Idempotency-Key", "chk-key-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":2500,\"currency\":\"SLE\",\"payment_method\":\"wallet\","
                    + "\"buyer\":{\"email\":\"" + buyerEmail + "\",\"phone\":\"+23276000077\"},"
                    + "\"payment_code\":\"CHK-SEC-1\",\"return_url\":\"https://merchant.example.com/return\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        java.util.regex.Matcher matcher = java.util.regex.Pattern
            .compile("\"id\":\"([^\"]+)\"").matcher(response);
        if (!matcher.find()) {
            throw new IllegalStateException("No checkout id in: " + response);
        }
        return matcher.group(1);
    }

    @Test
    void createWithoutApiKeyIsRejected() throws Exception {
        mockMvc.perform(post("/v1/checkouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":1500,\"currency\":\"SLE\",\"payment_method\":\"wallet\","
                    + "\"buyer\":{\"email\":\"b@x.com\",\"phone\":\"+23276000000\"},"
                    + "\"payment_code\":\"X\",\"return_url\":\"https://m.example.com/r\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void confirmByNonBuyerIsForbidden() throws Exception {
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/confirm")
                .header("Authorization", "Bearer " + attackerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin_token\":\"whatever\"}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void confirmRequiresPinToken() throws Exception {
        // Session IS the buyer; missing pin_token must still fail closed.
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/confirm")
                .header("Authorization", "Bearer " + buyerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void refundWithWrongMerchantKeyIsForbidden() throws Exception {
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", OTHER_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":2500}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void refundOnUnpaidCheckoutConflicts() throws Exception {
        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":2500}"))
            .andExpect(status().isConflict());
    }

    @Test
    void confirmAndRefundPostRealJournals() throws Exception {
        when(ledgerWalletService.findWalletForUser(any())).thenReturn(
            Optional.of(new LedgerWalletService.WalletRecord("w-1", "SLE", 1_000_000L, 0L, 1_000_000L, "active")));
        when(ledgerWalletService.postCheckoutPayment(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("journal-payment-1");
        when(ledgerWalletService.postRefund(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
            .thenReturn("journal-refund-1");

        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/confirm")
                .header("Authorization", "Bearer " + buyerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin_token\":\"" + pinToken() + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("succeeded"))
            .andExpect(jsonPath("$.journal_id").value("journal-payment-1"));

        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":2500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("refunded"))
            .andExpect(jsonPath("$.refunded_minor").value(2500));
    }

    @Test
    void refundWithoutResolvableWalletRecordFailsLoudly() throws Exception {
        // Payment succeeds with wallets resolvable...
        when(ledgerWalletService.findWalletForUser(any())).thenReturn(
            Optional.of(new LedgerWalletService.WalletRecord("w-1", "SLE", 1_000_000L, 0L, 1_000_000L, "active")));
        when(ledgerWalletService.postCheckoutPayment(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("journal-payment-2");

        String id = createCheckout();
        mockMvc.perform(post("/v1/checkouts/" + id + "/confirm")
                .header("Authorization", "Bearer " + buyerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin_token\":\"" + pinToken() + "\"}"))
            .andExpect(status().isOk());

        // ...then the wallet references become unresolvable. The refund MUST
        // fail (500) — never invent an in-memory refund.
        when(ledgerWalletService.findWalletForUser(any())).thenReturn(Optional.empty());
        mockMvc.perform(post("/v1/checkouts/" + id + "/refund")
                .header("X-API-Key", MERCHANT_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":2500}"))
            .andExpect(status().isInternalServerError());
    }
}
