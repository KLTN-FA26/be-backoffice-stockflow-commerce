package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.order.internal.domain.ProductionOrder;
import java.time.Clock;
import java.time.LocalDate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The day a production order needs its goods by, from its delivery batch's window (plan 2 of 2026-12-04, section B;
 * 17 BR-26): {@code stockflow.order.production.need-by-lead-days} days before the window starts, never before today.
 * A batch is now agreed as "deliver by X" ({@code window_start = window_end = X}); goods printed on X itself would leave
 * the warehouse no day to receive, pick and load them, so the producer is asked for them N days earlier. The same days
 * are what the PO_NEEDED alert counts with ({@link #leadDays}), so the alert and the date it warns about agree.
 */
@Component
public class ProductionNeedBy {

    private final int leadDays;
    private final Clock clock;

    ProductionNeedBy(@Value("${stockflow.order.production.need-by-lead-days:3}") int leadDays, Clock clock) {
        if (leadDays < 0 || leadDays > 60) {
            throw new IllegalArgumentException("stockflow.order.production.need-by-lead-days must be 0 to 60");
        }
        this.leadDays = leadDays;
        this.clock = clock;
    }

    /** The need-by day for a batch whose window starts on {@code windowStart}, as of today; null for no window. */
    public LocalDate of(LocalDate windowStart) {
        return windowStart == null ? null
                : ProductionOrder.needByFor(windowStart, leadDays, BusinessCalendar.date(clock.instant()));
    }

    /** The days before a window its goods are needed by. */
    public int leadDays() {
        return leadDays;
    }
}
