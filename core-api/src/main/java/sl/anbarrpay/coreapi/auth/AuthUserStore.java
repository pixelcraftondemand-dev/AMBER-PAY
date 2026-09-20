package sl.anbarrpay.coreapi.auth;

import jakarta.annotation.PostConstruct;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Persistent user store (Phase 1): {@code app.users} via JDBC.
 *
 * Same public API as the former in-memory store. What changes in kind:
 * - Email/phone uniqueness is enforced by the database (unique indexes,
 *   email case-insensitively), not by map atomicity — so it holds across
 *   restarts and across every Core API instance.
 * - Passwords are stored hashed (BCrypt as before); nothing else is cached
 *   in memory, so a restart loses nothing.
 */
@Service
public class AuthUserStore {

    private static final int MIN_PASSWORD_LENGTH = 12;

    private static final RowMapper<UserRecord> MAPPER = (rs, rowNum) -> new UserRecord(
        rs.getString("id"),
        rs.getString("email"),
        rs.getString("phone"),
        rs.getString("full_name"),
        rs.getString("password_hash"),
        rs.getString("status"));

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    public AuthUserStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Seeds the demo user once, in the database — only when the users table
     * is empty (a fresh migration). Concurrent instances may race here; the
     * loser's duplicate insert is absorbed (register's conflict path), so
     * every instance converges on exactly one demo row.
     */
    @PostConstruct
    public void seedDefaults() {
        if (jdbc.queryForObject("SELECT count(*) FROM app.users", Long.class) == 0) {
            try {
                register("user@example.com", "+23230000001", "Demo User", "secret-seed-demo-pass");
            } catch (ResponseStatusException alreadySeeded) {
                // Another instance seeded concurrently; nothing to do.
            }
        }
    }

    public UserRecord register(String email, String phone, String fullName, String rawPassword) {
        if (rawPassword == null || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        String normalizedEmail = normalizeEmail(email);
        String normalizedPhone = normalizePhone(phone);
        // Store E.164-normalized phone: the DB unique constraint must see the
        // canonical value, or "+232 344 00010" and "+23234400010" are two rows.
        UserRecord candidate = new UserRecord(
            UUID.randomUUID().toString(),
            normalizedEmail,
            normalizedPhone,
            fullName,
            passwordEncoder.encode(rawPassword),
            "active");
        try {
            jdbc.update(
                "INSERT INTO app.users (id, email, phone, full_name, password_hash, status) "
                    + "VALUES (?::uuid, ?, ?, ?, ?, ?)",
                candidate.id(), candidate.email(), candidate.phone(), candidate.fullName(),
                candidate.passwordHash(), candidate.status());
        } catch (DuplicateKeyException ex) {
            // Identical safe response for either field colliding — the DB
            // unique indexes are the source of truth, and we never reveal
            // WHICH field matched (docs/authentication.md).
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Account already exists with those details.");
        }
        return candidate;
    }

    public Optional<UserRecord> findByEmail(String email) {
        return jdbc.query(
            "SELECT id, email, phone, full_name, password_hash, status FROM app.users WHERE email = ?",
            MAPPER, normalizeEmail(email))
            .stream().findFirst();
    }

    public Optional<UserRecord> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        // Reject non-UUID input here rather than letting the uuid cast 500.
        try {
            UUID.fromString(id);
        } catch (IllegalArgumentException notAUuid) {
            return Optional.empty();
        }
        return jdbc.query(
            "SELECT id, email, phone, full_name, password_hash, status FROM app.users WHERE id = ?::uuid",
            MAPPER, id)
            .stream().findFirst();
    }

    public Optional<UserRecord> findByEmailOrPhone(String emailOrPhone) {
        if (emailOrPhone == null || emailOrPhone.isBlank()) {
            return Optional.empty();
        }
        String normalized = emailOrPhone.trim();
        return jdbc.query(
            "SELECT id, email, phone, full_name, password_hash, status FROM app.users "
                + "WHERE email = ? OR phone = ? OR lower(phone) = lower(?)",
            MAPPER, normalizeEmail(normalized), normalized, normalizePhone(normalized))
            .stream().findFirst();
    }

    /** Password change/reset. Old password is NOT required here — the caller enforces the OTP gate. */
    public void updatePassword(String userId, String newPassword) {
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        int updated = jdbc.update(
            // updated_at is maintained by the trg_users_updated_at trigger.
            "UPDATE app.users SET password_hash = ? WHERE id = ?::uuid",
            passwordEncoder.encode(newPassword), userId);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found.");
        }
    }

    public List<UserRecord> allUsers() {
        return jdbc.query(
            "SELECT id, email, phone, full_name, password_hash, status FROM app.users ORDER BY created_at",
            MAPPER);
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    private String normalizePhone(String phone) {
        return phone == null ? "" : phone.replaceAll("[\\s()\\-]", "");
    }

    public record UserRecord(String id, String email, String phone, String fullName,
                             String passwordHash, String status) {

        /** Back-compat constructor for callers/tests that don't model status. */
        public UserRecord(String id, String email, String phone, String fullName, String passwordHash) {
            this(id, email, phone, fullName, passwordHash, "active");
        }
    }
}
