package sl.anbarrpay.coreapi.compliance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Append-only audit trail on {@code app.audit_events} (audit GAP-003). A database trigger
 * refuses UPDATE and DELETE, so recorded history cannot be rewritten through the app.
 *
 * Never put secrets in {@code data}: no passwords, PINs, codes, tokens or full card/ID
 * numbers. A failure to write an audit event is logged loudly but does not fail the user's
 * request (the money path's own records stay authoritative).
 */
@Service
public class AuditLog {

    private static final Logger log = LoggerFactory.getLogger(AuditLog.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public AuditLog(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * @param actor a user id (UUID) or another principal such as {@code merchant:<key id>};
     *              null for the system itself
     */
    public void record(String actor, String action, String resourceType, String resourceId, Map<String, ?> data) {
        try {
            String actorUserId = actor != null && Roles.isUuid(actor) ? actor : null;
            jdbc.update("""
                INSERT INTO app.audit_events (actor_user_id, actor, action, resource_type, resource_id, data)
                VALUES (?::uuid, ?, ?, ?, ?, ?::jsonb)
                """, actorUserId, actor == null ? "system" : actor, action, resourceType, resourceId,
                data == null ? null : json.writeValueAsString(data));
        } catch (JsonProcessingException | RuntimeException e) {
            log.error("[audit] could not record {} on {}:{} by {}: {}", action, resourceType, resourceId, actor,
                e.getMessage());
        }
    }

    public List<Map<String, Object>> recent(String action, String resourceId, int limit) {
        int capped = Math.max(1, Math.min(limit, 500));
        return jdbc.queryForList("""
            SELECT id, actor, action, resource_type, resource_id, data::text AS data, created_at
            FROM app.audit_events
            WHERE (?::text IS NULL OR action = ?) AND (?::text IS NULL OR resource_id = ?)
            ORDER BY created_at DESC LIMIT ?
            """, action, action, resourceId, resourceId, capped);
    }
}
