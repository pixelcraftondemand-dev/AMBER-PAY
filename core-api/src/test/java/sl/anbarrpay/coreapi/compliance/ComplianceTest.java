package sl.anbarrpay.coreapi.compliance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.auth.AuthUserStore;

/** KYC tiers and limits, role checks, and the append-only audit trail (V5). */
@SpringBootTest
class ComplianceTest {

    @Autowired private KycService kyc;
    @Autowired private Roles roles;
    @Autowired private AuditLog audit;
    @Autowired private AuthUserStore users;
    @Autowired private JdbcTemplate jdbc;

    private String newUser() {
        long n = System.nanoTime();
        return users.register("kyc" + n + "@example.com",
            "+23277" + String.format("%06d", Math.floorMod(n, 1_000_000)),
            "Kyc Person", "kyc-password-123456").id();
    }

    private static HttpStatus statusOf(Throwable t) {
        return HttpStatus.valueOf(((ResponseStatusException) t).getStatusCode().value());
    }

    @Test
    void unverifiedAccountsAreHeldToTierZeroLimits() {
        String user = newUser();
        // Tier 0 SLE: 50,000 minor per payment, 100,000 a day.
        assertThatThrownBy(() -> kyc.reserve(user, 50_001, "SLE"))
            .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN))
            .hasMessageContaining("Verify your identity");
        kyc.reserve(user, 50_000, "SLE");
        kyc.reserve(user, 50_000, "SLE");
        assertThatThrownBy(() -> kyc.reserve(user, 1, "SLE"))
            .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN));
        // A failed payment gives its reservation back.
        kyc.release(user, 50_000, "SLE");
        kyc.reserve(user, 40_000, "SLE");
        // USD is closed to unverified accounts; unknown currencies are closed to everyone.
        assertThatThrownBy(() -> kyc.reserve(user, 1, "USD")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> kyc.reserve(user, 1, "XYZ")).isInstanceOf(ResponseStatusException.class);
        assertThat(audit.recent("limit.blocked", user, 10)).hasSizeGreaterThanOrEqualTo(4);
    }

    @Test
    void parallelPaymentsCannotOvershootTheDailyLimit() throws Exception {
        String user = newUser();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tries = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                tries.add(() -> {
                    try {
                        kyc.reserve(user, 10_000, "SLE");
                        return true;
                    } catch (ResponseStatusException e) {
                        return false;
                    }
                });
            }
            int accepted = 0;
            for (Future<Boolean> f : pool.invokeAll(tries)) {
                if (f.get()) accepted++;
            }
            assertThat(accepted).isEqualTo(10); // 10 x 10,000 = the 100,000 daily limit, exactly
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reviewIsFourEyesAndApprovalRaisesTheTier() {
        String customer = newUser();
        String reviewer = newUser();
        kyc.submit(customer, "AB12345", "national_id", "SL-998877",
            List.of(new KycService.SubmittedDocument("id_front", "kyc/" + customer + "/front.jpg")));
        assertThat(kyc.status(customer)).containsEntry("status", "pending");

        assertThatThrownBy(() -> kyc.approve(customer, customer, 1))
            .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN));

        kyc.approve(reviewer, customer, 1);
        assertThat(kyc.status(customer)).containsEntry("status", "verified").containsEntry("tier", 1);
        kyc.reserve(customer, 2_000_000, "SLE"); // over tier 0, within tier 1
        kyc.reserve(customer, 100_000, "USD");
        assertThat(audit.recent("kyc.approved", customer, 5)).hasSize(1);

        assertThatThrownBy(() -> kyc.approve(reviewer, customer, 2))
            .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void rejectionNeedsAReason() {
        String customer = newUser();
        String reviewer = newUser();
        kyc.submit(customer, "CD67890", "passport", "P0011223",
            List.of(new KycService.SubmittedDocument("passport_page", "kyc/" + customer + "/passport.jpg")));
        assertThatThrownBy(() -> kyc.reject(reviewer, customer, " "))
            .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        kyc.reject(reviewer, customer, "The photo is blurred; please upload a clearer one.");
        assertThat(kyc.status(customer)).containsEntry("status", "rejected").containsEntry("tier", 0);
    }

    @Test
    void rolesAreGrantedRevokedAndAudited() {
        String admin = newUser();
        String staff = newUser();
        roles.grant(admin, staff, "compliance");
        assertThat(roles.rolesOf(staff)).contains("compliance");
        assertThatThrownBy(() -> roles.grant(admin, staff, "superuser"))
            .isInstanceOf(ResponseStatusException.class);
        roles.grant(admin, admin, "admin");
        assertThatThrownBy(() -> roles.revoke(admin, admin, "admin"))
            .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.CONFLICT));
        roles.revoke(admin, staff, "compliance");
        assertThat(roles.rolesOf(staff)).doesNotContain("compliance");
        assertThat(audit.recent("role.granted", staff, 5)).hasSize(1);
        assertThat(audit.recent("role.revoked", staff, 5)).hasSize(1);
    }

    @Test
    void theAuditTrailCannotBeEditedOrDeleted() {
        String id = "audit-probe-" + System.nanoTime();
        audit.record(null, "test.probe", "probe", id, Map.of("n", 1));
        assertThat(audit.recent("test.probe", id, 5)).hasSize(1);
        assertThatThrownBy(() -> jdbc.update("UPDATE app.audit_events SET action = 'x' WHERE resource_id = ?", id))
            .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM app.audit_events WHERE resource_id = ?", id))
            .hasMessageContaining("append-only");
        assertThat(audit.recent("test.probe", id, 5)).hasSize(1);
    }
}
