package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The arithmetic of a quote's shipping budget (shipping fee plan 2026-12-01, HOP-DONG-API §1.4 - §1.6), in one place so
 * the budget Sales see, the snapshot a send keeps and the budget per carton an order carries to its trucks are the same
 * numbers. Pure: no Spring, no rows.
 *
 * <ul>
 *   <li><b>Budget</b> (VC-4): {@code B = HALF_UP_0(estimatedCost x (100 + c%) / 100)}, rounded once, here. The cost is
 *       already excluding VAT (Ahamove's VAT is split off where the carrier is asked).</li>
 *   <li><b>Per carton, by volume</b> (VC-3): cartons belong to the variant, so one quote holds several sizes, and a
 *       vehicle carrying packaging fills its space before its payload - so the budget is shared out by m³, not evenly by
 *       carton. {@code b_i = HALF_UP_4(B x v_i / V)} is the budget of one carton (internal, copied to the order line,
 *       VC-11); {@code s_i = CEIL_0(B x v_i / V)} is the suggestion, rounded up so it never falls short of the budget;
 *       the remainder {@code suggestedFee - B} lies in {@code [0, sum of c_i)} and is not redistributed (a price per
 *       carton cannot carry it exactly).</li>
 *   <li><b>The fee line</b> (VC-1, VC-2): {@code F = sum of S_i x c_i} over the surcharges Sales set; the difference
 *       {@code D = F - B} and {@code D% = HALF_UP_2(D x 100 / B)} are shown and kept, never refused.</li>
 * </ul>
 *
 * <p>A line whose carton cannot be measured is not in {@code V}, has no budget and no suggestion: Sales type its
 * surcharge. No budget ({@code B} null, nothing priced) means no figure per line either.</p>
 */
public final class FreightBudgetMath {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private FreightBudgetMath() {
    }

    /**
     * A carton line as the budget reads it.
     *
     * @param cartonVolumeM3 the m³ of one carton (L x W x H cm / 1 000 000, unrounded); null when it cannot be measured
     */
    public record LineInput(String sku, int cartons, BigDecimal cartonVolumeM3) {

        public LineInput {
            Objects.requireNonNull(sku, "sku");
            if (cartons < 0) {
                throw new IllegalArgumentException("cartons are not negative");
            }
            if (cartonVolumeM3 != null && cartonVolumeM3.signum() <= 0) {
                throw new IllegalArgumentException("a measured carton has a volume");
            }
        }

        boolean estimable() {
            return cartonVolumeM3 != null;
        }
    }

    /**
     * One line's share.
     *
     * @param volumeM3                    the line's m³, {@code c_i x v_i}; null when not estimable
     * @param budgetShare                 the line's part of the budget in VND, {@code B x c_i x v_i / V}, 4 dp; null
     *                                    without a budget
     * @param budgetPerCarton             {@code b_i}, 4 dp; null without a budget or a measure
     * @param suggestedSurchargePerCarton {@code s_i}, whole VND; null with it
     */
    public record LineBudget(String sku, int cartons, BigDecimal cartonVolumeM3, BigDecimal volumeM3, boolean estimable,
                             BigDecimal budgetShare, BigDecimal budgetPerCarton,
                             BigDecimal suggestedSurchargePerCarton) {
    }

    /**
     * The budget and the suggestion.
     *
     * @param budget              {@code B}, whole VND; null when nothing was priced
     * @param suggestedFee        {@code sum of s_i x c_i} over the estimable lines; null without a budget
     * @param suggestedDifference {@code suggestedFee - B}, the rounding remainder; null with it
     */
    public record Result(BigDecimal estimatedCost, BigDecimal budget, BigDecimal totalVolumeM3, List<LineBudget> lines,
                         BigDecimal suggestedFee, BigDecimal suggestedDifference) {
    }

    /** {@code B = HALF_UP_0(estimatedCost x (100 + c%) / 100)}; null cost, null budget. */
    public static BigDecimal budget(BigDecimal estimatedCost, BigDecimal contingencyPercent) {
        if (estimatedCost == null) {
            return null;
        }
        Objects.requireNonNull(contingencyPercent, "contingencyPercent");
        return estimatedCost.multiply(HUNDRED.add(contingencyPercent)).divide(HUNDRED, 0, RoundingMode.HALF_UP);
    }

    /**
     * The budget of {@code estimatedCost} at {@code contingencyPercent}, shared out over {@code lines} by volume.
     *
     * @param estimatedCost null when a batch was not priced: no budget, no figure per line
     */
    public static Result of(BigDecimal estimatedCost, BigDecimal contingencyPercent, List<LineInput> lines) {
        BigDecimal budget = budget(estimatedCost, contingencyPercent);
        BigDecimal total = BigDecimal.ZERO;
        for (LineInput line : lines) {
            if (line.estimable()) {
                total = total.add(line.cartonVolumeM3().multiply(BigDecimal.valueOf(line.cartons())));
            }
        }
        // Zero volume (no line measured, or measured lines of no carton): nothing to share the budget by.
        boolean shared = budget != null && total.signum() > 0;
        List<LineBudget> out = new ArrayList<>(lines.size());
        BigDecimal suggested = shared ? BigDecimal.ZERO : null;
        for (LineInput line : lines) {
            BigDecimal volume = line.estimable()
                    ? line.cartonVolumeM3().multiply(BigDecimal.valueOf(line.cartons())) : null;
            BigDecimal share = null;
            BigDecimal perCarton = null;
            BigDecimal suggestion = null;
            if (shared && line.estimable()) {
                BigDecimal scaled = budget.multiply(line.cartonVolumeM3());
                perCarton = scaled.divide(total, 4, RoundingMode.HALF_UP);
                suggestion = scaled.divide(total, 0, RoundingMode.CEILING);
                share = budget.multiply(volume).divide(total, 4, RoundingMode.HALF_UP);
            }
            // Over the lines with a suggestion only (§1.5, review fix 2026-12-01): a line that cannot be measured has
            // none - Sales type its surcharge - and must not hide the suggestion for the rest.
            if (suggested != null && suggestion != null) {
                suggested = suggested.add(suggestion.multiply(BigDecimal.valueOf(line.cartons())));
            }
            out.add(new LineBudget(line.sku(), line.cartons(), line.cartonVolumeM3(), volume, line.estimable(), share,
                    perCarton, suggestion));
        }
        return new Result(estimatedCost, budget, total, List.copyOf(out), suggested,
                suggested == null ? null : suggested.subtract(budget));
    }

    /** One line's surcharge as Sales set it: {@code surchargePerCarton} null when not set yet. */
    public record Surcharge(int cartons, BigDecimal surchargePerCarton) {
    }

    /** {@code F = sum of S_i x c_i} over the lines carrying a surcharge (VC-1); whole VND, 0 for none. */
    public static BigDecimal fee(List<Surcharge> surcharges) {
        BigDecimal fee = BigDecimal.ZERO;
        for (Surcharge s : surcharges) {
            if (s.surchargePerCarton() != null) {
                fee = fee.add(s.surchargePerCarton().multiply(BigDecimal.valueOf(s.cartons())));
            }
        }
        return fee.setScale(0, RoundingMode.UNNECESSARY);
    }

    /** {@code D = F - B}; null without a budget (VC-2). */
    public static BigDecimal difference(BigDecimal fee, BigDecimal budget) {
        return fee == null || budget == null ? null : fee.subtract(budget);
    }

    /** {@code D% = HALF_UP_2(D x 100 / B)}; null without a budget or when it is 0. */
    public static BigDecimal differencePercent(BigDecimal fee, BigDecimal budget) {
        if (fee == null || budget == null || budget.signum() <= 0) {
            return null;
        }
        return fee.subtract(budget).multiply(HUNDRED).divide(budget, 2, RoundingMode.HALF_UP);
    }
}
