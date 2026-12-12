package com.stockflow.order.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A shipment delivered with exceptions, as fulfillment recorded it (kltn-docs 09 §4.3 step 4, BR-46; delivery round
 * P5): what the order keeps of it - the cartons received per line - and what it announces
 * ({@code ShipmentDeliveredWithExceptions}).
 *
 * @param deliveredOn            the Vietnam day the driver recorded it (21 §4.1)
 * @param receivedPackageCount   the cartons the customer took over the whole shipment (at least one)
 * @param refusedPackageCount    the cartons refused ({@code missingPackageCount}: missing)
 * @param lines                  per order line the shipment carried a carton of
 * @param at                     when it was recorded; {@code by} by whom
 */
public record ShipmentExceptions(UUID orderId, UUID shipmentId, LocalDate deliveredOn, int receivedPackageCount,
                                 int refusedPackageCount, int missingPackageCount, List<Line> lines, Instant at,
                                 UUID by) {

    public ShipmentExceptions {
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(shipmentId, "shipmentId");
        Objects.requireNonNull(deliveredOn, "deliveredOn");
        Objects.requireNonNull(at, "at");
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    /**
     * The cartons of one order line.
     *
     * @param refusedByCriterion the refused cartons per criterion (WET, TORN, CRUSHED, WRONG_ITEM)
     */
    public record Line(UUID orderLineId, String sku, int receivedCartons, int refusedCartons, int missingCartons,
                       Map<String, Integer> refusedByCriterion) {

        public Line {
            Objects.requireNonNull(orderLineId, "orderLineId");
            refusedByCriterion = refusedByCriterion == null ? Map.of() : Map.copyOf(refusedByCriterion);
            if (receivedCartons < 0 || refusedCartons < 0 || missingCartons < 0) {
                throw new IllegalArgumentException("carton counts are never negative");
            }
        }
    }
}
