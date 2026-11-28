package com.ewalletlab.topupservice.service;

import com.ewalletlab.topupservice.domain.OutboxEvent;
import com.ewalletlab.topupservice.domain.OutboxEventStatus;
import com.ewalletlab.topupservice.domain.OutboxEventType;
import com.ewalletlab.topupservice.repository.OutboxEventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * TD-16 (#134): relays BANK_TRANSFER_OUT_REFUND outbox rows to wallet-service /credit with
 * idempotencyKey {@code refund:<orderId>} (same key twice credits once, wallet-side). Only picks this
 * event type, so the Kafka relay for TOPUP_CONFIRMED is untouched.
 *
 * <p>Retry policy: 5xx / network / timeout retry forever (ERROR {@code BTO_REFUND_OUTBOX_STUCK} from
 * {@link #ERROR_LOG_ESCALATION_ATTEMPTS}). A 4xx is permanent -> status FAILED (the existing value; the
 * Kafka relay never uses it, and it avoids widening the DB status CHECK) + ERROR
 * {@code BTO_REFUND_OUTBOX_FAILED}, no retry. Exceptions: 408/409/429 are transient by nature (409 =
 * wallet optimistic-lock contention, "thử lại") so they keep retrying - failing a refund permanently on
 * contention would lose the sender's money. Single replica assumed.
 */
@Component
public class BankTransferRefundOutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(BankTransferRefundOutboxRelay.class);
    private static final long FIXED_DELAY_MILLIS = 3_000;
    static final int ERROR_LOG_ESCALATION_ATTEMPTS = 10;

    private final OutboxEventRepository outboxEventRepository;
    private final WalletServiceClient walletServiceClient;
    private final ObjectMapper objectMapper;

    public BankTransferRefundOutboxRelay(OutboxEventRepository outboxEventRepository,
                                         WalletServiceClient walletServiceClient, ObjectMapper objectMapper) {
        this.outboxEventRepository = outboxEventRepository;
        this.walletServiceClient = walletServiceClient;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelay = FIXED_DELAY_MILLIS, initialDelay = FIXED_DELAY_MILLIS)
    public void relay() {
        for (OutboxEvent event : outboxEventRepository.findByStatusAndEventTypeOrderByCreatedAtAsc(
                OutboxEventStatus.PENDING, OutboxEventType.BANK_TRANSFER_OUT_REFUND)) {
            relayOnce(event);
        }
    }

    public void relayOnce(OutboxEvent event) {
        try {
            JsonNode p = objectMapper.readTree(event.getPayload());
            String orderId = p.get("orderId").asText();
            walletServiceClient.credit(UUID.fromString(p.get("userId").asText()),
                new BigDecimal(p.get("amount").asText()), p.get("type").asText(), orderId,
                p.get("note").asText(), "refund:" + orderId);
            event.markDelivered(Instant.now());
            outboxEventRepository.save(event);
            log.info("outbox event {} (BANK_TRANSFER_OUT_REFUND order={}) credited after {} attempt(s)",
                event.getId(), orderId, event.getAttemptCount() + 1);
        } catch (HttpClientErrorException e) {
            int code = e.getStatusCode().value();
            boolean transientCode = code == 408 || code == 409 || code == 429;
            if (transientCode) {
                handleTransient(event, e);
                return;
            }
            event.recordAttemptFailure(code + " " + e.getResponseBodyAsString());
            event.markFailed(code + " " + e.getResponseBodyAsString());
            outboxEventRepository.save(event);
            log.error("BTO_REFUND_OUTBOX_FAILED event {} permanently rejected by wallet-service ({}) - NOT retrying, " +
                "needs manual reconciliation: {}", event.getId(), code, event.getPayload());
        } catch (Exception e) {
            handleTransient(event, e);
        }
    }

    private void handleTransient(OutboxEvent event, Exception e) {
        event.recordAttemptFailure(e.getMessage() != null ? e.getMessage() : e.toString());
        outboxEventRepository.save(event);
        if (event.getAttemptCount() >= ERROR_LOG_ESCALATION_ATTEMPTS) {
            log.error("BTO_REFUND_OUTBOX_STUCK - event {} failed {} times (wallet-service down?), still retrying: {}",
                event.getId(), event.getAttemptCount(), e.toString());
        } else {
            log.warn("refund outbox event {} attempt {} failed, retrying next tick: {}",
                event.getId(), event.getAttemptCount(), e.toString());
        }
    }
}
