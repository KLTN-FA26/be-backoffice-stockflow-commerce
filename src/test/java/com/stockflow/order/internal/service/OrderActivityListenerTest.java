package com.stockflow.order.internal.service;

import com.stockflow.contracts.ContractChangeRequested;
import com.stockflow.contracts.ContractCustomerSigned;
import com.stockflow.contracts.ContractSignDeadlinePassed;
import com.stockflow.contracts.ContractTermsReviewDecided;
import com.stockflow.contracts.ContractTermsReviewRequested;
import com.stockflow.contracts.OrderCancellationRequested;
import com.stockflow.contracts.OrderPartialShipmentAllowed;
import com.stockflow.contracts.OrderRefundRecorded;
import com.stockflow.contracts.OrderRemainderClosed;
import com.stockflow.contracts.OrderShippingAddressChanged;
import com.stockflow.contracts.OrderShippingWarehouseChanged;
import com.stockflow.contracts.PaymentDueAtPacking;
import com.stockflow.contracts.PaymentReceiptRecorded;
import com.stockflow.contracts.PaymentReceiptVoided;
import com.stockflow.contracts.RedeliveryWithdrawn;
import com.stockflow.contracts.ReturnApproved;
import com.stockflow.contracts.ReturnAwaitingRefund;
import com.stockflow.contracts.ReturnClosed;
import com.stockflow.contracts.ReturnReceived;
import com.stockflow.contracts.ReturnRejected;
import com.stockflow.contracts.ReturnRequested;
import com.stockflow.contracts.ReturnResolved;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.contracts.ShipmentReturnSettled;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.order.internal.repository.OrderTouch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * The news that is not in the order row - a payment, a shipment, a return, a cancellation request, a refund - brings the
 * order to the top of the back-office list (SORT-COL-0303): each of these events names an order, and the listener stamps
 * it. A new event of this kind that nobody adds here is an order whose news the coordinator has to search for.
 */
class OrderActivityListenerTest {

    private final OrderTouch touch = mock(OrderTouch.class);
    private final OrderActivityListener listener = new OrderActivityListener(touch);
    private final UUID order = UUID.randomUUID();

    /** An event whose every UUID accessor answers {@link #order}: they all name the order, one way or another. */
    private <T> T naming(Class<T> type) {
        return mock(type, invocation -> invocation.getMethod().getReturnType() == UUID.class ? order
                : Mockito.RETURNS_DEFAULTS.answer(invocation));
    }

    private void touched(Runnable call) {
        Mockito.clearInvocations(touch);
        call.run();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<UUID>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(touch).touch(ids.capture());
        assertThat(ids.getValue()).contains(order);
    }

    @Test
    @DisplayName("every event that names an order stamps that order")
    void everyEventTouchesItsOrder() {
        touched(() -> listener.on(naming(ShipmentStatusChanged.class)));
        touched(() -> listener.on(naming(PaymentDueAtPacking.class)));
        touched(() -> listener.on(naming(OrderRefundRecorded.class)));
        touched(() -> listener.on(naming(OrderCancellationRequested.class)));
        touched(() -> listener.on(naming(OrderShippingAddressChanged.class)));
        touched(() -> listener.on(naming(OrderShippingWarehouseChanged.class)));
        touched(() -> listener.on(naming(OrderPartialShipmentAllowed.class)));
        touched(() -> listener.on(naming(OrderRemainderClosed.class)));
        touched(() -> listener.on(naming(ShipmentReturnSettled.class)));
        touched(() -> listener.on(naming(RedeliveryWithdrawn.class)));
        touched(() -> listener.on(naming(ReturnRequested.class)));
        touched(() -> listener.on(naming(ReturnApproved.class)));
        touched(() -> listener.on(naming(ReturnReceived.class)));
        touched(() -> listener.on(naming(ReturnRejected.class)));
        touched(() -> listener.on(naming(ReturnClosed.class)));
        touched(() -> listener.on(naming(ReturnAwaitingRefund.class)));
        touched(() -> listener.on(naming(ReturnResolved.class)));
    }

    @Test
    @DisplayName("SORT-HD-0303: the contract's own events bring its order up - signed, change asked, terms review asked or "
            + "decided, status changed")
    void contractEventsTouchTheirOrder() {
        touched(() -> listener.on(naming(ContractCustomerSigned.class)));
        touched(() -> listener.on(naming(ContractChangeRequested.class)));
        touched(() -> listener.on(naming(ContractTermsReviewRequested.class)));
        touched(() -> listener.on(naming(ContractTermsReviewDecided.class)));
        touched(() -> listener.on(naming(SalesContractStatusChanged.class)));
    }

    @Test
    @DisplayName("the signing deadline passing changes nothing on the contract, so it does not move the order")
    void aDeadlinePassingIsNotAChange() {
        boolean listened = java.util.Arrays.stream(OrderActivityListener.class.getDeclaredMethods())
                .anyMatch(method -> method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == ContractSignDeadlinePassed.class);
        assertThat(listened).isFalse();
    }

    @Test
    @DisplayName("a receipt, recorded or voided, stamps every order it paid or took money back from")
    void receiptsTouchTheOrdersOfTheirLines() {
        UUID other = UUID.randomUUID();
        listener.on(new PaymentReceiptRecorded(UUID.randomUUID(), UUID.randomUUID(), "FT1", BigDecimal.TEN, "VND",
                List.of(new PaymentReceiptRecorded.Line(UUID.randomUUID(), order, "ON_SIGNING", BigDecimal.TEN, true),
                        new PaymentReceiptRecorded.Line(UUID.randomUUID(), other, "ON_SIGNING", BigDecimal.ONE, false)),
                UUID.randomUUID(), java.time.Instant.now()));
        listener.on(new PaymentReceiptVoided(UUID.randomUUID(), UUID.randomUUID(), "FT1", BigDecimal.TEN, "VND",
                List.of(new PaymentReceiptVoided.Line(UUID.randomUUID(), order, "ON_SIGNING", BigDecimal.TEN)), false,
                UUID.randomUUID(), java.time.Instant.now()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<UUID>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(touch, Mockito.times(2)).touch(ids.capture());
        assertThat(ids.getAllValues().get(0)).containsExactlyInAnyOrder(order, other);
        assertThat(ids.getAllValues().get(1)).containsExactly(order);
    }
}
