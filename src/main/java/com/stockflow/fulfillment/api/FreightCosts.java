package com.stockflow.fulfillment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the vehicles that carried orders cost, for the freight P&L (VC-15; HOP-DONG-API §1.12, §4.1): the price each
 * dispatched load was booked at, shared out over the orders whose cartons were on it. The report sets it against the
 * shipping fee the orders charged ({@code order :: api} {@code FreightCharges}); fulfillment books the vehicles and
 * knows what was on them, so it answers this half.
 */
public interface FreightCosts {

    /**
     * One order on one dispatched load.
     *
     * @param bookedPrice        the load's booked price excluding VAT; null for a load booked before the price was
     *                           recorded (counted as unpriced, adding no cost)
     * @param share              the order's share of the load, 0..1, unrounded: the volume of its cartons on the load
     *                           over the volume of every carton on it - or their count when a carton of the load has no
     *                           size ({@code shareByCount})
     * @param cartonsByOrderLine the order's cartons on the load, by the order line each carries
     * @param redeliveredByOrderLine of those, the cartons a redelivery pick picked again ({@code pick.redelivery_case_id}
     *                           set): the second trip of goods that already left once, whose fee was earned by the first
     *                           (review fix 2026-12-01); their trip's cost still counts
     * @param priceUnavailable   the load was booked after the price was recorded, but its API carrier gave no price for
     *                           a trip that is not checked (source UNAVAILABLE): unpriced, told from a load booked before
     *                           the change (review fix 2026-12-01)
     */
    record LoadShare(UUID loadId, String loadCode, Instant dispatchedAt, BigDecimal bookedPrice, UUID orderId,
                     BigDecimal share, boolean shareByCount, Map<UUID, Integer> cartonsByOrderLine,
                     Map<UUID, Integer> redeliveredByOrderLine, boolean priceUnavailable) {

        public LoadShare {
            cartonsByOrderLine = Map.copyOf(cartonsByOrderLine);
            redeliveredByOrderLine = redeliveredByOrderLine == null ? Map.of() : Map.copyOf(redeliveredByOrderLine);
        }
    }

    /**
     * Every order on every load DISPATCHED in {@code [fromInclusive, toExclusive)}, one row per load and order; the
     * cartons are those on the vehicle at dispatch. Set-based and read-only: a fixed number of statements however many
     * loads.
     *
     * @param customerIdOrNull only the orders of this customer; the shares are still of the whole load
     */
    List<LoadShare> dispatchedBetween(Instant fromInclusive, Instant toExclusive, UUID customerIdOrNull);

    /**
     * The cartons of these orders that left for the first time - not on a redelivery pick - on loads DISPATCHED before
     * {@code beforeExclusive}, by order and order line (review fix 2026-12-01): what the fee of each order was already
     * spread over, so a period never allocates more of a fee than is left of it. One statement.
     */
    Map<UUID, Map<UUID, Integer>> firstDeliveredBefore(Instant beforeExclusive, Collection<UUID> orderIds);
}
