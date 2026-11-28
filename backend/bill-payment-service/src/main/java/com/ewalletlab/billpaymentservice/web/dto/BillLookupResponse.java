package com.ewalletlab.billpaymentservice.web.dto;

import com.ewalletlab.billpaymentservice.domain.BillCategory;

import java.math.BigDecimal;

public record BillLookupResponse(
    BillCategory category,
    String customerCode,
    String customerName,
    BigDecimal amount,
    String period,
    /** Issue #42 - flat service fee shown apart from the bill amount (0 except TUITION). */
    BigDecimal platformFee,
    BigDecimal totalAmount
) {
    public BillLookupResponse(BillCategory category, String customerCode, String customerName, BigDecimal amount,
                              String period) {
        this(category, customerCode, customerName, amount, period, BigDecimal.ZERO, amount);
    }
}
