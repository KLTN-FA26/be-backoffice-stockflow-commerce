package com.stockflow.invoicing.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A shipment delivered with exceptions (kltn-docs 09 §4.3 step 4, 21 §4.1; delivery round P5) is invoiced by the cartons
 * received - a draft drawn up from {@code ShipmentDeliveredWithExceptions.lines}, dated its delivery day - and that is
 * P6's, on the same merge. Until then nothing is drawn up, on purpose: an invoice of the whole shipment would bill
 * cartons the customer refused, and none at all is what the books may wait for. Heard and logged, so the gap shows.
 */
@Component("invoicingShipmentDeliveredWithExceptionsListener")
class ShipmentDeliveredWithExceptionsListener {

    private static final Logger log = LoggerFactory.getLogger(ShipmentDeliveredWithExceptionsListener.class);

    @ApplicationModuleListener
    public void on(ShipmentDeliveredWithExceptions event) {
        log.info("Shipment {} of order {} delivered with exceptions on {} ({} carton(s) received): no draft invoice "
                        + "until P6 invoices by the cartons received", LogSafe.text(event.shipmentCode()),
                LogSafe.text(event.orderNumber()), event.deliveredOn(), event.receivedCartons());
    }
}
