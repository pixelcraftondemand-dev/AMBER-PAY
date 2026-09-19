package sl.anbarrpay.coreapi.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Registration/login/refresh/Me/PIN flows against the seeded demo user. */
@SpringBootTest
@AutoConfigureMockMvc
class AuthControllerTest {

    /** PIN satisfying the store's format + weakness rules. */
    static final String TEST_PIN = "975310";

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void seedDemoUserPin(@Autowired AuthUserStore authUserStore,
            @Autowired TransactionPinStore pinStore) {
        authUserStore.findByEmail("user@example.com")
            .ifPresent(user -> {
                if (!pinStore.hasPin(user.id())) {
                    pinStore.setPin(user.id(), TEST_PIN);
                }
            });
    }

    @Test
    void loginEndpointReturnsTokens() throws Exception {
        mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"user@example.com\",\"password\":\"secret-seed-demo-pass\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.access_token").exists())
            .andExpect(jsonPath("$.refresh_token").exists());
    }

    @Test
    void pinVerifyRequiresAuthAndIssuesToken() throws Exception {
        // Unauthenticated PIN verification must not be possible.
        mockMvc.perform(post("/v1/auth/pin/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"" + TEST_PIN + "\"}"))
            .andExpect(status().isUnauthorized());

        String accessToken = loginAccessToken("user@example.com", "secret-seed-demo-pass");

        mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"" + TEST_PIN + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pin_token").exists());
    }

    @Test
    void registerRejectsShortPasswords() throws Exception {
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"shortpass@example.com\",\"phone\":\"+23230000009\",\"full_name\":\"Short Pass\",\"password\":\"short\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void registerRejectsDuplicateEmailCaseInsensitively() throws Exception {
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"dupe@example.com\",\"phone\":\"+23230000010\",\"full_name\":\"Dupe User\",\"password\":\"Password123!\"}"))
            .andExpect(status().isCreated());

        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"DUPE@example.com\",\"phone\":\"+23230000011\",\"full_name\":\"Dupe User 2\",\"password\":\"Password123!\"}"))
            .andExpect(status().isConflict());
    }

    @Test
    void registerCreatesUserAndLedgerWallet() throws Exception {
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"newuser@example.com\",\"phone\":\"+23230000000\",\"full_name\":\"New User\",\"password\":\"Password123!\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.user.email").value("newuser@example.com"))
            .andExpect(jsonPath("$.wallet.currency").value("SLE"));
    }

    @Test
    void walletListRequiresBearerToken() throws Exception {
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"tokenuser@example.com\",\"phone\":\"+23230000006\",\"full_name\":\"Token User\",\"password\":\"Password123!\"}"))
            .andExpect(status().isCreated());

        String accessToken = loginAccessToken("tokenuser@example.com", "Password123!");

        mockMvc.perform(get("/v1/wallets"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error.code").value("unauthorized"));

        mockMvc.perform(get("/v1/wallets").header("Authorization", "Bearer " + accessToken))
            .andExpect(status().isOk());
    }

    @Test
    void refreshEndpointRotatesTokens() throws Exception {
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"refreshuser@example.com\",\"phone\":\"+23230000008\",\"full_name\":\"Refresh User\",\"password\":\"Password123!\"}"))
            .andExpect(status().isCreated());

        String loginJson = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"refreshuser@example.com\",\"password\":\"Password123!\"}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        String refreshToken = loginJson.replaceAll(".*\"refresh_token\":\\s*\"([^\"]+)\".*", "$1");

        mockMvc.perform(post("/v1/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refresh_token\":\"" + refreshToken + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.access_token").exists())
            .andExpect(jsonPath("$.refresh_token").exists())
            .andExpect(jsonPath("$.expires_in").value(900));
    }

    @Test
    void meEndpointReturnsAuthenticatedUserAndWalletSummary() throws Exception {
        // Register via the API so the user has a ledger wallet attached.
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"meuser@example.com\",\"phone\":\"+23230000007\",\"full_name\":\"Me User\",\"password\":\"Password123!\"}"))
            .andExpect(status().isCreated());

        String accessToken = loginAccessToken("meuser@example.com", "Password123!");

        mockMvc.perform(get("/v1/me")
                .header("Authorization", "Bearer " + accessToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.user.email").value("meuser@example.com"))
            .andExpect(jsonPath("$.wallets[0].currency").value("SLE"));
    }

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
}
