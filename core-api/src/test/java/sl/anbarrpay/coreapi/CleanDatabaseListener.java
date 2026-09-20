package sl.anbarrpay.coreapi;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListener;
import sl.anbarrpay.coreapi.auth.AuthUserStore;

/**
 * Gives every test class a CLEAN database: all app tables are truncated
 * before each class and the demo user is re-seeded. This reproduces the
 * per-context-fresh semantics the suite was written against when the stores
 * were in memory — without it, two classes registering the same fixture
 * email would collide on the (now persistent) unique indexes.
 *
 * Flyway history is untouched: migrations run once per JVM, data resets per
 * class. Truncating in one statement with CASCADE keeps this fast and
 * order-independent as tables are added.
 */
public class CleanDatabaseListener implements TestExecutionListener {

    @Override
    public void beforeTestClass(TestContext testContext) {
        ApplicationContext context = testContext.getApplicationContext();
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        jdbc.execute("""
            TRUNCATE TABLE
              app.audit_events, app.kyc_documents, app.otp_codes, app.refresh_tokens,
              app.user_roles, app.transfers, app.topups, app.cash_movements,
              app.checkouts, app.webhook_deliveries, app.notifications,
              app.fraud_rule_hits, app.reconciliation_items, app.reconciliation_runs,
              app.merchants, app.agents, app.rail_transactions, app.velocity_limits,
              app.fee_configs, app.fx_rates, app.users
            RESTART IDENTITY CASCADE
            """);
        context.getBean(AuthUserStore.class).seedDefaults();
    }
}
