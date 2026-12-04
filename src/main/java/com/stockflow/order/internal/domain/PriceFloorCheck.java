package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.Optional;

/**
 * What Sales sees under a quote line's price before saving it (pricing plan 2026-12-03 section 1; kltn-docs 14 BR-10,
 * D40, D111): the reference price, where it came from, the floor - the lowest price that does not need the Sales
 * Manager - and, once a price is typed, whether it does.
 *
 * <p>The reference is read at the line's own cartons (D111): the customer's own price where it has a break that has
 * started by then (13 BR-05), else the standard price of the variant the SKU was drawn on (13 BR-04), else none. That is
 * the reading {@link QuotePriceCheck} makes at send, whose one break per line starts at the line's cartons (D108), so
 * the form and the send agree. The verdict is the send's own inequality - more than the threshold below, measured
 * exactly - not a comparison with the rounded floor, so the two cannot disagree on a price between them.</p>
 *
 * <p>Pure: the service reads the prices, the carton and the threshold.</p>
 */
public final class PriceFloorCheck {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** What the line's price means for the send. */
    public enum Verdict {
        /** At or above the floor: the quote goes to the customer without approval. */
        WITHIN,
        /** Below the floor: the quote waits for the Sales Manager. */
        BELOW_FLOOR,
        /** No reference at these cartons: any price waits for the Sales Manager (BR-10). */
        NO_REFERENCE,
        /** A reference, but no price typed yet: nothing to judge. */
        NOT_PRICED
    }

    /**
     * One line as checked; every price is per piece, as a quote line stores it (D108). Carton prices are these times
     * {@code unitsPerCarton}.
     *
     * @param referenceUnitPrice null without a reference
     * @param source             where the reference came from; null without one
     * @param floorUnitPrice     the lowest whole-dong price per piece that passes; null without a reference
     * @param enteredUnitPrice   the price typed; null when none was
     * @param discountPercent    how far below the reference the typed price is, 2 decimals, negative above; null unless
     *                           both are known
     */
    public record Line(String sku, int cartons, int unitsPerCarton, BigDecimal referenceUnitPrice,
                       QuotePriceCheck.Source source, BigDecimal floorUnitPrice, BigDecimal enteredUnitPrice,
                       BigDecimal discountPercent, BigDecimal thresholdPercent, Verdict verdict) {

        public boolean needsApproval() {
            return verdict == Verdict.BELOW_FLOOR || verdict == Verdict.NO_REFERENCE;
        }
    }

    private PriceFloorCheck() {
    }

    /**
     * @param own       the customer's own price of the SKU; null when it has none
     * @param standard  the standard price behind the SKU; null when it has none
     * @param entered   the price per piece typed; null when none was
     * @param threshold the threshold in force
     */
    public static Line of(String sku, int cartons, int unitsPerCarton, QuotePriceCheck.Reference own,
                          QuotePriceCheck.Reference standard, BigDecimal entered, PriceApprovalSetting threshold) {
        Objects.requireNonNull(threshold, "threshold");
        if (cartons < 1 || unitsPerCarton < 1) {
            throw new IllegalArgumentException("A line has at least one carton of at least one piece");
        }
        Optional<BigDecimal> fromOwn = own == null ? Optional.empty() : own.priceAt(cartons);
        Optional<BigDecimal> fromStandard = fromOwn.isPresent() || standard == null ? Optional.empty()
                : standard.priceAt(cartons);
        BigDecimal reference = fromOwn.or(() -> fromStandard).orElse(null);
        BigDecimal percent = threshold.thresholdPercent();
        if (reference == null) {
            return new Line(sku, cartons, unitsPerCarton, null, null, null, entered, null, percent,
                    Verdict.NO_REFERENCE);
        }
        QuotePriceCheck.Source source = fromOwn.isPresent() ? QuotePriceCheck.Source.CUSTOMER_PRICE
                : QuotePriceCheck.Source.STANDARD_PRICE;
        BigDecimal floor = threshold.floorOf(reference);
        if (entered == null) {
            return new Line(sku, cartons, unitsPerCarton, reference, source, floor, null, null, percent,
                    Verdict.NOT_PRICED);
        }
        BigDecimal below = reference.subtract(entered).multiply(HUNDRED);
        // Exactly as QuotePriceCheck: (reference - price) x 100 > threshold x reference.
        boolean over = below.compareTo(percent.multiply(reference)) > 0;
        BigDecimal discount = reference.signum() == 0 ? null : below.divide(reference, 2, RoundingMode.HALF_UP);
        return new Line(sku, cartons, unitsPerCarton, reference, source, floor, entered, discount, percent,
                over ? Verdict.BELOW_FLOOR : Verdict.WITHIN);
    }
}
