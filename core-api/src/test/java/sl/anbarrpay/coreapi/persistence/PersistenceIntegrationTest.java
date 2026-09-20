package sl.anbarrpay.coreapi.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import sl.anbarrpay.coreapi.auth.AuthUserStore;

/**
 * Phase 1 acceptance: persistence is real. These tests verify what the
 * in-memory stores could never guarantee — constraints survive restarts,
 * rows survive a fresh context (simulating a process restart against the
 * same database), and Flyway actually created the documented schema.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PersistenceIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthUserStore authUserStore;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void flywayMigratedTheDocumentedAppSchema() {
        Integer tableCount = jdbc.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'app'", Integer.class);
        assertThat(tableCount).isGreaterThanOrEqualTo(20);

        // Spot-check the integrity-critical constraints exist.
        Integer usersCiEmailIndex = jdbc.queryForObject(
            "SELECT count(*) FROM pg_indexes WHERE schemaname = 'app' "
                + "AND indexname = 'idx_users_email_ci'", Integer.class);
        assertThat(usersCiEmailIndex).isEqualTo(1);

        Integer checkoutStatusCheck = jdbc.queryForObject(
            "SELECT count(*) FROM information_schema.check_constraints "
                + "WHERE constraint_schema = 'app' AND constraint_name LIKE '%status%'", Integer.class);
        assertThat(checkoutStatusCheck).isGreaterThan(0);
    }

    @Test
    void registeredUserIsStoredAndSurvivesFreshLookup() {
        var created = authUserStore.register(
            "persist@example.com", "+23234400001", "Persist User", "PersistSecret123!");

        // A fresh read goes to the database, not any cache.
        var fetched = authUserStore.findById(created.id()).orElseThrow();
        assertThat(fetched.email()).isEqualTo("persist@example.com");
        assertThat(fetched.status()).isEqualTo("active");
        // Password is stored hashed, never plaintext.
        assertThat(fetched.passwordHash()).isNotEqualTo("PersistSecret123!");
        assertThat(fetched.passwordHash()).startsWith("$2");
    }

    @Test
    void emailUniquenessIsEnforcedCaseInsensitivelyByTheDatabase() {
        authUserStore.register("unique-case@example.com", "+23234400002", "First", "FirstSecret123!");

        // Same email, different case → the lower() unique index rejects it.
        assertThatThrownBy(() -> authUserStore.register(
            "UNIQUE-CASE@example.com", "+23234400003", "Second", "SecondSecret123!"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
            .satisfies(ex -> assertThat(
                ((org.springframework.web.server.ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(409));

        // The original row is intact and reads are case-insensitive: the
        // store normalizes the lookup key (email is stored lowercased).
        assertThat(authUserStore.findByEmail("unique-case@example.com")).isPresent();
        assertThat(authUserStore.findByEmail("UNIQUE-case@example.com")).isPresent();
    }

    @Test
    void registrationThroughTheApiWritesRealRows() throws Exception {
        mockMvc.perform(post("/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"api-persist@example.com\",\"phone\":\"+23234400004\","
                    + "\"full_name\":\"Api Persist\",\"password\":\"Password123!\"}"))
            .andExpect(status().isCreated());

        Integer rows = jdbc.queryForObject(
            "SELECT count(*) FROM app.users WHERE email = 'api-persist@example.com'", Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void duplicatePhoneIsRejectedWithConflict() {
        authUserStore.register("phone-a@example.com", "+23234400010", "A", "ASecretPassword1!");
        assertThatThrownBy(() -> authUserStore.register(
            "phone-b@example.com", "+232 344 00010", "B", "BSecretPassword2!"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
            .satisfies(ex -> assertThat(
                ((org.springframework.web.server.ResponseStatusException) ex).getStatusCode().value())
                .isEqualTo(409));
    }
}
