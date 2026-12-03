package com.stockflow.order.internal.service;

import com.stockflow.contracts.ContractChangeRequested;
import com.stockflow.contracts.ContractCustomerSigned;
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
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;


/**
 * Brings an order to the top of the back-office list when something that is part of it moves outside its own row: a
 * payment against one of its installments, a shipment on its way, a return, a cancellation request, a refund.
 *
 * <p>The list is ordered by when each order last changed (owner decision SORT-COL-0303), and the order row records a
 * change only when one of its own columns does. These facts live in other tables - often in other modules - so the
 * order would stay where it was while the coordinator's news is about it; he would have to search for it. Each of them
 * is announced as an event already, which is why this is a listener and not a call from every place that causes one.</p>
 *
 * <p>The contract is part of the order the coordinator reads (owner decision SORT-HD-0303): a contract is tied to one order
 * ({@code sales_contract.order_id} is unique), and each event of the contract that changes what the order's list or detail
 * shows brings that order up - the customer signed, asked for a change, a terms review was asked for or decided, the
 * contract changed status. {@code ContractSignDeadlinePassed} is left out on purpose: it announces that a clock ran out
 * ("nothing is cancelled or changed on the contract", {@link ContractSignDeadlineService}), and moving every order whose
 * deadline passed to the top each night would bury the orders somebody actually dealt with.</p>
 *
 * <p>Synchronous ({@code @EventListener}, not an {@code @ApplicationModuleListener}): it runs in the publisher's
 * transaction, so the stamp commits with the news and the list never shows one without the other. It does nothing the
 * publisher could be refused by - one bulk statement that never moves a stamp back.</p>
 */
@Component
class OrderActivityListener {

    private final OrderTouch touch;

    OrderActivityListener(OrderTouch touch) {
        this.touch = touch;
    }

    @EventListener
    @Transactional
    public void on(PaymentReceiptRecorded event) {
        touch.touch(event.lines().stream().map(PaymentReceiptRecorded.Line::orderId).toList());
    }

    @EventListener
    @Transactional
    public void on(PaymentReceiptVoided event) {
        touch.touch(event.lines().stream().map(PaymentReceiptVoided.Line::orderId).toList());
    }

    @EventListener
    @Transactional
    public void on(OrderRefundRecorded event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ShipmentStatusChanged event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(PaymentDueAtPacking event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(OrderCancellationRequested event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(OrderShippingAddressChanged event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(OrderShippingWarehouseChanged event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(OrderPartialShipmentAllowed event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(OrderRemainderClosed event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ShipmentReturnSettled event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(RedeliveryWithdrawn event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnRequested event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnApproved event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnReceived event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnRejected event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnClosed event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnAwaitingRefund event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ReturnResolved event) {
        touch.touch(java.util.Arrays.asList(event.orderId(), event.replacementOrderId()));
    }

    @EventListener
    @Transactional
    public void on(ContractCustomerSigned event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ContractChangeRequested event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ContractTermsReviewRequested event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(ContractTermsReviewDecided event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }

    @EventListener
    @Transactional
    public void on(SalesContractStatusChanged event) {
        touch.touch(java.util.Collections.singletonList(event.orderId()));
    }
}
