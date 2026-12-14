package com.stockflow.payment.internal.service;

import com.stockflow.contracts.DeliveryOutcomeCorrected;
import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * P8 (kltn-docs 15 §4.1 step 2a, BR-38; TT-9, TT-20): a delivery with exceptions, and a correction of a delivery's
 * result, are worked into the installments from the order's facts ({@link InstallmentService#deliveredWithExceptions});
 * the listeners only hand the order over - P5 and P6 had them log and do nothing.
 */
class ShipmentDeliveredWithExceptionsListenerTest {

    private static final UUID ORDER = UUID.randomUUID();

    @Test
    @DisplayName("a delivery with exceptions: the batch's installments are split from the order's facts")
    void splitsFromTheFacts() {
        InstallmentService installments = mock(InstallmentService.class);
        new ShipmentDeliveredWithExceptionsListener(installments).on(new ShipmentDeliveredWithExceptions(
                UUID.randomUUID(), ORDER, "SO-1", UUID.randomUUID(), UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(),
                LocalDate.of(2026, 12, 12), 8, 1, 1, List.of(new ShipmentDeliveredWithExceptions.Line(UUID.randomUUID(),
                "CUP-12OZ", 8, 1, 1, Map.of("WET", 1))), UUID.randomUUID(), Instant.parse("2026-12-12T03:00:00Z")));
        verify(installments).deliveredWithExceptions(ORDER, false);
        verifyNoMoreInteractions(installments);
    }

    @Test
    @DisplayName("a correction of the cartons received: the split follows them; only a correction to a failure takes "
            + "milestones back")
    void followsACorrection() {
        InstallmentService installments = mock(InstallmentService.class);
        DeliveryOutcomeCorrectedListener listener = new DeliveryOutcomeCorrectedListener(installments);
        listener.on(corrected("DELIVERED_WITH_EXCEPTIONS"));
        verify(installments).deliveredWithExceptions(ORDER, false);
        listener.on(corrected("DELIVERY_FAILED"));
        verify(installments).deliveredWithExceptions(ORDER, true);
        verifyNoMoreInteractions(installments);
    }

    private static DeliveryOutcomeCorrected corrected(String to) {
        return new DeliveryOutcomeCorrected(UUID.randomUUID(), UUID.randomUUID(), ORDER, "SO-1", UUID.randomUUID(),
                UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(), LocalDate.of(2026, 12, 12),
                "DELIVERED_WITH_EXCEPTIONS", to, 8, 9, List.of(), List.of(), UUID.randomUUID(),
                Instant.parse("2026-12-13T03:00:00Z"));
    }
}
