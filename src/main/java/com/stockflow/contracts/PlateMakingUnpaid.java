package com.stockflow.contracts;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b> (QUYET-DINH-16-12 C5, "nobody prints for free in silence"; SOAT-CODE-8 #1, SOAT-CODE-12
 * F1, F5, F6) when live orders come to need, or make, a plate set whose making the customer still owes and none of them
 * carries: production is not stopped, the making stays owed for the customer's next quote or supplement, and the margin
 * report counts it as the company's until an order carries it. The Sales owner of each order and the Sales Managers
 * are told once per order and making, in the inbox. Facts only: no cost (R5).
 *
 * @param plateSetId           the set whose making is owed
 * @param skus                 the set's SKUs, in SKU order
 * @param cause                how the orders came to it
 * @param cancelledOrderId     CARRIER_CANCELLED or CARRIER_DROPPED only: the order that carried the making and was
 *                             cancelled, or no longer prints with it, before production; else null
 * @param cancelledOrderNumber its number; else null
 * @param orders               the live orders printing with the set that carry no fee for it, in number order; never
 *                             empty
 * @param day                  the Vietnam business day it happened
 */
public record PlateMakingUnpaid(UUID plateSetId, List<String> skus, Cause cause, UUID cancelledOrderId,
                                String cancelledOrderNumber, List<OrderRef> orders, LocalDate day) {

    public PlateMakingUnpaid {
        skus = skus == null ? List.of() : List.copyOf(skus);
        orders = orders == null ? List.of() : List.copyOf(orders);
    }

    /** How the orders came to need a making nobody pays for. */
    public enum Cause {
        /** The order carrying the making was cancelled before the plates were made: the fee was given back. */
        CARRIER_CANCELLED,
        /**
         * SOAT-CODE-13 N1: a supplement took off every SKU of the order carrying the making that prints with it, before
         * the plates were made: the fee was given back.
         */
        CARRIER_DROPPED,
        /**
         * The order prints with a making decided owed after it was signed (a remake, a base made again, a full set), or
         * converted from a quote that did not charge it because another order carried it then.
         */
        ORDER_NEEDS_IT,
        /** The order's production order went into production printing with plates whose making is owed. */
        ORDER_MADE_IT
    }

    /** An order printing with the set. */
    public record OrderRef(UUID orderId, String orderNumber) {
    }
}
