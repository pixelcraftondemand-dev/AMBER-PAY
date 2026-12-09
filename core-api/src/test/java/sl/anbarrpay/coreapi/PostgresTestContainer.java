package sl.anbarrpay.coreapi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.MergedContextConfiguration;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shares ONE disposable Postgres container across every {@code @SpringBootTest}
 * in the suite (container startup dominates test time otherwise) and injects
 * its datasource properties into each Spring context.
 *
 * Registered globally in {@code META-INF/spring.factories} (via
 * {@link PostgresTestContainerFactory}) — no per-test annotation needed, so no
 * test can accidentally run against the wrong database or fall back to a
 * no-database configuration.
 */
public class PostgresTestContainer implements ContextCustomizer {

    private static final Logger log = LoggerFactory.getLogger(PostgresTestContainer.class);

    private static PostgreSQLContainer<?> container;

    private static synchronized PostgreSQLContainer<?> container() {
        if (container == null) {
            container = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("anbarr")
                .withUsername("anbarr")
                .withPassword("anbarr_test");
            container.start();
            log.info("Shared test Postgres started at {} (Flyway migrates it per context)",
                container.getJdbcUrl());
        }
        return container;
    }

    @Override
    public void customizeContext(ConfigurableApplicationContext context,
            MergedContextConfiguration mergedConfig) {
        initialize(context);
    }

    private void initialize(ConfigurableApplicationContext context) {
        // Every context talks to the shared in-process fake ledger and keeps its pool small:
        // the suite caches several contexts and each holds its own connections.
        TestPropertyValues.of(
            "ledger.grpc.address=" + FakeLedger.address(),
            "spring.datasource.hikari.maximum-pool-size=4",
            "spring.datasource.hikari.minimum-idle=0"
        ).applyTo(context.getEnvironment());
        // An externally provided database (CI service container, dev Postgres)
        // takes precedence over starting a Testcontainers instance; Flyway
        // migrates it exactly the same way.
        String providedUrl = System.getenv("SPRING_DATASOURCE_URL");
        if (providedUrl == null || providedUrl.isBlank()) {
            providedUrl = System.getProperty("spring.datasource.url");
        }
        if (providedUrl != null && !providedUrl.isBlank()) {
            log.info("Using provided test database: {}", providedUrl);
            TestPropertyValues.of("spring.datasource.url=" + providedUrl)
                .applyTo(context.getEnvironment());
            return;
        }
        PostgreSQLContainer<?> pg = container();
        TestPropertyValues.of(
            "spring.datasource.url=" + pg.getJdbcUrl(),
            "spring.datasource.username=" + pg.getUsername(),
            "spring.datasource.password=" + pg.getPassword()
        ).applyTo(context.getEnvironment());
    }

    @Override
    public boolean equals(Object obj) {
        // Single global instance: all test contexts merge into one.
        return obj instanceof PostgresTestContainer;
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
