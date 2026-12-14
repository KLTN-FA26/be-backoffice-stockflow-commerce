package com.stockflow.payment.internal.service;

import com.stockflow.contracts.FailedDeliveryTerminated;
import com.stockflow.contracts.HoldForCustomerDecided;
import com.stockflow.contracts.OrderReduced;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * P8: what the delivery failure cases and the reductions of the order module (P7) do to the money once they committed
 * (kltn-docs 15 §4.1, §4.6 steps 19a-19b, BR-34, BR-37; TT-6, TT-21). The money a reduction takes off is settled in its
 * own transaction ({@link ReductionMoneyService}); here only what follows from the order's new facts.
 */
@Component("paymentDeliveryMoneyListeners")
class DeliveryMoneyListeners {

    private final InstallmentService installments;
    private final CustomerPayableService payables;

    DeliveryMoneyListeners(InstallmentService installments, CustomerPayableService payables) {
        this.installments = installments;
        this.payables = payables;
    }

    /** TT-6, BR-34: the goods kept for the customer - the batch's installments after delivery are due from today. */
    @ApplicationModuleListener
    public void on(HoldForCustomerDecided event) {
        installments.heldForCustomer(event.orderId(), event.deliveryBatchId(), event.decidedAt(), event.dueFrom());
    }

    /**
     * A reduction may settle the batch's shortfall - the remainder, if anything is left of it, falls due from then (15
     * BR-38) - or the whole order (TT-21: its own {@code OrderDelivered} does that).
     */
    @ApplicationModuleListener
    public void on(OrderReduced event) {
        installments.deliveredWithExceptions(event.orderId(), false);
    }

    /** 15 §4.6 step 19a: what the termination's closure made payable reads as the termination's. */
    @ApplicationModuleListener
    public void on(FailedDeliveryTerminated event) {
        payables.markTermination(event.orderId(), event.decidedAt(), event.caseId());
    }
}
