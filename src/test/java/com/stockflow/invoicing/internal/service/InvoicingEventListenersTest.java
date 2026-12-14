package com.stockflow.invoicing.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.EInvoiceDraftFailed;
import com.stockflow.contracts.EInvoiceNeedsAttention;
import com.stockflow.contracts.DeliveryOutcomeCorrected;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceFixtures;
import com.stockflow.invoicing.internal.domain.EInvoiceRepository;
import com.stockflow.invoicing.internal.domain.EInvoiceStatus;
import com.stockflow.contracts.EInvoiceReturnUnadjusted;
import com.stockflow.contracts.OrderRemainderClosed;
import com.stockflow.contracts.ReturnResolved;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WF-05 integration items a and c: what invoicing tells the accountant when the document an event asks for cannot be
 * drawn up. Both listeners swallow the refusal (the event is not retried, nothing will change on a retry) and turn it
 * into an event the notification module puts in front of a person.
 */
class InvoicingEventListenersTest {

    private static final Instant AT = Instant.parse("2026-11-12T03:00:00Z");

    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    @Nested
    @DisplayName("a delivery corrected to a failure")
    class DeliveryCorrection {

        private final EInvoiceDrafts drafts = mock(EInvoiceDrafts.class);
        private final EInvoiceRepository invoices = mock(EInvoiceRepository.class);
        private final DeliveryCorrectionListener listener = new DeliveryCorrectionListener(drafts, invoices, events);
        private final UUID line = UUID.randomUUID();
        /** P6: the correction is heard as DeliveryOutcomeCorrected, which the order publishes with it. */
        private final DeliveryOutcomeCorrected corrected = correction("DELIVERED", "DELIVERY_FAILED", 3, 0);

        private DeliveryOutcomeCorrected correction(String from, String to, int before, int after) {
            return new DeliveryOutcomeCorrected(UUID.randomUUID(), UUID.randomUUID(),
                    corrected == null ? UUID.randomUUID() : corrected.orderId(), "SO-20261101-0007",
                    UUID.randomUUID(), corrected == null ? UUID.randomUUID() : corrected.shipmentId(),
                    "SO-20261101-0007-S1", UUID.randomUUID(), null, from, to, before, after,
                    List.of(new DeliveryOutcomeCorrected.Line(line, before)),
                    List.of(new DeliveryOutcomeCorrected.Line(line, after)), UUID.randomUUID(), AT);
        }

        @Test
        @DisplayName("WF-05 HĐ-3: an invoice still at the provider is not voided - the accountants are told it is "
                + "settled when the provider answers")
        void anInvoiceAtTheProviderWaitsForItsAnswer() {
            when(drafts.voidForCorrectedDelivery(corrected.orderId(), corrected.shipmentId()))
                    .thenReturn(EInvoiceDrafts.CorrectionOutcome.AWAITING_PROVIDER);
            EInvoice submitted = EInvoiceFixtures.in(EInvoiceStatus.SUBMITTING);
            when(invoices.findUnsettledDeliveryFailedOfShipment(corrected.shipmentId()))
                    .thenReturn(java.util.List.of(submitted));

            listener.on(corrected);

            var published = ArgumentCaptor.forClass(EInvoiceNeedsAttention.class);
            verify(events).publishEvent(published.capture());
            assertThat(published.getValue().einvoiceId()).isEqualTo(submitted.snapshot().id());
            assertThat(published.getValue().cause())
                    .isEqualTo(EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_AWAITING_PROVIDER);
        }

        @Test
        @DisplayName("review finding 5: a failure corrected back to delivered takes the marks back; any other step of "
                + "a shipment is not a correction and touches nothing")
        void aFailureCorrectedBackTakesTheMarksBack() {
            ShipmentStatusChanged restored = new ShipmentStatusChanged(UUID.randomUUID(), corrected.shipmentId(),
                    corrected.shipmentCode(), corrected.orderId(), corrected.orderNumber(), UUID.randomUUID(),
                    UUID.randomUUID(), "DELIVERY_FAILED", "DELIVERED", null, 3, null, UUID.randomUUID(), AT);
            when(drafts.restoreDelivered(corrected.orderId(), corrected.shipmentId())).thenReturn(1);

            listener.on(restored);
            listener.on(new ShipmentStatusChanged(UUID.randomUUID(), corrected.shipmentId(), corrected.shipmentCode(),
                    corrected.orderId(), corrected.orderNumber(), UUID.randomUUID(), UUID.randomUUID(), "HANDED_OVER",
                    "DELIVERED", null, 3, null, UUID.randomUUID(), AT));

            verify(drafts, times(1)).restoreDelivered(corrected.orderId(), corrected.shipmentId());
            verify(drafts, never()).voidForCorrectedDelivery(any(), any());
            verifyNoInteractions(events);
        }

        @Test
        @DisplayName("E0 M1, WF-05 BE-09/BE-11: an issued invoice the system could not reduce is the accountant's, "
                + "told why - a correction of it at the provider, or a replacement (reduced on the portal)")
        void anInvoiceBeingCorrectedIsRaised() {
            when(drafts.voidForCorrectedDelivery(corrected.orderId(), corrected.shipmentId()))
                    .thenReturn(EInvoiceDrafts.CorrectionOutcome.LEFT_FOR_ADJUSTMENT);
            when(drafts.reverseOrExplain(corrected.orderId(), corrected.shipmentId())).thenReturn(
                    new EInvoiceDrafts.Reversal(null, EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_NOT_REVERSED));
            EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
            when(invoices.findLiveOriginalOfShipment(corrected.shipmentId())).thenReturn(Optional.of(issued));

            listener.on(corrected);

            var published = ArgumentCaptor.forClass(EInvoiceNeedsAttention.class);
            verify(events).publishEvent(published.capture());
            assertThat(published.getValue().einvoiceId()).isEqualTo(issued.snapshot().id());
            assertThat(published.getValue().cause())
                    .isEqualTo(EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_NOT_REVERSED);
        }

        @Test
        @DisplayName("WF-05 HĐ-3: the provider's answer settled, the shipment delivered again meanwhile is drawn up "
                + "anew; not delivered again, nothing is drawn up; a draw-up refused is told")
        void theAnswerIsSettledAndTheRedeliveryDrawnUp() {
            UUID invoiceId = UUID.randomUUID();
            UUID order = corrected.orderId();
            UUID shipment = corrected.shipmentId();
            EInvoice.Snapshot redrawn = EInvoiceFixtures.draft().snapshot();
            when(drafts.settleCorrectedDelivery(invoiceId)).thenReturn(new EInvoiceDrafts.Settled(
                    EInvoiceDrafts.Settlement.REVERSED, order, shipment, true));
            when(drafts.drawUp(order, shipment)).thenReturn(new EInvoiceDrafts.DrawnUp(redrawn, true));

            listener.on(new DeliveryFailedInvoiceAnswered(invoiceId));
            verify(drafts).drawUp(order, shipment);

            UUID waiting = UUID.randomUUID();
            when(drafts.settleCorrectedDelivery(waiting)).thenReturn(new EInvoiceDrafts.Settled(
                    EInvoiceDrafts.Settlement.WAITING, order, shipment, true));
            listener.on(new DeliveryFailedInvoiceAnswered(waiting));
            UUID voided = UUID.randomUUID();
            when(drafts.settleCorrectedDelivery(voided)).thenReturn(new EInvoiceDrafts.Settled(
                    EInvoiceDrafts.Settlement.VOIDED, order, shipment, false));
            listener.on(new DeliveryFailedInvoiceAnswered(voided));
            verify(drafts, times(1)).drawUp(order, shipment);
            verifyNoInteractions(events);

            UUID refused = UUID.randomUUID();
            when(drafts.settleCorrectedDelivery(refused)).thenReturn(new EInvoiceDrafts.Settled(
                    EInvoiceDrafts.Settlement.VOIDED, order, shipment, true));
            when(drafts.drawUp(order, shipment)).thenThrow(new BusinessException(ErrorCode.EINVOICE_DELIVERY_TIME_MISSING));
            when(invoices.findById(refused)).thenReturn(Optional.of(EInvoiceFixtures.in(EInvoiceStatus.VOIDED_DRAFT)));
            listener.on(new DeliveryFailedInvoiceAnswered(refused));
            var failed = ArgumentCaptor.forClass(EInvoiceDraftFailed.class);
            verify(events).publishEvent(failed.capture());
            assertThat(failed.getValue().shipmentId()).isEqualTo(shipment);
            assertThat(failed.getValue().reasonCode()).isEqualTo("EINVOICE_DELIVERY_TIME_MISSING");
        }

        @Test
        @DisplayName("WF-05 HĐ-3: an issued original is reduced in full by the system - the accountants are told to "
                + "issue that draft, not to draw one up")
        void anIssuedInvoiceIsReducedByTheSystem() {
            when(drafts.voidForCorrectedDelivery(corrected.orderId(), corrected.shipmentId()))
                    .thenReturn(EInvoiceDrafts.CorrectionOutcome.LEFT_FOR_ADJUSTMENT);
            EInvoice.Snapshot reversal = EInvoice.drawUpDeliveryReversal(UUID.randomUUID(), "EINV-20261113-0009",
                    EInvoiceFixtures.in(EInvoiceStatus.ISSUED), "Giao khong thanh cong", EInvoiceFixtures.CORRECTED_ON,
                    EInvoice.Corrections.NONE).snapshot();
            when(drafts.reverseOrExplain(corrected.orderId(), corrected.shipmentId()))
                    .thenReturn(new EInvoiceDrafts.Reversal(reversal, null));

            listener.on(corrected);

            var published = ArgumentCaptor.forClass(EInvoiceNeedsAttention.class);
            verify(events).publishEvent(published.capture());
            assertThat(published.getValue().einvoiceId()).isEqualTo(reversal.id());
            assertThat(published.getValue().code()).isEqualTo("EINV-20261113-0009");
            assertThat(published.getValue().submittedAt()).isNull();
            assertThat(published.getValue().cause())
                    .isEqualTo(EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_REVERSAL_DRAWN_UP);
            verifyNoInteractions(invoices);
        }

        @Test
        @DisplayName("P6: the cartons received changed between deliveries - the drafts drawn are told to the "
                + "accountants; one at the provider is told it waits; one left to them is told why")
        void theCartonsReceivedChanged() {
            DeliveryOutcomeCorrected fewer = correction("DELIVERED", "DELIVERED_WITH_EXCEPTIONS", 3, 2);
            EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
            EInvoice.Snapshot decrease = EInvoiceFixtures.draft().snapshot();
            when(drafts.followCorrectedDelivery(fewer.orderId(), fewer.shipmentId())).thenReturn(
                    new EInvoiceDrafts.CorrectionFollowed(EInvoiceDrafts.Followed.ADJUSTED, List.of(decrease),
                            issued.snapshot()));

            listener.on(fewer);

            var told = ArgumentCaptor.forClass(EInvoiceNeedsAttention.class);
            verify(events).publishEvent(told.capture());
            assertThat(told.getValue().einvoiceId()).isEqualTo(decrease.id());
            assertThat(told.getValue().cause()).isEqualTo(EInvoiceNeedsAttention.Cause.DELIVERY_CORRECTED_DRAWN_UP);

            EInvoice submitting = EInvoiceFixtures.in(EInvoiceStatus.SUBMITTING);
            when(drafts.followCorrectedDelivery(fewer.orderId(), fewer.shipmentId())).thenReturn(
                    new EInvoiceDrafts.CorrectionFollowed(EInvoiceDrafts.Followed.AWAITING_PROVIDER, List.of(),
                            submitting.snapshot()));
            listener.on(fewer);
            when(drafts.followCorrectedDelivery(fewer.orderId(), fewer.shipmentId())).thenReturn(
                    new EInvoiceDrafts.CorrectionFollowed(EInvoiceDrafts.Followed.LEFT_FOR_ACCOUNTANT, List.of(),
                            issued.snapshot()));
            listener.on(fewer);
            verify(events, times(3)).publishEvent(told.capture());
            assertThat(told.getAllValues()).extracting(EInvoiceNeedsAttention::cause).endsWith(
                    EInvoiceNeedsAttention.Cause.DELIVERY_CORRECTED_AWAITING_PROVIDER,
                    EInvoiceNeedsAttention.Cause.DELIVERY_CORRECTED_NOT_ADJUSTED);
            verify(drafts, never()).voidForCorrectedDelivery(any(), any());
        }

        @Test
        @DisplayName("P6: a failure corrected to a delivery of every carton takes the marks back and draws nothing "
                + "(its OrderDelivered does); to a delivery with exceptions it follows the cartons received; nothing "
                + "received changed, nothing followed")
        void aFailureCorrectedToADelivery() {
            listener.on(correction("DELIVERY_FAILED", "DELIVERED", 0, 3));
            verify(drafts).restoreDelivered(corrected.orderId(), corrected.shipmentId());
            verify(drafts, never()).followCorrectedDelivery(any(), any());

            when(drafts.followCorrectedDelivery(corrected.orderId(), corrected.shipmentId())).thenReturn(
                    new EInvoiceDrafts.CorrectionFollowed(EInvoiceDrafts.Followed.UNCHANGED, List.of(), null));
            listener.on(correction("DELIVERY_FAILED", "DELIVERED_WITH_EXCEPTIONS", 0, 2));
            verify(drafts, times(1)).followCorrectedDelivery(corrected.orderId(), corrected.shipmentId());

            listener.on(correction("DELIVERED_WITH_EXCEPTIONS", "DELIVERED_WITH_EXCEPTIONS", 2, 2));
            verify(drafts, times(1)).followCorrectedDelivery(corrected.orderId(), corrected.shipmentId());
            verifyNoInteractions(events);
        }

        @Test
        @DisplayName("a draft voided: nothing to tell")
        void aVoidedDraftIsQuiet() {
            when(drafts.voidForCorrectedDelivery(corrected.orderId(), corrected.shipmentId()))
                    .thenReturn(EInvoiceDrafts.CorrectionOutcome.VOIDED);

            listener.on(corrected);

            verifyNoInteractions(events, invoices);
        }
    }

    @Nested
    @DisplayName("the rest of the shipping fee, when an order's remainder is closed")
    class ShippingFeeRest {

        private final EInvoiceDrafts drafts = mock(EInvoiceDrafts.class);
        private final OrderRemainderClosedListener listener = new OrderRemainderClosedListener(drafts, events);
        private final OrderRemainderClosed closed = new OrderRemainderClosed(UUID.randomUUID(), "SO-20261101-0007",
                UUID.randomUUID(), "CUSTOMER_REQUEST", List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, "VND", UUID.randomUUID(), AT, UUID.randomUUID());

        @Test
        @DisplayName("a refusal announces a failed draft that names the order and no shipment")
        void aRefusalIsAnnouncedWithoutAShipment() {
            when(drafts.drawUpShippingFeeRest(closed.orderId(), AT))
                    .thenThrow(new BusinessException(ErrorCode.EINVOICE_NOT_INVOICEABLE));

            listener.on(closed);

            var published = ArgumentCaptor.forClass(Object.class);
            verify(events).publishEvent(published.capture());
            assertThat(published.getValue()).isEqualTo(new EInvoiceDraftFailed(closed.orderId(),
                    "SO-20261101-0007", null, "EINVOICE_NOT_INVOICEABLE"));
        }

        @Test
        @DisplayName("nothing left to invoice: nothing to announce")
        void nothingLeft() {
            when(drafts.drawUpShippingFeeRest(closed.orderId(), AT)).thenReturn(Optional.empty());

            listener.on(closed);

            verifyNoInteractions(events);
        }
    }

    @Nested
    @DisplayName("adjustments for a resolved return")
    class Returns {

        private final EInvoiceCorrections corrections = mock(EInvoiceCorrections.class);
        private final ReturnResolvedListener listener = new ReturnResolvedListener(corrections, events);
        private final UUID lineA = UUID.randomUUID();
        private final UUID lineB = UUID.randomUUID();

        private ReturnResolved resolved(boolean vat) {
            return new ReturnResolved(UUID.randomUUID(), "RMA-20261112-0001", UUID.randomUUID(), "SO-20261101-0007",
                    UUID.randomUUID(), null, null, BigDecimal.ZERO, new BigDecimal("300000"), BigDecimal.ZERO, "VND",
                    vat, List.of(
                            new ReturnResolved.Line(lineA, "CUP-12OZ", 50, 0, 50, new BigDecimal("100000")),
                            new ReturnResolved.Line(lineB, "LID-90", 100, 0, 100, new BigDecimal("200000")),
                            new ReturnResolved.Line(lineB, "LID-90", 20, 20, 0, BigDecimal.ZERO)),
                    UUID.randomUUID(), AT);
        }

        private EInvoiceReturnUnadjusted announced() {
            var published = ArgumentCaptor.forClass(Object.class);
            verify(events).publishEvent(published.capture());
            return (EInvoiceReturnUnadjusted) published.getValue();
        }

        @Test
        @DisplayName("refunded goods no issued invoice carries: NOT_ON_AN_ISSUED_INVOICE with what is left")
        void unplacedGoodsAreAnnounced() {
            ReturnResolved event = resolved(true);
            when(corrections.drawUpForReturn(event)).thenReturn(
                    new EInvoiceCorrections.ReturnAdjustments(List.of(), Map.of(lineA, 30L)));

            listener.on(event);

            EInvoiceReturnUnadjusted sent = announced();
            assertThat(sent.cause()).isEqualTo(EInvoiceReturnUnadjusted.Cause.NOT_ON_AN_ISSUED_INVOICE);
            assertThat(sent.orderLines()).isEqualTo(1);
            assertThat(sent.pieces()).isEqualTo(30);
            assertThat(sent.reasonCode()).isNull();
            assertThat(sent.returnRequestId()).isEqualTo(event.returnRequestId());
            assertThat(sent.resolvedAt()).isEqualTo(AT);
        }

        @Test
        @DisplayName("a refusal: REFUSED with its code and every refunded piece, by order line")
        void aRefusalIsAnnounced() {
            ReturnResolved event = resolved(true);
            when(corrections.drawUpForReturn(event))
                    .thenThrow(new BusinessException(ErrorCode.EINVOICE_PROVIDER_CANNOT_CORRECT));

            listener.on(event);

            EInvoiceReturnUnadjusted sent = announced();
            assertThat(sent.cause()).isEqualTo(EInvoiceReturnUnadjusted.Cause.REFUSED);
            assertThat(sent.reasonCode()).isEqualTo("EINVOICE_PROVIDER_CANNOT_CORRECT");
            assertThat(sent.orderLines()).as("a line with no credited pieces is not owed").isEqualTo(2);
            assertThat(sent.pieces()).isEqualTo(150);
        }

        @Test
        @DisplayName("everything adjusted, or no VAT adjustment asked for: nothing to announce")
        void nothingOwed() {
            ReturnResolved event = resolved(true);
            when(corrections.drawUpForReturn(event))
                    .thenReturn(new EInvoiceCorrections.ReturnAdjustments(List.of(), Map.of()));

            listener.on(event);
            listener.on(resolved(false));

            verify(corrections, times(1)).drawUpForReturn(any());
            verifyNoInteractions(events);
        }

        @Test
        @DisplayName("the return's adjustments commit on their own: a failure in them never rolls back the caller")
        void drawnUpInATransactionOfTheirOwn() throws NoSuchMethodException {
            Transactional tx = EInvoiceCorrections.class.getMethod("drawUpForReturn", ReturnResolved.class)
                    .getAnnotation(Transactional.class);

            assertThat(tx).isNotNull();
            assertThat(tx.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        }
    }
}
