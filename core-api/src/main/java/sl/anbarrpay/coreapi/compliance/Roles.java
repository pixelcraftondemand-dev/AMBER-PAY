package sl.anbarrpay.coreapi.compliance;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.auth.AuthSessionStore;
import sl.anbarrpay.coreapi.auth.AuthUserStore;

/**
 * Staff roles (audit GAP-002; docs/authorization.md): {@code admin}, {@code ops},
 * {@code support}, {@code compliance}, held in {@code app.user_roles}. Customers have no role.
 *
 * {@link #require} is the guard every staff endpoint calls: it authenticates the session and
 * refuses with 403 unless the user holds one of the allowed roles. Role changes are audited.
 * The first admins come from {@code anbarr.security.bootstrap-admins} (emails) at startup.
 */
@Service
public class Roles {

    public static final Set<String> ALL = Set.of("admin", "ops", "support", "compliance");
    private static final Logger log = LoggerFactory.getLogger(Roles.class);

    private final JdbcTemplate jdbc;
    private final AuthSessionStore sessions;
    private final AuthUserStore users;
    private final AuditLog audit;
    private final String bootstrapAdmins;

    public Roles(JdbcTemplate jdbc, AuthSessionStore sessions, AuthUserStore users, AuditLog audit,
            @Value("${anbarr.security.bootstrap-admins:}") String bootstrapAdmins) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.users = users;
        this.audit = audit;
        this.bootstrapAdmins = bootstrapAdmins;
    }

    public Set<String> rolesOf(String userId) {
        if (!isUuid(userId)) return Set.of();
        return Set.copyOf(jdbc.queryForList(
            "SELECT role FROM app.user_roles WHERE user_id = ?::uuid", String.class, userId));
    }

    /** Authenticates the caller and requires one of {@code allowed}. Returns the user id. */
    public String require(String authorization, String... allowed) {
        String userId = sessions.requireUserId(authorization);
        Set<String> held = rolesOf(userId);
        if (Arrays.stream(allowed).noneMatch(held::contains)) {
            audit.record(userId, "authz.denied", "endpoint", String.join(",", allowed), null);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have access to this.");
        }
        return userId;
    }

    public void grant(String actorUserId, String userId, String role) {
        checkRole(role);
        if (users.findById(userId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found.");
        }
        jdbc.update("INSERT INTO app.user_roles (user_id, role) VALUES (?::uuid, ?) ON CONFLICT DO NOTHING",
            userId, role);
        audit.record(actorUserId, "role.granted", "user", userId, java.util.Map.of("role", role));
    }

    public void revoke(String actorUserId, String userId, String role) {
        checkRole(role);
        if (actorUserId.equals(userId) && "admin".equals(role)) {
            // An admin removing their own admin role could leave nobody able to manage roles.
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Ask another admin to remove your admin role.");
        }
        jdbc.update("DELETE FROM app.user_roles WHERE user_id = ?::uuid AND role = ?", userId, role);
        audit.record(actorUserId, "role.revoked", "user", userId, java.util.Map.of("role", role));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void bootstrapAdmins() {
        if (bootstrapAdmins == null || bootstrapAdmins.isBlank()) return;
        List<String> emails = Arrays.stream(bootstrapAdmins.split(","))
            .map(String::trim).filter(e -> !e.isEmpty()).collect(Collectors.toList());
        for (String email : emails) {
            users.findByEmail(email).ifPresentOrElse(user -> {
                int added = jdbc.update(
                    "INSERT INTO app.user_roles (user_id, role) VALUES (?::uuid, 'admin') ON CONFLICT DO NOTHING",
                    user.id());
                if (added > 0) {
                    audit.record(null, "role.granted", "user", user.id(), java.util.Map.of("role", "admin",
                        "source", "bootstrap-admins"));
                    log.info("[roles] bootstrap admin granted to {}", email);
                }
            }, () -> log.warn("[roles] bootstrap admin {} has no account yet", email));
        }
    }

    private static void checkRole(String role) {
        if (!ALL.contains(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "role must be one of " + ALL + ".");
        }
    }

    static boolean isUuid(String value) {
        try {
            java.util.UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
    }
}
