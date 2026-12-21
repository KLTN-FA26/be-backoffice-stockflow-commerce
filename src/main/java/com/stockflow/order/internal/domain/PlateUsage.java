package com.stockflow.order.internal.domain;

import java.time.LocalDate;

/**
 * What a plate set has printed, worked out from the production orders, never typed (KE-HOACH 3.11.3; THIET-KE c.12):
 * the production orders not cancelled that went into production with a line of the set - or of a PARTIAL set built on
 * it, whose run printed with this set's other plates too.
 *
 * @param lastUsedOn   the Vietnam day the latest of them went into production; null when none did
 * @param unitsPrinted the pieces they printed: received cartons times units per carton
 */
public record PlateUsage(LocalDate lastUsedOn, long unitsPrinted) {

    /** A set nothing printed with yet. */
    public static final PlateUsage NONE = new PlateUsage(null, 0);

    public PlateUsage {
        if (unitsPrinted < 0) {
            throw new IllegalArgumentException("unitsPrinted is never below 0");
        }
    }
}
