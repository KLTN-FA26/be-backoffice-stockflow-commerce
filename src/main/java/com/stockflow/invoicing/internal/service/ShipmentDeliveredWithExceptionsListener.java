package com.stockflow.invoicing.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.EInvoiceDraftFailed;
import com.stockflow.contracts.EInvoiceNeedsAttention;
import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import com.stockflow.invoicing.internal.domain.EInvoice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A shipment delivered with exceptions (kltn-docs 09 §4.3 step 4; 21 §4.1; delivery rounds P5, P6) is invoiced by the
 * cartons received: its draft is drawn up as any delivery's ({@link EInvoiceDrafts#drawUp}), dated its delivery day,
 * from what the order says it delivered - the cartons received times their count, never a carton refused or missing
 * ({@code DeliveredShipments}). The accountants are told of every draft the system draws up this way
 * ({@link EInvoiceNeedsAttention.Cause#EXCEPTIONS_DRAWN_UP}).
 *
 * <p>As {@code OrderDeliveredListener}: after the delivery's transaction, in a transaction of its own; a refusal that
 * would come again however often the event is delivered ends here as {@link EInvoiceDraftFailed}; anything else is
 * thrown and the event retried. Heard again, the draft drawn up already is found and nothing is told twice.</p>
 */
@Component("invoicingShipmentDeliveredWithExceptionsListener")
class ShipmentDeliveredWithExceptionsListener {

    private static final Logger log = LoggerFactory.getLogger(ShipmentDeliveredWithExceptionsListener.class);

    private final EInvoiceDrafts drafts;
    private final ApplicationEventPublisher events;

    ShipmentDeliveredWithExceptionsListener(EInvoiceDrafts drafts, ApplicationEventPublisher events) {
        this.drafts = drafts;
        this.events = events;
    }

    @ApplicationModuleListener
    public void on(ShipmentDeliveredWithExceptions event) {
        try {
            EInvoiceDrafts.DrawnUp drawn = drafts.drawUp(event.orderId(), event.shipmentId());
            if (!drawn.created()) {
                return;
            }
            EInvoice.Snapshot draft = drawn.invoice();
            log.info("E-invoice {} drawn up for shipment {} of order {}, delivered with exceptions: {} carton(s) "
                    + "received", LogSafe.text(draft.code()), LogSafe.text(event.shipmentCode()),
                    LogSafe.text(event.orderNumber()), event.receivedCartons());
            events.publishEvent(new EInvoiceNeedsAttention(draft.id(), draft.code(), draft.orderId(),
                    draft.orderNumber(), EInvoiceNeedsAttention.Cause.EXCEPTIONS_DRAWN_UP, null, null,
                    draft.issueDueAt()));
        } catch (BusinessException refused) {
            log.warn("No e-invoice for shipment {} of order {}, delivered with exceptions: {}", event.shipmentId(),
                    LogSafe.text(event.orderNumber()), refused.errorCode());
            events.publishEvent(new EInvoiceDraftFailed(event.orderId(), event.orderNumber(), event.shipmentId(),
                    refused.errorCode().name()));
        }
    }
}
