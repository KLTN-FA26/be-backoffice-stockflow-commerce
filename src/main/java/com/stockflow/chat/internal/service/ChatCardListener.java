package com.stockflow.chat.internal.service;

import com.stockflow.contracts.DesignBatchSubmittedForReview;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.contracts.DesignReviewed;
import com.stockflow.contracts.EInvoiceIssued;
import com.stockflow.contracts.InstallmentDue;
import com.stockflow.contracts.InstallmentOverdue;
import com.stockflow.contracts.OrderCancelled;
import com.stockflow.contracts.OrderRemainderClosed;
import com.stockflow.contracts.PaymentReceiptRecorded;
import com.stockflow.contracts.PaymentReceiptVoided;
import com.stockflow.contracts.ProductionOrderStopped;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.contracts.SampleRoundChanged;
import com.stockflow.contracts.ShipmentStatusChanged;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * The events the chat's cards follow (kltn-docs 16 §3 Output, BR-03). Each runs after the publishing transaction
 * committed, in its own transaction, and is redelivered by the event publication registry until it completes - so a
 * card is never lost to a crash, and {@link DocumentCards} makes every redelivery harmless. A card failing never fails
 * the step that published the event: a quote is sent whether or not its card could be drawn.
 *
 * <p>CHAT-HOP-DONG D11: the after-sales cards (a cancellation request, a return request, a delivery failure) and the
 * production progress card follow their documents' events here too, each read again from {@code order :: api}.</p>
 */
@Component
class ChatCardListener {

    private final DocumentCards cards;

    ChatCardListener(DocumentCards cards) {
        this.cards = cards;
    }

    @ApplicationModuleListener
    public void on(DesignProjectQuoteRequested event) {
        cards.projectQuoteRequested(event.requestId());
    }

    @ApplicationModuleListener
    public void on(DesignReviewed event) {
        cards.designChanged(event.designId());
    }

    @ApplicationModuleListener
    public void on(DesignBatchSubmittedForReview event) {
        // A design returned and submitted again: the cards that show it move to "waiting for review" (BR-25.3).
        event.designIds().forEach(cards::designChanged);
    }

    /** Designs Sales forwarded to the coordinator (design-3d-print plan §11): their cards show the new step. */
    @ApplicationModuleListener
    public void on(com.stockflow.contracts.DesignsForwardedForReview event) {
        event.designIds().forEach(cards::designChanged);
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.DesignProjectQuoteRequestClosed event) {
        cards.projectQuoteRequestClosed(event.requestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.DesignProjectQuoteRequestReady event) {
        cards.projectQuoteRequestChanged(event.requestId());
    }

    /** A merge ask decided: the request's card says merged into which quote, or declined and why (design §7.6). */
    @ApplicationModuleListener
    public void on(com.stockflow.contracts.QuoteMergeAskDecided event) {
        cards.projectQuoteRequestChanged(event.requestId());
    }

    /** A supplement amended the order: its contract's cards name it (design §7.6). */
    @ApplicationModuleListener
    public void on(com.stockflow.contracts.OrderAmended event) {
        cards.orderAmended(event);
    }

    @ApplicationModuleListener
    public void on(QuoteStatusChanged event) {
        cards.quoteChanged(event);
    }

    @ApplicationModuleListener
    public void on(SalesContractStatusChanged event) {
        cards.contractChanged(event);
    }

    @ApplicationModuleListener
    public void on(InstallmentDue event) {
        cards.installmentDue(event);
    }

    @ApplicationModuleListener
    public void on(PaymentReceiptRecorded event) {
        cards.paymentsChanged(event.customerId());
    }

    @ApplicationModuleListener
    public void on(PaymentReceiptVoided event) {
        cards.paymentsChanged(event.customerId());
    }

    /**
     * An order cancelled takes its installments with it (4B-9): its transfer cards stop asking for money and lose their
     * VietQR, or the customer could still pay an order that no longer exists.
     */
    @ApplicationModuleListener
    public void on(OrderCancelled event) {
        cards.paymentsChanged(event.customerId());
        // D11.1 extra: Sales cancelled it with no request from the customer - the customer still hears of it here.
        cards.orderCancelledDirectly(event);
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.OrderCancellationRequested event) {
        cards.cancellationChanged(event.requestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.OrderCancellationRequestDecided event) {
        cards.cancellationChanged(event.requestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnRequested event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnApproved event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnRejected event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnReceived event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnAwaitingRefund event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnResolved event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ReturnClosed event) {
        cards.returnChanged(event.returnRequestId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.DeliveryFailureCaseChanged event) {
        cards.deliveryFailureChanged(event.caseId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ShortfallCardChanged event) {
        cards.shortfallChanged(event.cardId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ProductionOrderSent event) {
        cards.productionProgressChanged(event.productionOrderId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ProductionOrderSampleApproved event) {
        cards.productionProgressChanged(event.productionOrderId());
    }

    @ApplicationModuleListener
    public void on(com.stockflow.contracts.DelayAlertOpened event) {
        cards.productionProgressChanged(event.productionOrderId());
    }

    /** Goods received against a production order (a return receipt names none: nothing to show). */
    @ApplicationModuleListener
    public void on(com.stockflow.contracts.GoodsReceiptConfirmed event) {
        cards.productionProgressChanged(event.productionOrderId());
    }

    /**
     * What was left of an order closed (4B-9, a delivery failure Sales cancelled included): its installments were
     * reduced or cancelled, so its transfer cards show what is left, as for a cancelled order.
     */
    @ApplicationModuleListener
    public void on(OrderRemainderClosed event) {
        cards.paymentsChanged(event.customerId());
    }

    /**
     * WF-05 Q-2 / Q-19: a shipment the carrier brought back, or lost, was settled - its value and its share of the
     * shipping fee came off the order's installments - so its transfer cards show what is left, as for a closed rest.
     */
    @ApplicationModuleListener
    public void on(com.stockflow.contracts.ShipmentReturnSettled event) {
        cards.paymentsChanged(event.customerId());
    }

    /**
     * An installment turned overdue (the nightly scan): its transfer cards say so, as the order page does - the card
     * was written when it was posted or last paid, and kept saying "not overdue" (15 §4.3 step 11).
     */
    @ApplicationModuleListener
    public void on(InstallmentOverdue event) {
        cards.paymentsChanged(event.customerId());
    }

    @ApplicationModuleListener
    public void on(SampleRoundChanged event) {
        cards.sampleRoundChanged(event);
        cards.productionProgressChanged(event.productionOrderId());
    }

    @ApplicationModuleListener
    public void on(ProductionOrderStopped event) {
        cards.productionOrderStopped(event);
        cards.productionProgressChanged(event.productionOrderId());
    }

    @ApplicationModuleListener
    public void on(EInvoiceIssued event) {
        cards.einvoiceIssued(event);
    }

    @ApplicationModuleListener
    public void on(ShipmentStatusChanged event) {
        cards.shipmentChanged(event);
    }
}
