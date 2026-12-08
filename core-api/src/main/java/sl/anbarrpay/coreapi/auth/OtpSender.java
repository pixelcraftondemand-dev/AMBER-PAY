package sl.anbarrpay.coreapi.auth;

/**
 * Delivers a one-time code to the user (audit GAP-009: codes used to go nowhere). Selected by
 * {@code anbarr.otp.delivery}; see {@link OtpSenderConfig}.
 */
public interface OtpSender {

    /** Sends the code; throws {@link DeliveryFailedException} when the provider refused it. */
    void send(String phoneE164, String purpose, String code);

    /** True when codes really reach the user (false for the development logger). */
    boolean delivers();

    class DeliveryFailedException extends RuntimeException {
        public DeliveryFailedException(String message) {
            super(message);
        }
    }
}
