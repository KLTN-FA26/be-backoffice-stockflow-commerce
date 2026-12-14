package com.stockflow.payment.internal.service;

import com.stockflow.contracts.DeliveryOutcomeCorrected;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A delivery result corrected by the warehouse manager (kltn-docs 09 §4.3 step 10, 15 §4.6 step 19d, BR-38; TT-9,
 * TT-20): the split of the batch's after-delivery installments follows the cartons received now - the remainder due at
 * once by the first delivery's day when nothing is missing any more, the share worked out again while something still
 * is, the original not due while the delivery is a failure ({@link InstallmentService#deliveredWithExceptions}). A
 * correction to a delivery of every carton is also an {@code OrderDelivered}, as before P6.
 */
@Component("paymentDeliveryOutcomeCorrectedListener")
class DeliveryOutcomeCorrectedListener {

    private final InstallmentService installments;

    DeliveryOutcomeCorrectedListener(InstallmentService installments) {
        this.installments = installments;
    }

    @ApplicationModuleListener
    public void on(DeliveryOutcomeCorrected event) {
        // Only a correction to a failure takes milestones back (as DeliveryCorrectedListener's DELIVERED -> FAILED); one
        // that changes the cartons received re-splits and follows the order as any delivery does.
        installments.deliveredWithExceptions(event.orderId(), "DELIVERY_FAILED".equals(event.status()));
    }
}
