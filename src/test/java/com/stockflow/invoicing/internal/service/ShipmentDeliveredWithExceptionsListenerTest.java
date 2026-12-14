package com.stockflow.invoicing.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.EInvoiceDraftFailed;
import com.stockflow.contracts.EInvoiceNeedsAttention;
import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P6 (21 §4.1): a shipment delivered with exceptions is drawn up by the cartons received - the draft is what the order
 * says it delivered ({@code DeliveredShipments}, tested in the order module) - and the accountants are told; a refusal
 * is told as any delivery's; the draft found again is told nothing twice.
 */
class ShipmentDeliveredWithExceptionsListenerTest {

    private final EInvoiceDrafts drafts = mock(EInvoiceDrafts.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ShipmentDeliveredWithExceptionsListener listener =
            new ShipmentDeliveredWithExceptionsListener(drafts, events);
    private final ShipmentDeliveredWithExceptions event = new ShipmentDeliveredWithExceptions(UUID.randomUUID(),
            UUID.randomUUID(), "SO-1", UUID.randomUUID(), UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(),
            LocalDate.of(2026, 12, 12), 8, 1, 1, List.of(new ShipmentDeliveredWithExceptions.Line(UUID.randomUUID(),
            "CUP-12OZ", 8, 1, 1, Map.of("WET", 1))), UUID.randomUUID(), Instant.parse("2026-12-12T03:00:00Z"));

    @Test
    @DisplayName("the draft by the cartons received is drawn up and the accountants told")
    void drawsUpAndTells() {
        EInvoice.Snapshot draft = EInvoiceFixtures.draft().snapshot();
        when(drafts.drawUp(event.orderId(), event.shipmentId())).thenReturn(new EInvoiceDrafts.DrawnUp(draft, true));

        listener.on(event);

        var told = ArgumentCaptor.forClass(EInvoiceNeedsAttention.class);
        verify(events).publishEvent(told.capture());
        assertThat(told.getValue().einvoiceId()).isEqualTo(draft.id());
        assertThat(told.getValue().cause()).isEqualTo(EInvoiceNeedsAttention.Cause.EXCEPTIONS_DRAWN_UP);
    }

    @Test
    @DisplayName("heard again: the draft is found, nothing is told twice")
    void heardAgain() {
        when(drafts.drawUp(event.orderId(), event.shipmentId()))
                .thenReturn(new EInvoiceDrafts.DrawnUp(EInvoiceFixtures.draft().snapshot(), false));

        listener.on(event);

        verifyNoInteractions(events);
    }

    @Test
    @DisplayName("a refusal is told as a draft that failed, and the event completes")
    void aRefusalIsTold() {
        when(drafts.drawUp(event.orderId(), event.shipmentId()))
                .thenThrow(new BusinessException(ErrorCode.EINVOICE_NOT_INVOICEABLE));

        listener.on(event);

        var failed = ArgumentCaptor.forClass(EInvoiceDraftFailed.class);
        verify(events).publishEvent(failed.capture());
        assertThat(failed.getValue().reasonCode()).isEqualTo("EINVOICE_NOT_INVOICEABLE");
        assertThat(failed.getValue().shipmentId()).isEqualTo(event.shipmentId());
    }
}
