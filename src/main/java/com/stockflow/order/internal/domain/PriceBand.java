package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * The price band of one unit (ADR-0021; KE-HOACH 3.3; BR-Q08): the floor and the suggested price worked out from a
 * unit cost and a markup pair. <b>The one place prices are rounded:</b>
 *
 * <pre>
 *   floor     = ceil( cost x (100 + min%)    / 100 )                     to 1 VND
 *   suggested = ceil( cost x (100 + target%) / 100 / step ) x step       to the policy's price step
 * </pre>
 *
 * <p>Both up, so the floor never falls under what the minimum markup asks and the suggested price never under what the
 * target asks; the floor always to 1 VND, so it is never pushed above the formula by a step meant to make the suggested
 * price look round. Exact decimal arithmetic throughout: the cost is whole dong and a percent has two decimals, so
 * {@code cost x (100 + p)} is exact and dividing it by 100 is exact; only the final rounding to a whole step rounds.
 * Both prices are whole dong per unit, so a carton's price - a unit's price times the units of a carton - is always
 * whole too. It follows that {@code cost <= floor <= suggested}.</p>
 *
 * <p>{@link #marginOnPricePercent} is the other reading of a price the screens show beside the markup typed ("markup
 * 25 % = margin 20 %", P10): {@code (price - cost) / price}, as a percent to two decimals, half up - shown only, never
 * compared.</p>
 */
public record PriceBand(BigDecimal unitCost, MarginPair pair, MarginLayer layer, int priceStep,
                        BigDecimal floorUnitPrice, BigDecimal suggestedUnitPrice) {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public PriceBand {
        Objects.requireNonNull(unitCost, "unitCost");
        Objects.requireNonNull(pair, "pair");
        Objects.requireNonNull(layer, "layer");
        Objects.requireNonNull(floorUnitPrice, "floorUnitPrice");
        Objects.requireNonNull(suggestedUnitPrice, "suggestedUnitPrice");
    }

    /**
     * The band of {@code unitCost} under {@code pair}, the suggested price rounded up to {@code priceStep}.
     *
     * @throws com.stockflow.common.error.BusinessException {@code COST_SHEET_BREAKS_INVALID} for a cost that is not a
     *         whole number of dong above 0; {@code MARGIN_POLICY_INVALID} for a step not in
     *         {@link PricingPolicy#PRICE_STEPS}
     */
    public static PriceBand of(BigDecimal unitCost, MarginPair pair, MarginLayer layer, int priceStep) {
        BigDecimal cost = new CostBreak(1, unitCost).unitCost();
        PricingPolicy.requirePriceStep(priceStep);
        BigDecimal floor = markedUp(cost, pair.minPercent()).setScale(0, RoundingMode.CEILING);
        BigDecimal step = BigDecimal.valueOf(priceStep);
        BigDecimal suggested = markedUp(cost, pair.targetPercent()).divide(step, 0, RoundingMode.CEILING)
                .multiply(step);
        return new PriceBand(cost, pair, layer, priceStep, floor, suggested);
    }

    /** Where {@code unitPrice} falls against this band (BR-Q10). */
    public PriceZone zoneOf(BigDecimal unitPrice) {
        return PriceZone.of(unitPrice, this);
    }

    /** The margin on the price {@code unitPrice} would give, in percent to two decimals; null for a price of 0. */
    public BigDecimal marginOnPricePercent(BigDecimal unitPrice) {
        if (unitPrice == null || unitPrice.signum() <= 0) {
            return null;
        }
        return unitPrice.subtract(unitCost).multiply(HUNDRED).divide(unitPrice, 2, RoundingMode.HALF_UP);
    }

    /** The margin on the price the floor gives. */
    public BigDecimal floorMarginOnPricePercent() {
        return marginOnPricePercent(floorUnitPrice);
    }

    /** The margin on the price the suggested price gives. */
    public BigDecimal suggestedMarginOnPricePercent() {
        return marginOnPricePercent(suggestedUnitPrice);
    }

    /** {@code cost x (100 + percent) / 100}, exact (scale at most 4). */
    private static BigDecimal markedUp(BigDecimal cost, BigDecimal percent) {
        return cost.multiply(HUNDRED.add(percent)).divide(HUNDRED, 4, RoundingMode.UNNECESSARY);
    }
}
