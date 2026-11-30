package com.stockflow.order.api;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What the load estimate of one delivery batch needs to know of it (HOP-DONG-API-2 LE): where the batch stands and the
 * units of each order line it carries. The warehouse manager estimates the trucks of a batch before it leaves, and only
 * a batch nothing of which was handed over is estimated, so its units are all still to ship. Read-only, unscoped as
 * every read of another module is: the caller has checked the order's warehouse.
 */
public interface DeliveryBatchEstimates {

    /**
     * A batch of the order's signed schedule.
     *
     * @param seq              its place in the schedule, from 1
     * @param state            as the order's delivery schedule shows it: AWAITING_STOCK, READY, IN_DELIVERY,
     *                         DELIVERED or CLOSED
     * @param unitsByOrderLine the units of each order line the batch carries (its cartons in pieces), lines with none
     *                         left out
     */
    record BatchToEstimate(UUID deliveryBatchId, int seq, String state, Map<UUID, Integer> unitsByOrderLine) {

        public BatchToEstimate {
            unitsByOrderLine = unitsByOrderLine == null ? Map.of() : Map.copyOf(unitsByOrderLine);
        }
    }

    /** Batch {@code deliveryBatchId} of order {@code orderId}'s signed schedule; empty when the order has none such. */
    Optional<BatchToEstimate> batch(UUID orderId, UUID deliveryBatchId);
}
