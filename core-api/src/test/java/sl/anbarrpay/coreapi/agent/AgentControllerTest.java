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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Agent cash-in/out/float under the corrected (authenticated) contract.
 * The pre-remediation test called these money-moving endpoints with no
 * credentials at all — that behavior was audit finding C-4 and is gone by
 * design.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "anbarr.security.agents.agent-01=agent-credential-0123456789abcdef"
})
class AgentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    private static final String AGENT_AUTH = "Bearer agent-01.agent-credential-0123456789abcdef";

    @Test
    void cashInCreditsCustomerWallet() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-in")
                .header("Authorization", AGENT_AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000002\",\"amount_minor\":5000,\"currency\":\"SLE\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("completed"))
            .andExpect(jsonPath("$.agent_id").value("agent-01"))
            .andExpect(jsonPath("$.customer_wallet_id").exists());
    }

    @Test
    void cashOutDebitsCustomerWallet() throws Exception {
        mockMvc.perform(post("/v1/agents/cash-out")
                .header("Authorization", AGENT_AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"user_phone\":\"+23230000003\",\"amount_minor\":3000,\"currency\":\"SLE\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("completed"))
            .andExpect(jsonPath("$.agent_id").value("agent-01"));
    }

    @Test
    void floatRouteReportsAgentIdentity() throws Exception {
        mockMvc.perform(get("/v1/agents/float")
                .header("Authorization", AGENT_AUTH))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.agent_id").value("agent-01"));
    }
}
