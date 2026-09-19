package sl.anbarrpay.coreapi.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
class AuthMfaFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MfaStore mfaStore;

    @Autowired
    private OtpService otpService;

    private String registerAndLogin() throws Exception {
        String email = "mfa-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"phone\":\"+23239990" + (Math.abs(email.hashCode()) % 90 + 10)
                    + "\",\"full_name\":\"MFA User\",\"password\":\"MfaSecret123!\"}"))
            .andExpect(status().isCreated());

        MvcResult login = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"MfaSecret123!\"}"))
            .andExpect(status().isOk())
            .andReturn();
        String body = login.getResponse().getContentAsString();
        return extract(body, "access_token");
    }

    @Test
    void mfaEnabledAccountRequiresSecondFactorOnLogin() throws Exception {
        String accessToken = registerAndLogin();
        String email = "mfaflow-" + System.nanoTime() + "@example.com";

        // Register a dedicated user for this test to avoid cross-test MFA state.
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"phone\":\"+23239991" + (Math.abs(email.hashCode()) % 90 + 10)
                    + "\",\"full_name\":\"MFA Flow\",\"password\":\"MfaFlowSecret1!\"}"))
            .andExpect(status().isCreated());
        String userToken = login(email, "MfaFlowSecret1!");

        // Enroll: pending secret → activate with a valid TOTP code.
        MvcResult enroll = mockMvc.perform(post("/v1/auth/mfa/enroll")
                .header("Authorization", "Bearer " + userToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.secret").exists())
            .andReturn();
        String secret = extract(enroll.getResponse().getContentAsString(), "secret");
        String code = currentTotp(secret);

        mockMvc.perform(post("/v1/auth/mfa/activate")
                .header("Authorization", "Bearer " + userToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"" + code + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("mfa_enabled"));

        // Login now returns mfa_required and NO tokens.
        mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"MfaFlowSecret1!\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mfa_required").value(true))
            .andExpect(jsonPath("$.access_token").doesNotExist());

        // A wrong code is rejected.
        mockMvc.perform(post("/v1/auth/login/mfa")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"code\":\"000000\"}"))
            .andExpect(status().isUnauthorized());

        // The right code issues tokens.
        mockMvc.perform(post("/v1/auth/login/mfa")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"code\":\"" + currentTotp(secret) + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.access_token").exists());
    }

    @Test
    void disablingMfaRequiresOtp() throws Exception {
        String email = "mfadisable-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"phone\":\"+23239992" + (Math.abs(email.hashCode()) % 90 + 10)
                    + "\",\"full_name\":\"MFA Off\",\"password\":\"MfaDisable123!\"}"))
            .andExpect(status().isCreated());
        String userToken = login(email, "MfaDisable123!");

        MvcResult enroll = mockMvc.perform(post("/v1/auth/mfa/enroll")
                .header("Authorization", "Bearer " + userToken))
            .andExpect(status().isOk())
            .andReturn();
        String secret = extract(enroll.getResponse().getContentAsString(), "secret");
        mockMvc.perform(post("/v1/auth/mfa/activate")
                .header("Authorization", "Bearer " + userToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"" + currentTotp(secret) + "\"}"))
            .andExpect(status().isOk());

        // Disable without OTP fails.
        mockMvc.perform(post("/v1/auth/mfa/disable")
                .header("Authorization", "Bearer " + userToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"otp\":\"000000\"}"))
            .andExpect(status().isUnauthorized());

        // Disable with the verified profile_change OTP succeeds.
        String otp = otpService.issue(extractUserId(userToken), "profile_change");
        mockMvc.perform(post("/v1/auth/mfa/disable")
                .header("Authorization", "Bearer " + userToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"otp\":\"" + otp + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("mfa_disabled"));

        // Login no longer requires MFA.
        mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"MfaDisable123!\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.access_token").exists());
    }

    @Test
    void pinSetRequiresVerifiedOtpAndThenVerifies() throws Exception {
        String accessToken = registerAndLogin();
        String userId = extractUserId(accessToken);

        // OTP-gated PIN set.
        String otp = otpService.issue(userId, "pin_change");
        mockMvc.perform(post("/v1/auth/pin/set")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"5678\",\"otp\":\"" + otp + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("pin_set"));

        // pin/verify now requires the CORRECT PIN.
        mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"1234\"}"))
            .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"5678\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pin_token").exists());
    }

    @Test
    void passwordResetFlowRevokesOldSessions() throws Exception {
        String email = "reset-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"phone\":\"+23239993" + (Math.abs(email.hashCode()) % 90 + 10)
                    + "\",\"full_name\":\"Reset User\",\"password\":\"ResetSecret123!\"}"))
            .andExpect(status().isCreated());
        String accessToken = login(email, "ResetSecret123!");
        String userId = extractUserId(accessToken);

        String otp = otpService.issue(userId, "password_reset");
        mockMvc.perform(post("/v1/auth/password/reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"otp\":\"" + otp
                    + "\",\"new_password\":\"NewResetSecret1!\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("password_reset"));

        // The old access token is revoked (all sessions killed on reset).
        mockMvc.perform(post("/v1/auth/pin/verify")
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pin\":\"1234\"}"))
            .andExpect(status().isUnauthorized());

        // Login works with the new password only.
        mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"OldResetSecret123!\"}"))
            .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"NewResetSecret1!\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.access_token").exists());
    }

    @Test
    void unknownEmailPasswordResetResponseMatchesKnownAccount() throws Exception {
        // Same response shape for unknown email (no enumeration) — status ok.
        mockMvc.perform(post("/v1/auth/password/reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"nobody-" + System.nanoTime() + "@example.com\",\"otp\":\"000000\",\"new_password\":\"Whatever123!\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("password_reset"));
    }

    // ---- helpers ---------------------------------------------------------

    private String login(String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
        return extract(result.getResponse().getContentAsString(), "access_token");
    }

    private String extractUserId(String accessToken) throws Exception {
        // The access token is an opaque UUID; resolve the user id via /v1/me.
        MvcResult me = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/v1/me")
                .header("Authorization", "Bearer " + accessToken))
            .andExpect(status().isOk())
            .andReturn();
        String body = me.getResponse().getContentAsString();
        return extract(body.replace("{\"user\":{", "{\"user\":{\"__\":1,"), "id");
    }

    private String extract(String body, String field) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("\\\"" + field + "\\\":\\\"([^\\\"]+)\\\"").matcher(body);
        if (!m.find()) {
            throw new IllegalStateException("Field " + field + " not found in: " + body);
        }
        return m.group(1);
    }

    private String currentTotp(String base32Secret) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(Totp.base32Decode(base32Secret), "HmacSHA1"));
            long step = java.time.Instant.now().getEpochSecond() / 30;
            byte[] hash = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(step).array());
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24) | ((hash[offset + 1] & 0xFF) << 16)
                | ((hash[offset + 2] & 0xFF) << 8) | (hash[offset + 3] & 0xFF);
            return String.format("%06d", binary % 1_000_000);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
