package com.stockflow.invoicing.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.EInvoiceDraftFailed;
import com.stockflow.contracts.EInvoiceNeedsAttention;
import com.stockflow.contracts.DeliveryOutcomeCorrected;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * What a shipment's invoice becomes when its delivery result is corrected (kltn-docs 09 §4.3 steps 5 and 10; 21 §4.4,
 * §4.5; WF-05 HĐ-3; P6). Heard as {@link DeliveryOutcomeCorrected}, which the order publishes with every correction
 * (P6 moved it from {@code ShipmentStatusChanged} DELIVERED to DELIVERY_FAILED, which no longer says it all: a
 * delivery with exceptions is corrected too, and its cartons alone may change). The cartons received changing between
 * deliveries is {@link EInvoiceDrafts#followCorrectedDelivery}'s; a delivery corrected to a failure is, as before:
 *
 * <ul>
 *   <li><b>A draft</b>, or one the provider refused: voided. So is a replacement of an issued original that is drawn
 *       up or refused; the original is then reduced as below.</li>
 *   <li><b>Issued</b> - the original, or the replacement standing for the shipment: reduced in full by a draft the
 *       system draws up ({@link EInvoiceDrafts#reverseForCorrectedDelivery}, basis {@code DELIVERY_FAILED}, no
 *       agreement to wait for) and no longer standing for the shipment; the accountants are told to issue it
 *       ({@link EInvoiceNeedsAttention.Cause#DELIVERY_FAILED_REVERSAL_DRAWN_UP}).</li>
 *   <li><b>Still at the provider</b> - the original, or the replacement of an issued original: nothing can be done yet - it may come back issued, or refused. It is marked, the
 *       accountants are told it will be dealt with when the provider answers
 *       ({@link EInvoiceNeedsAttention.Cause#DELIVERY_FAILED_AWAITING_PROVIDER}), and the answer is settled here
 *       ({@link DeliveryFailedInvoiceAnswered}): issued, reduced in full as above; refused, voided - never corrected
 *       and sent again for goods nobody received (a refused replacement also has its original reduced). Delivered
 *       after all on the day the invoice stands for, before the provider answered - the failure corrected back to
 *       delivered, or a carrier's retry that day - the mark is taken back and the invoice is an ordinary one again.
 *       Delivered on a later day it is a new delivery (audit r2 M-3; decision HĐ-3 step 4): the mark stays, the old
 *       invoice is settled as a failure, and the new day gets an original of its own.</li>
 *   <li><b>Already being corrected</b> - an adjustment of it exists, issued or not, or a replacement is being drawn up:
 *       a full reduction could take it below nothing or reduce the wrong invoice, so it stays the accountant's to bring
 *       to nothing by hand ({@link EInvoiceNeedsAttention.Cause#DELIVERY_FAILED_AFTER_SUBMISSION}).</li>
 * </ul>
 *
 * <p>If the delivery's own event has not been handled yet, there is no draft to void - and none will be drawn up: by
 * then the shipment is no longer delivered ({@code DeliveredShipments} answers nothing). A shipment delivered again
 * later gets a new draft: when its invoice was voided or reversed, from the new delivery's own event; when its invoice
 * was still at the provider, that event found it still standing and drew nothing up, so the settling of the answer
 * draws the new one up.</p>
 *
 * <p>Every outcome is recorded with its notice in one transaction: a log line alone would leave the invoice standing
 * until somebody happened to read the log.</p>
 */
@Component
class DeliveryCorrectionListener {

    private static final Logger log = LoggerFactory.getLogger(DeliveryCorrectionListener.class);

    private final EInvoiceDrafts drafts;
    private final EInvoiceRepository invoices;
    private final ApplicationEventPublisher events;

    DeliveryCorrectionListener(EInvoiceDrafts drafts, EInvoiceRepository invoices, ApplicationEventPublisher events) {
        this.drafts = drafts;
        this.invoices = invoices;
        this.events = events;
    }

    /**
     * A failed shipment delivered after all on a step that is not the warehouse manager's correction (a retry recorded
     * from DELIVERY_FAILED; review finding 5): an invoice marked while at the provider is an ordinary one again - on the
     * day it stands for; delivered on another day, a new delivery (audit r2 M-3). A correction is heard as
     * {@link DeliveryOutcomeCorrected} instead (P6); hearing both does no harm - the second finds nothing marked.
     */
    @ApplicationModuleListener
    public void on(ShipmentStatusChanged event) {
        if (!"DELIVERY_FAILED".equals(event.previousStatus()) || !"DELIVERED".equals(event.status())) {
            return;
        }
        int restored = drafts.restoreDelivered(event.orderId(), event.shipmentId());
        if (restored > 0) {
            log.info("Shipment {} of order {} was delivered after all: {} e-invoice(s) at the provider are no longer "
                    + "marked for a failed delivery", LogSafe.text(event.shipmentCode()),
                    LogSafe.text(event.orderNumber()), restored);
        }
    }

    /**
     * The warehouse manager corrected a delivery result (09 §4.3 step 10, §5.1; P6): the invoice follows.
     * <ul>
     *   <li>to a <b>failure</b> (from a delivery, whole or with exceptions) - the WF-05 HĐ-3 path, as before: a draft
     *       voided, an issued invoice reduced in full, one at the provider marked;</li>
     *   <li>from a failure to a <b>delivery</b> - the marks taken back ({@link EInvoiceDrafts#restoreDelivered}); a
     *       delivery of every carton is drawn up from its {@code OrderDelivered}, one with exceptions here;</li>
     *   <li>between deliveries, the <b>cartons received</b> changed - the draft drawn up again, the issued invoice
     *       adjusted by the difference, up or down ({@link EInvoiceDrafts#followCorrectedDelivery}).</li>
     * </ul>
     * Every draft the system draws up is told to the accountants; what it does not draw up, and why, too.
     */
    @ApplicationModuleListener
    public void on(DeliveryOutcomeCorrected event) {
        if ("DELIVERY_FAILED".equals(event.status())) {
            if (!"DELIVERY_FAILED".equals(event.previousStatus())) {
                correctedToFailure(event.orderId(), event.orderNumber(), event.shipmentId(), event.shipmentCode());
            }
            return;
        }
        if ("DELIVERY_FAILED".equals(event.previousStatus())) {
            int restored = drafts.restoreDelivered(event.orderId(), event.shipmentId());
            if (restored > 0) {
                log.info("Shipment {} of order {} was delivered after all: {} e-invoice(s) at the provider are no "
                        + "longer marked for a failed delivery", LogSafe.text(event.shipmentCode()),
                        LogSafe.text(event.orderNumber()), restored);
            }
            if ("DELIVERED".equals(event.status())) {
                return; // drawn up from its OrderDelivered, as any delivery
            }
        } else if (!event.receivedChanged()) {
            return;
        }
        follow(event.orderId(), event.orderNumber(), event.shipmentId(), () -> drafts.followCorrectedDelivery(
                event.orderId(), event.shipmentId()));
    }

    /**
     * The provider answered for an invoice marked when its delivery's cartons received were corrected (P6): the
     * correction is followed now.
     */
    @ApplicationModuleListener
    public void on(DeliveryCorrectedInvoiceAnswered event) {
        EInvoice.Snapshot invoice = invoices.findById(event.einvoiceId()).map(EInvoice::snapshot).orElse(null);
        if (invoice == null) {
            return;
        }
        follow(invoice.orderId(), invoice.orderNumber(), invoice.shipmentId(),
                () -> drafts.followAnswered(event.einvoiceId()));
    }

    private void follow(java.util.UUID orderId, String orderNumber, java.util.UUID shipmentId,
                        java.util.function.Supplier<EInvoiceDrafts.CorrectionFollowed> following) {
        EInvoiceDrafts.CorrectionFollowed followed;
        try {
            followed = following.get();
        } catch (BusinessException refused) {
            log.warn("No e-invoice for corrected shipment {} of order {}: {}", shipmentId, LogSafe.text(orderNumber),
                    refused.errorCode());
            events.publishEvent(new EInvoiceDraftFailed(orderId, orderNumber, shipmentId, refused.errorCode().name()));
            return;
        }
        log.info("Shipment {} of order {}: its corrected delivery is followed by its e-invoice ({})", shipmentId,
                LogSafe.text(orderNumber), followed.outcome());
        switch (followed.outcome()) {
            case DRAWN_UP, REDRAWN, ADJUSTED -> followed.drawn().forEach(drawn -> events.publishEvent(
                    new EInvoiceNeedsAttention(drawn.id(), drawn.code(), drawn.orderId(), drawn.orderNumber(),
                            EInvoiceNeedsAttention.Cause.DELIVERY_CORRECTED_DRAWN_UP, null, null,
                            drawn.issueDueAt())));
            case AWAITING_PROVIDER -> tell(followed.standing(),
                    EInvoiceNeedsAttention.Cause.DELIVERY_CORRECTED_AWAITING_PROVIDER);
            case LEFT_FOR_ACCOUNTANT -> tell(followed.standing(),
                    EInvoiceNeedsAttention.Cause.DELIVERY_CORRECTED_NOT_ADJUSTED);
            case NOT_DELIVERED, UNCHANGED -> { }
        }
    }

    private void tell(EInvoice.Snapshot invoice, EInvoiceNeedsAttention.Cause cause) {
        if (invoice != null) {
            events.publishEvent(new EInvoiceNeedsAttention(invoice.id(), invoice.code(), invoice.orderId(),
                    invoice.orderNumber(), cause, null, invoice.submittedAt(), invoice.issueDueAt()));
        }
    }

    /** A delivery corrected to a failure (WF-05 HĐ-3, kept as it was when it was heard as ShipmentStatusChanged). */
    private void correctedToFailure(java.util.UUID orderId, String orderNumber, java.util.UUID shipmentId,
                                    String shipmentCode) {
        switch (drafts.voidForCorrectedDelivery(orderId, shipmentId)) {
            case VOIDED -> log.info("The draft e-invoice of shipment {} was voided: its delivery was corrected to a "
                    + "failure", LogSafe.text(shipmentCode));
            case AWAITING_PROVIDER -> {
                log.info("Shipment {} of order {} was corrected to a failed delivery while its e-invoice was at the "
                        + "provider: it is settled when the provider answers", LogSafe.text(shipmentCode),
                        LogSafe.text(orderNumber));
                // The invoice marked: the original, or the replacement of an issued original (review finding 4).
                invoices.findUnsettledDeliveryFailedOfShipment(shipmentId).stream().map(EInvoice::snapshot)
                        .forEach(invoice -> events.publishEvent(new EInvoiceNeedsAttention(invoice.id(),
                                invoice.code(), invoice.orderId(), invoice.orderNumber(),
                                EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_AWAITING_PROVIDER, null,
                                invoice.submittedAt(), invoice.issueDueAt())));
            }
            case LEFT_FOR_ADJUSTMENT -> {
                EInvoiceDrafts.Reversal reversal = drafts.reverseOrExplain(orderId, shipmentId);
                if (reversal.drawn() != null) {
                    EInvoice.Snapshot drawn = reversal.drawn();
                    log.info("Shipment {} of order {} was corrected to a failed delivery after its e-invoice was "
                            + "issued: the full reduction {} is drawn up", LogSafe.text(shipmentCode),
                            LogSafe.text(orderNumber), LogSafe.text(drawn.code()));
                    events.publishEvent(new EInvoiceNeedsAttention(drawn.id(), drawn.code(), drawn.orderId(),
                            drawn.orderNumber(), EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_REVERSAL_DRAWN_UP, null,
                            null, drawn.issueDueAt()));
                    return;
                }
                if (reversal.notReversed() == null) {
                    // Nothing to reduce: delivered again meanwhile, or reversed already (a replayed event).
                    return;
                }
                // WF-05 BE-09, BE-11: told why, so the accountant knows the way out - a replacement is settled on the
                // provider's portal and recorded (Q-9, Q-8); anything else is reduced with "reduce for the failed
                // delivery" once the correction holding it back is settled.
                log.warn("Shipment {} of order {} was corrected to a failed delivery after its e-invoice was issued, "
                        + "and the system could not reduce it: {}", LogSafe.text(shipmentCode),
                        LogSafe.text(orderNumber), reversal.notReversed());
                // Same transaction as the correction's handling: told once, or not at all if this rolls back.
                invoices.findLiveOriginalOfShipment(shipmentId).map(EInvoice::snapshot).ifPresent(invoice ->
                        events.publishEvent(new EInvoiceNeedsAttention(invoice.id(), invoice.code(), invoice.orderId(),
                                invoice.orderNumber(), reversal.notReversed(), null, invoice.submittedAt(),
                                invoice.issueDueAt())));
            }
            case NO_INVOICE -> { /* nothing was drawn up for it */ }
        }
    }

    /**
     * The provider answered for an invoice of a delivery corrected to a failure: it is reduced in full or voided
     * ({@link EInvoiceDrafts#settleCorrectedDelivery}, its own transaction, with its notice), and a shipment delivered
     * again meanwhile is drawn up anew - in a transaction of its own too, after the first let the order's lock go.
     *
     * <p>A draw-up refused is told as {@link EInvoiceDraftFailed}, in this listener's transaction, as the delivery's own
     * listener does ({@code OrderDeliveredListener}): it would be refused again however often this event came, and the
     * accountant draws it up by hand once the cause is gone. Anything else is thrown, and the registry delivers the
     * event again: settling is idempotent - the invoice is found reduced or voided - and drawing up returns the draft
     * already drawn up.</p>
     */
    @ApplicationModuleListener
    public void on(DeliveryFailedInvoiceAnswered event) {
        EInvoiceDrafts.Settled settled = drafts.settleCorrectedDelivery(event.einvoiceId());
        log.info("E-invoice {} of a delivery corrected to a failure was settled: {}", event.einvoiceId(),
                settled.settlement());
        if (!settled.released() || !settled.deliveredAgain()) {
            return;
        }
        try {
            EInvoiceDrafts.DrawnUp drawn = drafts.drawUp(settled.orderId(), settled.shipmentId());
            if (drawn.created()) {
                log.info("E-invoice {} drawn up for shipment {}, delivered again", LogSafe.text(drawn.invoice().code()),
                        settled.shipmentId());
            }
        } catch (BusinessException refused) {
            EInvoice.Snapshot invoice = invoices.findById(event.einvoiceId()).map(EInvoice::snapshot).orElseThrow();
            log.warn("No e-invoice for shipment {} delivered again: {}", settled.shipmentId(), refused.errorCode());
            events.publishEvent(new EInvoiceDraftFailed(settled.orderId(), invoice.orderNumber(),
                    settled.shipmentId(), refused.errorCode().name()));
        }
    }
}
