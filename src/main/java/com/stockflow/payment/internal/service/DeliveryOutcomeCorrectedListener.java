package com.stockflow.payment.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.DeliveryOutcomeCorrected;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A delivery result corrected by the warehouse manager (kltn-docs 09 §4.3 step 10, 15 BR-34, BR-38; delivery round P6)
 * changes nothing here yet, on purpose: the installment split by the cartons received - and its child installment
 * following a correction - is P8's, on the same merge. What the order already tells payment is unchanged: a correction
 * to a delivery of every carton is an {@code OrderDelivered}, as before P6. Heard and logged, so the gap shows.
 */
@Component("paymentDeliveryOutcomeCorrectedListener")
class DeliveryOutcomeCorrectedListener {

    private static final Logger log = LoggerFactory.getLogger(DeliveryOutcomeCorrectedListener.class);

    @ApplicationModuleListener
    public void on(DeliveryOutcomeCorrected event) {
        log.info("Shipment {} of order {} corrected from {} to {} ({} -> {} carton(s) received): no installment moves "
                        + "until the split of P8", LogSafe.text(event.shipmentCode()), LogSafe.text(event.orderNumber()),
                event.previousStatus(), event.status(), event.receivedBefore(), event.receivedAfter());
    }
}
