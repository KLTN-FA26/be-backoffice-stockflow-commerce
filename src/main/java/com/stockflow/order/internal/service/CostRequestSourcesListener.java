package com.stockflow.order.internal.service;

import com.stockflow.contracts.CustomerSkuStatusChanged;
import com.stockflow.contracts.DesignProjectQuoteRequestClosed;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.contracts.DesignReviewed;
import com.stockflow.contracts.QuoteStatusChanged;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * What opens, moves and withdraws the system's sources of pricing requests (ADR-0021; KE-HOACH 3.6; THIET-KE c.8;
 * SOAT-THIET-KE #2), each after the commit that told of it and in a transaction of its own: a pricing request is the
 * Accountant's queue, never a reason to roll back a customer's quote request, a design review or a quote.
 *
 * <p>Every design event only says "look at this quote request again": {@link CostRequestService} reads it as it is now,
 * so a repeated or late delivery (the registry retries a failed one) converges on the same rows. A quote request closed
 * because Sales drew a quote from it keeps its sources, now naming the quote; one closed with no quote withdraws them.
 * A quote is followed the same way: each of its moves and each save of its draft re-reads it.</p>
 */
@Component
class CostRequestSourcesListener {

    private final CostRequestService costRequests;

    CostRequestSourcesListener(CostRequestService costRequests) {
        this.costRequests = costRequests;
    }

    /** A customer asked for a quote, changed what they ask, or asked to join a quote: its approved SKUs. */
    @ApplicationModuleListener
    public void on(DesignProjectQuoteRequested event) {
        costRequests.followQuoteRequest(event.requestId());
    }

    /** A design approved: the open quote requests naming it now have its SKU to price. */
    @ApplicationModuleListener
    public void on(DesignReviewed event) {
        if ("APPROVED".equals(event.outcome()) && event.designId() != null) {
            costRequests.followDesignApproved(event.designId());
        }
    }

    /** A quote request closed: drawn into a quote (sources move onto it) or closed without one (withdrawn). */
    @ApplicationModuleListener
    public void on(DesignProjectQuoteRequestClosed event) {
        costRequests.followQuoteRequest(event.requestId());
    }

    /**
     * A quote moved (SOAT-CODE-3 #2): cancelled, expired (the sweeper publishes it too), converted into its order - its
     * sources are withdrawn - or any other move, which may have changed its lines (a merge): its sources keep what it
     * carries. There is no "rejected" status: a customer's answer is CHANGES_REQUESTED, and the quote is drafted again.
     */
    @ApplicationModuleListener
    public void on(QuoteStatusChanged event) {
        if (event.quoteId() != null) {
            costRequests.followQuote(event.quoteId());
        }
    }

    /** Sales saved a draft's lines: a SKU or a count taken off it is no longer asked for it. */
    @ApplicationModuleListener
    public void on(QuoteDraftEdited event) {
        costRequests.followQuote(event.quoteId());
    }

    /**
     * A customer SKU made OBSOLETE: its open request is cancelled ({@code SKU_RETIRED}). A BLOCKED SKU may be sold
     * again, so its request stays - and a quote request followed meanwhile leaves its sources alone. The same event retires the SKU's plate sets ({@code PlateSetSkuListener}), each in
     * a transaction of its own.
     */
    @ApplicationModuleListener
    public void on(CustomerSkuStatusChanged event) {
        if ("OBSOLETE".equals(event.status())) {
            costRequests.cancelForRetiredSku(event.customerSkuId(), event.sku());
        }
    }
}
