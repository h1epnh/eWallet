package com.ewalletlab.topupservice.web;

import com.ewalletlab.topupservice.domain.BankTransferOutRequest;
import com.ewalletlab.topupservice.domain.TopupStatus;
import com.ewalletlab.topupservice.repository.BankTransferOutRequestRepository;
import com.ewalletlab.topupservice.service.BankTransferOutMutationExecutor;
import com.ewalletlab.topupservice.service.IpnSignatureVerifier;
import com.ewalletlab.topupservice.web.dto.IpnRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Confirms or fails an outbound bank transfer. Unlike {@link IpnController} (top-up: IPN success
 * triggers the ONLY credit), the wallet was already debited synchronously when the transfer was
 * initiated — so here, CONFIRMED needs no wallet action, and FAILED must refund the sender. Same
 * protections as IpnController (issue #52): signature, replay window, amount match.
 */
@RestController
public class BankTransferOutIpnController {

    private static final Logger log = LoggerFactory.getLogger(BankTransferOutIpnController.class);

    private final BankTransferOutRequestRepository repository;
    private final BankTransferOutMutationExecutor mutationExecutor;
    private final IpnSignatureVerifier signatureVerifier;

    public BankTransferOutIpnController(BankTransferOutRequestRepository repository,
                                         BankTransferOutMutationExecutor mutationExecutor,
                                         IpnSignatureVerifier signatureVerifier) {
        this.repository = repository;
        this.mutationExecutor = mutationExecutor;
        this.signatureVerifier = signatureVerifier;
    }

    @PostMapping("/ipn/bank-transfer-out")
    public ResponseEntity<Void> handleIpn(@RequestBody IpnRequest ipn) {
        if (!signatureVerifier.isSignatureValid(ipn)) {
            log.warn("Rejected bank-transfer-out IPN with invalid signature for orderId={}", ipn.orderId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!signatureVerifier.isWithinReplayWindow(ipn, System.currentTimeMillis())) {
            log.warn("Rejected bank-transfer-out IPN outside replay window for orderId={}", ipn.orderId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        BankTransferOutRequest request = repository.findByOrderId(ipn.orderId()).orElse(null);
        if (request == null) {
            log.warn("Bank-transfer-out IPN for unknown orderId={}", ipn.orderId());
            return ResponseEntity.noContent().build();
        }
        if (request.getStatus() != TopupStatus.PENDING) {
            log.info("Bank-transfer-out IPN for orderId={} already processed (status={}), ignoring duplicate",
                ipn.orderId(), request.getStatus());
            return ResponseEntity.noContent().build();
        }

        if (request.getAmount().compareTo(java.math.BigDecimal.valueOf(ipn.amount())) != 0) {
            log.warn("Rejected bank-transfer-out IPN for orderId={}: amount {} does not match {}",
                ipn.orderId(), ipn.amount(), request.getAmount());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        boolean success = ipn.resultCode() == 0;
        // Atomic PENDING -> final transition: only the single winner refunds (issue #52 race fix).
        // FAILED: transition + refund outbox row in one transaction (TD-16 / #134), no HTTP inside it.
        boolean won;
        if (success) {
            won = repository.transitionFromPending(ipn.orderId(), TopupStatus.CONFIRMED) > 0;
        } else {
            log.warn("Bank-transfer-out orderId={} failed at the bank — enqueueing refund for sender {}",
                ipn.orderId(), request.getUserId());
            won = mutationExecutor.failAndEnqueueRefund(ipn.orderId(),
                "Hoàn tiền do chuyển khoản ra ngân hàng thất bại");
        }
        if (!won) {
            log.info("Bank-transfer-out IPN for orderId={} lost the race / already processed, ignoring", ipn.orderId());
            return ResponseEntity.noContent().build();
        }

        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }
}
