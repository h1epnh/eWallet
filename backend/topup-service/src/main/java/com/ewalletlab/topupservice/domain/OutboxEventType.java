package com.ewalletlab.topupservice.domain;

/**
 * Issue #66 (TD-04b) — Outbox event types for topup-service.
 */
public enum OutboxEventType {
    TOPUP_CONFIRMED,
    /** TD-16 (#134): refund of a failed outbound bank transfer, relayed to wallet-service /credit over HTTP (not Kafka). */
    BANK_TRANSFER_OUT_REFUND
}
