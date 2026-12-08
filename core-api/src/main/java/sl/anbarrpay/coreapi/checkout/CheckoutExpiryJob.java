package sl.anbarrpay.coreapi.checkout;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import sl.anbarrpay.coreapi.webhook.WebhookOutbox;

/**
 * Expires unpaid checkouts whose lifetime ran out and announces
 * checkout.expired. Only 'created' checkouts expire: one in 'processing' has a
 * rail collection in flight and is left for the rail's callback to settle, so
 * money a buyer already approved is never orphaned by a timer.
 */
@Component
public class CheckoutExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(CheckoutExpiryJob.class);
    private static final int BATCH = 100;

    private final CheckoutStore store;
    private final WebhookOutbox outbox;
    private final TransactionTemplate tx;

    public CheckoutExpiryJob(CheckoutStore store, WebhookOutbox outbox, TransactionTemplate tx) {
        this.store = store;
        this.outbox = outbox;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${anbarr.payments.expiry-interval-ms:60000}",
        initialDelayString = "${anbarr.payments.expiry-interval-ms:60000}")
    public void scheduledExpire() {
        try {
            expireDue();
        } catch (RuntimeException e) {
            log.error("[checkouts] expiry pass failed: {}", e.getMessage());
        }
    }

    /** Expires one batch atomically with its webhook events. Returns how many expired. */
    public int expireDue() {
        Integer count = tx.execute(s -> {
            List<CheckoutRecord> expired = store.expireDue(BATCH);
            expired.forEach(c -> outbox.enqueue("checkout.expired", c));
            return expired.size();
        });
        return count == null ? 0 : count;
    }
}
