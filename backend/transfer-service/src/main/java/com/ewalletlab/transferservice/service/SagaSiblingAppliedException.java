package com.ewalletlab.transferservice.service;

/** wallet-service refused a saga credit/compensation with 409 + {@code X-Ledger-Refusal: SAGA_SIBLING_APPLIED}
 * (ADR-07, #137): the sibling row (:credit vs :compensate) already exists. Decided by the header only,
 * never by message text. */
public class SagaSiblingAppliedException extends RuntimeException {
    public static final String HEADER = "X-Ledger-Refusal";
    public static final String HEADER_VALUE = "SAGA_SIBLING_APPLIED";

    public SagaSiblingAppliedException() {
        super(HEADER_VALUE);
    }
}
