package com.stockflow.procurement.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * WF-05 redelivery (team decision 2026-12-03): on a carrier's return for a reason Sales decide - its cartons going back
 * to the dispatch areas they left from - the warehouse sends a carton it finds damaged into a quarantine area instead,
 * carton by carton; nothing else of the return is put away.
 */
class ReturnReceiptCartonQuarantineTest {

    private static final Instant NOW = Instant.parse("2026-12-03T03:00:00Z");
    private static final UUID CLERK = UUID.randomUUID();
    private static final UUID QC = UUID.randomUUID();

    private static ReturnReceipt toDispatch() {
        return ReturnReceipt.forShipment(UUID.randomUUID(), "GR-RET-9", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), null, CLERK, null, NOW);
    }

    private static ReturnReceipt.Carton carton(UUID packageId, int counted) {
        return new ReturnReceipt.Carton(UUID.randomUUID(), packageId, "LPN-0001", "CUP-12OZ", "LOT-1", 24, null, CLERK,
                NOW, counted, CLERK).from(ReturnReceipt.Carton.FAILED_SHIPMENT);
    }

    private static ErrorCode code(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("a damaged carton is sent into quarantine, and back to its dispatch area again; a rescan keeps the choice")
    void sentIntoQuarantineAndBack() {
        ReturnReceipt receipt = toDispatch();
        UUID pkg = UUID.randomUUID();
        receipt.scan(carton(pkg, 24));

        assertThat(receipt.quarantine(pkg, QC).quarantined()).isTrue();
        receipt.scan(new ReturnReceipt.Carton(UUID.randomUUID(), pkg, "LPN-0001", "CUP-12OZ", "LOT-1", 24, "dented",
                CLERK, NOW, 24, CLERK).from(ReturnReceipt.Carton.FAILED_SHIPMENT));
        assertThat(receipt.cartons().getFirst().quarantineLocationId()).as("a note added keeps the choice").isEqualTo(QC);
        assertThat(receipt.quarantine(pkg, null).quarantined()).isFalse();
    }

    @Test
    @DisplayName("an opened carton goes into no stock, so into no quarantine; a carton not on the receipt is refused")
    void openedOrUnknownRefused() {
        ReturnReceipt receipt = toDispatch();
        UUID opened = UUID.randomUUID();
        receipt.scan(carton(opened, 10));

        assertThat(code(catchThrowable(() -> receipt.quarantine(opened, QC)))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(code(catchThrowable(() -> receipt.quarantine(UUID.randomUUID(), QC))))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("a receipt whose cartons all go into its quarantine area (LOST / DAMAGED, a return request) has no "
            + "per-carton choice")
    void receiptAreaTakesEveryCarton() {
        ReturnReceipt receipt = ReturnReceipt.forShipment(UUID.randomUUID(), "GR-RET-8", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), QC, CLERK, null, NOW);
        UUID pkg = UUID.randomUUID();
        receipt.scan(carton(pkg, 24));

        assertThat(code(catchThrowable(() -> receipt.quarantine(pkg, UUID.randomUUID()))))
                .isEqualTo(ErrorCode.INVALID_RECEIPT_TRANSITION);
    }
}
