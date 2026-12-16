package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What making plates cost the company itself (coordinator choices C1, C3 of 16/12/2026; SOAT-CODE-8 #1, SOAT-CODE-9
 * #3): the plate sets made in a period whose making no customer pays, or pays only in part - for the margin report's
 * "chi phí khuôn công ty chịu". Read only, from {@code ordering.plate_set} as it stands: a making counted as
 * {@link Kind#NO_ORDER_CARRIES} today leaves the figure once an order carries its fee.
 *
 * <p>Costs are what the Production Coordinator entered: never shown to Sales Staff or a customer (R5). A set made
 * before the plate-fee rule (a backfill) is not counted - nobody knows whether its making was paid.</p>
 */
public interface PlateCostsBorne {

    /** Why the company bears it. */
    enum Kind {
        /** The set is the company's to make: the workshop's damage, another producer, an expired set's remake agreed. */
        COMPANY_BORNE,
        /** The customer's making, but no order carries its fee: given back by an order cancelled before production. */
        NO_ORDER_CARRIES,
        /**
         * A full set ("làm đủ bộ") replacing a PARTIAL set whose fee an order carries: that order paid what the PARTIAL
         * set cost, the company bears the rest - the customer never pays twice for one making. The full set took the
         * order over when it is the customer's; a full set the company bears leaves the fee on the replaced set.
         */
        FULL_SET_EXCESS,
        /**
         * The customer's making, carried by an order cancelled after the plates were made whose cancellation kept none
         * of its money - the plate fee refunded with the rest (SOAT-CODE-14 M3). The plates serve the next order free.
         */
        CARRIER_CANCELLED_AFTER_MADE
    }

    /**
     * One plate set made in the period, and what of its making the company bears.
     *
     * @param skus    the set's SKUs, in SKU order
     * @param madeOn  the Vietnam day it was made
     * @param amount  whole dong, above 0
     * @param orderId the order that carried the PARTIAL set's fee, for {@link Kind#FULL_SET_EXCESS}; the order cancelled,
     *                for {@link Kind#CARRIER_CANCELLED_AFTER_MADE}; null otherwise
     */
    record PlateCostBorne(UUID plateSetId, List<String> skus, LocalDate madeOn, Kind kind, BigDecimal amount,
                          UUID orderId) {

        public PlateCostBorne {
            skus = skus == null ? List.of() : List.copyOf(skus);
        }
    }

    /** The sets made from {@code from} to {@code to} (Vietnam days, both included), by day then set. */
    List<PlateCostBorne> madeBetween(LocalDate from, LocalDate to);
}
