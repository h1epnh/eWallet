package com.ewalletlab.luckymoneyservice.service;

import com.ewalletlab.luckymoneyservice.domain.GiftCardStatus;
import com.ewalletlab.luckymoneyservice.domain.GiftCardTransfer;
import com.ewalletlab.luckymoneyservice.repository.GiftCardTransferRepository;
import com.ewalletlab.luckymoneyservice.repository.LuckyMoneyRepository;
import com.ewalletlab.luckymoneyservice.repository.OutboxEventRepository;
import com.ewalletlab.luckymoneyservice.domain.OutboxEvent;
import com.ewalletlab.luckymoneyservice.domain.OutboxEventType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ewalletlab.luckymoneyservice.web.dto.SendGiftCardRequestDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GiftCardServiceTests {

    private GiftCardTransferRepository repository;
    private UserServiceClient userServiceClient;
    private WalletServiceClient walletServiceClient;
    private GiftCardService giftCardService;
    private OutboxEventRepository outboxRepository;

    @BeforeEach
    void setup() {
        repository = mock(GiftCardTransferRepository.class);
        userServiceClient = mock(UserServiceClient.class);
        walletServiceClient = mock(WalletServiceClient.class);
        outboxRepository = mock(OutboxEventRepository.class);
        LuckyMoneyMutationExecutor executor = new LuckyMoneyMutationExecutor(
            mock(LuckyMoneyRepository.class), repository, outboxRepository, new ObjectMapper());
        giftCardService = new GiftCardService(repository, userServiceClient, walletServiceClient, executor);
    }

    @Test
    void testGetTemplates() {
        var templates = giftCardService.getTemplates();
        assertEquals(4, templates.size());
        assertTrue(templates.stream().anyMatch(t -> t.templateCode().equals("BIRTHDAY_CHEER")));
        assertTrue(templates.stream().anyMatch(t -> t.templateCode().equals("WEDDING_LOVE")));
        assertTrue(templates.stream().anyMatch(t -> t.templateCode().equals("THANK_YOU_WARM")));
        assertTrue(templates.stream().anyMatch(t -> t.templateCode().equals("CONGRATS_SUCCESS")));
    }

    @Test
    void testSend_Success() {
        UUID senderId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        String recipientPhone = "0987654321";

        when(userServiceClient.findByPhone(recipientPhone))
            .thenReturn(new UserServiceClient.UserResponse(recipientId, recipientPhone, "Tran Thi B"));
        when(repository.save(any(GiftCardTransfer.class)))
            .thenAnswer(inv -> inv.getArgument(0));

        var req = new SendGiftCardRequestDto(
            senderId,
            "Nguyen Van A",
            recipientPhone,
            new BigDecimal("50000"),
            "BIRTHDAY_CHEER",
            "Sinh nhat vui ve!",
            false
        );

        GiftCardTransfer card = giftCardService.send(req);
        assertNotNull(card);
        assertEquals(senderId, card.getSenderId());
        assertEquals(recipientId, card.getRecipientUserId());
        assertEquals(GiftCardStatus.SENT, card.getStatus());
        assertEquals(new BigDecimal("50000"), card.getAmount());

        verify(walletServiceClient, times(1)).debit(eq(senderId), eq(new BigDecimal("50000")), eq("TRANSFER_OUT"), anyString(), anyString(), anyString(), anyBoolean());
        // Issue #56: the recipient credit is NOT called inline any more — it is an outbox row written with the card.
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString());
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
        org.mockito.ArgumentCaptor<OutboxEvent> cap = org.mockito.ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxRepository).save(cap.capture());
        assertEquals(OutboxEventType.GIFT_CARD_CREDIT_RECIPIENT, cap.getValue().getEventType());
    }

    @Test
    void testSend_StepUpRequiredAbove10M() {
        UUID senderId = UUID.randomUUID();
        var req = new SendGiftCardRequestDto(
            senderId,
            "Nguyen Van A",
            "0987654321",
            new BigDecimal("12000000"),
            "BIRTHDAY_CHEER",
            "Chuc mung!",
            false
        );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));
        assertEquals(HttpStatus.PRECONDITION_REQUIRED, ex.getStatusCode());
    }

    @Test
    void testSend_SelfTransferRejected() {
        UUID senderId = UUID.randomUUID();
        String phone = "0987654321";
        when(userServiceClient.findByPhone(phone))
            .thenReturn(new UserServiceClient.UserResponse(senderId, phone, "Nguyen Van A"));

        var req = new SendGiftCardRequestDto(
            senderId,
            "Nguyen Van A",
            phone,
            new BigDecimal("10000"),
            "BIRTHDAY_CHEER",
            "Hello",
            false
        );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    @Test
    void testOpen_Success() {
        UUID cardId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        GiftCardTransfer card = new GiftCardTransfer(
            UUID.randomUUID(), "Sender", recipientId, "0987654321", "Recipient",
            new BigDecimal("50000"), "BIRTHDAY_CHEER", "Wish"
        );

        when(repository.findById(cardId)).thenReturn(Optional.of(card));
        when(repository.save(any(GiftCardTransfer.class))).thenAnswer(inv -> inv.getArgument(0));

        GiftCardTransfer opened = giftCardService.open(cardId, recipientId);
        assertEquals(GiftCardStatus.OPENED, opened.getStatus());
        assertNotNull(opened.getOpenedAt());
    }

    @Test
    void testReply_Success() {
        UUID cardId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        GiftCardTransfer card = new GiftCardTransfer(
            UUID.randomUUID(), "Sender", recipientId, "0987654321", "Recipient",
            new BigDecimal("50000"), "BIRTHDAY_CHEER", "Wish"
        );

        when(repository.findById(cardId)).thenReturn(Optional.of(card));
        when(repository.save(any(GiftCardTransfer.class))).thenAnswer(inv -> inv.getArgument(0));

        GiftCardTransfer replied = giftCardService.reply(cardId, recipientId, "Cam on ban rat nhieu!");
        assertEquals("Cam on ban rat nhieu!", replied.getReplyMessage());
    }

    @Test
    void testReply_ForbiddenForNonRecipient() {
        UUID cardId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        UUID intruderId = UUID.randomUUID();
        GiftCardTransfer card = new GiftCardTransfer(
            UUID.randomUUID(), "Sender", recipientId, "0987654321", "Recipient",
            new BigDecimal("50000"), "BIRTHDAY_CHEER", "Wish"
        );

        when(repository.findById(cardId)).thenReturn(Optional.of(card));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
            giftCardService.reply(cardId, intruderId, "Thank you!")
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    // ---- Issue #135: optional idempotencyKey ----

    private final UUID keySender = UUID.randomUUID();
    private final UUID keyRecipient = UUID.randomUUID();

    private SendGiftCardRequestDto keyed(String key, String amount) {
        when(userServiceClient.findByPhone("0987654321"))
            .thenReturn(new UserServiceClient.UserResponse(keyRecipient, "0987654321", "B"));
        return new SendGiftCardRequestDto(keySender, "A", "0987654321", new BigDecimal(amount), "BIRTHDAY_CHEER",
            "hi", false, key);
    }

    private GiftCardTransfer cardFor(String key, String amount) {
        GiftCardTransfer c = new GiftCardTransfer(keySender, "A", keyRecipient, "0987654321", "B",
            new BigDecimal(amount), "BIRTHDAY_CHEER", "hi");
        c.setIdempotencyKey(key);
        return c;
    }

    @Test
    void keyed_firstSend_usesDeterministicDebitKey_andStoresKey() {
        var req = keyed("K1", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "K1")).thenReturn(Optional.empty());
        when(walletServiceClient.hasTransactionWithKey(any(), anyString())).thenReturn(false);
        when(repository.save(any(GiftCardTransfer.class))).thenAnswer(inv -> inv.getArgument(0));

        GiftCardTransfer card = giftCardService.send(req);

        assertEquals("K1", card.getIdempotencyKey());
        verify(walletServiceClient).debit(eq(keySender), any(), eq("TRANSFER_OUT"), anyString(), anyString(),
            eq("giftcard-send:" + keySender + ":K1"), anyBoolean());
    }

    @Test
    void keyed_replay_returnsSameCard_noDebit_noOutbox() {
        var req = keyed("K2", "50000");
        GiftCardTransfer existing = cardFor("K2", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "K2")).thenReturn(Optional.of(existing));

        assertSame(existing, giftCardService.send(req));
        verifyNoInteractions(walletServiceClient);
        verifyNoInteractions(outboxRepository);
        verify(repository, never()).save(any());
    }

    @Test
    void keyed_samePayloadDifferent_409() {
        var req = keyed("K3", "70000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "K3")).thenReturn(Optional.of(cardFor("K3", "50000")));
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));
        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        verifyNoInteractions(walletServiceClient);
    }

    @Test
    void keyed_lostRaceOnUniqueConstraint_returnsWinnersCard_neverRefunds() {
        var req = keyed("K4", "50000");
        GiftCardTransfer winner = cardFor("K4", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "K4"))
            .thenReturn(Optional.empty())      // pre-check: nothing yet
            .thenReturn(Optional.of(winner));  // after the unique violation: the winner's card
        when(walletServiceClient.hasTransactionWithKey(any(), anyString())).thenReturn(false);
        when(repository.save(any(GiftCardTransfer.class)))
            .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uk_gift_card_sender_idempotency"));

        assertSame(winner, giftCardService.send(req));
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void keyed_saveFailsWithNoWinner_stillRefundsOnce() {
        var req = keyed("K5", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "K5")).thenReturn(Optional.empty());
        when(walletServiceClient.hasTransactionWithKey(any(), anyString())).thenReturn(false);
        when(repository.save(any(GiftCardTransfer.class))).thenThrow(new RuntimeException("db down"));

        assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));
        verify(walletServiceClient).credit(eq(keySender), any(), eq("REFUND"), anyString(), anyString(),
            eq("refund:giftcard-send:" + keySender + ":K5"));
    }

    @Test
    void keyed_replayAfterRefund_rejected409_noDebit_noCard() {
        var req = keyed("K6", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "K6")).thenReturn(Optional.empty());
        when(walletServiceClient.hasTransactionWithKey(keySender, "refund:giftcard-send:" + keySender + ":K6")).thenReturn(true);

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));
        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        verify(walletServiceClient, never()).debit(any(), any(), anyString(), anyString(), anyString(), anyString(), anyBoolean());
        verify(repository, never()).save(any());
    }

    @Test
    void noKey_legacyBehaviour_twoCards_randomDebitKeys_noLookups() {
        when(userServiceClient.findByPhone("0987654321"))
            .thenReturn(new UserServiceClient.UserResponse(keyRecipient, "0987654321", "B"));
        when(repository.save(any(GiftCardTransfer.class))).thenAnswer(inv -> inv.getArgument(0));
        var req = new SendGiftCardRequestDto(keySender, "A", "0987654321", new BigDecimal("50000"), "BIRTHDAY_CHEER", "hi", false);
        giftCardService.send(req);
        giftCardService.send(req);
        org.mockito.ArgumentCaptor<String> keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(walletServiceClient, times(2)).debit(any(), any(), anyString(), anyString(), anyString(), keys.capture(), anyBoolean());
        assertNotEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
        verify(repository, never()).findBySenderIdAndIdempotencyKey(any(), any());
        verify(walletServiceClient, never()).hasTransactionWithKey(any(), anyString());
    }

    // ---- Issue #141: wallet 428 step-up (daily total over QĐ 2345) ----

    private SendGiftCardRequestDto stepUpReq(boolean confirmed) {
        return new SendGiftCardRequestDto(keySender, "A", "0987654321", new BigDecimal("50000"), "BIRTHDAY_CHEER", "hi",
            confirmed);
    }

    @Test
    void wallet428_isMappedTo428WithWalletMessage_noCardNoOutboxNoCredit() {
        when(userServiceClient.findByPhone("0987654321"))
            .thenReturn(new UserServiceClient.UserResponse(keyRecipient, "0987654321", "B"));
        when(walletServiceClient.debit(any(), any(), anyString(), anyString(), anyString(), anyString(), eq(false)))
            .thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.PRECONDITION_REQUIRED,
                "Precondition Required", new org.springframework.http.HttpHeaders(),
                "Tổng tiền ra trong ngày vượt 20 triệu, cần xác thực bổ sung".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.charset.StandardCharsets.UTF_8));

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> giftCardService.send(stepUpReq(false)));

        assertEquals(HttpStatus.PRECONDITION_REQUIRED, e.getStatusCode());
        assertEquals("Tổng tiền ra trong ngày vượt 20 triệu, cần xác thực bổ sung", e.getReason());
        verify(repository, never()).save(any());
        verify(outboxRepository, never()).save(any(OutboxEvent.class));
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString());
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void wallet428_emptyBody_usesDefaultVietnameseMessage() {
        when(userServiceClient.findByPhone("0987654321"))
            .thenReturn(new UserServiceClient.UserResponse(keyRecipient, "0987654321", "B"));
        when(walletServiceClient.debit(any(), any(), anyString(), anyString(), anyString(), anyString(), anyBoolean()))
            .thenThrow(org.springframework.web.client.HttpClientErrorException.create(HttpStatus.PRECONDITION_REQUIRED,
                "Precondition Required", new org.springframework.http.HttpHeaders(), new byte[0],
                java.nio.charset.StandardCharsets.UTF_8));

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> giftCardService.send(stepUpReq(false)));

        assertEquals(HttpStatus.PRECONDITION_REQUIRED, e.getStatusCode());
        assertTrue(e.getReason().contains("xác thực bổ sung"));
    }

    @Test
    void stepUpConfirmedTrue_isForwardedToWalletDebit() {
        when(userServiceClient.findByPhone("0987654321"))
            .thenReturn(new UserServiceClient.UserResponse(keyRecipient, "0987654321", "B"));
        when(repository.save(any(GiftCardTransfer.class))).thenAnswer(inv -> inv.getArgument(0));

        giftCardService.send(stepUpReq(true));

        verify(walletServiceClient).debit(any(), any(), anyString(), anyString(), anyString(), anyString(), eq(true));
    }

    // ---- Issue #142: REFUNDED tombstone keeps the (sender, key) slot ----

    private GiftCardTransfer tombstone(String key) {
        GiftCardTransfer t = cardFor(key, "50000");
        t.markRefunded();
        return t;
    }

    @Test
    void keyed_replayAfterOutboxCompensation_tombstoneFound_409_noWalletCalls_noNewCard() {
        var req = keyed("T1", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "T1")).thenReturn(Optional.of(tombstone("T1")));

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));

        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        assertTrue(e.getReason().contains("đã hoàn tiền"));
        verifyNoInteractions(walletServiceClient);
        verify(repository, never()).save(any());
        verify(outboxRepository, never()).save(any(OutboxEvent.class));
    }

    @Test
    void compensateGiftCard_tombstonesInsteadOfDeleting_andEnqueuesRefund() {
        LuckyMoneyMutationExecutor executor = new LuckyMoneyMutationExecutor(
            mock(LuckyMoneyRepository.class), repository, outboxRepository, new ObjectMapper());
        GiftCardTransfer card = cardFor("T2", "50000");
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.of(card));

        executor.compensateGiftCard(id, keySender, keyRecipient, new BigDecimal("50000"));

        assertEquals(GiftCardStatus.REFUNDED, card.getStatus());
        assertEquals("T2", card.getIdempotencyKey());
        verify(repository).save(card);
        verify(repository, never()).delete(any());
        org.mockito.ArgumentCaptor<OutboxEvent> cap = org.mockito.ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxRepository).save(cap.capture());
        assertEquals(OutboxEventType.GIFT_CARD_REFUND_SENDER, cap.getValue().getEventType());
    }

    @Test
    void keyed_saveFails_tombstoneIsWrittenBeforeTheRefund() {
        var req = keyed("T3", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "T3")).thenReturn(Optional.empty());
        when(walletServiceClient.hasTransactionWithKey(any(), anyString())).thenReturn(false);
        when(repository.save(any(GiftCardTransfer.class))).thenThrow(new RuntimeException("outbox down"));

        assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));

        org.mockito.InOrder order = inOrder(repository, walletServiceClient);
        org.mockito.ArgumentCaptor<GiftCardTransfer> t = org.mockito.ArgumentCaptor.forClass(GiftCardTransfer.class);
        order.verify(repository).saveAndFlush(t.capture());
        order.verify(walletServiceClient).credit(eq(keySender), any(), eq("REFUND"), anyString(), anyString(),
            eq("refund:giftcard-send:" + keySender + ":T3"));
        assertEquals(GiftCardStatus.REFUNDED, t.getValue().getStatus());
        assertEquals("T3", t.getValue().getIdempotencyKey());
    }

    @Test
    void keyed_raceWinnerFailedButLoserSavedCard_winnerMustNotRefund_returnsFundedCard() {
        // A's save failed (not a unique violation) and A would refund; B already owns the slot with a funded card.
        var req = keyed("T4", "50000");
        GiftCardTransfer bsCard = cardFor("T4", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "T4"))
            .thenReturn(Optional.empty())       // pre-check
            .thenReturn(Optional.empty())       // catch: winner lookup, B not committed yet
            .thenReturn(Optional.of(bsCard));   // after tombstone unique violation: B's card owns the slot
        when(walletServiceClient.hasTransactionWithKey(any(), anyString())).thenReturn(false);
        when(repository.save(any(GiftCardTransfer.class))).thenThrow(new RuntimeException("outbox down"));
        when(repository.saveAndFlush(any(GiftCardTransfer.class)))
            .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uk_gift_card_sender_idempotency"));

        assertSame(bsCard, giftCardService.send(req));
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void keyed_raceLoserFindsTombstone_409_noCard() {
        var req = keyed("T5", "50000");
        when(repository.findBySenderIdAndIdempotencyKey(keySender, "T5"))
            .thenReturn(Optional.empty())
            .thenReturn(Optional.of(tombstone("T5")));
        when(walletServiceClient.hasTransactionWithKey(any(), anyString())).thenReturn(false);
        when(repository.save(any(GiftCardTransfer.class)))
            .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uk_gift_card_sender_idempotency"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> giftCardService.send(req));
        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        verify(walletServiceClient, never()).credit(any(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void refundedTombstone_isHiddenFromListsAndGet() {
        UUID id = UUID.randomUUID();
        GiftCardTransfer live = cardFor("L1", "50000");
        when(repository.findBySenderIdOrderByCreatedAtDesc(keySender)).thenReturn(java.util.List.of(tombstone("T6"), live));
        when(repository.findByRecipientUserIdOrderByCreatedAtDesc(keyRecipient)).thenReturn(java.util.List.of(tombstone("T7")));
        when(repository.findById(id)).thenReturn(Optional.of(tombstone("T8")));

        assertEquals(java.util.List.of(live), giftCardService.getSent(keySender));
        assertTrue(giftCardService.getReceived(keyRecipient).isEmpty());
        assertEquals(HttpStatus.NOT_FOUND,
            assertThrows(ResponseStatusException.class, () -> giftCardService.get(id)).getStatusCode());
        assertThrows(ResponseStatusException.class, () -> giftCardService.open(id, null));
        assertThrows(ResponseStatusException.class, () -> giftCardService.reply(id, null, "cam on"));
    }
}
