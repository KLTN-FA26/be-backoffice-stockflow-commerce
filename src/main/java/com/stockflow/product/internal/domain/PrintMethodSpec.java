package com.stockflow.product.internal.domain;

import java.math.BigDecimal;

/**
 * What a print method can print at all - everything of {@code product.print_methods} but its identity, status and
 * version. Checked whole on construction, so a method never holds a combination the database would refuse: the
 * constructor states {@code ck_print_methods_*} a second time (CLAUDE.md §7), and a stored row that breaks one fails on
 * load rather than in a customer's design.
 *
 * @param maxColours        colours one design may use, 1-12; a matrix cell or a variant exception may override it
 * @param whiteCounts       whether white ink counts as a colour; only with {@code whiteInk}
 * @param whiteUnderbase    whether white may be laid under other colours; only with {@code whiteInk}
 * @param minLineMm         thinnest positive line; the four thresholds are above 0
 * @param minReverseLineMm  thinnest reversed (knocked-out) line
 * @param customerNote      a short note shown to the customer, or null for none
 * @param minOrderQuantity  the fewest pieces an order of the method should be, above 0; null = not declared. Shown and
 *                          flagged on a line below it, never priced and never refused (owner rule: quotes do not price
 *                          by print method); not a print rule, so not in the fingerprint
 * @param leadTimeDays      working days printing by the method takes, 1-365; null = not declared. Shown only
 * @param plateLife         how the method's plates live (kept or made per run, and the limits of a kept set); read by
 *                          the plate sets, not a print rule, so not in the fingerprint
 */
public record PrintMethodSpec(String name, PrintInkMode inkMode, int maxColours, boolean whiteInk,
                              boolean whiteCounts, boolean whiteUnderbase, PrintToneMode toneMode,
                              BigDecimal minLineMm, BigDecimal minTextPt, BigDecimal minReverseLineMm,
                              BigDecimal minReverseTextPt, boolean specialInks, OverLimitPolicy overLimitPolicy,
                              TaperedCupArtwork taperedCupArtwork, String customerNote, int sortOrder,
                              Integer minOrderQuantity, Integer leadTimeDays, PlateLife plateLife) {

    /** {@code ck_print_methods_lead_time_days}: a working-day figure beyond a year is a typing mistake. */
    public static final int MAX_LEAD_TIME_DAYS = 365;

    /** {@code numeric(6,2)}: the largest threshold the column holds. */
    private static final BigDecimal MAX_THRESHOLD = new BigDecimal("9999.99");

    public PrintMethodSpec {
        name = PrintRules.requireText(name, "name", 100);
        if (inkMode == null) {
            throw PrintRules.invalid("inkMode", "NotNull", "Choose how the method lays colour down");
        }
        PrintRules.requireColours(maxColours, "maxColours");
        // ck_print_methods_process: process colour is cyan, magenta, yellow and black - four plates at least.
        if (inkMode != PrintInkMode.SPOT && maxColours < 4) {
            throw PrintRules.invalidTogether("ProcessNeedsFour", "Process colour needs at least 4 colours",
                    "inkMode", "maxColours");
        }
        // ck_print_methods_white: white can count, or lie under other inks, only on a press that has white ink.
        if (!whiteInk && whiteCounts) {
            throw PrintRules.invalidTogether("WhiteWithoutInk", "White cannot count as a colour without white ink",
                    "whiteInk", "whiteCounts");
        }
        if (!whiteInk && whiteUnderbase) {
            throw PrintRules.invalidTogether("WhiteWithoutInk", "There is no white underbase without white ink",
                    "whiteInk", "whiteUnderbase");
        }
        if (toneMode == null) {
            throw PrintRules.invalid("toneMode", "NotNull", "Choose what tones the method can print");
        }
        minLineMm = requireThreshold(minLineMm, "minLineMm");
        minTextPt = requireThreshold(minTextPt, "minTextPt");
        minReverseLineMm = requireThreshold(minReverseLineMm, "minReverseLineMm");
        minReverseTextPt = requireThreshold(minReverseTextPt, "minReverseTextPt");
        if (overLimitPolicy == null) {
            throw PrintRules.invalid("overLimitPolicy", "NotNull", "Choose what happens to a design over the limit");
        }
        if (taperedCupArtwork == null) {
            throw PrintRules.invalid("taperedCupArtwork", "NotNull", "Choose the artwork shape for a tapered cup");
        }
        customerNote = PrintRules.optionalText(customerNote, "customerNote", 200);
        // ck_print_methods_min_order_quantity, ck_print_methods_lead_time_days.
        if (minOrderQuantity != null && minOrderQuantity < 1) {
            throw PrintRules.invalid("minOrderQuantity", "Range", "The minimum order quantity is at least 1 piece");
        }
        if (leadTimeDays != null && (leadTimeDays < 1 || leadTimeDays > MAX_LEAD_TIME_DAYS)) {
            throw PrintRules.invalid("leadTimeDays", "Range", "The lead time is 1 to 365 working days");
        }
        if (plateLife == null) {
            throw PrintRules.invalid("plateReuse", "NotNull", "Choose whether the method's plates are kept");
        }
    }

    /** A method whose plates are kept until marked worn. */
    @SuppressWarnings("java:S107") // one argument per column of the method's specification
    public PrintMethodSpec(String name, PrintInkMode inkMode, int maxColours, boolean whiteInk, boolean whiteCounts,
                           boolean whiteUnderbase, PrintToneMode toneMode, BigDecimal minLineMm, BigDecimal minTextPt,
                           BigDecimal minReverseLineMm, BigDecimal minReverseTextPt, boolean specialInks,
                           OverLimitPolicy overLimitPolicy, TaperedCupArtwork taperedCupArtwork, String customerNote,
                           int sortOrder, Integer minOrderQuantity, Integer leadTimeDays) {
        this(name, inkMode, maxColours, whiteInk, whiteCounts, whiteUnderbase, toneMode, minLineMm, minTextPt,
                minReverseLineMm, minReverseTextPt, specialInks, overLimitPolicy, taperedCupArtwork, customerNote,
                sortOrder, minOrderQuantity, leadTimeDays, PlateLife.KEPT_UNTIL_WORN);
    }

    /** A method that declares neither a minimum order quantity nor a lead time. */
    @SuppressWarnings("java:S107") // one argument per column of the method's specification
    public PrintMethodSpec(String name, PrintInkMode inkMode, int maxColours, boolean whiteInk, boolean whiteCounts,
                           boolean whiteUnderbase, PrintToneMode toneMode, BigDecimal minLineMm, BigDecimal minTextPt,
                           BigDecimal minReverseLineMm, BigDecimal minReverseTextPt, boolean specialInks,
                           OverLimitPolicy overLimitPolicy, TaperedCupArtwork taperedCupArtwork, String customerNote,
                           int sortOrder) {
        this(name, inkMode, maxColours, whiteInk, whiteCounts, whiteUnderbase, toneMode, minLineMm, minTextPt,
                minReverseLineMm, minReverseTextPt, specialInks, overLimitPolicy, taperedCupArtwork, customerNote,
                sortOrder, null, null);
    }

    private static BigDecimal requireThreshold(BigDecimal value, String field) {
        if (value == null) {
            throw PrintRules.invalid(field, "NotNull", "The " + field + " is required");
        }
        return PrintRules.requireSize(value, field, false, MAX_THRESHOLD);
    }
}
