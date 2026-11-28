package com.ewalletlab.topupservice.service;

import com.ewalletlab.topupservice.domain.*;
import com.ewalletlab.topupservice.repository.BankTransferOutRequestRepository;
import com.ewalletlab.topupservice.repository.OutboxEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** TD-16 (#134): refund outbox written with the FAILED transition; relay retry policy. */
class BankTransferRefundOutboxTests {

    private final BankTransferOutRequestRepository repo = mock(BankTransferOutRequestRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final WalletServiceClient wallet = mock(WalletServiceClient.class);
    private final BankGatewayClient gateway = mock(BankGatewayClient.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID user = UUID.randomUUID();

    private BankTransferOutRequest pendingReq() {
        BankTransferOutRequest r = new BankTransferOutRequest("bto-1", user, "VCB", "123456", new BigDecimal("20000"));
        when(repo.findByOrderId("bto-1")).thenReturn(Optional.of(r));
        when(repo.transitionFromPending(eq("bto-1"), any())).thenAnswer(inv -> {
            if (r.getStatus() != TopupStatus.PENDING) return 0;
            r.markStatus(inv.getArgument(1));
            return 1;
        });
        return r;
    }

    private OutboxEvent refundEvent() {
        return OutboxEvent.pending(OutboxEventType.BANK_TRANSFER_OUT_REFUND, String.format(
            "{\"orderId\":\"bto-1\",\"userId\":\"%s\",\"amount\":\"20000\",\"note\":\"n\",\"type\":\"REFUND\"}", user));
    }

    private BankTransferRefundOutboxRelay relay() {
        return new BankTransferRefundOutboxRelay(outbox, wallet, mapper);
    }

    @Test
    void executor_writesOutboxWithFailedTransition_andReplayDoesNotDuplicate() {
        pendingReq();
        BankTransferOutMutationExecutor ex = new BankTransferOutMutationExecutor(repo, outbox, mapper);
        assertTrue(ex.failAndEnqueueRefund("bto-1", "note"));
        assertFalse(ex.failAndEnqueueRefund("bto-1", "note"));
        ArgumentCaptor<OutboxEvent> cap = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox, times(1)).save(cap.capture());
        assertEquals(OutboxEventType.BANK_TRANSFER_OUT_REFUND, cap.getValue().getEventType());
        assertEquals(OutboxEventStatus.PENDING, cap.getValue().getStatus());
    }

    @Test
    void synchronousGatewayRejection_refundsViaOutbox_notDirectCredit() {
        pendingReq();
        when(repo.save(any(BankTransferOutRequest.class))).thenAnswer(inv -> inv.getArgument(0));
        when(gateway.createOutboundTransfer(anyString(), any())).thenReturn(new CollectionResponse("p", "r", "bto", 20000L, 0L, "x", 1000, "rejected", null));
        BankTransferOutService svc = new BankTransferOutService(repo, gateway, wallet,
            new BankTransferOutMutationExecutor(repo, outbox, mapper));
        // initiate() generates its own orderId; stub lookups for any id
        when(repo.findByOrderId(anyString())).thenAnswer(inv -> Optional.of(new BankTransferOutRequest(
            inv.getArgument(0), user, "VCB", "123456", new BigDecimal("20000"))));
        when(repo.transitionFromPending(anyString(), any())).thenReturn(1);

        svc.initiate(user, "VCB", "123456", new BigDecimal("20000"), false);

        verify(wallet, never()).credit(any(), any(), anyString(), anyString());
        verify(wallet, never()).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
        verify(outbox, times(1)).save(any(OutboxEvent.class));
    }

    @Test
    void relay_success_creditsWithRefundKey_marksDelivered() {
        OutboxEvent e = refundEvent();
        relay().relayOnce(e);
        verify(wallet).credit(eq(user), eq(new BigDecimal("20000")), eq("REFUND"), eq("bto-1"), eq("n"), eq("refund:bto-1"));
        assertEquals(OutboxEventStatus.DELIVERED, e.getStatus());
    }

    @Test
    void relay_5xxAndNetworkErrors_stayPending_forever() {
        OutboxEvent e = refundEvent();
        when(wallet.credit(any(), any(), anyString(), anyString(), anyString(), anyString()))
            .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE))
            .thenThrow(new ResourceAccessException("connection refused"));
        for (int i = 0; i < 2; i++) relay().relayOnce(e);
        assertEquals(OutboxEventStatus.PENDING, e.getStatus());
        assertEquals(2, e.getAttemptCount());
    }

    @Test
    void relay_409Contention_isTransient_notPermanent() {
        OutboxEvent e = refundEvent();
        when(wallet.credit(any(), any(), anyString(), anyString(), anyString(), anyString()))
            .thenThrow(HttpClientErrorException.create(HttpStatus.CONFLICT, "busy", null, new byte[0], null));
        relay().relayOnce(e);
        assertEquals(OutboxEventStatus.PENDING, e.getStatus());
    }

    @Test
    void relay_permanent4xx_marksFailed_noRetry() {
        OutboxEvent e = refundEvent();
        when(wallet.credit(any(), any(), anyString(), anyString(), anyString(), anyString()))
            .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "no wallet", null, new byte[0], null));
        relay().relayOnce(e);
        assertEquals(OutboxEventStatus.FAILED, e.getStatus());
        // FAILED rows are not selected by the PENDING query -> no loop
        when(outbox.findByStatusAndEventTypeOrderByCreatedAtAsc(OutboxEventStatus.PENDING, OutboxEventType.BANK_TRANSFER_OUT_REFUND))
            .thenReturn(List.of());
        relay().relay();
        verify(wallet, times(1)).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
    }
}
