package sl.anbarrpay.coreapi.rails;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
 * Rail callback authentication (audit C-6): unsigned callbacks are 401,
 * bad signatures are 401, stale timestamps are 401, valid signatures pass,
 * and replayed event ids are 409.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.rail-webhook-secrets.orange-money=rail-callback-secret-0123456789"
})
class RailCallbackSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    private static final String SECRET = "rail-callback-secret-0123456789";

    private static String sign(String secret, String timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        byte[] digest = mac.doFinal();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String currentTimestamp() {
        return String.valueOf(java.time.Instant.now().getEpochSecond());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signedPost(
            String rail, String eventId, String timestamp, String body, String signature) {
        return post("/v1/rails/" + rail + "/callbacks")
            .header("X-Anbarr-Rail", rail)
            .header("X-Anbarr-Event-Id", eventId)
            .header("X-Anbarr-Timestamp", timestamp)
            .header("X-Anbarr-Signature", signature)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body);
    }

    private static final String BODY = "{\"status\":\"success\",\"reference\":\"R1\",\"amount_minor\":100,\"currency\":\"SLE\"}";

    @Test
    void unsignedCallbackIsRejected() throws Exception {
        mockMvc.perform(post("/v1/rails/orange-money/callbacks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void badSignatureIsRejected() throws Exception {
        mockMvc.perform(signedPost("orange-money", "evt-" + System.nanoTime(),
                currentTimestamp(), BODY, "deadbeef"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void staleTimestampIsRejected() throws Exception {
        String ts = String.valueOf(java.time.Instant.now().minusSeconds(3600).getEpochSecond());
        mockMvc.perform(signedPost("orange-money", "evt-stale-" + System.nanoTime(), ts, BODY, sign(SECRET, ts, BODY)))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void unknownRailIsRejected() throws Exception {
        String ts = currentTimestamp();
        mockMvc.perform(signedPost("afrimoney", "evt-unknown-rail-" + System.nanoTime(), ts, BODY, sign(SECRET, ts, BODY)))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void validSignedCallbackIsAccepted() throws Exception {
        String ts = currentTimestamp();
        mockMvc.perform(signedPost("orange-money", "evt-ok-" + System.nanoTime(), ts, BODY, sign(SECRET, ts, BODY)))
            .andExpect(status().isOk());
    }

    @Test
    void replayedEventIdConflicts() throws Exception {
        String ts = currentTimestamp();
        String eventId = "evt-replay-" + System.nanoTime();
        mockMvc.perform(signedPost("orange-money", eventId, ts, BODY, sign(SECRET, ts, BODY)))
            .andExpect(status().isOk());
        mockMvc.perform(signedPost("orange-money", eventId, ts, BODY, sign(SECRET, ts, BODY)))
            .andExpect(status().isConflict());
    }
}
