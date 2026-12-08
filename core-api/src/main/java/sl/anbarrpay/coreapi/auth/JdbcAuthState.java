package sl.anbarrpay.coreapi.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Postgres-backed {@link AuthState} on {@code app.auth_state}. Values are JSON; keys are
 * namespaced and, for tokens, hashed by the caller. Expired rows are invisible to reads and
 * swept every few minutes.
 */
@Component
public class JdbcAuthState implements AuthState {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public JdbcAuthState(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
    }

    @Override
    public <V> Entries<V> entries(String namespace, Class<V> type) {
        return new Entries<>() {
            @Override
            public Optional<V> get(String key) {
                List<String> rows = jdbc.queryForList("""
                    SELECT value::text FROM app.auth_state
                    WHERE namespace = ? AND key = ? AND (expires_at IS NULL OR expires_at > now())
                    """, String.class, namespace, key);
                return rows.isEmpty() ? Optional.empty() : Optional.of(read(rows.get(0), type));
            }

            @Override
            public void put(String key, String owner, V value, Instant expiresAt) {
                jdbc.update("""
                    INSERT INTO app.auth_state (namespace, key, owner, value, expires_at)
                    VALUES (?, ?, ?, ?::jsonb, ?)
                    ON CONFLICT (namespace, key) DO UPDATE
                      SET owner = EXCLUDED.owner, value = EXCLUDED.value, expires_at = EXCLUDED.expires_at,
                          updated_at = now()
                    """, namespace, key, owner, write(value), ts(expiresAt));
            }

            @Override
            public Optional<V> take(String key) {
                List<String> rows = jdbc.queryForList("""
                    DELETE FROM app.auth_state WHERE namespace = ? AND key = ?
                    RETURNING CASE WHEN expires_at IS NULL OR expires_at > now() THEN value::text END
                    """, String.class, namespace, key);
                if (rows.isEmpty() || rows.get(0) == null) return Optional.empty();
                return Optional.of(read(rows.get(0), type));
            }

            @Override
            public void removeByOwner(String owner) {
                jdbc.update("DELETE FROM app.auth_state WHERE namespace = ? AND owner = ?", namespace, owner);
            }

            @Override
            public V update(String key, String owner, Instant expiresAt, UnaryOperator<V> change) {
                return tx.execute(status -> {
                    List<String> rows = jdbc.queryForList("""
                        SELECT CASE WHEN expires_at IS NULL OR expires_at > now() THEN value::text END
                        FROM app.auth_state WHERE namespace = ? AND key = ? FOR UPDATE
                        """, String.class, namespace, key);
                    if (rows.isEmpty()) {
                        // Serialize first writers too: insert a placeholder and lock it.
                        jdbc.update("""
                            INSERT INTO app.auth_state (namespace, key, owner, value, expires_at)
                            VALUES (?, ?, ?, 'null'::jsonb, now()) ON CONFLICT DO NOTHING
                            """, namespace, key, owner);
                        rows = jdbc.queryForList("""
                            SELECT CASE WHEN expires_at IS NULL OR expires_at > now() THEN value::text END
                            FROM app.auth_state WHERE namespace = ? AND key = ? FOR UPDATE
                            """, String.class, namespace, key);
                    }
                    String raw = rows.isEmpty() ? null : rows.get(0);
                    V before = raw == null || "null".equals(raw) ? null : read(raw, type);
                    V after = change.apply(before);
                    if (after == null) {
                        jdbc.update("DELETE FROM app.auth_state WHERE namespace = ? AND key = ?", namespace, key);
                    } else {
                        jdbc.update("""
                            UPDATE app.auth_state SET owner = ?, value = ?::jsonb, expires_at = ?, updated_at = now()
                            WHERE namespace = ? AND key = ?
                            """, owner, write(after), ts(expiresAt), namespace, key);
                    }
                    return after;
                });
            }
        };
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    public void sweepExpired() {
        jdbc.update("DELETE FROM app.auth_state WHERE expires_at IS NOT NULL AND expires_at < now() - interval '1 day'");
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("auth state is not serializable", e);
        }
    }

    private <V> V read(String raw, Class<V> type) {
        try {
            return json.readValue(raw, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("auth state row is unreadable", e);
        }
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
