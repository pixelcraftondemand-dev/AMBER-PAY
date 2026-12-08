package sl.anbarrpay.coreapi.auth;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/** Process-memory {@link AuthState} for unit tests. Never used by the running service. */
public final class InMemoryAuthState implements AuthState {

    private final Map<String, Map<String, Slot>> namespaces = new ConcurrentHashMap<>();

    private record Slot(String owner, Object value, Instant expiresAt) {
        boolean expired() {
            return expiresAt != null && Instant.now().isAfter(expiresAt);
        }
    }

    @Override
    public <V> Entries<V> entries(String namespace, Class<V> type) {
        Map<String, Slot> slots = namespaces.computeIfAbsent(namespace, ignored -> new ConcurrentHashMap<>());
        return new Entries<>() {
            @Override
            public Optional<V> get(String key) {
                Slot slot = slots.get(key);
                if (slot == null || slot.expired()) return Optional.empty();
                return Optional.of(type.cast(slot.value()));
            }

            @Override
            public void put(String key, String owner, V value, Instant expiresAt) {
                slots.put(key, new Slot(owner, value, expiresAt));
            }

            @Override
            public Optional<V> take(String key) {
                Slot slot = slots.remove(key);
                if (slot == null || slot.expired()) return Optional.empty();
                return Optional.of(type.cast(slot.value()));
            }

            @Override
            public void removeByOwner(String owner) {
                slots.values().removeIf(slot -> owner.equals(slot.owner()));
            }

            @Override
            public V update(String key, String owner, Instant expiresAt, UnaryOperator<V> change) {
                Slot result = slots.compute(key, (k, current) -> {
                    V before = current == null || current.expired() ? null : type.cast(current.value());
                    V after = change.apply(before);
                    return after == null ? null : new Slot(owner, after, expiresAt);
                });
                return result == null ? null : type.cast(result.value());
            }
        };
    }
}
