package com.ewalletlab.topupservice.service;

import com.ewalletlab.topupservice.domain.BankTransferOutRequest;
import com.ewalletlab.topupservice.domain.OutboxEvent;
import com.ewalletlab.topupservice.domain.OutboxEventType;
import com.ewalletlab.topupservice.domain.TopupStatus;
import com.ewalletlab.topupservice.repository.BankTransferOutRequestRepository;
import com.ewalletlab.topupservice.repository.OutboxEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TD-16 (#134): single transaction boundary for "outbound bank transfer FAILED + refund owed". The
 * PENDING -> FAILED compare-and-set and the BANK_TRANSFER_OUT_REFUND outbox row commit together, so a
 * crash can never leave a FAILED order without a pending refund. No HTTP happens here (principle 7).
 */
@Component
public class BankTransferOutMutationExecutor {

    private final BankTransferOutRequestRepository repository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    public BankTransferOutMutationExecutor(BankTransferOutRequestRepository repository,
                                           OutboxEventRepository outboxEventRepository,
                                           ObjectMapper objectMapper) {
        this.repository = repository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
    }

    /** @return true only for the single caller that won the PENDING -> FAILED race (and enqueued the refund). */
    @Transactional
    public boolean failAndEnqueueRefund(String orderId, String note) {
        BankTransferOutRequest request = repository.findByOrderId(orderId)
            .orElseThrow(() -> new IllegalStateException("bank-transfer-out order not found: " + orderId));
        if (repository.transitionFromPending(orderId, TopupStatus.FAILED) == 0) {
            return false;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", orderId);
        payload.put("userId", request.getUserId().toString());
        payload.put("amount", request.getAmount().toPlainString());
        payload.put("note", note);
        payload.put("type", "REFUND");
        try {
            outboxEventRepository.save(OutboxEvent.pending(OutboxEventType.BANK_TRANSFER_OUT_REFUND,
                objectMapper.writeValueAsString(payload)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e); // rolls back the FAILED transition too
        }
        return true;
    }
}
