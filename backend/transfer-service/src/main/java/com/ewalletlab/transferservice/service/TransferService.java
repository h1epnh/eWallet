package com.ewalletlab.transferservice.service;

import com.ewalletlab.transferservice.web.dto.TransferRequestDto;
import com.ewalletlab.transferservice.web.dto.TransferResponseDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.server.ResponseStatusException;

/**
 * P2P transfer saga: look up recipient → debit sender → credit recipient, with a compensating
 * credit back to the sender if the credit step fails after the debit already succeeded.
 *
 * <p><strong>Known gap, not hidden:</strong> this is a synchronous, in-memory saga with no
 * persisted state (unlike topup-service's {@code TopupRequest} row, which survives a crash and
 * can be recovered/inspected). If this JVM crashes between the debit and credit calls, the
 * compensation never runs and the sender's money is stuck debited with no recipient credited —
 * a real system would persist saga state (STARTED/DEBITED/CREDITED/COMPENSATED) the same way
 * topup-service does, so a recovery job could finish or roll back an interrupted transfer. Left
 * out here to keep this lab-scale feature from needing its own database.
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final UserServiceClient userServiceClient;
    private final WalletServiceClient walletServiceClient;
    private final SavedPayeeService savedPayeeService;

    public TransferService(UserServiceClient userServiceClient, WalletServiceClient walletServiceClient,
                           SavedPayeeService savedPayeeService) {
        this.userServiceClient = userServiceClient;
        this.walletServiceClient = walletServiceClient;
        this.savedPayeeService = savedPayeeService;
    }

    public TransferResponseDto transfer(TransferRequestDto request) {
        UserServiceClient.UserResponse recipient = lookupRecipient(request.toPhone());

        if (recipient.id().equals(request.fromUserId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Không thể chuyển tiền cho chính mình");
        }

        boolean keyed = request.idempotencyKey() != null && !request.idempotencyKey().isBlank();
        String creditKey = keyed ? request.idempotencyKey() + ":credit" : null;
        String compensateKey = keyed ? request.idempotencyKey() + ":compensate" : null;

        WalletServiceClient.WalletResult senderAfterDebit = debitSender(request, recipient);

        // Replay of a saga that was already compensated: never credit the recipient after the sender
        // was refunded (would create money). Return the original failure instead.
        // NOTE (ADR-07/TD-18): this is only a fast-path shortcut, NOT the guard - it is check-then-act. The
        // authoritative guard is wallet-service refusing ":credit" (409 + X-Ledger-Refusal) once ":compensate"
        // exists, decided under a per-root advisory lock (see creditRecipient).
        if (keyed && walletServiceClient.hasTransactionWithKey(request.fromUserId(), compensateKey)) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "Chuyển tiền thất bại, số tiền đã được hoàn lại vào ví");
        }

        String recipientNote = "Nhận tiền chuyển khoản";
        if (request.greetingCardTheme() != null && !request.greetingCardTheme().isBlank()) {
            String theme = request.greetingCardTheme().trim();
            String msg = request.greetingMessage() != null ? request.greetingMessage().trim() : "";
            recipientNote = msg.isEmpty()
                ? "Nhận tiền kèm thiệp [" + theme + "]"
                : "Nhận tiền kèm thiệp [" + theme + "]: " + msg;
        }

        creditRecipient(request, recipient, recipientNote, creditKey, compensateKey);

        try {
            savedPayeeService.recordTransfer(request.fromUserId(), request.toPhone());
        } catch (Exception e) {
            log.warn("Failed to record transfer in saved payees for sender {} payee {}: {}",
                request.fromUserId(), request.toPhone(), e.getMessage());
        }

        return new TransferResponseDto(
            request.fromUserId(),
            recipient.id(),
            recipient.name(),
            senderAfterDebit.balance(),
            request.greetingCardTheme(),
            request.greetingMessage()
        );
    }

    private static final int CREDIT_MAX_ATTEMPTS = 3;
    private static final long CREDIT_RETRY_BACKOFF_MS = 150;

    /**
     * Credit step. Keyed transfers: an AMBIGUOUS failure (timeout/I-O/5xx other than 503) is retried
     * with the SAME {@code <key>:credit} (idempotent, can only apply once) and never compensated; if still
     * ambiguous we leave the transfer stuck (502 + TRANSFER_CREDIT_UNKNOWN) and a replay retries the credit.
     * Only a DEFINITE rejection (4xx / clean 503) AND no {@code <key>:credit} row triggers the refund.
     * Unkeyed transfers keep the legacy behaviour (cannot be retried safely).
     */
    private void creditRecipient(TransferRequestDto request, UserServiceClient.UserResponse recipient,
                                 String recipientNote, String creditKey, String compensateKey) {
        boolean keyed = creditKey != null;
        Exception last = null;
        for (int attempt = 1; attempt <= (keyed ? CREDIT_MAX_ATTEMPTS : 1); attempt++) {
            try {
                if (keyed) {
                    walletServiceClient.credit(recipient.id(), request.amount(), "TRANSFER_IN",
                        request.fromUserId().toString(), recipientNote, creditKey,
                        request.idempotencyKey(), "CREDIT");
                } else {
                    walletServiceClient.credit(recipient.id(), request.amount(), "TRANSFER_IN",
                        request.fromUserId().toString(), recipientNote, creditKey);
                }
                return;
            } catch (SagaSiblingAppliedException refused) {
                // Authoritative: ":compensate" already committed => sender was refunded; never credit now.
                log.warn("Credit for key {} refused: sender already refunded", creditKey);
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Chuyển tiền thất bại, số tiền đã được hoàn lại vào ví");
            } catch (Exception e) {
                last = e;
                if (!keyed || isDefiniteRejection(e)) {
                    break;
                }
                log.warn("Credit attempt {} for key {} ambiguous ({}), retrying with same key", attempt, creditKey,
                    e.toString());
                if (attempt < CREDIT_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(CREDIT_RETRY_BACKOFF_MS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        if (keyed) {
            Boolean applied = null;
            try {
                applied = walletServiceClient.hasTransactionWithKey(recipient.id(), creditKey);
            } catch (Exception lookupFailure) {
                log.warn("Cannot check credit row for key {}: {}", creditKey, lookupFailure.toString());
            }
            if (Boolean.TRUE.equals(applied)) {
                return; // the credit did apply (timeout was ambiguous) — transfer succeeded, never refund
            }
            if (applied == null || !isDefiniteRejection(last)) {
                log.error("TRANSFER_CREDIT_UNKNOWN ref={} key={} — credit outcome unknown, NOT compensating",
                    request.fromUserId() + "->" + recipient.id(), creditKey, last);
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Giao dịch đang xử lý, thử lại với cùng idempotencyKey");
            }
        }

        log.error("Credit to recipient {} definitively failed after debiting sender {} — compensating",
            recipient.id(), request.fromUserId(), last);
        try {
            compensateSender(request, recipient, compensateKey);
        } catch (CreditAlreadyAppliedSignal creditApplied) {
            return; // credit did happen (decided under wallet-service's lock) - transfer succeeded
        }
        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
            "Chuyển tiền thất bại, số tiền đã được hoàn lại vào ví");
    }

    /**
     * Refund the sender under the ADR-07 exclusion. Refused (409 + SAGA_SIBLING_APPLIED) means the
     * ":credit" row already exists, i.e. the credit DID happen: the transfer succeeded, never refund.
     * Any other failure is ambiguous: retry the same key (idempotent + exclusive), then 502 so a replay finishes.
     */
    private void compensateSender(TransferRequestDto request, UserServiceClient.UserResponse recipient,
                                  String compensateKey) {
        if (compensateKey == null) { // unkeyed legacy transfer: no exclusion possible, behaviour unchanged
            walletServiceClient.credit(request.fromUserId(), request.amount(), "TRANSFER_IN",
                recipient.id().toString(), "Hoàn tiền do chuyển thất bại", null);
            return;
        }
        Exception last = null;
        for (int attempt = 1; attempt <= CREDIT_MAX_ATTEMPTS; attempt++) {
            try {
                walletServiceClient.credit(request.fromUserId(), request.amount(), "TRANSFER_IN",
                    recipient.id().toString(), "Hoàn tiền do chuyển thất bại", compensateKey,
                    request.idempotencyKey(), "COMPENSATE");
                return; // refunded; caller throws the original failure
            } catch (SagaSiblingAppliedException refused) {
                log.warn("Compensation for key {} refused: recipient credit already applied - transfer succeeded",
                    compensateKey);
                throw new CreditAlreadyAppliedSignal();
            } catch (Exception e) {
                last = e;
                log.warn("Compensation attempt {} for key {} failed ({}), retrying with same key", attempt,
                    compensateKey, e.toString());
                if (attempt < CREDIT_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(CREDIT_RETRY_BACKOFF_MS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        log.error("TRANSFER_COMPENSATE_UNKNOWN key={} - refund outcome unknown", compensateKey, last);
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Giao dịch đang xử lý, thử lại với cùng idempotencyKey");
    }

    /** Internal control-flow marker: compensation was refused because the credit already applied. */
    private static final class CreditAlreadyAppliedSignal extends RuntimeException {
        CreditAlreadyAppliedSignal() {
            super(null, null, false, false);
        }
    }

    private static boolean isDefiniteRejection(Exception e) {
        return e instanceof HttpClientErrorException || e instanceof HttpServerErrorException.ServiceUnavailable;
    }

    private UserServiceClient.UserResponse lookupRecipient(String phone) {
        try {
            return userServiceClient.findByPhone(phone);
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy người nhận với số điện thoại này");
        }
    }

    private WalletServiceClient.WalletResult debitSender(TransferRequestDto request, UserServiceClient.UserResponse recipient) {
        String senderNote = "Chuyển tiền cho " + recipient.name();
        if (request.greetingCardTheme() != null && !request.greetingCardTheme().isBlank()) {
            String theme = request.greetingCardTheme().trim();
            String msg = request.greetingMessage() != null ? request.greetingMessage().trim() : "";
            senderNote = msg.isEmpty()
                ? senderNote + " (Thiệp " + theme + ")"
                : senderNote + " (Thiệp " + theme + ": " + msg + ")";
        }
        try {
            if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()) {
                return walletServiceClient.debit(
                    request.fromUserId(), request.amount(), recipient.id().toString(),
                    senderNote, request.isStepUpConfirmed(), request.idempotencyKey());
            } else {
                return walletServiceClient.debit(
                    request.fromUserId(), request.amount(), recipient.id().toString(),
                    senderNote, request.isStepUpConfirmed());
            }
        } catch (HttpClientErrorException.Conflict e) {
            String msg = e.getResponseBodyAsString();
            if (msg != null && !msg.isBlank()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, msg);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Số dư không đủ để chuyển");
        } catch (HttpClientErrorException e) {
            // Issue #15 — wallet-service surfaces "step-up required" as 428 (see
            // StepUpRequiredException's javadoc), distinct from the 409 above. No named subclass
            // for 428 exists on HttpClientErrorException, so check the status explicitly; forward
            // wallet-service's own message (already the precise, sourced Vietnamese copy) rather
            // than re-wording it here.
            if (e.getStatusCode().value() == 428) {
                throw new ResponseStatusException(HttpStatus.valueOf(428), e.getResponseBodyAsString());
            }
            throw e;
        } catch (HttpServerErrorException.ServiceUnavailable e) {
            // Issue #85: wallet-service 503 = debit rejected BEFORE execution (eKYC unverifiable, ADR-02).
            // The debit is the FIRST saga step, so nothing needs undoing; retryable; no credit/refund call.
            // Other 5xx / I/O errors are ambiguous (debit may have applied) and are intentionally not mapped.
            String body = e.getResponseBodyAsString();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, body != null && !body.isBlank() ? body
                : "Hệ thống chưa thể xác minh định danh hoặc xử lý giao dịch lúc này, vui lòng thử lại sau");
        }
    }
}
