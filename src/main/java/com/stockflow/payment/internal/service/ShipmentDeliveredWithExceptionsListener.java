package com.stockflow.payment.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A shipment delivered with exceptions (kltn-docs 09 §4.3 step 4, 15 BR-34, BR-38; delivery round P5) makes nothing due
 * here, on purpose. Its after-delivery installment is split by value - the part of the cartons received due on the
 * delivery day, the rest a child installment "phần còn lại" due with the make-up delivery or reduced by the reduction -
 * and that split is P8's, on the same merge. Until then no amount is guessed: the order is not delivered in full while
 * its shortfall waits ({@code OrderShipment.pending}), so {@code OrderDelivered} never comes for it and the installment
 * stays NOT_DUE. Heard and logged, so the gap shows.
 */
@Component("paymentShipmentDeliveredWithExceptionsListener")
class ShipmentDeliveredWithExceptionsListener {

    private static final Logger log = LoggerFactory.getLogger(ShipmentDeliveredWithExceptionsListener.class);

    @ApplicationModuleListener
    public void on(ShipmentDeliveredWithExceptions event) {
        log.info("Shipment {} of order {} delivered with exceptions ({} received, {} refused, {} missing): no "
                        + "installment comes due until the split of P8", LogSafe.text(event.shipmentCode()),
                LogSafe.text(event.orderNumber()), event.receivedCartons(), event.refusedCartons(),
                event.missingCartons());
    }
}
