package com.stockflow.payment.internal.service;

import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A shipment delivered with exceptions (kltn-docs 09 §4.3 step 4, 15 §4.1 step 2a, BR-34, BR-38; TT-10): the
 * after-delivery installments tied to its batch are split by value once the batch's first delivery is over - the share
 * of the cartons received due from the delivery day, the rest a remainder ("phần còn lại") due when the make-up
 * delivery (or the reduction) settles the batch ({@link InstallmentService#deliveredWithExceptions}). Worked out from
 * the order's facts, never the event alone: heard twice, or after a later event, it changes nothing more.
 */
@Component("paymentShipmentDeliveredWithExceptionsListener")
class ShipmentDeliveredWithExceptionsListener {

    private final InstallmentService installments;

    ShipmentDeliveredWithExceptionsListener(InstallmentService installments) {
        this.installments = installments;
    }

    @ApplicationModuleListener
    public void on(ShipmentDeliveredWithExceptions event) {
        installments.deliveredWithExceptions(event.orderId(), false);
    }
}
