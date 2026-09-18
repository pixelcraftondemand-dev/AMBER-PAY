package sl.anbarrpay.coreapi.auth;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AuthUserStore {

    private static final int MIN_PASSWORD_LENGTH = 12;

    private final Map<String, UserRecord> usersByEmail = new ConcurrentHashMap<>();
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @PostConstruct
    public void seedDefaults() {
        register("user@example.com", "+23230000001", "Demo User", "secret-seed-demo-pass");
    }

    public UserRecord register(String email, String phone, String fullName, String rawPassword) {
        if (rawPassword == null || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        String normalizedEmail = normalizeEmail(email);
        UserRecord candidate = new UserRecord(
            UUID.randomUUID().toString(),
            normalizedEmail,
            phone,
            fullName,
            passwordEncoder.encode(rawPassword)
        );
        // putIfAbsent makes the uniqueness check and insert atomic; a second
        // concurrent register for the same email deterministically loses.
        UserRecord existing = usersByEmail.putIfAbsent(normalizedEmail, candidate);
        if (existing != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "User already exists.");
        }
        return candidate;
    }

    public Optional<UserRecord> findByEmail(String email) {
        return Optional.ofNullable(usersByEmail.get(normalizeEmail(email)));
    }

    public Optional<UserRecord> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return usersByEmail.values().stream()
            .filter(user -> user.id().equals(id))
            .findFirst();
    }

    public Optional<UserRecord> findByEmailOrPhone(String emailOrPhone) {
        if (emailOrPhone == null || emailOrPhone.isBlank()) {
            return Optional.empty();
        }
        String normalized = emailOrPhone.trim();
        return usersByEmail.values().stream()
            .filter(user -> user.email().equalsIgnoreCase(normalized) || user.phone().equalsIgnoreCase(normalized))
            .findFirst();
    }

    public List<UserRecord> allUsers() {
        return List.copyOf(usersByEmail.values());
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    public record UserRecord(String id, String email, String phone, String fullName, String passwordHash) {}
}
