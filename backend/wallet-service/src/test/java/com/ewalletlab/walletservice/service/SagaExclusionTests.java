package com.ewalletlab.walletservice.service;

import com.ewalletlab.walletservice.domain.Transaction;
import com.ewalletlab.walletservice.domain.TransactionType;
import com.ewalletlab.walletservice.domain.Wallet;
import com.ewalletlab.walletservice.repository.TransactionRepository;
import com.ewalletlab.walletservice.repository.WalletRepository;
import com.ewalletlab.walletservice.web.WalletController;
import com.ewalletlab.walletservice.web.dto.AdjustBalanceRequest.SagaRole;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Issue #137 / ADR-07: unit tests pin the ORDER (lock, self-check, sibling check, write) and the
 * contract. They cannot prove the lock itself (no real Postgres here) - that is covered by
 * scripts/verify-saga-exclusion.py against the Kiri Postgres.
 */
class SagaExclusionTests {

    private final WalletRepository walletRepository = mock(WalletRepository.class);
    private final TransactionRepository transactionRepository = mock(TransactionRepository.class);
    private final EntityManager em = mock(EntityManager.class);
    private final Query query = mock(Query.class);
    private WalletMutationExecutor executor;
    private final UUID userId = UUID.randomUUID();
    private Wallet wallet;

    @BeforeEach
    void setUp() {
        executor = new WalletMutationExecutor(walletRepository, transactionRepository, new BigDecimal("100000000"),
            mock(StepUpPolicy.class), mock(FamilyWalletServiceClient.class), mock(UserServiceClient.class));
        ReflectionTestUtils.setField(executor, "entityManager", em);
        wallet = new Wallet(userId);
        ReflectionTestUtils.setField(wallet, "id", UUID.randomUUID());
        when(walletRepository.findByUserId(userId)).thenReturn(Optional.of(wallet));
        when(transactionRepository.findByIdempotencyKey(any())).thenReturn(Optional.empty());
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(i -> i.getArgument(0));
        when(em.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.executeUpdate()).thenReturn(0);
        when(query.getSingleResult()).thenReturn(null);
    }

    @Test
    void lockIsTakenBeforeAnyLedgerCheck_thenSelfThenSibling_thenWrite() {
        executor.creditOnce(userId, new BigDecimal("1000"), TransactionType.TRANSFER_IN, "r", "n",
            "R1:credit", "R1", SagaRole.CREDIT);
        InOrder o = inOrder(em, query, transactionRepository);
        o.verify(em).createNativeQuery(contains("lock_timeout"));
        o.verify(em).createNativeQuery(contains("pg_advisory_xact_lock"));
        o.verify(transactionRepository).findByIdempotencyKey("R1:credit");
        o.verify(transactionRepository).findByIdempotencyKey("R1:compensate");
        o.verify(transactionRepository).save(any(Transaction.class));
    }

    @Test
    void siblingPresent_refusedAndNothingWritten_bothDirections() {
        when(transactionRepository.findByIdempotencyKey("R2:compensate")).thenReturn(Optional.of(mock(Transaction.class)));
        assertThrows(SagaSiblingAppliedException.class, () -> executor.creditOnce(userId, new BigDecimal("1000"),
            TransactionType.TRANSFER_IN, "r", "n", "R2:credit", "R2", SagaRole.CREDIT));
        when(transactionRepository.findByIdempotencyKey("R3:credit")).thenReturn(Optional.of(mock(Transaction.class)));
        assertThrows(SagaSiblingAppliedException.class, () -> executor.creditOnce(userId, new BigDecimal("1000"),
            TransactionType.TRANSFER_IN, "r", "n", "R3:compensate", "R3", SagaRole.COMPENSATE));
        verify(transactionRepository, never()).save(any(Transaction.class));
        verify(walletRepository, never()).save(any(Wallet.class));
    }

    @Test
    void idempotentReplayOfOwnKey_isNoOpEvenIfSiblingExists() {
        when(transactionRepository.findByIdempotencyKey("R4:credit")).thenReturn(Optional.of(mock(Transaction.class)));
        WalletMutationExecutor.MutationResult r = executor.creditOnce(userId, new BigDecimal("1000"),
            TransactionType.TRANSFER_IN, "r", "n", "R4:credit", "R4", SagaRole.CREDIT);
        assertNull(r.transaction());
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    @Test
    void noSagaFields_oldBehaviour_noLockNoSiblingLookup_evenIfKeyEndsWithCredit() {
        executor.creditOnce(userId, new BigDecimal("1000"), TransactionType.TRANSFER_IN, "r", "n", "X:credit");
        verifyNoInteractions(em);
        verify(transactionRepository, times(1)).findByIdempotencyKey(any());
        verify(transactionRepository).save(any(Transaction.class));
    }

    @Test
    void serviceRejectsMismatchedKeyOrHalfSpecifiedSagaFields_with400() {
        WalletService svc = new WalletService(walletRepository, transactionRepository, executor,
            mock(StepUpPolicy.class), mock(PaymentNotificationPublisher.class));
        ResponseStatusException e1 = assertThrows(ResponseStatusException.class, () -> svc.credit(userId,
            new BigDecimal("1"), TransactionType.TRANSFER_IN, "r", "n", "OTHER:credit", "R5", SagaRole.CREDIT));
        assertEquals(HttpStatus.BAD_REQUEST, e1.getStatusCode());
        ResponseStatusException e2 = assertThrows(ResponseStatusException.class, () -> svc.credit(userId,
            new BigDecimal("1"), TransactionType.TRANSFER_IN, "r", "n", "R5:credit", "R5", null));
        assertEquals(HttpStatus.BAD_REQUEST, e2.getStatusCode());
        ResponseStatusException e3 = assertThrows(ResponseStatusException.class, () -> svc.credit(userId,
            new BigDecimal("1"), TransactionType.TRANSFER_IN, "r", "n", "R5:compensate", "R5", SagaRole.CREDIT));
        assertEquals(HttpStatus.BAD_REQUEST, e3.getStatusCode());
    }

    @Test
    void byKey_ownKey200_otherWalletsKey404_unknown404_noScan() {
        WalletService svc = new WalletService(walletRepository, transactionRepository, executor,
            mock(StepUpPolicy.class), mock(PaymentNotificationPublisher.class));
        Transaction own = new Transaction(wallet.getId(), TransactionType.TRANSFER_IN, new BigDecimal("5"), "r", "n", "K:credit");
        Transaction foreign = new Transaction(UUID.randomUUID(), TransactionType.TRANSFER_IN, new BigDecimal("5"), "r", "n", "F:credit");
        when(transactionRepository.findByIdempotencyKey("K:credit")).thenReturn(Optional.of(own));
        when(transactionRepository.findByIdempotencyKey("F:credit")).thenReturn(Optional.of(foreign));

        assertTrue(svc.findTransactionByKey(userId, "K:credit").isPresent());
        assertTrue(svc.findTransactionByKey(userId, "F:credit").isEmpty());   // exists, other wallet
        assertTrue(svc.findTransactionByKey(userId, "NOPE").isEmpty());        // unknown
        verify(transactionRepository, never()).findByWalletIdOrderByCreatedAtDesc(any());
        // unknown user: no wallet created as a side effect
        assertTrue(svc.findTransactionByKey(UUID.randomUUID(), "K:credit").isEmpty());
        verify(walletRepository, never()).save(any(Wallet.class));

        WalletController c = new WalletController(svc);
        assertEquals("K:credit", c.getTransactionByKey(userId, "K:credit").idempotencyKey());
        ResponseStatusException nf = assertThrows(ResponseStatusException.class, () -> c.getTransactionByKey(userId, "F:credit"));
        assertEquals(HttpStatus.NOT_FOUND, nf.getStatusCode());
    }
}
