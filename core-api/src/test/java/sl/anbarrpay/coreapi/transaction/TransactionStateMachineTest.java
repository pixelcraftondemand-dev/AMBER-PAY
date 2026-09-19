package sl.anbarrpay.coreapi.transaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * State machine contract tests — docs/transaction-state-machine.md §1 and §7.
 * The failure-path guarantees are encoded in the guard set; these tests pin
 * them so a future edit cannot silently allow an illegal edge.
 */
class TransactionStateMachineTest {

    private final TransactionState.Machine machine = new TransactionState.Machine();

    @Test
    void happyTransferPathCompletes() {
        machine.transition("t1", TransactionState.CREATED, TransactionState.PENDING, "awaiting pin");
        machine.transition("t1", TransactionState.PENDING, TransactionState.PROCESSING, "posting");
        TransactionState.TransitionResult result = machine.transition(
            "t1", TransactionState.PROCESSING, TransactionState.COMPLETED, "journal posted");

        assertThat(result.state()).isEqualTo(TransactionState.COMPLETED);
        assertThat(machine.history("t1")).isPresent();
        assertThat(machine.history("t1").orElseThrow().events()).hasSize(3);
        assertThat(machine.history("t1").orElseThrow().current()).isEqualTo(TransactionState.COMPLETED);
    }

    @Test
    void timeoutNeverMapsToFailed() {
        // §4 rule 1: a timeout (lost response) lands on PENDING or UNKNOWN —
        // the FAILED transition from PROCESSING requires a DEFINITIVE failure.
        machine.transition("t2", TransactionState.CREATED, TransactionState.PENDING, "awaiting pin");
        machine.transition("t2", TransactionState.PENDING, TransactionState.PROCESSING, "posting");
        TransactionState.TransitionResult unknown = machine.transition(
            "t2", TransactionState.PROCESSING, TransactionState.UNKNOWN, "provider timeout");
        assertThat(unknown.state()).isEqualTo(TransactionState.UNKNOWN);

        // UNKNOWN is not a dead end: reconciliation resolves it, in either direction.
        assertThat(TransactionState.Machine.canTransition(TransactionState.UNKNOWN, TransactionState.COMPLETED)).isTrue();
        assertThat(TransactionState.Machine.canTransition(TransactionState.UNKNOWN, TransactionState.FAILED)).isTrue();
        assertThat(unknown.state().resolvedByReconciliation()).isTrue();
    }

    @Test
    void completedCannotGoBackToPendingOrFailed() {
        machine.transition("t3", TransactionState.CREATED, TransactionState.PENDING, "awaiting pin");
        machine.transition("t3", TransactionState.PENDING, TransactionState.PROCESSING, "posting");
        machine.transition("t3", TransactionState.PROCESSING, TransactionState.COMPLETED, "posted");

        assertThat(TransactionState.Machine.canTransition(TransactionState.COMPLETED, TransactionState.PENDING)).isFalse();
        assertThat(TransactionState.Machine.canTransition(TransactionState.COMPLETED, TransactionState.FAILED)).isFalse();
        assertThatThrownBy(() -> machine.transition(
            "t3", TransactionState.COMPLETED, TransactionState.FAILED, "nope"))
            .isInstanceOf(TransactionState.IllegalTransitionException.class);
    }

    @Test
    void completedOnlyLeadsToPostCompletionFinancialEvents() {
        // COMPLETED → REVERSED / REFUNDED / DISPUTED: new financial events,
        // never an edit of the original record (§6).
        assertThat(TransactionState.Machine.canTransition(TransactionState.COMPLETED, TransactionState.REVERSED)).isTrue();
        assertThat(TransactionState.Machine.canTransition(TransactionState.COMPLETED, TransactionState.REFUNDED)).isTrue();
        assertThat(TransactionState.Machine.canTransition(TransactionState.COMPLETED, TransactionState.DISPUTED)).isTrue();
        assertThat(TransactionState.Machine.canTransition(TransactionState.COMPLETED, TransactionState.PROCESSING)).isFalse();
    }

    @Test
    void disputedResolvesBackToCompleted() {
        machine.transition("t4", TransactionState.CREATED, TransactionState.PENDING, "awaiting pin");
        machine.transition("t4", TransactionState.PENDING, TransactionState.PROCESSING, "posting");
        machine.transition("t4", TransactionState.PROCESSING, TransactionState.COMPLETED, "posted");
        machine.transition("t4", TransactionState.COMPLETED, TransactionState.DISPUTED, "customer dispute");
        TransactionState.TransitionResult resolved = machine.transition(
            "t4", TransactionState.DISPUTED, TransactionState.COMPLETED, "resolved for customer");
        assertThat(resolved.state()).isEqualTo(TransactionState.COMPLETED);
    }

    @Test
    void failedCancelledExpiredAreTerminal() {
        assertThat(TransactionState.FAILED.terminal()).isTrue();
        assertThat(TransactionState.CANCELLED.terminal()).isTrue();
        assertThat(TransactionState.EXPIRED.terminal()).isTrue();
        assertThat(TransactionState.COMPLETED.terminal()).isTrue();
        assertThat(TransactionState.PENDING.terminal()).isFalse();
        assertThat(TransactionState.UNKNOWN.terminal()).isFalse();
    }

    @Test
    void historyPreservesFullTransitionTrail() {
        machine.transition("t5", TransactionState.CREATED, TransactionState.PENDING, "a");
        machine.transition("t5", TransactionState.PENDING, TransactionState.PROCESSING, "b");
        machine.transition("t5", TransactionState.PROCESSING, TransactionState.UNKNOWN, "c");
        machine.transition("t5", TransactionState.UNKNOWN, TransactionState.COMPLETED, "reconciled");

        TransactionState.TransactionHistory history = machine.history("t5").orElseThrow();
        assertThat(history.initialState()).isEqualTo(TransactionState.CREATED);
        assertThat(history.current()).isEqualTo(TransactionState.COMPLETED);
        assertThat(history.events()).extracting(TransactionState.TransitionEvent::reason)
            .containsExactly("a", "b", "c", "reconciled");
    }

    @Test
    void heldForReviewBlocksMoneyMovementThenResumes() {
        machine.transition("t6", TransactionState.CREATED, TransactionState.PENDING, "created");
        machine.transition("t6", TransactionState.PENDING, TransactionState.HELD_FOR_REVIEW, "fraud hold");
        // No money moves while held; resolution returns to PENDING to re-run gates.
        TransactionState.TransitionResult resumed = machine.transition(
            "t6", TransactionState.HELD_FOR_REVIEW, TransactionState.PENDING, "case closed");
        assertThat(resumed.state()).isEqualTo(TransactionState.PENDING);
        assertThat(TransactionState.Machine.canTransition(TransactionState.HELD_FOR_REVIEW, TransactionState.COMPLETED)).isFalse();
    }
}
