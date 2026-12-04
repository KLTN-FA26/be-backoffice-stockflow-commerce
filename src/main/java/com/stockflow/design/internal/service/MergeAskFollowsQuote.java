package com.stockflow.design.internal.service;

import com.stockflow.contracts.QuoteStatusChanged;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A quote a merge ask waits on was cancelled or expired (flow audit 2026-12-03 §4.6, decision Q11): the ask can never
 * be merged, so the system declines it, saying why - it becomes the ordinary request of its address, or closes when
 * that address has one open. Runs after the quote's commit, in its own transaction under the design module's locks
 * (project, then request), so no path locks a quote and then a project. Idempotent: an ask already decided, or none,
 * changes nothing. Only the quote the customer named counts: a supplementary quote cancelled leaves the ask to the next
 * one Sales open for the order.
 */
@Component
public class MergeAskFollowsQuote {

    private final QuoteRequestMergeService merges;

    MergeAskFollowsQuote(QuoteRequestMergeService merges) {
        this.merges = merges;
    }

    @ApplicationModuleListener
    public void on(QuoteStatusChanged event) {
        if ("CANCELLED".equals(event.toStatus()) || "EXPIRED".equals(event.toStatus())) {
            merges.quoteEnded(event.quoteId(), event.quoteNumber(), event.toStatus(), event.changedBy());
        }
    }
}
