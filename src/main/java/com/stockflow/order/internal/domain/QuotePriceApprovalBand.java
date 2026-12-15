package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * "Approve and keep as the SKU's band" (ADR-0021; KE-HOACH 3.10 c; BR-Q16): the Sales Manager approves prices below the
 * floor and makes them the floor of the SKU from now on, so the next quote at those prices goes out without asking
 * again. The band is set on the SKU's cost sheet in force, a pair of its own for every cost break a BELOW_FLOOR break of
 * the quote read:
 *
 * <pre>
 *   min %    = (approved price / unit cost - 1) x 100, rounded DOWN to 2 decimals     so the new floor <= the price
 *   target % = what the Manager typed, else the break's target now (never below the new min)
 * </pre>
 *
 * <p>Rounding the minimum down is what keeps the approved price at or above the new floor: {@code ceil(cost x (100 +
 * min) / 100)} with that min is at most the price, which is whole dong. Several breaks of the quote reading one cost
 * break take the lowest price. The other breaks keep the pair they had - the existing band's, or the one the type or
 * the company gives them - so nothing else moves.</p>
 *
 * <p>Refused with {@code PRICE_APPROVAL_BAND_NOT_ALLOWED} when any break of the review is BELOW_COST: a price under the
 * cost is approved for this quote alone, never as a band (BR-Q15). The band names the review and takes its reason
 * ({@code tg_sku_margin_override_from_review}).</p>
 */
public final class QuotePriceApprovalBand {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /**
     * A break of the quote approved below its floor: the cost break it read, the unit cost of its snapshot and its
     * price.
     */
    public record ApprovedBreak(int costBreakCartons, BigDecimal unitCost, BigDecimal unitPrice) {

        public ApprovedBreak {
            Objects.requireNonNull(unitCost, "unitCost");
            Objects.requireNonNull(unitPrice, "unitPrice");
        }
    }

    private QuotePriceApprovalBand() {
    }

    /** {@code (price / cost - 1) x 100}, rounded down to two decimals. */
    public static BigDecimal minPercentOf(BigDecimal unitPrice, BigDecimal unitCost) {
        return unitPrice.subtract(unitCost).multiply(HUNDRED).divide(unitCost, 2, RoundingMode.FLOOR);
    }

    /**
     * The band of {@code sheet} after the approval.
     *
     * @param existing     the sheet's band now; null for none
     * @param pairsNow     the pair each cost break of the sheet takes now (from the band, the type or the company)
     * @param otherPair    the pair the breaks without one of their own take when the sheet has no band yet
     * @param approved     the BELOW_FLOOR breaks of the review for this SKU
     * @param typedTarget  the target the Manager typed; null to keep each break's
     * @param belowCost    whether any break of the review is BELOW_COST
     * @throws BusinessException {@code PRICE_APPROVAL_BAND_NOT_ALLOWED} below cost; {@code MARGIN_POLICY_INVALID} for a
     *         typed target out of bounds or under the new minimum; {@code MARGIN_OVERRIDE_REASON_REQUIRED} without a
     *         reason; {@code COST_SHEET_SUPERSEDED} for a sheet no longer in force
     */
    public static SkuMarginBand of(UUID bandId, CostSheet sheet, SkuMarginBand existing,
                                   Map<Integer, MarginPair> pairsNow, MarginPair otherPair,
                                   List<ApprovedBreak> approved, BigDecimal typedTarget, boolean belowCost,
                                   String reason, UUID reviewId, UUID setBy, Instant setAt) {
        if (belowCost) {
            throw new BusinessException(ErrorCode.PRICE_APPROVAL_BAND_NOT_ALLOWED,
                    "A price below cost is approved for this quote alone, never as the SKU's band")
                    .localized("refusal.quote.priceApprovalBandBelowCost");
        }
        if (approved.isEmpty()) {
            throw new IllegalArgumentException("A band from a review needs a break approved below its floor");
        }
        Map<Integer, BigDecimal> lowestByBreak = new TreeMap<>();
        Map<Integer, BigDecimal> costByBreak = new TreeMap<>();
        for (ApprovedBreak b : approved) {
            lowestByBreak.merge(b.costBreakCartons(), b.unitPrice(), BigDecimal::min);
            costByBreak.put(b.costBreakCartons(), b.unitCost());
        }
        Map<Integer, MarginPair> breaks = new TreeMap<>(existing == null ? Map.of() : existing.breakPairs());
        lowestByBreak.forEach((minCartons, price) -> {
            BigDecimal min = minPercentOf(price, costByBreak.get(minCartons));
            BigDecimal target = typedTarget;
            if (target == null) {
                MarginPair now = pairsNow.getOrDefault(minCartons, existing == null ? otherPair : existing.pair());
                target = now.targetPercent().max(min);
            }
            breaks.put(minCartons, new MarginPair(min, target));
        });
        MarginPair pair = existing == null ? otherPair : existing.pair();
        SkuMarginBand set = SkuMarginBand.set(bandId, sheet, pair, breaks, reason, setBy, setAt, null,
                existing == null ? 0 : existing.version());
        return set.fromPriceReview(reviewId);
    }
}
