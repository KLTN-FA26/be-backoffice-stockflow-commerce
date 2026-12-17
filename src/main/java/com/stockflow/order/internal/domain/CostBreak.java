package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * One carton break of a cost sheet (ADR-0021, BR-Q02): from {@code minCartons} cartons on, one unit costs
 * {@code unitCost} whole VND. The same bounds are {@code ck_sku_cost_break_min_cartons} and
 * {@code ck_sku_cost_break_unit_cost}; the column is {@code numeric(19,0)}, so a fraction of a dong, which the column
 * would round away silently, is refused here before it gets there.
 */
public record CostBreak(int minCartons, BigDecimal unitCost) {

    /** The largest break a sheet may start at: {@code ck_sku_cost_break_min_cartons}. */
    public static final int MAX_CARTONS = 1_000_000;

    public CostBreak {
        if (minCartons < 1 || minCartons > MAX_CARTONS) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.minCartons",
                    "A break starts at 1 to " + MAX_CARTONS + " cartons");
        }
        if (unitCost == null || unitCost.signum() <= 0 || unitCost.stripTrailingZeros().scale() > 0) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.unitCost",
                    "The cost of one unit is a whole number of dong above 0");
        }
        unitCost = unitCost.setScale(0, RoundingMode.UNNECESSARY);
    }
}
