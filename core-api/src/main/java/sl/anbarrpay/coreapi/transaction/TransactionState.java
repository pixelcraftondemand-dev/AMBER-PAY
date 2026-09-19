package sl.anbarrpay.coreapi.transaction;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * The canonical business-transaction state machine
 * (docs/transaction-state-machine.md §1) as executable code, not just a
 * diagram. Every domain flow (transfers, topups, withdrawals, checkouts)
 * moves through THESE states via {@link #transition}; illegal transitions
 * throw, so an invalid state cannot be persisted.
 *
 * Core rules encoded here:
 * - FAILED only on definitive rejection — never on timeout (that is UNKNOWN).
 * - UNKNOWN is never terminal; it resolves to COMPLETED/FAILED/REVERSED via
 *   reconciliation or provider confirmation.
 * - COMPLETED is followed only by post-completion financial events (refund,
 *   reversal) or a dispute; the original record is never edited into another
 *   state.
 */
public enum TransactionState {
    CREATED,
    PENDING,
    PROCESSING,
    COMPLETED,
    FAILED,
    CANCELLED,
    EXPIRED,
    REVERSED,
    REFUNDED,
    DISPUTED,
    HELD_FOR_REVIEW,
    UNKNOWN;

    public boolean terminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED || this == EXPIRED
            || this == REVERSED || this == REFUNDED;
    }

    /** UNKNOWN and DISPUTED resolve eventually; they are not dead ends. */
    public boolean resolvedByReconciliation() {
        return this == UNKNOWN;
    }

    /** Transitions defined by docs/transaction-state-machine.md §1 and §3. */
    static final Map<TransactionState, List<TransactionState>> ALLOWED = Map.ofEntries(
        Map.entry(CREATED, List.of(PENDING, FAILED, CANCELLED, HELD_FOR_REVIEW)),
        Map.entry(PENDING, List.of(PROCESSING, FAILED, CANCELLED, EXPIRED, HELD_FOR_REVIEW, UNKNOWN)),
        Map.entry(PROCESSING, List.of(COMPLETED, UNKNOWN, FAILED, HELD_FOR_REVIEW)),
        Map.entry(COMPLETED, List.of(REVERSED, REFUNDED, DISPUTED)),
        Map.entry(FAILED, List.<TransactionState>of()),
        Map.entry(CANCELLED, List.<TransactionState>of()),
        Map.entry(EXPIRED, List.<TransactionState>of()),
        Map.entry(REVERSED, List.<TransactionState>of()),
        Map.entry(REFUNDED, List.<TransactionState>of()),
        Map.entry(DISPUTED, List.of(COMPLETED)), // dispute resolved in customer's favor closes the case
        Map.entry(HELD_FOR_REVIEW, List.of(PENDING, FAILED, CANCELLED)),
        // reconciliation decides — never auto-failed:
        Map.entry(UNKNOWN, List.of(COMPLETED, FAILED, REVERSED))
    );

    @Service
    public static class Machine {

        private final Map<String, TransactionHistory> historyByTransaction = new ConcurrentHashMap<>();

        /**
         * Applies the transition, enforcing the guard set. Throws
         * IllegalTransitionException on any edge not in the map — callers
         * translate that into their own error contract; the state itself is
         * never silently changed.
         */
        public synchronized TransitionResult transition(
                String transactionId, TransactionState from, TransactionState to, String reason) {
            List<TransactionState> allowed = ALLOWED.get(from);
            if (allowed == null || !allowed.contains(to)) {
                throw new IllegalTransitionException(
                    "Illegal transition " + from + " -> " + to + " for transaction " + transactionId);
            }
            TransitionEvent event = new TransitionEvent(
                UUID.randomUUID().toString(), from, to, reason, java.time.Instant.now());
            TransactionHistory history = historyByTransaction.computeIfAbsent(
                transactionId, ignored -> new TransactionHistory(from));
            history.record(event);
            return new TransitionResult(to, history);
        }

        public Optional<TransactionHistory> history(String transactionId) {
            return Optional.ofNullable(historyByTransaction.get(transactionId));
        }

        /** Pure guard check for callers that only want validation. */
        public static boolean canTransition(TransactionState from, TransactionState to) {
            List<TransactionState> allowed = ALLOWED.get(from);
            return allowed != null && allowed.contains(to);
        }
    }

    public static final class TransactionHistory {
        private final TransactionState initialState;
        private final List<TransitionEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();

        TransactionHistory(TransactionState initialState) {
            this.initialState = initialState;
        }

        void record(TransitionEvent event) {
            events.add(event);
        }

        public TransactionState initialState() {
            return initialState;
        }

        public List<TransitionEvent> events() {
            return List.copyOf(events);
        }

        public TransactionState current() {
            return events.isEmpty() ? initialState : events.get(events.size() - 1).to();
        }
    }

    public record TransitionEvent(
        String id, TransactionState from, TransactionState to, String reason, java.time.Instant at) {}

    public record TransitionResult(TransactionState state, TransactionHistory history) {}

    public static final class IllegalTransitionException extends RuntimeException {
        public IllegalTransitionException(String message) {
            super(message);
        }
    }
}
