package sl.anbarrpay.coreapi.rails;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Rail endpoints under the corrected (signed) contract. The unsigned
 * callback behavior pinned by the pre-remediation test is gone by design —
 * that test pinned an audit finding (C-6).
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.rail-webhook-secrets.orange-money=rail-callback-secret-0123456789"
})
class RailControllerTest {

    @Autowired
    private MockMvc mockMvc;

    private static final String SECRET = "rail-callback-secret-0123456789";

    private static String sign(String timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        byte[] digest = mac.doFinal();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    @Test
    void signedCallbackIsAccepted() throws Exception {
        String body = "{\"status\":\"success\",\"reference\":\"REF-1001\",\"amount_minor\":1500,\"currency\":\"SLE\"}";
        String ts = String.valueOf(java.time.Instant.now().getEpochSecond());
        mockMvc.perform(post("/v1/rails/orange-money/callbacks")
                .header("X-Anbarr-Rail", "orange-money")
                .header("X-Anbarr-Event-Id", "evt-" + System.nanoTime())
                .header("X-Anbarr-Timestamp", ts)
                .header("X-Anbarr-Signature", sign(ts, body))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("accepted"))
            .andExpect(jsonPath("$.event_id").exists());
    }

    @Test
    void railStatusReportsHealth() throws Exception {
        mockMvc.perform(get("/v1/rails/orange-money/status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rail").value("orange-money"))
            .andExpect(jsonPath("$.status").exists());
    }
}
