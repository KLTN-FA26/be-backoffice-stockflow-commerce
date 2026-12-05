package com.stockflow.inventory.internal.controller.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * The trial packing of one bin, to draw in 3D (owner decision 2026-12-04): one arrangement in which the cartons
 * stand, 10 mm apart and from the walls, each on the floor or wholly on cartons of one height. Positions are in
 * millimetres from the bin's front-left corner on the floor: x across its width, y along its length, z up.
 *
 * @param drawable    false for a bin without a width or a length: nothing can be drawn and nothing is limited
 * @param fits        every measured carton found a place
 * @param fillPercent the placed cartons' volume as a share of the bin's; null without a clear height
 * @param refusal     for a putaway task: DOES_NOT_FIT, NO_ROOM (room or load) or null when the bin takes the carton
 * @param placed      each carton drawn, kind STANDING, RESERVED (a putaway trip's) or INCOMING (the task's)
 * @param left        the cartons without a place: UNMEASURED (no size recorded, not judged) or NO_SPACE
 * @param countHidden the warehouse / shelf read only: a carton in the bin is under a blind count the caller may not
 *                    see the books of (kltn-docs 20 BR-07), so nothing is placed or left and there is no fill
 */
public record BinPackingResponse(String locationCode, BigDecimal widthM, BigDecimal lengthM, BigDecimal heightM,
                                 boolean drawable, boolean fits, BigDecimal fillPercent, String refusal,
                                 List<PlacedCarton> placed, List<LeftCarton> left, boolean countHidden) {

    public record PlacedCarton(String lpn, String sku, String kind, int xMm, int yMm, int zMm, int widthMm,
                               int lengthMm, int heightMm, boolean turned) {
    }

    public record LeftCarton(String lpn, String sku, String kind, String reason) {
    }
}
