package sl.anbarrpay.coreapi.agent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.TestPropertySource;

/**
 * Agent endpoint security (audit C-4): every agent route requires agent
 * authentication. Missing, malformed, unknown-agent, and wrong-credential
 * requests all fail 401 with the same generic message.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.agents.agent-01=agent-credential-0123456789abcdef"
})
class AgentControllerSecurityTest {


    @Autowired
    private MockMvc mockMvc;

    private static final String VALID = "Bearer agent-01.agent-credential-0123456789abcdef";

    @Test
    void cashInWithoutAuthIsRejected() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-in")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000002\",\"amount_minor\":5000,\"currency\":\"SLE\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void cashInWithWrongCredentialIsRejected() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-in")
                .header("Authorization", "Bearer agent-01.wrong-credential-0123456789")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000002\",\"amount_minor\":5000,\"currency\":\"SLE\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void cashInWithUnknownAgentIsRejected() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-in")
                .header("Authorization", "Bearer ghost.agent-credential-0123456789abcdef")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000002\",\"amount_minor\":5000,\"currency\":\"SLE\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void cashOutWithoutAuthIsRejected() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-out")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000003\",\"amount_minor\":3000,\"currency\":\"SLE\"}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void floatWithoutAuthIsRejected() throws Exception {
        mockMvc.perform(get("/v1/agents/float"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void cashInWithValidAgentCredentialIsAccepted() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-in")
                .header("Authorization", VALID)
                .header("Idempotency-Key", "sec-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000002\",\"amount_minor\":5000,\"currency\":\"SLE\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.agent_id").value("agent-01"))
            .andExpect(jsonPath("$.status").value("completed"));
    }
}
