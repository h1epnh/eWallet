package com.ewalletlab.luckymoneyservice.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Calls wallet-service's own /credit and /debit directly — unlike payment-request-service (issue
 * #3/#8), which always settles through transfer-service's saga, lucky money debits the sender at
 * creation time (escrow) and only credits the recipient (or refunds the sender) later, which isn't
 * a single "transfer now" call transfer-service's API models. No new {@code TransactionType} value
 * needed: reuses {@code TRANSFER_OUT} (escrow debit), {@code TRANSFER_IN} (claim credit), and
 * {@code REFUND} (already used by topup-service's bank-transfer-out compensating credit) — same
 * enum values wallet-service already has, per CLAUDE.md's "không tự bịa giá trị enum" rule.
 */
@Component
public class WalletServiceClient {

    private final RestClient restClient;

    public WalletServiceClient(@Value("${ewallet-lab.wallet-service.base-url}") String walletServiceBaseUrl) {
        this.restClient = RestClient.create(walletServiceBaseUrl);
    }

    public record WalletResult(UUID userId, BigDecimal balance) {
    }

    private record AdjustBalanceRequest(BigDecimal amount, String type, String reference, String note,
                                         String idempotencyKey, Boolean stepUpConfirmed) {
    }

    public WalletResult debit(UUID userId, BigDecimal amount, String type, String reference, String note) {
        return adjust(userId, "debit", amount, type, reference, note, null, null);
    }

    /** Issue #56 — {@code idempotencyKey} (null = old behaviour): a repeated call with the same key is a
     * no-op on wallet-service (Transaction.idempotencyKey UNIQUE), so relay retries never double-apply. */
    public WalletResult debit(UUID userId, BigDecimal amount, String type, String reference, String note,
                               String idempotencyKey) {
        return adjust(userId, "debit", amount, type, reference, note, idempotencyKey, null);
    }

    /** Issue #141 - same as the keyed debit but forwards {@code stepUpConfirmed} (wallet-service reads it in
     * AdjustBalanceRequest#isStepUpConfirmed; wallet answers 428 above the QĐ 2345 daily total without it). */
    public WalletResult debit(UUID userId, BigDecimal amount, String type, String reference, String note,
                               String idempotencyKey, boolean stepUpConfirmed) {
        return adjust(userId, "debit", amount, type, reference, note, idempotencyKey, stepUpConfirmed);
    }

    public WalletResult credit(UUID userId, BigDecimal amount, String type, String reference, String note) {
        return adjust(userId, "credit", amount, type, reference, note, null, null);
    }

    public WalletResult credit(UUID userId, BigDecimal amount, String type, String reference, String note,
                                String idempotencyKey) {
        return adjust(userId, "credit", amount, type, reference, note, idempotencyKey, null);
    }

    /** True if the user's wallet holds a ledger row with this key (wallet-service by-key endpoint, #137):
     * 200 = true, 404 = false, anything else throws (never a guess). */
    public boolean hasTransactionWithKey(UUID userId, String idempotencyKey) {
        try {
            restClient.get().uri("/wallets/{userId}/transactions/by-key/{key}", userId, idempotencyKey)
                .retrieve().toBodilessEntity();
            return true;
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return false;
        }
    }

    private WalletResult adjust(UUID userId, String action, BigDecimal amount, String type, String reference,
                                 String note, String idempotencyKey, Boolean stepUpConfirmed) {
        AdjustBalanceRequest request = new AdjustBalanceRequest(amount, type, reference, note, idempotencyKey,
            stepUpConfirmed);
        return restClient.post()
            .uri("/wallets/{userId}/{action}", userId, action)
            .body(request)
            .retrieve()
            .body(WalletResult.class);
    }
}
