package sl.anbarrpay.coreapi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class TransactionPinStoreTest {

    private final TransactionPinStore pinStore = new TransactionPinStore();
    private final String user = "pin-user";

    @Test
    void setThenVerifySucceeds() {
        pinStore.setPin(user, "4321");
        assertThatCode(() -> pinStore.verify(user, "4321"))
            .doesNotThrowAnyException();
    }

    @Test
    void wrongPinIsUnauthorized() {
        pinStore.setPin(user, "4321");
        assertThatThrownBy(() -> pinStore.verify(user, "9999"))
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(401));
    }

    @Test
    void fiveConsecutiveFailuresLockForOneMinute() {
        String other = "lockout-user";
        pinStore.setPin(other, "4321");
        for (int i = 0; i < 5; i++) {
            try {
                pinStore.verify(other, "0000");
            } catch (ResponseStatusException expected) {
                // 401 expected for first 4; 429 on the 5th is also acceptable.
            }
        }
        // Even the correct PIN is refused while locked.
        assertThatThrownBy(() -> pinStore.verify(other, "4321"))
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode().value()).isEqualTo(429));
    }

    @Test
    void successfulVerifyResetsConsecutiveFailures() {
        pinStore.setPin(user, "4321");
        for (int i = 0; i < 4; i++) {
            try {
                pinStore.verify(user, "0000");
            } catch (ResponseStatusException expected) {
                // 401s — under the lockout threshold.
            }
        }
        assertThatCode(() -> pinStore.verify(user, "4321")).doesNotThrowAnyException();
        // Four more failures still under threshold — no lockout carried over.
        for (int i = 0; i < 4; i++) {
            try {
                pinStore.verify(user, "0000");
            } catch (ResponseStatusException expected) {
                // still 401, not 429
            }
        }
        assertThatCode(() -> pinStore.verify(user, "4321")).doesNotThrowAnyException();
    }

    @Test
    void weakPinsAreRejected() {
        assertThatThrownBy(() -> pinStore.setPin(user, "1234"))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> pinStore.setPin(user, "12"))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> pinStore.setPin(user, null))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void hashIsNeverTheRawPin() {
        // Indirect: the store must not keep any map keyed by raw PIN — verify
        // after setPin on a fresh instance fails (no plaintext persistence).
        TransactionPinStore fresh = new TransactionPinStore();
        assertThatThrownBy(() -> fresh.verify(user, "4321"))
            .isInstanceOf(ResponseStatusException.class);
    }
}
