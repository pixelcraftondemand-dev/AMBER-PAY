package sl.anbarrpay.coreapi.rails;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sl.anbarrpay.coreapi.api.RawBodyAdvice;
import sl.anbarrpay.coreapi.rails.RailCallbackVerifier.VerifiedCallback;

/**
 * Inbound rail callbacks (docs/providers-webhooks.md §2.1). EVERY callback
 * must carry a valid HMAC signature over {@code "<timestamp>.<raw body>"},
 * a fresh timestamp, and a previously-unseen event id — unsigned or replayed
 * callbacks are rejected 401/409 (audit finding C-6, now closed).
 *
 * The raw body is captured via {@link RawBodyAdvice} so the signature is
 * verified against the exact bytes the provider signed, not a re-serialized
 * copy. Callbacks are state-reporting today; Phase 4 connects verified
 * events to transaction state resolution — the authentication contract
 * established here is final.
 */
@RestController
@RequestMapping("/v1")
public class RailController {

    private final RailCallbackVerifier verifier;
    private final Map<String, RailStatus> railStatuses = new ConcurrentHashMap<>();

    public RailController(RailCallbackVerifier verifier) {
        this.verifier = verifier;
    }

    @PostMapping("/rails/{rail}/callbacks")
    public ResponseEntity<Map<String, Object>> callback(
        @PathVariable String rail,
        @RequestHeader(value = "X-Anbarr-Rail", required = false) String railHeader,
        @RequestHeader(value = "X-Anbarr-Event-Id", required = false) String eventIdHeader,
        @RequestHeader(value = "X-Anbarr-Timestamp", required = false) String timestampHeader,
        @RequestHeader(value = "X-Anbarr-Signature", required = false) String signatureHeader,
        @Valid @RequestBody RailCallbackRequest request
    ) {
        VerifiedCallback verified = verifier.requireVerifiedCallback(
            railHeader != null ? railHeader : rail,
            eventIdHeader,
            timestampHeader,
            signatureHeader,
            RawBodyAdvice.currentBody());

        String normalizedRail = verified.railId();
        railStatuses.put(normalizedRail, new RailStatus(
            normalizedRail, "healthy", Instant.now().toString(), request.status()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "accepted");
        body.put("rail", normalizedRail);
        body.put("event_id", verified.eventId());
        body.put("reference", request.reference());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/rails/{rail}/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String rail) {
        String normalizedRail = rail == null ? "unknown" : rail.trim();
        RailStatus status = railStatuses.getOrDefault(normalizedRail,
            new RailStatus(normalizedRail, "healthy", Instant.now().toString(), "unknown"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rail", status.rail());
        body.put("status", status.state());
        body.put("updated_at", status.updatedAt());
        body.put("last_callback_status", status.lastCallbackStatus());
        return ResponseEntity.ok(body);
    }

    public record RailCallbackRequest(
        @NotBlank(message = "status is required") String status,
        @NotBlank(message = "reference is required") String reference,
        long amount_minor,
        @NotBlank(message = "currency is required") String currency
    ) {}

    private record RailStatus(String rail, String state, String updatedAt, String lastCallbackStatus) {}
}
