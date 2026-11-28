package com.ewalletlab.walletservice.service;

/**
 * Issue #137 / ADR-07: a saga credit ({@code <root>:credit}) or compensation ({@code <root>:compensate})
 * was refused because its sibling already exists in the ledger. Mapped to 409 + header
 * {@code X-Ledger-Refusal: SAGA_SIBLING_APPLIED} by WalletController (409 alone is ambiguous: it is also
 * insufficient balance / optimistic-lock exhaustion).
 */
public class SagaSiblingAppliedException extends RuntimeException {
    public static final String HEADER = "X-Ledger-Refusal";
    public static final String HEADER_VALUE = "SAGA_SIBLING_APPLIED";

    public SagaSiblingAppliedException(String message) {
        super(message);
    }
}
