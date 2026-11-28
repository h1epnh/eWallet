package com.ewalletlab.billpaymentservice.service;

import com.ewalletlab.billpaymentservice.domain.BillCategory;
import com.ewalletlab.billpaymentservice.domain.BillPayment;
import com.ewalletlab.billpaymentservice.domain.PaymentSource;
import com.ewalletlab.billpaymentservice.repository.AutoBillRegistrationRepository;
import com.ewalletlab.billpaymentservice.repository.BillPaymentRepository;
import com.ewalletlab.billpaymentservice.web.dto.BillLookupResponse;
import com.ewalletlab.billpaymentservice.web.dto.BillPayRequestDto;
import com.ewalletlab.billpaymentservice.web.dto.BillPaymentReceiptDto;
import com.ewalletlab.billpaymentservice.web.dto.RegisterAutoBillRequestDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Issue #42 - TUITION category with a flat 5.000đ platform fee stored apart from the bill amount. */
class BillPaymentServiceTests {

    private static final BigDecimal FEE = new BigDecimal("5000");
    private final UUID user = UUID.randomUUID();
    private WalletServiceClient wallet;
    private LoyaltyServiceClient loyalty;
    private BnplServiceClient bnpl;
    private BillPaymentRepository billRepo;
    private BillPaymentService service;

    @BeforeEach
    void setUp() {
        wallet = mock(WalletServiceClient.class);
        loyalty = mock(LoyaltyServiceClient.class);
        bnpl = mock(BnplServiceClient.class);
        billRepo = mock(BillPaymentRepository.class);
        when(billRepo.saveAndFlush(any(BillPayment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(billRepo.save(any(BillPayment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(wallet.debit(any(), any(), anyString(), anyString(), anyBoolean()))
            .thenReturn(new WalletServiceClient.DebitResult(user, new BigDecimal("1000000")));
        service = new BillPaymentService(billRepo, mock(AutoBillRegistrationRepository.class), wallet, loyalty, bnpl);
    }

    private BigDecimal due(BillCategory c, String code) {
        return service.lookup(c, code).amount();
    }

    @Test
    void lookupTuition_showsFeeApartFromAmount() {
        BillLookupResponse r = service.lookup(BillCategory.TUITION, "HS0001");
        assertEquals(FEE, r.platformFee());
        assertEquals(r.amount().add(FEE), r.totalAmount());
    }

    @Test
    void lookupOtherCategory_hasNoFee() {
        BillLookupResponse r = service.lookup(BillCategory.ELECTRICITY, "PE01001234");
        assertEquals(0, BigDecimal.ZERO.compareTo(r.platformFee()));
        assertEquals(r.amount(), r.totalAmount());
    }

    @Test
    void payTuition_debitsDuePlusFee_storesFeeSeparately_receiptSplits() {
        BigDecimal due = due(BillCategory.TUITION, "HS0002");

        BillPaymentReceiptDto r = service.pay(new BillPayRequestDto(user, BillCategory.TUITION, "HS0002", false, null));

        ArgumentCaptor<BigDecimal> amount = ArgumentCaptor.forClass(BigDecimal.class);
        ArgumentCaptor<String> note = ArgumentCaptor.forClass(String.class);
        verify(wallet).debit(eq(user), amount.capture(), eq("TUITION:HS0002"), note.capture(), eq(false));
        assertEquals(due.add(FEE), amount.getValue());
        assertTrue(note.getValue().contains("học phí"));
        assertTrue(note.getValue().contains("phí dịch vụ 5.000đ"));
        assertEquals(due, r.amount());
        assertEquals(due, r.finalAmount());
        assertEquals(FEE, r.platformFee());
        assertEquals(due.add(FEE), r.totalCharged());
        ArgumentCaptor<BillPayment> saved = ArgumentCaptor.forClass(BillPayment.class);
        verify(billRepo, atLeastOnce()).save(saved.capture());
        assertEquals(FEE, saved.getValue().getPlatformFee());
        assertEquals(due, saved.getValue().getFinalAmount());
    }

    @Test
    void payOtherCategory_noFee_behaviourUnchanged() {
        BigDecimal due = due(BillCategory.ELECTRICITY, "PE01001234");

        BillPaymentReceiptDto r = service.pay(new BillPayRequestDto(user, BillCategory.ELECTRICITY, "PE01001234", false, null));

        verify(wallet).debit(eq(user), eq(due), eq("ELECTRICITY:PE01001234"), argThat(n -> !n.contains("phí dịch vụ")), eq(false));
        assertEquals(0, BigDecimal.ZERO.compareTo(r.platformFee()));
        assertEquals(due, r.totalCharged());
    }

    @Test
    void payTuitionWithVoucher_discountOnlyOnDue_feeStays5000() {
        BigDecimal due = due(BillCategory.TUITION, "HS0003");
        UUID voucher = UUID.randomUUID();
        when(loyalty.claimVoucher(any(), any(), eq("TUITION"), eq(due), any()))
            .thenReturn(new LoyaltyServiceClient.ClaimResult(voucher, "C", "T", new BigDecimal("10000")));

        BillPaymentReceiptDto r = service.pay(new BillPayRequestDto(user, BillCategory.TUITION, "HS0003", false, voucher));

        verify(wallet).debit(eq(user), eq(due.subtract(new BigDecimal("10000")).add(FEE)), anyString(), anyString(), eq(false));
        assertEquals(FEE, r.platformFee());
        assertEquals(due.subtract(new BigDecimal("10000")), r.finalAmount());
        assertEquals(new BigDecimal("10000"), r.discountAmount());
    }

    @Test
    void payTuition_saveFails_refundsFullCharge() {
        BigDecimal due = due(BillCategory.TUITION, "HS0004");
        when(billRepo.save(any(BillPayment.class))).thenThrow(new RuntimeException("db down"));

        assertThrows(ResponseStatusException.class,
            () -> service.pay(new BillPayRequestDto(user, BillCategory.TUITION, "HS0004", false, null)));

        verify(wallet).credit(eq(user), eq(due.add(FEE)), eq("REFUND"), anyString(), anyString());
    }

    @Test
    void payTuitionFromBnpl_drawsDuePlusFee() {
        BigDecimal due = due(BillCategory.TUITION, "HS0005");
        when(bnpl.getWallet(user)).thenReturn(new BnplServiceClient.BnplWalletDto(true, new BigDecimal("5000000"),
            new BigDecimal("5000000"), BigDecimal.ZERO, BigDecimal.ZERO));
        when(bnpl.draw(eq(user), any(), anyString())).thenReturn(new BnplServiceClient.BnplWalletDto(true,
            new BigDecimal("5000000"), new BigDecimal("4000000"), BigDecimal.ZERO, BigDecimal.ZERO));

        BillPaymentReceiptDto r = service.pay(new BillPayRequestDto(user, BillCategory.TUITION, "HS0005", false, null,
            PaymentSource.BNPL_WALLET));

        verify(bnpl).draw(eq(user), eq(due.add(FEE)), anyString());
        assertEquals(FEE, r.platformFee());
        assertEquals(due.add(FEE), r.totalCharged());
    }

    @Test
    void autoDebitForTuition_isRejected_oneOffOnly() {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> service.registerAutoBill(
            new RegisterAutoBillRequestDto(user, BillCategory.TUITION, "HS0006", new BigDecimal("2000000"), 5)));
        assertEquals(HttpStatus.BAD_REQUEST, e.getStatusCode());
    }
}
