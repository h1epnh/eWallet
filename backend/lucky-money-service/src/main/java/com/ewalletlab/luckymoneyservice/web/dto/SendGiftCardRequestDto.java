package com.ewalletlab.luckymoneyservice.web.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

public record SendGiftCardRequestDto(
    @NotNull UUID senderId,
    @NotBlank String senderName,
    @NotBlank String recipientPhone,
    @NotNull @DecimalMin("1000") BigDecimal amount,
    @NotBlank String templateCode,
    String customMessage,
    Boolean stepUpConfirmed,
    /** Issue #135 - optional client-supplied key (scoped to senderId). Blank/null = legacy behaviour:
     * every call is a new card + a new debit. With a key, a replay returns the SAME card, debited once. */
    @Size(max = 100) String idempotencyKey
) {
    /** Pre-#135 shape (no key) - keeps existing callers source-compatible. */
    public SendGiftCardRequestDto(UUID senderId, String senderName, String recipientPhone, BigDecimal amount,
                                  String templateCode, String customMessage, Boolean stepUpConfirmed) {
        this(senderId, senderName, recipientPhone, amount, templateCode, customMessage, stepUpConfirmed, null);
    }

    public boolean hasIdempotencyKey() {
        return idempotencyKey != null && !idempotencyKey.isBlank();
    }
}
