package com.stockflow.inventory.api;

import java.math.BigDecimal;
import java.util.Map;

/**
 * What the cartons standing in a warehouse take of it (kltn-docs 06 §4.6 "Đang chiếm", C40, decided again 2026-11-16 in
 * SCRUM-669): every carton IN_STOCK in a bin, whatever the bin's status, or in a RECEIVING, QUARANTINE or OVERFLOW area,
 * whatever the status of the stock in it. Cartons in a STAGING or DISPATCH area are on their way out and never need a
 * bin again: they are left out of the totals and appear only in {@code m3ByLocation}, for their area's row. A carton is its carton unit's length x width x height (06 BR-19), the measure putaway
 * fits it into a bin by, and weighs that unit's full weight, nothing when it has none (the item has no weight of its
 * own, V20261215000100).
 *
 * @param totalM3            Σ their volume, six decimals
 * @param totalKg            Σ their full weight, for reference (06 §4.6 step 3)
 * @param cartons            how many cartons stand there
 * @param cartonsWithoutSize those whose carton unit lacks a dimension: they take no volume here, so the total is short by
 *                           them - the board says how many
 * @param m3ByLocation       the volume per location code, STAGING and DISPATCH areas included; a location with nothing in
 *                           it is absent
 */
public record OccupiedVolume(BigDecimal totalM3, BigDecimal totalKg, int cartons, int cartonsWithoutSize,
                             Map<String, BigDecimal> m3ByLocation) {
}
