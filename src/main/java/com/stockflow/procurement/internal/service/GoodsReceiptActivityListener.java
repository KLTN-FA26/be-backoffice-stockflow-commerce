package com.stockflow.procurement.internal.service;

import com.stockflow.contracts.PutawayCompleted;
import com.stockflow.procurement.internal.repository.GoodsReceiptTouch;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Brings a goods receipt to the top of its lists when one of its cartons is put away (owner decision SORT-COL-0303): the
 * clerk who just put a carton away finds the receipt first, not somewhere down the page.
 *
 * <p>A task is one carton, so {@link PutawayCompleted} - published per task, once, when it is DONE - is one carton put
 * away. Synchronous ({@code @EventListener}, unlike {@link PutawayCompletedListener}, which closes the receipt after
 * commit): the stamp commits with the putaway, so the list never shows one without the other, and a clerk who follows the
 * "next step" link right away already sees the receipt on top. It does nothing the publisher could be refused by: one
 * statement, the last the putaway runs, so the receipt row is locked for the rest of that transaction only.</p>
 */
@Component
class GoodsReceiptActivityListener {

    private final GoodsReceiptTouch touch;

    GoodsReceiptActivityListener(GoodsReceiptTouch touch) {
        this.touch = touch;
    }

    @EventListener
    @Transactional
    public void on(PutawayCompleted event) {
        touch.touch(event.goodsReceiptId());
    }
}
