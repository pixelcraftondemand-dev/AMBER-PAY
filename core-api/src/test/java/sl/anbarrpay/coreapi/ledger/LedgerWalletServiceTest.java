package sl.anbarrpay.coreapi.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import anbarr.ledger.v1.LedgerGrpc;
import anbarr.ledger.v1.LedgerOuterClass;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Pins the idempotent-retry contract between core-api and the ledger: the
 * ledger's request_hash covers origin.session_id, so a genuine retry (same
 * Idempotency-Key) must reach the wire with a deterministic session_id — a
 * fresh UUID per call would make retries hash differently and fail with
 * "idempotency key ... reused with a different request".
 */
class LedgerWalletServiceTest {

    private Server server;
    private FakeLedgerService fake;
    private LedgerWalletService service;

    static final class FakeLedgerService extends LedgerGrpc.LedgerImplBase {
        final List<LedgerOuterClass.TransferRequest> transferRequests = new CopyOnWriteArrayList<>();
        private int accountCounter = 0;

        @Override
        public void createAccount(LedgerOuterClass.CreateAccountRequest request,
                StreamObserver<LedgerOuterClass.CreateAccountResponse> responseObserver) {
            accountCounter++;
            responseObserver.onNext(LedgerOuterClass.CreateAccountResponse.newBuilder()
                .setAccountId("account-" + accountCounter)
                .setCreated(true)
                .setStatus("active")
                .build());
            responseObserver.onCompleted();
        }

        @Override
        public void postTransfer(LedgerOuterClass.TransferRequest request,
                StreamObserver<LedgerOuterClass.TransferResponse> responseObserver) {
            transferRequests.add(request);
            responseObserver.onNext(LedgerOuterClass.TransferResponse.newBuilder()
                .setJournalId("journal-" + transferRequests.size())
                .build());
            responseObserver.onCompleted();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakeLedgerService();
        server = ServerBuilder.forPort(0).addService(fake).build().start();
        service = new LedgerWalletService("127.0.0.1:" + server.getPort(), "test-token");
    }

    @AfterEach
    void tearDown() {
        server.shutdownNow();
    }

    @Test
    void transferRetriesReachTheWireWithIdenticalSessionIdForSameIdempotencyKey() {
        service.postTransfer("payer", "payee", 1000, "SLE", "note", "retry-key-A");
        service.postTransfer("payer", "payee", 1000, "SLE", "note", "retry-key-A");
        service.postTransfer("payer", "payee", 1000, "SLE", "note", "other-key-B");

        List<LedgerOuterClass.TransferRequest> requests = fake.transferRequests;
        assertEquals(3, requests.size(), "all three postTransfer calls must reach the fake ledger");

        String original = requests.get(0).getOrigin().getSessionId();
        String retry = requests.get(1).getOrigin().getSessionId();
        String differentKey = requests.get(2).getOrigin().getSessionId();

        assertEquals("retry-key-A", requests.get(0).getIdempotencyKey());
        assertEquals("retry-key-A", requests.get(1).getIdempotencyKey());
        assertEquals(original, retry,
            "same Idempotency-Key must produce the same origin.session_id so the ledger's request_hash matches on retry");
        assertNotEquals(original, differentKey,
            "a different Idempotency-Key must produce a different origin.session_id");
    }
}
