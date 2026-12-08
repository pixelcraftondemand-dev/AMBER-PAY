package sl.anbarrpay.coreapi.webhook;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import sl.anbarrpay.coreapi.api.PaymentsProperties;

/**
 * Delivers the {@link WebhookOutbox} to merchants.
 *
 * Claiming is one atomic UPDATE … FOR UPDATE SKIP LOCKED that pushes the
 * claimed rows' next_attempt_at into the future (a lease), so several Core
 * API instances can dispatch concurrently without sending an event twice in
 * the same window, and a crashed dispatcher's rows become due again when the
 * lease runs out. Delivery is therefore at-least-once: merchants deduplicate
 * on the event id, which is inside the signed body.
 *
 * A 2xx response marks the event delivered. Anything else — non-2xx, timeout,
 * connection failure — schedules a retry with exponential backoff and jitter
 * (base × 2^(attempt-1), capped), and after the configured number of attempts
 * the event is dead-lettered (status 'dead') for operators to inspect and
 * replay. Redirects are never followed: a webhook body is never re-sent to a
 * host other than the one configured.
 */
@Service
public class WebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final int MAX_ERROR_LENGTH = 500;

    private final JdbcTemplate jdbc;
    private final PaymentsProperties.Webhooks settings;
    private final HttpClient http;

    public WebhookDispatcher(JdbcTemplate jdbc, PaymentsProperties payments) {
        this.jdbc = jdbc;
        this.settings = payments.getWebhooks();
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    @Scheduled(fixedDelayString = "${anbarr.payments.webhooks.poll-interval-ms:5000}",
        initialDelayString = "${anbarr.payments.webhooks.poll-interval-ms:5000}")
    public void scheduledDispatch() {
        if (!settings.isDispatchEnabled()) {
            return;
        }
        try {
            dispatchDue();
        } catch (RuntimeException e) {
            log.error("[webhook] dispatch pass failed: {}", e.getMessage());
        }
    }

    /** Sends every due event once. Returns how many were attempted. */
    public int dispatchDue() {
        List<Claimed> claimed = jdbc.query("""
            UPDATE app.webhook_deliveries SET next_attempt_at = now() + make_interval(secs => ?)
            WHERE id IN (
              SELECT id FROM app.webhook_deliveries
              WHERE status = 'pending' AND next_attempt_at <= now()
              ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
            RETURNING id, event_id, event_type, url, body, signature, attempts
            """,
            (rs, row) -> new Claimed(
                rs.getObject("id", java.util.UUID.class),
                rs.getString("event_id"),
                rs.getString("event_type"),
                rs.getString("url"),
                rs.getString("body"),
                rs.getString("signature"),
                rs.getInt("attempts")),
            (double) LEASE.toSeconds(), settings.getBatchSize());
        claimed.forEach(this::deliver);
        return claimed.size();
    }

    private void deliver(Claimed event) {
        Integer statusCode = null;
        String error = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(event.url()))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("User-Agent", "AnbarrPay-Webhooks/1")
                .header("X-Anbarr-Event-Id", event.eventId())
                .header("X-Anbarr-Event-Type", event.eventType())
                .header("X-Anbarr-Signature", event.signature())
                .POST(HttpRequest.BodyPublishers.ofString(event.body()))
                .build();
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            statusCode = response.statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                jdbc.update("""
                    UPDATE app.webhook_deliveries
                    SET status = 'delivered', attempts = attempts + 1, delivered_at = now(),
                        last_status_code = ?, last_error = NULL
                    WHERE id = ?
                    """, statusCode, event.id());
                return;
            }
            error = "HTTP " + statusCode;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "interrupted";
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        recordFailure(event, statusCode, error);
    }

    private void recordFailure(Claimed event, Integer statusCode, String error) {
        int attempts = event.attempts() + 1;
        String trimmed = error == null ? null : error.substring(0, Math.min(error.length(), MAX_ERROR_LENGTH));
        if (attempts >= settings.getMaxAttempts()) {
            jdbc.update("""
                UPDATE app.webhook_deliveries
                SET status = 'dead', attempts = ?, last_status_code = ?, last_error = ?
                WHERE id = ?
                """, attempts, statusCode, trimmed, event.id());
            log.warn("[webhook] {} {} dead-lettered after {} attempts: {}",
                event.eventType(), event.eventId(), attempts, trimmed);
            return;
        }
        jdbc.update("""
            UPDATE app.webhook_deliveries
            SET attempts = ?, next_attempt_at = ?, last_status_code = ?, last_error = ?
            WHERE id = ?
            """, attempts, Timestamp.from(Instant.now().plus(backoff(attempts))), statusCode, trimmed, event.id());
    }

    /** base × 2^(attempts-1), capped, ±10% jitter so retries from one outage spread out. */
    Duration backoff(int attempts) {
        long base = settings.getBaseBackoffSeconds();
        long exponential = base * (1L << Math.min(attempts - 1, 30));
        long capped = Math.min(exponential, settings.getMaxBackoffSeconds());
        double jitter = 0.9 + ThreadLocalRandom.current().nextDouble() * 0.2;
        return Duration.ofMillis(Math.round(capped * 1000 * jitter));
    }

    private record Claimed(java.util.UUID id, String eventId, String eventType, String url, String body,
                           String signature, int attempts) {}
}
