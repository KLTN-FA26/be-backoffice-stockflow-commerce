package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * A markup pair of the margin policy (ADR-0021; KE-HOACH 3.3; BR-Q05): the percent added on the cost for the floor
 * ({@code minPercent}) and for the suggested price ({@code targetPercent}). Markup on cost, never margin on price: 25 %
 * on a cost of 1,000 is 1,250 - a margin of 20 % on the price, which {@link PriceBand#marginOnPricePercent} shows.
 *
 * <p>{@code 0 <= min <= target <= 1000}, at most two decimals (the columns are {@code numeric(6,2)}, which would round
 * a third away silently); equal is allowed - there is then no zone where Sales decide. The same bounds are
 * {@code ck_pricing_policy_markup}, {@code ck_margin_policy_product_type_markup}, {@code ck_sku_margin_override_markup}
 * and {@code ck_sku_margin_override_break_markup}.</p>
 */
public record MarginPair(BigDecimal minPercent, BigDecimal targetPercent) {

    /** The highest markup a pair may give: {@code target_markup_percent <= 1000}. */
    public static final BigDecimal MAX_PERCENT = BigDecimal.valueOf(1000);

    public MarginPair {
        minPercent = percent("minMarkupPercent", minPercent);
        targetPercent = percent("targetMarkupPercent", targetPercent);
        if (targetPercent.compareTo(MAX_PERCENT) > 0) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, "targetMarkupPercent",
                    "The target markup is at most " + MAX_PERCENT + " %");
        }
        if (minPercent.compareTo(targetPercent) > 0) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, "minMarkupPercent",
                    "The minimum markup is at most the target markup");
        }
    }

    public static MarginPair of(String min, String target) {
        return new MarginPair(new BigDecimal(min), new BigDecimal(target));
    }

    /** Whether the two pairs give the same prices (10 and 10.00 are equal). */
    public boolean sameAs(MarginPair other) {
        return other != null && minPercent.compareTo(other.minPercent) == 0
                && targetPercent.compareTo(other.targetPercent) == 0;
    }

    private static BigDecimal percent(String field, BigDecimal value) {
        if (value == null) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, field, field + " is required");
        }
        if (value.signum() < 0) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, field, field + " is 0 or more");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, field, field + " has at most two decimals");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }
}
