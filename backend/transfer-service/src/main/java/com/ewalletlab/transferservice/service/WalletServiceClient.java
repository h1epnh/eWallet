package com.ewalletlab.transferservice.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.UUID;

/** Calls wallet-service's own /credit and /debit — same "internal, meant for a peer service"
 * endpoints WalletController's javadoc names transfer-service as a caller of. */
@Component
public class WalletServiceClient {

    private final RestClient restClient;

    public WalletServiceClient(@Value("${ewallet-lab.wallet-service.base-url}") String walletServiceBaseUrl) {
        this.restClient = RestClient.create(walletServiceBaseUrl);
    }

    public record WalletResult(UUID userId, BigDecimal balance) {
    }

    private record AdjustBalanceRequest(BigDecimal amount, String type, String reference, String note,
                                         Boolean stepUpConfirmed, String idempotencyKey,
                                         String sagaRootKey, String sagaRole) {
    }

    /** Issue #15 — stepUpConfirmed only matters for debit (see wallet-service's AdjustBalanceRequest
     * javadoc for why credit doesn't need it). */
    public WalletResult debit(UUID userId, BigDecimal amount, String reference, String note, boolean stepUpConfirmed,
                              String idempotencyKey) {
        return adjust(userId, "debit", amount, "TRANSFER_OUT", reference, note, stepUpConfirmed, idempotencyKey);
    }

    public WalletResult debit(UUID userId, BigDecimal amount, String reference, String note, boolean stepUpConfirmed) {
        return debit(userId, amount, reference, note, stepUpConfirmed, null);
    }

    public WalletResult credit(UUID userId, BigDecimal amount, String type, String reference, String note) {
        return credit(userId, amount, type, reference, note, null);
    }

    /** Stable idempotencyKey makes wallet-service dedupe a replayed credit (null = every call is its own credit). */
    public WalletResult credit(UUID userId, BigDecimal amount, String type, String reference, String note,
                               String idempotencyKey) {
        return credit(userId, amount, type, reference, note, idempotencyKey, null, null);
    }

    /** ADR-07 (#137): saga credit/compensate. {@code sagaRole} is "CREDIT" or "COMPENSATE" and
     * {@code idempotencyKey} must equal sagaRootKey + ":credit"/":compensate". Throws
     * {@link SagaSiblingAppliedException} when wallet-service refuses because the sibling row exists. */
    public WalletResult credit(UUID userId, BigDecimal amount, String type, String reference, String note,
                               String idempotencyKey, String sagaRootKey, String sagaRole) {
        return adjust(userId, "credit", amount, type, reference, note, false, idempotencyKey, sagaRootKey, sagaRole);
    }

    /**
     * True if wallet-service holds a ledger row of this user with this idempotencyKey (O(1) by-key
     * endpoint, #137/TD-19). 200 = true, 404 = false (unknown key OR another wallet's key - pass the
     * right owner), ANY other status/timeout throws: false means "refund", so it must never be a guess.
     */
    public boolean hasTransactionWithKey(UUID userId, String idempotencyKey) {
        try {
            restClient.get()
                .uri("/wallets/{userId}/transactions/by-key/{key}", userId, idempotencyKey)
                .retrieve()
                .toBodilessEntity();
            return true;
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return false;
        }
    }

    private WalletResult adjust(UUID userId, String action, BigDecimal amount, String type, String reference,
                                 String note, boolean stepUpConfirmed, String idempotencyKey) {
        return adjust(userId, action, amount, type, reference, note, stepUpConfirmed, idempotencyKey, null, null);
    }

    private WalletResult adjust(UUID userId, String action, BigDecimal amount, String type, String reference,
                                 String note, boolean stepUpConfirmed, String idempotencyKey,
                                 String sagaRootKey, String sagaRole) {
        AdjustBalanceRequest request = new AdjustBalanceRequest(amount, type, reference, note, stepUpConfirmed,
            idempotencyKey, sagaRootKey, sagaRole);
        try {
            return restClient.post()
                .uri("/wallets/{userId}/{action}", userId, action)
                .body(request)
                .retrieve()
                .body(WalletResult.class);
        } catch (org.springframework.web.client.HttpClientErrorException.Conflict e) {
            if (SagaSiblingAppliedException.HEADER_VALUE.equals(
                    e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst(SagaSiblingAppliedException.HEADER))) {
                throw new SagaSiblingAppliedException();
            }
            throw e;
        }
    }
}
