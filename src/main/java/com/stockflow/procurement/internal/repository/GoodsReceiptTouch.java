package com.stockflow.procurement.internal.repository;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/**
 * Stamps a goods receipt as changed now, for news that is not a column of its own row: a carton of it put away.
 *
 * <p>The receipt lists are ordered by when each row last changed (owner decision SORT-COL-0303) and auditing stamps
 * {@code last_modified_at} only when the receipt's own columns move, so the receipt the clerk just put cartons away
 * for would stay where it was. Now, not the time the fact carries; one statement that never moves a stamp back.</p>
 */
@Component
public class GoodsReceiptTouch {

    private final GoodsReceiptJpaRepository receipts;
    private final Clock clock;

    GoodsReceiptTouch(GoodsReceiptJpaRepository receipts, Clock clock) {
        this.receipts = receipts;
        this.clock = clock;
    }

    /** A null id, or one that is no receipt, is a no-op. */
    @Transactional
    public void touch(UUID goodsReceiptId) {
        if (goodsReceiptId != null) {
            receipts.touch(goodsReceiptId, clock.instant());
        }
    }
}
