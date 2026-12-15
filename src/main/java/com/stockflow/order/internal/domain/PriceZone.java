package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Where a unit price falls against its band (ADR-0021; KE-HOACH 3.5; BR-Q10), a function of four numbers - the price,
 * the cost, the floor and the suggested price:
 *
 * <pre>
 *   AT_OR_ABOVE_SUGGESTED   price >= suggested               sent at once
 *   DISCRETION              floor <= price < suggested       sent at once, recorded
 *   BELOW_FLOOR             cost <= price < floor            waits for the Sales Manager
 *   BELOW_COST              price < cost                     waits for the Sales Manager, with a reason
 * </pre>
 *
 * <p>Sales never learn the cost from a zone: whatever a Sales user reads goes through {@link #forSales()}, which says
 * BELOW_FLOOR for both zones below the floor - a price probed between the floor and the cost tells them nothing more.</p>
 */
public enum PriceZone {
    AT_OR_ABOVE_SUGGESTED,
    DISCRETION,
    BELOW_FLOOR,
    BELOW_COST;

    /** The zone of {@code unitPrice} against {@code band}. */
    public static PriceZone of(BigDecimal unitPrice, PriceBand band) {
        Objects.requireNonNull(unitPrice, "unitPrice");
        Objects.requireNonNull(band, "band");
        if (unitPrice.compareTo(band.suggestedUnitPrice()) >= 0) {
            return AT_OR_ABOVE_SUGGESTED;
        }
        if (unitPrice.compareTo(band.floorUnitPrice()) >= 0) {
            return DISCRETION;
        }
        if (unitPrice.compareTo(band.unitCost()) >= 0) {
            return BELOW_FLOOR;
        }
        return BELOW_COST;
    }

    /** The zone as a Sales user may read it: BELOW_COST is BELOW_FLOOR, the rest as they are. */
    public PriceZone forSales() {
        return this == BELOW_COST ? BELOW_FLOOR : this;
    }

    /** Whether a price in this zone waits for the Sales Manager (BR-Q11). */
    public boolean needsApproval() {
        return this == BELOW_FLOOR || this == BELOW_COST;
    }
}
