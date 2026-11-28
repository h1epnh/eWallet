package com.ewalletlab.transferservice.service;

import com.ewalletlab.transferservice.web.dto.TransferRequestDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Money-creation bug: replayed /transfers with the same idempotencyKey must debit once AND credit once. */
class TransferServiceIdempotencyTests {

    /** Wallet fake that dedupes by idempotencyKey exactly like wallet-service (null key = never dedupes). */
    static class FakeWallet extends WalletServiceClient {
        final List<String> ledger = new CopyOnWriteArrayList<>(); // "<kind>:<key>"
        final List<String> keys = new CopyOnWriteArrayList<>();
        volatile boolean refuseSibling = true;
        volatile String creditMode = "OK"; // OK | TIMEOUT_APPLIED | TIMEOUT_NOT_APPLIED | REJECT_4XX
        volatile int creditFailures = Integer.MAX_VALUE; // how many :credit calls fail before succeeding
        final java.util.concurrent.atomic.AtomicInteger creditCalls = new java.util.concurrent.atomic.AtomicInteger();
        final Object lock = new Object();

        FakeWallet() { super("http://localhost:0"); }

        private WalletResult apply(UUID u, String kind, String key) {
            synchronized (lock) {
                if (key == null || !keys.contains(key)) {
                    ledger.add(kind + ":" + key);
                    if (key != null) keys.add(key);
                }
            }
            return new WalletResult(u, BigDecimal.ZERO);
        }

        @Override
        public WalletResult debit(UUID u, BigDecimal a, String r, String n, boolean s, String key) {
            return apply(u, "DEBIT", key);
        }

        @Override
        public WalletResult debit(UUID u, BigDecimal a, String r, String n, boolean s) {
            return apply(u, "DEBIT", null);
        }

        @Override
        public WalletResult credit(UUID u, BigDecimal a, String t, String r, String n, String key,
                                   String sagaRoot, String sagaRole) {
            if (key != null) { // every keyed transfer credit MUST carry the saga pair (ADR-07)
                String suffix = key.endsWith(":credit") ? "CREDIT" : "COMPENSATE";
                assertEquals(key.substring(0, key.lastIndexOf(':')), sagaRoot);
                assertEquals(suffix, sagaRole);
                if (refuseSibling) {
                    String sibling = sagaRoot + (suffix.equals("CREDIT") ? ":compensate" : ":credit");
                    if (keys.contains(sibling)) throw new SagaSiblingAppliedException();
                }
            }
            if (key != null && key.endsWith(":credit") && !"OK".equals(creditMode)
                    && creditCalls.getAndIncrement() < creditFailures) {
                switch (creditMode) {
                    case "TIMEOUT_APPLIED" -> {
                        apply(u, "CREDIT", key);
                        throw new org.springframework.web.client.ResourceAccessException("read timed out");
                    }
                    case "TIMEOUT_NOT_APPLIED" -> throw new org.springframework.web.client.ResourceAccessException("read timed out");
                    default -> throw org.springframework.web.client.HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.NOT_FOUND, "no wallet", new org.springframework.http.HttpHeaders(),
                        new byte[0], java.nio.charset.StandardCharsets.UTF_8);
                }
            }
            return apply(u, key != null && key.endsWith(":compensate") ? "REFUND" : "CREDIT", key);
        }

        @Override
        public boolean hasTransactionWithKey(UUID u, String key) {
            return keys.contains(key);
        }

        long count(String kind) {
            return ledger.stream().filter(e -> e.startsWith(kind + ":")).count();
        }
    }

    FakeWallet wallet;
    TransferService service;
    UUID sender = UUID.randomUUID();
    UUID recipient = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        wallet = new FakeWallet();
        UserServiceClient users = mock(UserServiceClient.class);
        when(users.findByPhone(anyString())).thenReturn(new UserServiceClient.UserResponse(recipient, "0987654321", "B"));
        service = new TransferService(users, wallet, mock(SavedPayeeService.class));
    }

    private TransferRequestDto req(String key) {
        return new TransferRequestDto(sender, "0987654321", new BigDecimal("100000"), false, null, null, key);
    }

    @Test
    void sequentialReplay_oneDebitOneCredit() {
        service.transfer(req("K1"));
        service.transfer(req("K1"));
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(1, wallet.count("CREDIT"));
        assertTrue(wallet.keys.contains("K1:credit"));
    }

    @Test
    void parallelSameKey_oneDebitOneCredit() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < 6; i++) fs.add(pool.submit(() -> service.transfer(req("K2"))));
        for (Future<?> f : fs) f.get(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(1, wallet.count("CREDIT"));
    }

    private ResponseStatusException status(String key, int code) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> service.transfer(req(key)));
        assertEquals(code, e.getStatusCode().value());
        return e;
    }

    @Test
    void definite4xx_refundOnce_replayNeverCredits() {
        wallet.creditMode = "REJECT_4XX";
        status("K3", 500);
        wallet.creditMode = "OK"; // wallet recovered; replay must NOT credit after the refund
        status("K3", 500);
        status("K3", 500);
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(1, wallet.count("REFUND"));
        assertEquals(0, wallet.count("CREDIT"));
    }

    @Test
    void timeoutButApplied_noRefund_oneCredit_replayDedupes() {
        wallet.creditMode = "TIMEOUT_APPLIED";
        wallet.creditFailures = 1; // first call applies then times out; retry is deduped by key
        service.transfer(req("K4"));
        service.transfer(req("K4")); // replay
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(1, wallet.count("CREDIT"));
        assertEquals(0, wallet.count("REFUND"));
    }

    @Test
    void timeoutNotApplied_retryAppliesOnce_replayDedupes() {
        wallet.creditMode = "TIMEOUT_NOT_APPLIED";
        wallet.creditFailures = 2; // fails twice, third attempt applies
        service.transfer(req("K5"));
        service.transfer(req("K5"));
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(1, wallet.count("CREDIT"));
        assertEquals(0, wallet.count("REFUND"));
    }

    @Test
    void ambiguousForever_stuck502_noRefund_replayRetriesCredit() {
        wallet.creditMode = "TIMEOUT_NOT_APPLIED";
        status("K6", 502);
        status("K6", 502);
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(0, wallet.count("REFUND"));
        assertEquals(0, wallet.count("CREDIT"));
        wallet.creditMode = "OK"; // wallet back: replay with same key completes the transfer
        service.transfer(req("K6"));
        assertEquals(1, wallet.count("DEBIT"));
        assertEquals(1, wallet.count("CREDIT"));
        assertEquals(0, wallet.count("REFUND"));
    }

    @Test
    void ambiguousButCreditRowExists_treatedAsSuccess() {
        wallet.creditMode = "TIMEOUT_APPLIED"; // every call applies (deduped) then times out
        service.transfer(req("K7"));
        assertEquals(1, wallet.count("CREDIT"));
        assertEquals(0, wallet.count("REFUND"));
    }

    @Test
    void noKey_eachRequestIsOwnTransfer() {
        service.transfer(req(null));
        service.transfer(req(null));
        assertEquals(2, wallet.count("DEBIT"));
        assertEquals(2, wallet.count("CREDIT"));
    }

    @Test
    void creditRefusedBecauseCompensated_neverCredits() {
        wallet.keys.add("K8:compensate"); // sender already refunded (e.g. earlier attempt)
        wallet.ledger.add("DEBIT:K8");
        wallet.keys.add("K8");
        // bypass the fast-path shortcut (it would hit first); make it blind like a lost race
        FakeWallet blind = new FakeWallet() {
            @Override public boolean hasTransactionWithKey(UUID u, String key) { return false; }
        };
        blind.keys.addAll(wallet.keys);
        UserServiceClient users = mock(UserServiceClient.class);
        when(users.findByPhone(anyString())).thenReturn(new UserServiceClient.UserResponse(recipient, "0987654321", "B"));
        TransferService svc = new TransferService(users, blind, mock(SavedPayeeService.class));
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> svc.transfer(req("K8")));
        assertEquals(500, e.getStatusCode().value());
        assertEquals(0, blind.count("CREDIT"));
    }

    @Test
    void compensationRefusedBecauseCreditApplied_returnsSuccess_noRefund() {
        // 4xx on :credit => definite rejection path => compensate; but the credit row already exists
        // (race: a concurrent replay applied it) => wallet refuses :compensate => transfer is a success.
        FakeWallet racy = new FakeWallet() {
            @Override public boolean hasTransactionWithKey(UUID u, String key) { return false; }
            @Override public WalletResult credit(UUID u, BigDecimal a, String t, String r, String n, String key,
                                                 String root, String role) {
                if ("CREDIT".equals(role)) {
                    keys.add(key); ledger.add("CREDIT:" + key); // the concurrent replay's credit lands
                    throw org.springframework.web.client.HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.NOT_FOUND, "x", new org.springframework.http.HttpHeaders(),
                        new byte[0], java.nio.charset.StandardCharsets.UTF_8);
                }
                return super.credit(u, a, t, r, n, key, root, role);
            }
        };
        UserServiceClient users = mock(UserServiceClient.class);
        when(users.findByPhone(anyString())).thenReturn(new UserServiceClient.UserResponse(recipient, "0987654321", "B"));
        TransferService svc = new TransferService(users, racy, mock(SavedPayeeService.class));
        // applied=false by the blind lookup, definite rejection => compensate => refused => success
        svc.transfer(req("K9"));
        assertEquals(1, racy.count("CREDIT"));
        assertEquals(0, racy.count("REFUND"));
    }
}
