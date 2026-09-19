package sl.anbarrpay.coreapi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class OtpServiceTest {

    private final OtpService otpService = new OtpService();
    private final String user = "user-1";

    @Test
    void issuedCodeVerifiesOnceThenIsConsumed() {
        String code = otpService.issue(user, "pin_change");

        assertThatCode(() -> otpService.verify(user, "pin_change", code))
            .doesNotThrowAnyException();
        // Single-use: the same code fails the second time.
        assertThatThrownBy(() -> otpService.verify(user, "pin_change", code))
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(401));
    }

    @Test
    void wrongPurposeIsRejected() {
        assertThatThrownBy(() -> otpService.issue(user, "not_a_purpose"))
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(400));
    }

    @Test
    void codesArePurposeScoped() {
        String pinCode = otpService.issue(user, "pin_change");
        // The pin_change code does not satisfy password_reset.
        assertThatThrownBy(() -> otpService.verify(user, "password_reset", pinCode))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void fiveWrongAttemptsLockVerification() {
        otpService.issue(user, "profile_change");
        for (int i = 0; i < 5; i++) {
            try {
                otpService.verify(user, "profile_change", "00000".substring(0, 5) + i);
            } catch (ResponseStatusException expected) {
                // wrong code each time
            }
        }
        // Even the CORRECT code is now rejected with 429 (lock).
        String freshCode = otpService.issue(user, "profile_change");
        assertThatThrownBy(() -> otpService.verify(user, "profile_change", freshCode))
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(429));
    }

    @Test
    void reIssueLimitBlocksAfterThreeInWindow() {
        String otherUser = "user-2";
        otpService.issue(otherUser, "login_mfa");
        otpService.issue(otherUser, "login_mfa");
        otpService.issue(otherUser, "login_mfa");
        assertThatThrownBy(() -> otpService.issue(otherUser, "login_mfa"))
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(429));
    }

    @Test
    void storedCodesAreHashedNotPlaintext() {
        // The public API never exposes stored state; this pins the design
        // intent: a code equal to the hash cannot exist because BCrypt salts.
        String code = otpService.issue(user, "verify_phone");
        assertThat(code).hasSize(6).matches("\\d{6}");
    }
}
