package com.stockflow.order.internal.domain;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 4B-8 (kltn-docs 17 §4.5, BR-29): the delivery batch of an order whose goods are on their way out - the latest one
 * released. Its shipments carry it, they leave from the first day of its delivery window in force (09 BR-04), and the
 * units of the batches after it are not "left behind" by them (17 BR-15).
 *
 * @param windowStart the first day of its window in force (the contract's, or the latest change, BR-28); null for a
 *                    batch whose window was never set
 * @param laterUnits  the units the order still wants that do not leave on this flight: those of its later batches, not
 *                    released yet, and (WF-05 redelivery review M1) those owed again by returned shipments whose
 *                    redelivery does not ride with it - undecided, not released, or on a trip of their own
 * @param together    whether goods delivered again ride with this batch (WITH_NEXT_BATCH, review M4): they leave in
 *                    the same load plan as the batch, on vehicles that carry it (dispatch's RidingTogether); the
 *                    batch's own shipments may use as many vehicles as it needs
 */
public record BatchInFlight(UUID batchId, int seq, LocalDate windowStart, int laterUnits, boolean together) {

    public BatchInFlight {
        java.util.Objects.requireNonNull(batchId, "batchId");
        if (laterUnits < 0) {
            throw new IllegalArgumentException("laterUnits is not negative");
        }
    }

    /** A batch nothing delivered again rides with. */
    public BatchInFlight(UUID batchId, int seq, LocalDate windowStart, int laterUnits) {
        this(batchId, seq, windowStart, laterUnits, false);
    }
}
