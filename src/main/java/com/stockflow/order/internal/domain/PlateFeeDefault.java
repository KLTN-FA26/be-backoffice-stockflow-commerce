package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A default plate (mould) fee (pricing plan 2026-12-03 section 3; kltn-docs 14 BR-17): what a first-time SKU's plate-fee
 * line starts from, for one catalogue product - or every product - and one number of print colours - or any. Sales may
 * still change the amount on the quote; the Sales Manager keeps the table.
 *
 * <p>{@code taxRatePercent} is the plate fee's own VAT rate (plan, VAT section): null follows the STANDARD class rate in
 * force on the day, which the quote reads from {@code ordering.tax_rate}, so no rate is written into code. The bounds are
 * {@code ck_plate_fee_default_*} in the table.</p>
 *
 * @param productId   null: every product without a row of its own
 * @param colourCount null: any number of colours
 */
public record PlateFeeDefault(UUID id, UUID productId, Integer colourCount, BigDecimal amount,
                              BigDecimal taxRatePercent, long version) {

    public static final int MAX_COLOURS = 12;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public PlateFeeDefault {
        Objects.requireNonNull(id, "id");
        if (colourCount != null && (colourCount < 1 || colourCount > MAX_COLOURS)) {
            throw SettingRefusals.invalid("colourCount", "Print colours are 1 to " + MAX_COLOURS + ", or any",
                    "Range", "refusal.plateFee.colours", MAX_COLOURS);
        }
        amount = SettingRefusals.wholeDong("amount", amount);
        taxRatePercent = taxRate(taxRatePercent);
    }

    /** Whether this row applies to a SKU of {@code product} printed in {@code colours} colours (null: not known). */
    boolean appliesTo(UUID product, Integer colours) {
        return (productId == null || productId.equals(product))
                && (colourCount == null || colourCount.equals(colours));
    }

    /** How specific the row is: a product counts more than a number of colours. */
    int specificity() {
        return (productId == null ? 0 : 2) + (colourCount == null ? 0 : 1);
    }

    /**
     * The row a SKU of {@code product} in {@code colours} colours starts from: the most specific that applies -
     * (product, colours), (product, any), (every product, colours), (every product, any). With the colours unknown only
     * rows for any colours apply.
     */
    public static Optional<PlateFeeDefault> lookup(Collection<PlateFeeDefault> rows, UUID product, Integer colours) {
        return rows.stream().filter(row -> row.appliesTo(product, colours))
                .max(Comparator.comparingInt(PlateFeeDefault::specificity));
    }

    /** A change's note: trimmed, null for none or blank, refused above 500 characters (the log's column). */
    public static String note(String note) {
        return SettingRefusals.note(note);
    }

    private static BigDecimal taxRate(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.signum() < 0 || value.compareTo(HUNDRED) >= 0 || value.stripTrailingZeros().scale() > 2) {
            throw SettingRefusals.invalid("taxRatePercent", "A VAT rate is a percentage from 0 up to, not including,"
                    + " 100, with at most two decimals", "Range", "refusal.plateFee.taxRate");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }
}
