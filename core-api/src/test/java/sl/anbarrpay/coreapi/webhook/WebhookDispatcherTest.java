package sl.anbarrpay.coreapi.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import sl.anbarrpay.coreapi.api.PaymentsProperties;
import sl.anbarrpay.coreapi.api.SecurityProperties;

/**
 * Outbound webhook delivery against a real local HTTP endpoint: signed bodies
 * arrive byte-for-byte, failures back off exponentially, exhausted events are
 * dead-lettered, and redirects are never followed.
 */
@SpringBootTest
@TestPropertySource(properties = {
    "anbarr.payments.webhooks.dispatch-enabled=false",
    "anbarr.payments.webhooks.max-attempts=3",
    "anbarr.payments.webhooks.allow-insecure-localhost=true"
})
class WebhookDispatcherTest {

    private static final String SECRET = "dispatcher-test-secret-0123456789abcdef";

    @Autowired private WebhookDispatcher dispatcher;
    @Autowired private JdbcTemplate jdbc;

    private HttpServer server;
    private final AtomicInteger responseCode = new AtomicInteger(200);
    private final List<Map<String, String>> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hooks", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(Map.of(
                "body", body,
                "signature", String.valueOf(exchange.getRequestHeaders().getFirst("X-Anbarr-Signature")),
                "event_id", String.valueOf(exchange.getRequestHeaders().getFirst("X-Anbarr-Event-Id"))));
            int code = responseCode.get();
            if (code == 302) {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port() + "/elsewhere");
            }
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        });
        server.start();
        jdbc.update("DELETE FROM app.webhook_deliveries");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private String enqueue(int attempts) {
        String eventId = "evt_" + UUID.randomUUID();
        String body = "{\"id\":\"" + eventId + "\",\"type\":\"checkout.succeeded\",\"data\":{\"amount_minor\":1500}}";
        jdbc.update("""
            INSERT INTO app.webhook_deliveries (event_id, merchant_key, event_type, url, body, signature, attempts)
            VALUES (?, 'mer-hook', 'checkout.succeeded', ?, ?, ?, ?)
            """, eventId, "http://127.0.0.1:" + port() + "/hooks", body, WebhookOutbox.sign(SECRET, body), attempts);
        return eventId;
    }

    private Map<String, Object> row(String eventId) {
        return jdbc.queryForMap("SELECT * FROM app.webhook_deliveries WHERE event_id = ?", eventId);
    }

    @Test
    void deliversSignedBodyAndMarksDelivered() {
        String eventId = enqueue(0);
        assertEquals(1, dispatcher.dispatchDue());

        assertEquals(1, received.size());
        Map<String, String> request = received.get(0);
        assertEquals(eventId, request.get("event_id"));
        assertEquals(WebhookOutbox.sign(SECRET, request.get("body")), request.get("signature"));
        assertTrue(request.get("signature").startsWith("sha256="));

        Map<String, Object> row = row(eventId);
        assertEquals("delivered", row.get("status"));
        assertEquals(1, row.get("attempts"));
        assertEquals(200, row.get("last_status_code"));
        // Delivered events are not sent again.
        assertEquals(0, dispatcher.dispatchDue());
    }

    @Test
    void failureSchedulesBackoffRetry() {
        responseCode.set(500);
        String eventId = enqueue(0);
        dispatcher.dispatchDue();

        Map<String, Object> row = row(eventId);
        assertEquals("pending", row.get("status"));
        assertEquals(1, row.get("attempts"));
        assertEquals("HTTP 500", row.get("last_error"));
        Instant next = ((Timestamp) row.get("next_attempt_at")).toInstant();
        assertTrue(next.isAfter(Instant.now().plusSeconds(50)), "first retry is about a minute out: " + next);
        // Not due yet, so nothing is re-sent immediately.
        assertEquals(0, dispatcher.dispatchDue());
    }

    @Test
    void exhaustedEventIsDeadLettered() {
        responseCode.set(503);
        String eventId = enqueue(2);
        dispatcher.dispatchDue();
        Map<String, Object> row = row(eventId);
        assertEquals("dead", row.get("status"));
        assertEquals(3, row.get("attempts"));
    }

    @Test
    void redirectIsNotFollowed() {
        responseCode.set(302);
        String eventId = enqueue(0);
        dispatcher.dispatchDue();
        assertEquals(1, received.size());
        Map<String, Object> row = row(eventId);
        assertEquals("pending", row.get("status"));
        assertEquals(302, row.get("last_status_code"));
        assertNull(row.get("delivered_at"));
    }

    @Test
    void backoffDoublesAndIsCapped() {
        PaymentsProperties props = new PaymentsProperties();
        WebhookDispatcher unit = new WebhookDispatcher(jdbc, props);
        assertBetween(unit.backoff(1), 54, 66);
        assertBetween(unit.backoff(2), 108, 132);
        assertBetween(unit.backoff(4), 432, 528);
        assertBetween(unit.backoff(30), 6 * 3600 * 0.9, 6 * 3600 * 1.1);
    }

    @Test
    void plaintextOrWeaklySignedEndpointsAreRefusedAtStartup() {
        PaymentsProperties payments = new PaymentsProperties();
        SecurityProperties insecure = new SecurityProperties();
        SecurityProperties.MerchantWebhook http = new SecurityProperties.MerchantWebhook();
        http.setUrl("http://merchant.example.com/hooks");
        http.setSecret(SECRET);
        insecure.setMerchantWebhooks(Map.of("m", http));
        assertThrows(IllegalStateException.class, () -> new WebhookOutbox(jdbc, null, insecure, payments));

        SecurityProperties weak = new SecurityProperties();
        SecurityProperties.MerchantWebhook shortSecret = new SecurityProperties.MerchantWebhook();
        shortSecret.setUrl("https://merchant.example.com/hooks");
        shortSecret.setSecret("too-short");
        weak.setMerchantWebhooks(Map.of("m", shortSecret));
        assertThrows(IllegalStateException.class, () -> new WebhookOutbox(jdbc, null, weak, payments));
    }

    private static void assertBetween(Duration actual, double minSeconds, double maxSeconds) {
        double seconds = actual.toMillis() / 1000.0;
        assertTrue(seconds >= minSeconds && seconds <= maxSeconds,
            "expected " + minSeconds + ".." + maxSeconds + "s, got " + seconds + "s");
    }
}
