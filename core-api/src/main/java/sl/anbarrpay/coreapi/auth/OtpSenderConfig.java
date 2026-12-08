package sl.anbarrpay.coreapi.auth;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses how one-time codes reach users, from {@code anbarr.otp.delivery}:
 * <ul>
 *   <li>{@code log} (default, development only): records that a code was issued, never the
 *       code, and delivers nothing. A loud warning says so at startup.</li>
 *   <li>{@code twilio}: SMS through Twilio's Messages API, which reaches Sierra Leone
 *       networks. Needs {@code TWILIO_ACCOUNT_SID}, {@code TWILIO_AUTH_TOKEN} and a sender
 *       ({@code TWILIO_FROM} number or {@code TWILIO_MESSAGING_SERVICE_SID}).</li>
 * </ul>
 * Any other value refuses to start.
 */
@Configuration
public class OtpSenderConfig {

    private static final Logger log = LoggerFactory.getLogger(OtpSenderConfig.class);

    @Bean
    public OtpSender otpSender(
        @Value("${anbarr.otp.delivery:log}") String delivery,
        @Value("${anbarr.otp.twilio.base-url:https://api.twilio.com}") String twilioBaseUrl,
        @Value("${anbarr.otp.twilio.account-sid:}") String accountSid,
        @Value("${anbarr.otp.twilio.auth-token:}") String authToken,
        @Value("${anbarr.otp.twilio.from:}") String from,
        @Value("${anbarr.otp.twilio.messaging-service-sid:}") String messagingServiceSid
    ) {
        String mode = delivery == null ? "log" : delivery.trim().toLowerCase();
        return switch (mode) {
            case "log" -> {
                log.warn("[otp] anbarr.otp.delivery=log: one-time codes are NOT delivered to users. "
                    + "Set anbarr.otp.delivery=twilio before going live.");
                yield new LoggingOtpSender();
            }
            case "twilio" -> new TwilioOtpSender(twilioBaseUrl, accountSid, authToken, from, messagingServiceSid,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
            default -> throw new IllegalStateException("anbarr.otp.delivery must be 'log' or 'twilio', got '"
                + delivery + "'.");
        };
    }

    /** Development: delivery is recorded, the code is never written anywhere. */
    static final class LoggingOtpSender implements OtpSender {
        @Override
        public void send(String phoneE164, String purpose, String code) {
            log.info("[otp] code issued for purpose={} to …{} (not delivered: anbarr.otp.delivery=log)",
                purpose, phoneE164 == null || phoneE164.length() < 3 ? "" : phoneE164.substring(phoneE164.length() - 3));
        }

        @Override
        public boolean delivers() {
            return false;
        }
    }

    /** SMS through Twilio's Messages API (POST /2010-04-01/Accounts/{sid}/Messages.json). */
    static final class TwilioOtpSender implements OtpSender {
        private final String baseUrl;
        private final String accountSid;
        private final String authHeader;
        private final String from;
        private final String messagingServiceSid;
        private final HttpClient http;

        TwilioOtpSender(String baseUrl, String accountSid, String authToken, String from, String messagingServiceSid,
                HttpClient http) {
            if (accountSid == null || !accountSid.startsWith("AC") || authToken == null || authToken.isBlank()) {
                throw new IllegalStateException("anbarr.otp.twilio.account-sid (AC...) and auth-token are required.");
            }
            if ((from == null || from.isBlank()) && (messagingServiceSid == null || messagingServiceSid.isBlank())) {
                throw new IllegalStateException("Set anbarr.otp.twilio.from or anbarr.otp.twilio.messaging-service-sid.");
            }
            boolean local = baseUrl.startsWith("http://127.0.0.1:") || baseUrl.startsWith("http://localhost:");
            if (!baseUrl.startsWith("https://") && !local) {
                throw new IllegalStateException("anbarr.otp.twilio.base-url must be https.");
            }
            this.baseUrl = baseUrl.replaceAll("/+$", "");
            this.accountSid = accountSid;
            this.authHeader = "Basic " + Base64.getEncoder().encodeToString(
                (accountSid + ":" + authToken).getBytes(StandardCharsets.UTF_8));
            this.from = from;
            this.messagingServiceSid = messagingServiceSid;
            this.http = http;
        }

        @Override
        public void send(String phoneE164, String purpose, String code) {
            Map<String, String> form = new java.util.LinkedHashMap<>();
            form.put("To", phoneE164);
            if (messagingServiceSid != null && !messagingServiceSid.isBlank()) {
                form.put("MessagingServiceSid", messagingServiceSid);
            } else {
                form.put("From", from);
            }
            form.put("Body", "Your Anbarr Pay code is " + code + ". It expires in 5 minutes. "
                + "Never share it, not even with Anbarr staff.");
            String body = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/2010-04-01/Accounts/" + accountSid + "/Messages.json"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", authHeader)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 != 2) {
                    log.error("[otp] Twilio refused the SMS for purpose={}: HTTP {}", purpose, response.statusCode());
                    throw new DeliveryFailedException("The code could not be sent.");
                }
            } catch (IOException e) {
                throw new DeliveryFailedException("The code could not be sent.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DeliveryFailedException("The code could not be sent.");
            }
        }

        @Override
        public boolean delivers() {
            return true;
        }
    }
}
