package sl.anbarrpay.coreapi;

import anbarr.ledger.v1.LedgerGrpc;
import anbarr.ledger.v1.LedgerOuterClass;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * A small stateful stand-in for the Rust ledger, for Spring tests that exercise real wallet
 * flows: idempotent account creation, balances, transfers with the funds rule, and statements.
 * One server per JVM; tests point the Core API at it with {@link #register}.
 *
 * {@code transfersDown} makes PostTransfer answer UNAVAILABLE, to test the honest-state rules.
 */
public final class FakeLedger extends LedgerGrpc.LedgerImplBase {

    public static final FakeLedger INSTANCE = new FakeLedger();
    private static final Server SERVER;

    static {
        try {
            SERVER = ServerBuilder.forPort(0).addService(INSTANCE).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String address() {
        return "127.0.0.1:" + SERVER.getPort();
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("ledger.grpc.address", () -> "127.0.0.1:" + SERVER.getPort());
    }

    public volatile boolean transfersDown = false;

    private record Account(String id, String currency, String ownerType) {}

    private record Entry(String entryId, String journalId, String journalType, String direction, long amount,
                         String currency, Instant at) {}

    private final Map<String, Account> accounts = new ConcurrentHashMap<>();
    private final Map<String, Long> balances = new ConcurrentHashMap<>();
    private final Map<String, List<Entry>> entries = new ConcurrentHashMap<>();
    private final Map<String, LedgerOuterClass.TransferResponse> journalsByKey = new ConcurrentHashMap<>();

    /** Gives an account money (for tests that need a funded payer). */
    public void credit(String accountId, long amountMinor) {
        balances.merge(accountId, amountMinor, Long::sum);
        Account account = accounts.get(accountId);
        entries.computeIfAbsent(accountId, k -> new ArrayList<>()).add(new Entry(UUID.randomUUID().toString(),
            UUID.randomUUID().toString(), "test_funding", "credit", amountMinor,
            account == null ? "SLE" : account.currency(), Instant.now()));
    }

    public long balanceOf(String accountId) {
        return balances.getOrDefault(accountId, 0L);
    }

    @Override
    public void createAccount(LedgerOuterClass.CreateAccountRequest request,
            StreamObserver<LedgerOuterClass.CreateAccountResponse> observer) {
        String id = UUID.nameUUIDFromBytes((request.getOwnerType() + ":" + request.getOwnerId() + ":"
            + request.getAccountType() + ":" + request.getCurrency()).getBytes(StandardCharsets.UTF_8)).toString();
        boolean created = accounts.putIfAbsent(id, new Account(id, request.getCurrency(), request.getOwnerType())) == null;
        observer.onNext(LedgerOuterClass.CreateAccountResponse.newBuilder()
            .setAccountId(id).setCreated(created).setStatus("active").build());
        observer.onCompleted();
    }

    @Override
    public void getAccount(LedgerOuterClass.AccountRequest request,
            StreamObserver<LedgerOuterClass.AccountResponse> observer) {
        Account account = accounts.get(request.getAccountId());
        if (account == null) {
            observer.onError(Status.NOT_FOUND.withDescription("no such account").asRuntimeException());
            return;
        }
        long balance = balanceOf(account.id());
        observer.onNext(LedgerOuterClass.AccountResponse.newBuilder()
            .setAccountId(account.id()).setCurrency(account.currency())
            .setAvailableMinor(balance).setHeldMinor(0).setTotalMinor(balance).build());
        observer.onCompleted();
    }

    @Override
    public void listEntries(LedgerOuterClass.ListRequest request,
            StreamObserver<LedgerOuterClass.ListResponse> observer) {
        List<Entry> all = new ArrayList<>(entries.getOrDefault(request.getAccountId(), List.of()));
        java.util.Collections.reverse(all); // newest first
        int offset;
        try {
            offset = request.getPageToken().isBlank() ? 0 : Integer.parseInt(request.getPageToken());
        } catch (NumberFormatException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription("invalid page_token").asRuntimeException());
            return;
        }
        int limit = request.getLimit() <= 0 ? 25 : request.getLimit();
        List<Entry> page = all.subList(Math.min(offset, all.size()), Math.min(offset + limit, all.size()));
        LedgerOuterClass.ListResponse.Builder out = LedgerOuterClass.ListResponse.newBuilder();
        for (Entry e : page) {
            out.addEntries(LedgerOuterClass.ListResponse.Entry.newBuilder()
                .setEntryId(e.entryId()).setJournalId(e.journalId()).setJournalType(e.journalType())
                .setDirection(e.direction()).setAmountMinor(e.amount()).setCurrency(e.currency())
                .setCreatedAt(com.google.protobuf.Timestamp.newBuilder()
                    .setSeconds(e.at().getEpochSecond()).setNanos(e.at().getNano())));
        }
        out.setNextPageToken(offset + limit < all.size() ? String.valueOf(offset + limit) : "");
        observer.onNext(out.build());
        observer.onCompleted();
    }

    @Override
    public void postTransfer(LedgerOuterClass.TransferRequest request,
            StreamObserver<LedgerOuterClass.TransferResponse> observer) {
        if (transfersDown) {
            observer.onError(Status.UNAVAILABLE.withDescription("ledger down (test)").asRuntimeException());
            return;
        }
        String key = request.getIdempotencyScope() + ":" + request.getIdempotencyKey();
        LedgerOuterClass.TransferResponse replay = journalsByKey.get(key);
        if (replay != null) {
            observer.onNext(replay);
            observer.onCompleted();
            return;
        }
        String payer = request.getPayerAccountId();
        Account payerAccount = accounts.get(payer);
        boolean exempt = payerAccount == null || !"user".equals(payerAccount.ownerType());
        if (!exempt && balanceOf(payer) < request.getAmountMinor()) {
            observer.onError(Status.FAILED_PRECONDITION.withDescription("insufficient funds").asRuntimeException());
            return;
        }
        String journal = UUID.randomUUID().toString();
        Instant now = Instant.now();
        balances.merge(payer, -request.getAmountMinor(), Long::sum);
        balances.merge(request.getPayeeAccountId(), request.getAmountMinor(), Long::sum);
        entries.computeIfAbsent(payer, k -> new ArrayList<>()).add(new Entry(UUID.randomUUID().toString(), journal,
            request.getJournalType(), "debit", request.getAmountMinor(), request.getCurrency(), now));
        entries.computeIfAbsent(request.getPayeeAccountId(), k -> new ArrayList<>()).add(new Entry(
            UUID.randomUUID().toString(), journal, request.getJournalType(), "credit", request.getAmountMinor(),
            request.getCurrency(), now));
        LedgerOuterClass.TransferResponse response = LedgerOuterClass.TransferResponse.newBuilder()
            .setJournalId(journal).build();
        journalsByKey.put(key, response);
        observer.onNext(response);
        observer.onCompleted();
    }

    @Override
    public void refundPayment(LedgerOuterClass.RefundRequest request,
            StreamObserver<LedgerOuterClass.JournalResponse> observer) {
        String key = request.getIdempotencyScope() + ":refund:" + request.getIdempotencyKey();
        LedgerOuterClass.TransferResponse replay = journalsByKey.get(key);
        String journal;
        if (replay != null) {
            journal = replay.getJournalId();
        } else {
            journal = UUID.randomUUID().toString();
            String from = request.getRefundFromAccountId();
            String to = request.getRefundToAccountId();
            long amount = request.getAmountMinor();
            Instant now = Instant.now();
            balances.merge(from, -amount, Long::sum);
            balances.merge(to, amount, Long::sum);
            String currency = accounts.containsKey(to) ? accounts.get(to).currency() : "SLE";
            entries.computeIfAbsent(from, k -> new ArrayList<>()).add(new Entry(UUID.randomUUID().toString(), journal,
                "refund", "debit", amount, currency, now));
            entries.computeIfAbsent(to, k -> new ArrayList<>()).add(new Entry(UUID.randomUUID().toString(), journal,
                "refund", "credit", amount, currency, now));
            journalsByKey.put(key, LedgerOuterClass.TransferResponse.newBuilder().setJournalId(journal).build());
        }
        observer.onNext(LedgerOuterClass.JournalResponse.newBuilder().setJournalId(journal).build());
        observer.onCompleted();
    }
}
