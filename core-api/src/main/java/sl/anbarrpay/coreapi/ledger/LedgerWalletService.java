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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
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
    // Idempotency replay cache: key → transfer/topup id whose result is replayed.
    private final Map<String, String> topupIdByKey = new ConcurrentHashMap<>();
    private final LedgerGrpc.LedgerBlockingStub ledger;
    /**
     * Durable links (app.wallets, app.transfers). Absent only in plain unit tests, where the
     * maps above stand in. Balances and statements always come from the ledger itself.
     */
    private JdbcTemplate jdbc;

    @Autowired(required = false)
    public void setJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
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

    /**
     * Returns the user's ledger wallet in {@code currency}, creating it if needed. The ledger's
     * CreateAccount is idempotent per (owner, type, currency), so calling this again, even after
     * a restart that lost every cache, returns the SAME account and never strands a balance.
     * When the ledger cannot be reached this throws: a wallet that exists only in Core API memory
     * would accept no money and hide the real one.
     */
    public WalletRecord createWallet(String userId, String currency, String name) {
        LedgerOuterClass.CreateAccountResponse response;
        try {
            response = ledger.createAccount(LedgerOuterClass.CreateAccountRequest.newBuilder()
                .setOwnerType("user")
                .setOwnerId(userId)
                .setAccountType("wallet")
                .setCurrency(currency)
                .setName(name == null ? "" : name)
                .build());
        } catch (RuntimeException ex) {
            log.warn("Ledger createAccount failed for user {}: {}", userId, ex.getMessage());
            throw new LedgerUnavailableException("Ledger is unavailable; the wallet could not be opened. Try again.");
        }
        WalletRecord wallet = new WalletRecord(response.getAccountId(), currency, 0L, 0L, 0L,
            response.getStatus().isBlank() ? "active" : response.getStatus());
        remember(userId, wallet, name);
        return wallet;
    }

    public List<WalletRecord> wallets() {
        return walletsById.values().stream().toList();
    }

    /** The wallet with its live balance from the ledger. Callers check ownership first. */
    public WalletRecord getWallet(String id) {
        String currency = jdbc == null
            ? Optional.ofNullable(walletsById.get(id)).map(WalletRecord::currency).orElse("SLE")
            : jdbc.query("SELECT currency FROM app.wallets WHERE account_id = CAST(? AS uuid)",
                (rs, i) -> rs.getString(1).trim(), id).stream().findFirst().orElse("SLE");
        return balance(id, currency);
    }

    /** The user's first wallet (its id only; no ledger call). Empty if the user has none yet. */
    public Optional<WalletRecord> findWalletForUser(String userId) {
        return mappedWallets(userId).stream().findFirst();
    }

    /** Every wallet of the user, each with its live balance from the ledger. */
    public List<WalletRecord> walletsForUser(String userId) {
        return mappedWallets(userId).stream().map(w -> balance(w.id(), w.currency())).toList();
    }

    public boolean userOwnsWallet(String userId, String walletId) {
        return mappedWallets(userId).stream().anyMatch(wallet -> wallet.id().equals(walletId));
    }

    /** Live balance of one ledger account. Throws when the ledger cannot answer: never a made-up 0. */
    public WalletRecord balance(String accountId, String currency) {
        try {
            LedgerOuterClass.AccountResponse account = ledger.getAccount(
                LedgerOuterClass.AccountRequest.newBuilder().setAccountId(accountId).build());
            return new WalletRecord(accountId,
                account.getCurrency().isBlank() ? currency : account.getCurrency(),
                account.getAvailableMinor(), account.getHeldMinor(), account.getTotalMinor(), "active");
        } catch (RuntimeException ex) {
            log.warn("Ledger getAccount failed for {}: {}", accountId, ex.getMessage());
            throw new LedgerUnavailableException("Ledger is unavailable; balances cannot be shown right now.");
        }
    }

    /** One page of a wallet statement, newest first, straight from the ledger's entries. */
    public StatementPage statement(String walletId, int limit, String pageToken) {
        try {
            LedgerOuterClass.ListResponse response = ledger.listEntries(LedgerOuterClass.ListRequest.newBuilder()
                .setAccountId(walletId)
                .setLimit(limit)
                .setPageToken(pageToken == null ? "" : pageToken)
                .build());
            List<StatementEntry> entries = response.getEntriesList().stream()
                .map(e -> new StatementEntry(e.getEntryId(), e.getJournalId(), e.getJournalType(), e.getDirection(),
                    e.getAmountMinor(), e.getCurrency(),
                    Instant.ofEpochSecond(e.getCreatedAt().getSeconds(), e.getCreatedAt().getNanos()).toString()))
                .toList();
            return new StatementPage(entries, response.getNextPageToken());
        } catch (io.grpc.StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == io.grpc.Status.Code.INVALID_ARGUMENT) {
                throw new IllegalArgumentException("Invalid page cursor.");
            }
            log.warn("Ledger listEntries failed for {}: {}", walletId, ex.getMessage());
            throw new LedgerUnavailableException("Ledger is unavailable; activity cannot be shown right now.");
        }
    }

    public record StatementPage(List<StatementEntry> entries, String nextPageToken) {}

    private List<WalletRecord> mappedWallets(String userId) {
        if (jdbc == null) {
            return List.copyOf(walletsByUserId.getOrDefault(userId, List.of()));
        }
        if (!isUuid(userId)) return List.of();
        return jdbc.query("""
            SELECT account_id::text, currency FROM app.wallets WHERE user_id = CAST(? AS uuid) ORDER BY created_at
            """, (rs, i) -> new WalletRecord(rs.getString(1), rs.getString(2).trim(), 0L, 0L, 0L, "active"), userId);
    }

    private void remember(String userId, WalletRecord wallet, String name) {
        if (jdbc != null && isUuid(userId) && isUuid(wallet.id())) {
            jdbc.update("""
                INSERT INTO app.wallets (account_id, user_id, currency, name)
                VALUES (CAST(? AS uuid), CAST(? AS uuid), ?, ?)
                ON CONFLICT DO NOTHING
                """, wallet.id(), userId, wallet.currency(), name);
            return;
        }
        if (walletsByUserId.getOrDefault(userId, List.of()).stream().noneMatch(w -> w.id().equals(wallet.id()))) {
            addWallet(userId, wallet);
        }
    }

    private static boolean isUuid(String value) {
        if (value == null) return false;
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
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
        persistTransfer(result, amountMinor, currency, note, idempotencyKey);
        // Canonical path (docs/transaction-state-machine.md §3.1):
        // CREATED → PENDING (awaiting confirmation) → PROCESSING (posting) →
        // COMPLETED | UNKNOWN (lost ledger response; reconciliation resolves).
        stateMachine.transition(transferId, TransactionState.CREATED, TransactionState.PENDING,
            "awaiting confirmation");
        stateMachine.transition(transferId, TransactionState.PENDING, TransactionState.PROCESSING,
            "ledger call issued");
        stateMachine.transition(transferId, TransactionState.PROCESSING, state,
            state == TransactionState.COMPLETED ? "ledger journal posted" : "ledger outcome unknown");

        // Statements come from the ledger's own entries (statement()), so nothing is kept here.
        return result;
    }

    public Optional<TransferResult> getTransfer(String id) {
        TransferResult cached = transfersById.get(id);
        if (cached != null || jdbc == null || !isUuid(id)) {
            return Optional.ofNullable(cached);
        }
        return jdbc.query("""
            SELECT id::text, journal_id, fee_minor, tax_minor, status, sender_id::text, recipient_id::text, state
              FROM app.transfers WHERE id = CAST(? AS uuid)
            """, (rs, i) -> new TransferResult(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(3) + rs.getLong(4), "posted".equals(rs.getString(5)) ? "completed" : "pending",
                rs.getString(6), rs.getString(7), rs.getString(8)), id).stream().findFirst();
    }

    /** Keeps the transfer across restarts. A failure here never undoes money the ledger moved. */
    private void persistTransfer(TransferResult result, long amountMinor, String currency, String note,
            String idempotencyKey) {
        if (jdbc == null || !isUuid(result.payerUserId()) || !isUuid(result.payeeUserId())) return;
        try {
            jdbc.update("""
                INSERT INTO app.transfers (id, sender_id, recipient_id, amount_minor, currency, status, journal_id,
                                           idempotency_key, fee_minor, tax_minor, note, state)
                VALUES (CAST(? AS uuid), CAST(? AS uuid), CAST(? AS uuid), ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET status = EXCLUDED.status, journal_id = EXCLUDED.journal_id,
                    fee_minor = EXCLUDED.fee_minor, tax_minor = EXCLUDED.tax_minor, state = EXCLUDED.state
                 WHERE app.transfers.status <> 'posted'
                """, result.id(), result.payerUserId(), result.payeeUserId(), amountMinor, currency,
                "completed".equals(result.status()) ? "posted" : "pending", result.journalId(), idempotencyKey,
                result.feeMinor(), result.taxMinor(), note, result.state());
        } catch (DataAccessException ex) {
            log.error("[transfers] could not record transfer {}: {}", result.id(), ex.getMessage());
        }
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

    /**
     * The ledger account an agent's cash comes from and goes to (owner_type agent, type float).
     * Idempotent in the ledger, like wallets. The agent id is mapped to a stable UUID.
     */
    public String agentFloatAccount(String agentId, String currency) {
        String ownerId = UUID.nameUUIDFromBytes(("agent:" + agentId).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .toString();
        try {
            return ledger.createAccount(LedgerOuterClass.CreateAccountRequest.newBuilder()
                .setOwnerType("agent")
                .setOwnerId(ownerId)
                .setAccountType("float")
                .setCurrency(currency)
                .setName("Agent " + agentId + " float")
                .build()).getAccountId();
        } catch (RuntimeException ex) {
            throw new LedgerUnavailableException("Ledger is unavailable; the agent float could not be found.");
        }
    }

    /**
     * Posts one journal between two ledger accounts and returns its id. Idempotent per key.
     * Throws {@link LedgerUnavailableException} when the ledger cannot be reached (the outcome
     * may be unknown; retry with the same key) and {@link InsufficientFundsException} when the
     * payer cannot cover it.
     */
    public String postJournal(String payerAccountId, String payeeAccountId, long amountMinor, String currency,
            String journalType, String idempotencyKey, String channel, String paymentCode) {
        LedgerOuterClass.TransferRequest request = LedgerOuterClass.TransferRequest.newBuilder()
            .setIdempotencyScope("core-api")
            .setIdempotencyKey(idempotencyKey)
            .setJournalType(journalType)
            .setCurrency(currency)
            .setPayerAccountId(payerAccountId)
            .setPayeeAccountId(payeeAccountId)
            .setAmountMinor(amountMinor)
            .setFeeBps(0)
            .setTaxBps(0)
            .setOrigin(LedgerOuterClass.Origin.newBuilder()
                .setChannel(channel)
                .setSessionId(journalType + "-" + idempotencyKey)
                .setPaymentCode(paymentCode == null || paymentCode.isBlank() ? journalType : paymentCode)
                .build())
            .build();
        try {
            return ledger.postTransfer(request).getJournalId();
        } catch (io.grpc.StatusRuntimeException ex) {
            io.grpc.Status.Code code = ex.getStatus().getCode();
            if (code == io.grpc.Status.Code.FAILED_PRECONDITION) {
                throw new InsufficientFundsException("Not enough money for this.");
            }
            if (code == io.grpc.Status.Code.INVALID_ARGUMENT || code == io.grpc.Status.Code.NOT_FOUND) {
                throw new IllegalArgumentException("The ledger refused this movement: " + ex.getStatus().getDescription());
            }
            throw new LedgerUnavailableException("Ledger is unavailable; nothing was moved. Try again with the same request.");
        }
    }

    public static class InsufficientFundsException extends RuntimeException {
        public InsufficientFundsException(String message) {
            super(message);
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
        return statement(walletId, 100, "").entries();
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
