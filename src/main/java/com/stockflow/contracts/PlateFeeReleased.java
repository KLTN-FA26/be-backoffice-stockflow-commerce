package com.stockflow.contracts;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b> (coordinator choice C1 of 16/12/2026; SOAT-CODE-8 #1) when an order cancelled before its
 * plates were made gives a plate set's fee back while other live orders print with that set (its SKUs, or a revision
 * built on it) and carry no fee for it: production is not stopped, so whoever makes the plates first makes them unpaid
 * until a quote charges the fee again. The Sales owners of those orders and the Sales Managers are told at once, in the
 * inbox, so the next quote or supplement of the customer carries the fee. Facts only: no cost (R5).
 *
 * @param plateSetId       the set whose fee no order carries now
 * @param skus             the set's SKUs, in SKU order
 * @param cancelledOrderId the order that gave it back
 * @param cancelledOrderNumber its number
 * @param ordersNeeding    the live orders printing with the set, in number order; never empty
 * @param day              the Vietnam business day of the release
 */
public record PlateFeeReleased(UUID plateSetId, List<String> skus, UUID cancelledOrderId, String cancelledOrderNumber,
                               List<OrderRef> ordersNeeding, LocalDate day) {

    public PlateFeeReleased {
        skus = skus == null ? List.of() : List.copyOf(skus);
        ordersNeeding = ordersNeeding == null ? List.of() : List.copyOf(ordersNeeding);
    }

    /** An order printing with the set. */
    public record OrderRef(UUID orderId, String orderNumber) {
    }
}
