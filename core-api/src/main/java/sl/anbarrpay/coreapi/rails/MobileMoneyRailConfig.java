package sl.anbarrpay.coreapi.rails;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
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
    public MobileMoneyRail mobileMoneyRail(PaymentsProperties payments, ObjectMapper json) {
        String mode = payments.getMobileMoneyMode() == null ? "disabled"
            : payments.getMobileMoneyMode().trim().toLowerCase();
        switch (mode) {
            case "sandbox" -> {
                log.warn("[rails] mobile money is in SANDBOX mode: no real money is collected. "
                    + "Never run this mode in production.");
                return new SandboxMobileMoneyRail();
            }
            case "monime" -> {
                HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
                return new MonimeMobileMoneyRail(payments.getMonime(), http, json);
            }
            case "disabled" -> {
                log.info("[rails] mobile money is disabled; mobile-money checkout payments are refused.");
                return new DisabledRail();
            }
            default -> throw new IllegalStateException(
                "anbarr.payments.mobile-money-mode must be 'disabled', 'sandbox' or 'monime', got '"
                    + mode + "'.");
        }
    }

    static final class DisabledRail implements MobileMoneyRail {
        @Override
        public Set<String> supportedRails() {
            return Set.of();
        }

        @Override
        public Collection requestCollection(CollectionRequest request) {
            throw new RailUnavailableException("Mobile money is not available.");
        }
    }
}
