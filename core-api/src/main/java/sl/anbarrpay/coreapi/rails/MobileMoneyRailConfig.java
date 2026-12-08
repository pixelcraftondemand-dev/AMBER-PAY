package sl.anbarrpay.coreapi.rails;

import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import sl.anbarrpay.coreapi.api.PaymentsProperties;

/** Chooses the mobile-money rail from {@code anbarr.payments.mobile-money-mode}. Fail closed. */
@Configuration
public class MobileMoneyRailConfig {

    private static final Logger log = LoggerFactory.getLogger(MobileMoneyRailConfig.class);

    @Bean
    public MobileMoneyRail mobileMoneyRail(PaymentsProperties payments) {
        String mode = payments.getMobileMoneyMode() == null ? "disabled"
            : payments.getMobileMoneyMode().trim().toLowerCase();
        switch (mode) {
            case "sandbox" -> {
                log.warn("[rails] mobile money is in SANDBOX mode: no real money is collected. "
                    + "Never run this mode in production.");
                return new SandboxMobileMoneyRail();
            }
            case "disabled" -> {
                log.info("[rails] mobile money is disabled; mobile-money checkout payments are refused.");
                return new DisabledRail();
            }
            default -> throw new IllegalStateException(
                "anbarr.payments.mobile-money-mode must be 'disabled' or 'sandbox', got '" + mode
                    + "'. No live rail adapter is installed yet.");
        }
    }

    static final class DisabledRail implements MobileMoneyRail {
        @Override
        public Set<String> supportedRails() {
            return Set.of();
        }

        @Override
        public String requestCollection(CollectionRequest request) {
            throw new RailUnavailableException("Mobile money is not available.");
        }
    }
}
