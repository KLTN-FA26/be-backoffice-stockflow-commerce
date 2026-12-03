package com.stockflow.warehouse.api;

/**
 * Why a putaway task exists (kltn-docs 05 BR-01): there are three sources of goods to put into a bin. Stored as
 * {@code warehouse.putaway_task.source} and checked by {@code ck_putaway_task_source}.
 */
public enum PutawaySource {
    /** A carton of a confirmed goods-receipt line, INBOUND at the receiving area; the task names the line. */
    RECEIPT,
    /**
     * A carton a warehouse manager released from quarantine (kltn-docs 05 §4.4, 20 §4.8): QUARANTINE at the quarantine
     * area until the task puts it into a bin, AVAILABLE from then on (05 BR-14). No receipt line.
     */
    QUARANTINE_RELEASE,
    /**
     * History (WF-05, 2026-12-02 to 2026-12-03): a carton a carrier brought back for a reason Sales decide, put away
     * only if a warehouse manager chose to. Withdrawn (V20270221000200): such a carton waits at dispatch to be delivered
     * again or goes into quarantine; no task of this source is opened any more ({@code tg_putaway_task_no_carrier_return}).
     */
    CARRIER_RETURN
}
