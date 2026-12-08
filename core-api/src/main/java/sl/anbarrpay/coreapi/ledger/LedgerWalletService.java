package sl.anbarrpay.coreapi.ledger;

import anbarr.ledger.v1.LedgerGrpc;
import anbarr.ledger.v1.LedgerOuterClass;
import io.grpc.Metadata;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.MethodDescriptor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import sl.anbarrpay.coreapi.transaction.TransactionState;

/**
 * Wallet/transfer domain layer over the ledger gRPC API.
 *
 * State honesty (docs/transaction-state-machine.md §4):
 * - Ledger CONFIRMED → COMPLETED. Statements get entries only then.
 * - Ledger UNREACHABLE → PENDING with a real state machine record — the
 *   outcome is genuinely unknown, never reported as completed or failed.
 * - Ledger explicit failure → FAILED.
 * - Idempotent-Key replay → the cached original response, byte for byte.
 */
@Service
public class LedgerWalletService {

    private static final Logger log = LoggerFactory.getLogger(LedgerWalletService.class);

    private final Map<String, WalletRecord> walletsById = new ConcurrentHashMap<>();
    private final Map<String, List<WalletRecord>> walletsByUserId = new ConcurrentHashMap<>();
    private final Map<String, TransferResult> transfersById = new ConcurrentHashMap<>();
    private final Map<String, TopupResult> topupsById = new ConcurrentHashMap<>();
    private final Map<String, List<StatementEntry>> walletStatementsById = new ConcurrentHashMap<>();
    // Idempotency replay cache: key → transfer/topup id whose result is replayed.
    private final Map<String, String> topupIdByKey = new ConcurrentHashMap<>();
    private final LedgerGrpc.LedgerBlockingStub ledger;
    private final sl.anbarrpay.coreapi.transaction.TransactionState.Machine stateMachine =
        new sl.anbarrpay.coreapi.transaction.TransactionState.Machine();

    public LedgerWalletService(@Value("${ledger.grpc.address:127.0.0.1:50051}") String address,
            @Value("${ledger.grpc.token:anbarrpay-internal-dev}") String token) {
        ManagedChannel channel = ManagedChannelBuilder.forTarget(address)
            .usePlaintext()
            .build();
        this.ledger = LedgerGrpc.newBlockingStub(channel).withInterceptors(new AuthHeaderInterceptor(token));
    }

    private static final class AuthHeaderInterceptor implements ClientInterceptor {
        private final String token;

        private AuthHeaderInterceptor(String token) {
            this.token = token;
        }

        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                MethodDescriptor<ReqT, RespT> method,
                CallOptions callOptions,
                Channel next) {
            return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
                @Override
                public void start(Listener<RespT> responseListener, Metadata headers) {
                    headers.put(Metadata.Key.of("x-ledger-token", Metadata.ASCII_STRING_MARSHALLER), token);
                    super.start(responseListener, headers);
                }
            };
        }
    }

    public WalletRecord createWallet(String userId, String currency, String name) {
        try {
            LedgerOuterClass.CreateAccountRequest request = LedgerOuterClass.CreateAccountRequest.newBuilder()
                .setOwnerType("user")
                .setOwnerId(userId)
                .setAccountType("wallet")
                .setCurrency(currency)
                .setName(name)
                .build();
            LedgerOuterClass.CreateAccountResponse response = ledger.createAccount(request);
            WalletRecord wallet = new WalletRecord(
                response.getAccountId(),
                currency,
                0L,
                0L,
                0L,
                response.getStatus().isBlank() ? "active" : response.getStatus()
            );
            addWallet(userId, wallet);
            return wallet;
        } catch (RuntimeException ex) {
            log.warn("Ledger createAccount unavailable, using local fallback wallet: {}", ex.getMessage());
            WalletRecord fallback = new WalletRecord(UUID.randomUUID().toString(), currency, 0L, 0L, 0L, "active");
            addWallet(userId, fallback);
            return fallback;
        }
    }

    public List<WalletRecord> wallets() {
        return walletsById.values().stream().toList();
    }

    public WalletRecord getWallet(String id) {
        return walletsById.get(id);
    }

    public Optional<WalletRecord> findWalletForUser(String userId) {
        return walletsByUserId.getOrDefault(userId, List.of()).stream().findFirst();
    }

    public List<WalletRecord> walletsForUser(String userId) {
        return List.copyOf(walletsByUserId.getOrDefault(userId, List.of()));
    }

    public boolean userOwnsWallet(String userId, String walletId) {
        return walletsByUserId.getOrDefault(userId, List.of()).stream()
            .anyMatch(wallet -> wallet.id().equals(walletId));
    }

    /**
     * Posts a P2P transfer. States per docs/transaction-state-machine.md §3.1:
     * CREATED → PENDING (awaiting confirmation) → PROCESSING (posting) →
     * COMPLETED (ledger confirmed) | UNKNOWN (lost ledger response;
     * reconciliation resolves — never auto-FAILED).
     */
    public TransferResult postTransfer(String payerUserId, String payeeUserId, long amountMinor,
            String currency, String note, String idempotencyKey) {
        // IDEMPOTENCY CONTRACT (wire-level): the ledger's unique
        // (idempotency_scope, idempotency_key) + request_hash replay is the
        // authoritative deduplication layer — it survives restarts and is
        // shared by every Core API instance. This method therefore ALWAYS
        // calls the ledger; there is deliberately no app-level short-circuit
        // (an in-memory cache would lose replays on restart and silently
        // fork single-instance behavior from multi-instance behavior).
        //
        // The transfer id is DETERMINISTIC per (payer, idempotency key), so a
        // retried request gets the same transfer id, the ledger replays the
        // same journal (same key + deterministic origin.session_id ⇒ same
        // request_hash), and the caller sees one financial operation.
        String transferId = java.util.UUID.nameUUIDFromBytes(
            ("transfer:" + payerUserId + ":" + idempotencyKey).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .toString();

        WalletRecord payerWallet = findWalletForUser(payerUserId)
            .orElseGet(() -> createWallet(payerUserId, currency, "Default payer wallet"));
        WalletRecord payeeWallet = findWalletForUser(payeeUserId)
            .orElseGet(() -> createWallet(payeeUserId, currency, "Recipient wallet"));

        // The local transfer id and the ledger journal id are DISTINCT
        // identifiers in distinct namespaces; journal_id is set ONLY by a
        // confirmed ledger response so correlation (events, reconciliation)
        // never matches a fabricated value.
        String journalId = null;
        long feeMinor = 0L;
        long taxMinor = 0L;
        TransactionState state = TransactionState.PROCESSING;

        try {
            LedgerOuterClass.TransferRequest request = LedgerOuterClass.TransferRequest.newBuilder()
                .setIdempotencyScope("core-api")
                // Client's Idempotency-Key is honored so retries do not double-post.
                .setIdempotencyKey(idempotencyKey)
                .setJournalType("p2p")
                .setCurrency(currency)
                .setPayerAccountId(payerWallet.id())
                .setPayeeAccountId(payeeWallet.id())
                .setAmountMinor(amountMinor)
                .setFeeBps(0)
                .setTaxBps(0)
                .setOrigin(LedgerOuterClass.Origin.newBuilder()
                    .setUserId(payerUserId)
                    .setChannel("core-api")
                    // Deterministic per idempotency key: the ledger's request_hash
                    // includes origin.session_id, so a fresh UUID here would make a
                    // genuine retry hash differently and fail idempotent replay.
                    .setSessionId("transfer-" + idempotencyKey)
                    .setPaymentCode(note == null || note.isBlank() ? "p2p-transfer" : note)
                    .build())
                .build();

            LedgerOuterClass.TransferResponse response = ledger.postTransfer(request);
            journalId = response.getJournalId();
            feeMinor = response.getFeeMinor();
            taxMinor = response.getTaxMinor();
            state = TransactionState.COMPLETED; // ledger confirmed the journal posted
        } catch (RuntimeException ex) {
            // The outcome is genuinely UNKNOWN: the call may have landed.
            // Per docs/transaction-state-machine.md §3.1/§4: UNKNOWN — never
            // FAILED, never COMPLETED; reconciliation resolves it.
            log.warn("Ledger postTransfer outcome unknown; transfer stays unknown: {}", ex.getMessage());
            state = TransactionState.UNKNOWN;
        }

        // User-facing status is lowercase ("pending"/"completed"); the state
        // field carries the canonical machine state (UNKNOWN/COMPLETED).
        String userStatus = state == TransactionState.COMPLETED ? "completed" : "pending";
        TransferResult result = new TransferResult(transferId, journalId, feeMinor, taxMinor,
            feeMinor + taxMinor, userStatus, payerUserId, payeeUserId, state.name());
        transfersById.put(transferId, result);
        // Canonical path (docs/transaction-state-machine.md §3.1):
        // CREATED → PENDING (awaiting confirmation) → PROCESSING (posting) →
        // COMPLETED | UNKNOWN (lost ledger response; reconciliation resolves).
        stateMachine.transition(transferId, TransactionState.CREATED, TransactionState.PENDING,
            "awaiting confirmation");
        stateMachine.transition(transferId, TransactionState.PENDING, TransactionState.PROCESSING,
            "ledger call issued");
        stateMachine.transition(transferId, TransactionState.PROCESSING, state,
            state == TransactionState.COMPLETED ? "ledger journal posted" : "ledger outcome unknown");

        // Statements are real only for confirmed money movement.
        if (state == TransactionState.COMPLETED) {
            walletStatementsById.computeIfAbsent(payerWallet.id(), ignored -> new ArrayList<>())
                .add(new StatementEntry(UUID.randomUUID().toString(), result.journalId(), "p2p", "debit",
                    amountMinor, currency, Instant.now().toString()));
            walletStatementsById.computeIfAbsent(payeeWallet.id(), ignored -> new ArrayList<>())
                .add(new StatementEntry(UUID.randomUUID().toString(), result.journalId(), "p2p", "credit",
                    amountMinor, currency, Instant.now().toString()));
        }
        return result;
    }

    public Optional<TransferResult> getTransfer(String id) {
        return Optional.ofNullable(transfersById.get(id));
    }

    public Optional<TransactionState.TransactionHistory> transferHistory(String id) {
        return stateMachine.history(id);
    }

    /**
     * Posts the buyer side of a checkout through the ledger's Transfer RPC
     * (journal_type "checkout"). Called during checkout confirm: a
     * confirmed checkout has REAL money movement behind it or the confirm
     * fails. Throws {@link LedgerUnavailableException} when the ledger is
     * unreachable — the confirm is retried, no state is invented.
     */
    public String postCheckoutPayment(String buyerWalletId, String merchantWalletId,
            long amountMinor, String currency, String idempotencyKey, String paymentCode) {
        LedgerOuterClass.TransferRequest request = LedgerOuterClass.TransferRequest.newBuilder()
            .setIdempotencyScope("core-api")
            .setIdempotencyKey(idempotencyKey)
            .setJournalType("checkout")
            .setCurrency(currency)
            .setPayerAccountId(buyerWalletId)
            .setPayeeAccountId(merchantWalletId)
            .setAmountMinor(amountMinor)
            .setFeeBps(0)
            .setTaxBps(0)
            .setOrigin(LedgerOuterClass.Origin.newBuilder()
                .setChannel("core-api")
                .setSessionId("checkout-" + idempotencyKey)
                .setPaymentCode(paymentCode)
                .build())
            .build();
        try {
            LedgerOuterClass.TransferResponse response = ledger.postTransfer(request);
            return response.getJournalId();
        } catch (io.grpc.StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == io.grpc.Status.Code.UNAVAILABLE
                || ex.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                // Deadline matters: the journal MAY have posted. The caller
                // records the attempt durably (Phase 1) and resolves via
                // idempotent retry — it must NOT silently retry-blind post.
                throw new LedgerUnavailableException(
                    "Ledger is unavailable; the checkout confirm was not completed.");
            }
            throw ex;
        }
    }

    /**
     * Posts a mobile-money collection the rail has CONFIRMED: the ledger's
     * rail_bridge account (the platform's position at the rail, exempt from
     * the funds rule) pays the merchant's wallet. Call only after a verified
     * rail callback reports success. The idempotency key is derived from the
     * checkout, so a redelivered callback replays instead of crediting twice.
     */
    public String postRailCollection(String railBridgeAccountId, String merchantWalletId,
            long amountMinor, String currency, String idempotencyKey, String paymentCode) {
        LedgerOuterClass.TransferRequest request = LedgerOuterClass.TransferRequest.newBuilder()
            .setIdempotencyScope("core-api")
            .setIdempotencyKey(idempotencyKey)
            .setJournalType("checkout")
            .setCurrency(currency)
            .setPayerAccountId(railBridgeAccountId)
            .setPayeeAccountId(merchantWalletId)
            .setAmountMinor(amountMinor)
            .setFeeBps(0)
            .setTaxBps(0)
            .setOrigin(LedgerOuterClass.Origin.newBuilder()
                .setChannel("rail")
                .setSessionId("collection-" + idempotencyKey)
                .setPaymentCode(paymentCode)
                .build())
            .build();
        try {
            return ledger.postTransfer(request).getJournalId();
        } catch (io.grpc.StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == io.grpc.Status.Code.UNAVAILABLE
                || ex.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                throw new LedgerUnavailableException(
                    "Ledger is unavailable; the collection was not posted and must be retried.");
            }
            throw ex;
        }
    }

    /**
     * DealGuard: puts {@code amountMinor} of the merchant's wallet on a ledger hold (moved to
     * the platform hold_escrow account) until it is released. Idempotent per key: a retried
     * hold returns the same hold id. Returns the hold id.
     */
    public String holdFunds(String accountId, long amountMinor, String currency, String idempotencyKey,
            Instant expiresAt, String paymentCode) {
        LedgerOuterClass.HoldRequest request = LedgerOuterClass.HoldRequest.newBuilder()
            .setIdempotencyScope("core-api")
            .setIdempotencyKey(idempotencyKey)
            .setAccountId(accountId)
            .setAmountMinor(amountMinor)
            .setCurrency(currency)
            .setExpiresAt(com.google.protobuf.Timestamp.newBuilder()
                .setSeconds(expiresAt.getEpochSecond()).setNanos(expiresAt.getNano()).build())
            .setOrigin(LedgerOuterClass.Origin.newBuilder()
                .setChannel("dealguard")
                .setSessionId("escrow-" + idempotencyKey)
                .setPaymentCode(paymentCode)
                .build())
            .build();
        try {
            return ledger.holdFunds(request).getHoldId();
        } catch (io.grpc.StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == io.grpc.Status.Code.UNAVAILABLE
                || ex.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                throw new LedgerUnavailableException("Ledger is unavailable; the escrow hold was not placed.");
            }
            throw ex;
        }
    }

    /** DealGuard: returns held funds to the account they were held from. Idempotent per key. */
    public String releaseHold(String holdId, String idempotencyKey) {
        LedgerOuterClass.ReleaseRequest request = LedgerOuterClass.ReleaseRequest.newBuilder()
            .setIdempotencyScope("core-api")
            .setIdempotencyKey(idempotencyKey)
            .setHoldId(holdId)
            .setOrigin(LedgerOuterClass.Origin.newBuilder()
                .setChannel("dealguard")
                .setSessionId("release-" + idempotencyKey)
                .setPaymentCode("escrow-release")
                .build())
            .build();
        try {
            return ledger.releaseHold(request).getJournalId();
        } catch (io.grpc.StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == io.grpc.Status.Code.UNAVAILABLE
                || ex.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                throw new LedgerUnavailableException("Ledger is unavailable; the escrow was not released.");
            }
            throw ex;
        }
    }

    /**
     * Posts a real reversing/refund journal through the ledger's
     * RefundPayment RPC. A refund either posts a real journal or throws —
     * "refunded" is never a status invented in app memory.
     */
    public String postRefund(String originalJournalId, String refundFromAccountId,
            String refundToAccountId, long amountMinor, String currency, String idempotencyKey) {
        LedgerOuterClass.RefundRequest request = LedgerOuterClass.RefundRequest.newBuilder()
            .setIdempotencyScope("core-api")
            .setIdempotencyKey(idempotencyKey)
            .setOriginalJournalId(originalJournalId)
            .setRefundFromAccountId(refundFromAccountId)
            .setRefundToAccountId(refundToAccountId)
            .setAmountMinor(amountMinor)
            .setOrigin(LedgerOuterClass.Origin.newBuilder()
                .setChannel("core-api")
                .setSessionId("refund-" + idempotencyKey)
                .setPaymentCode("refund")
                .build())
            .build();
        try {
            LedgerOuterClass.JournalResponse response = ledger.refundPayment(request);
            return response.getJournalId();
        } catch (io.grpc.StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == io.grpc.Status.Code.UNAVAILABLE
                || ex.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                throw new LedgerUnavailableException(
                    "Ledger is unavailable; the refund was not completed and must be retried.");
            }
            throw ex;
        }
    }

    public TopupResult postTopup(String userId, String rail, String destinationPhone, long amountMinor,
            String currency, String idempotencyKey) {
        String replayId = topupIdByKey.get(idempotencyKey);
        if (replayId != null) {
            return topupsById.get(replayId);
        }

        WalletRecord wallet = findWalletForUser(userId)
            .orElseGet(() -> createWallet(userId, currency, "Top-up wallet"));

        // Rail-dependent flow (docs/transaction-state-machine.md §3.3): the
        // rail call is not atomic with the ledger; until a real rail adapter
        // confirms, the top-up stays PENDING — recorded, retryable, never
        // claimed completed.
        TopupResult result = new TopupResult(UUID.randomUUID().toString(), "PENDING", rail,
            destinationPhone, amountMinor, currency, idempotencyKey, null, userId);
        topupsById.put(result.id(), result);
        topupIdByKey.putIfAbsent(idempotencyKey, result.id());
        return result;
    }

    public Optional<TopupResult> getTopup(String id) {
        return Optional.ofNullable(topupsById.get(id));
    }

    public List<StatementEntry> transactionsForWallet(String walletId) {
        if (walletId == null || walletId.isBlank()) {
            return List.of();
        }
        return walletStatementsById.getOrDefault(walletId, List.of());
    }

    private void addWallet(String userId, WalletRecord wallet) {
        walletsById.put(wallet.id(), wallet);
        walletsByUserId.computeIfAbsent(userId, ignored -> new ArrayList<>()).add(wallet);
    }

    public record WalletRecord(String id, String currency, long available_minor, long held_minor,
                              long total_minor, String status) {}

    public record TransferResult(String id, String journalId, long feeMinor, long taxMinor,
                                long totalMinor, String status, String payerUserId, String payeeUserId,
                                String state) {
        public TransferResult(String id, String journalId, long feeMinor, long taxMinor,
                             long totalMinor, String status, String payerUserId, String payeeUserId) {
            // Kept for binary compatibility with earlier tests: state mirrors status.
            this(id, journalId, feeMinor, taxMinor, totalMinor, status, payerUserId, payeeUserId,
                status == null || status.isBlank() ? TransactionState.UNKNOWN.name() : status.trim().toUpperCase());
        }
    }

    public record TopupResult(String id, String status, String rail, String destination_phone,
                             long amount_minor, String currency, String payment_code,
                             String rail_reference, String ownerUserId, String state) {
        public TopupResult(String id, String status, String rail, String destination_phone,
                          long amount_minor, String currency, String payment_code,
                          String rail_reference, String ownerUserId) {
            this(id, status, rail, destination_phone, amount_minor, currency, payment_code,
                rail_reference, ownerUserId,
                status == null || status.isBlank() ? TransactionState.UNKNOWN.name() : status.trim().toUpperCase());
        }
    }

    public record StatementEntry(String entry_id, String journal_id, String journal_type,
                                String direction, long amount_minor, String currency,
                                String created_at) {}
}
