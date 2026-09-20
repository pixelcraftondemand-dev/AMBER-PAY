package sl.anbarrpay.coreapi;

import java.util.List;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;

/**
 * Global registration point for {@link PostgresTestContainer}: Spring's
 * TestContext framework loads ContextCustomizerFactory implementations from
 * {@code META-INF/spring.factories} and calls this for every test class.
 * Returning the same singleton customizer keeps all contexts in one cache
 * bucket (equality is type-based), so the suite boots one context per
 * distinct configuration — not per test class.
 */
public class PostgresTestContainerFactory implements ContextCustomizerFactory {

    private static final PostgresTestContainer CUSTOMIZER = new PostgresTestContainer();

    @Override
    public ContextCustomizer createContextCustomizer(Class<?> testClass,
            List<ContextConfigurationAttributes> configAttributes) {
        return CUSTOMIZER;
    }
}
