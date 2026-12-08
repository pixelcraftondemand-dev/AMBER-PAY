package sl.anbarrpay.coreapi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** OTP codes reach the user by SMS (Twilio Messages API, against a local stand-in). */
class OtpDeliveryTest {

    private HttpServer twilio;
    private final List<String> requests = new ArrayList<>();
    private final List<String> auths = new ArrayList<>();
    private final AtomicInteger statusToReturn = new AtomicInteger(201);

    @BeforeEach
    void startTwilio() throws Exception {
        twilio = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        twilio.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + "\n"
                + URLDecoder.decode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                    StandardCharsets.UTF_8));
            auths.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"sid\":\"SM123\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusToReturn.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        twilio.start();
    }

    @AfterEach
    void stopTwilio() {
        twilio.stop(0);
    }

    private OtpSender sender() {
        return new OtpSenderConfig.TwilioOtpSender("http://127.0.0.1:" + twilio.getAddress().getPort(),
            "AC0123456789", "test-auth-token", "+15005550006", "", HttpClient.newHttpClient());
    }

    @Test
    void theCodeIsTextedToThePhoneOnFile() {
        OtpService otp = new OtpService(new InMemoryAuthState(), sender(), id -> Optional.of("+23276123456"));
        String code = otp.issue("user-1", "pin_change");

        assertThat(requests).hasSize(1);
        assertThat(requests.get(0))
            .startsWith("POST /2010-04-01/Accounts/AC0123456789/Messages.json")
            .contains("To=+23276123456").contains("From=+15005550006").contains(code);
        assertThat(auths.get(0)).startsWith("Basic ");
        otp.verify("user-1", "pin_change", code); // the texted code is the one that verifies
    }

    @Test
    void aRefusedSmsIsA503AndAMissingPhoneIsA409() {
        statusToReturn.set(400);
        OtpService otp = new OtpService(new InMemoryAuthState(), sender(), id -> Optional.of("+23276123456"));
        assertThatThrownBy(() -> otp.issue("user-2", "pin_change"))
            .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value()));

        OtpService noPhone = new OtpService(new InMemoryAuthState(), sender(), id -> Optional.empty());
        assertThatThrownBy(() -> noPhone.issue("user-3", "pin_change"))
            .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(HttpStatus.CONFLICT.value()));
    }

    @Test
    void misconfigurationRefusesToStart() {
        HttpClient http = HttpClient.newHttpClient();
        assertThatThrownBy(() -> new OtpSenderConfig.TwilioOtpSender("https://api.twilio.com", "bad", "t", "+1", "", http))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpSenderConfig.TwilioOtpSender("https://api.twilio.com", "AC1", "t", "", "", http))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpSenderConfig.TwilioOtpSender("http://evil.example", "AC1", "t", "+1", "", http))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpSenderConfig().otpSender("carrier-pigeon", "", "", "", "", ""))
            .isInstanceOf(IllegalStateException.class);
    }
}
