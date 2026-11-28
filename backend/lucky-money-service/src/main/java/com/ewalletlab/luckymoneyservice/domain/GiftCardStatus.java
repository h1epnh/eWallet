package com.ewalletlab.luckymoneyservice.domain;

public enum GiftCardStatus {
    SENT,
    OPENED,
    /** Issue #142 - tombstone: the sender was refunded, the card has no money behind it. Kept (not deleted) so the
     * (sender_id, idempotency_key) slot stays taken and a replay can never mint an unfunded card. Hidden from lists. */
    REFUNDED
}
