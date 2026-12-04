package com.stockflow.warehouse.api;

import java.math.BigDecimal;

/**
 * How full a warehouse lets putaway fill its bins (owner decision 2026-12-04, kltn-docs 06 §4.6, C43 re-decided): the
 * trial packing keeps {@code clearanceMm} between cartons and to a bin's walls, and the cartons' volume stays within
 * {@code utilizationFactor} of the bin's. Each warehouse's manager sets both; inventory judges room by them.
 *
 * @param utilizationFactor [0.7, 1]: 0.85 lets cartons take 85% of a bin's computed volume
 * @param clearanceMm       0..50 millimetres
 */
public record BinPackingSettings(BigDecimal utilizationFactor, int clearanceMm) {

    /** What a warehouse has until its manager changes it: the whole volume, 10 mm. */
    public static final BinPackingSettings DEFAULT = new BinPackingSettings(BigDecimal.ONE, 10);
}
