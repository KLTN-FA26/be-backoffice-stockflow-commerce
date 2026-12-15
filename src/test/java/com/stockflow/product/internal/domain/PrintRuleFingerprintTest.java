package com.stockflow.product.internal.domain;

import com.stockflow.product.api.PrintOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The fingerprint is what a design's file is compared by (data design d): it must not move for what is not a rule (a
 * name, a type, the template, the scale of a number) and must move for every field that is one. The canonical string
 * is pinned literally, because the SQL twin is written from the javadoc and must produce the same bytes.
 */
class PrintRuleFingerprintTest {

    /** SCREEN on a paper cup, one side, as the seed gives it. */
    static PrintOption screenOneSide() {
        return option(UUID.randomUUID(), "SCREEN", "ONE_SIDE", 3, new BigDecimal("60"), null, null, null,
                new BigDecimal("3"), new BigDecimal("3"), new BigDecimal("3"), new BigDecimal("3"));
    }

    static PrintOption option(UUID templateId, String method, String layout, int maxColours, BigDecimal frameWidth,
                              BigDecimal frameHeight, String seamMode, BigDecimal seamGap, BigDecimal safeTop,
                              BigDecimal safeBottom, BigDecimal safeSide, BigDecimal bleed) {
        return new PrintOption(templateId, UUID.randomUUID(), method, "In lụa", null, layout, "SPOT", maxColours,
                true, true, true, "SOLID", new BigDecimal("0.35"), new BigDecimal("8"), new BigDecimal("0.50"),
                new BigDecimal("10"), true, "BLOCK", "FLAT_DEVELOPED", frameWidth, frameHeight, seamMode, seamGap,
                safeTop, safeBottom, safeSide, bleed, UUID.randomUUID(), "CUP_PAPER_WHITE", "Ly giấy trắng",
                Map.of(), null);
    }

    @Test
    @DisplayName("The canonical string is the javadoc's: prefix, 23 values, two decimals, '-' for absent")
    void canonicalString() {
        assertThat(PrintRuleFingerprint.canonical(screenOneSide())).isEqualTo(
                "print-rule/1|SCREEN|ONE_SIDE|SPOT|3|true|true|true|SOLID|0.35|8.00|0.50|10.00|true|BLOCK|"
                        + "FLAT_DEVELOPED|60.00|-|-|-|3.00|3.00|3.00|3.00");
        assertThat(PrintRuleFingerprint.canonical(screenOneSide()).split("\\|", -1)).hasSize(24);
    }

    @Test
    @DisplayName("sha256 of the canonical string, 64 lower-case hex digits")
    void sha256OfTheString() {
        String fingerprint = PrintRuleFingerprint.of(screenOneSide());
        assertThat(fingerprint).matches("[0-9a-f]{64}");
        assertThat(fingerprint).isEqualTo(PrintRuleFingerprint.sha256(PrintRuleFingerprint.canonical(
                screenOneSide())));
        // sha256("abc"), the FIPS 180-2 test vector: the digest and its hex form are the standard ones.
        assertThat(PrintRuleFingerprint.sha256("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    @DisplayName("The same rule gives the same fingerprint, whatever the template, type, names, sources or scale")
    void stableForWhatIsNotARule() {
        PrintOption a = screenOneSide();
        PrintOption b = new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "SCREEN", "Another name",
                "a customer note", "ONE_SIDE", "SPOT", 3, true, true, true, "SOLID", new BigDecimal("0.350"),
                new BigDecimal("8.0"), new BigDecimal("0.5"), new BigDecimal("10.00"), true, "BLOCK",
                "FLAT_DEVELOPED", new BigDecimal("60.00"), null, null, null, new BigDecimal("3.0"),
                new BigDecimal("3.00"), new BigDecimal("3"), new BigDecimal("3.000"), UUID.randomUUID(), "OTHER_TYPE",
                "Other", Map.of("maxColours", "MATRIX"), "ignored");
        assertThat(PrintRuleFingerprint.of(b)).isEqualTo(PrintRuleFingerprint.of(a));
    }

    @Test
    @DisplayName("The method's minimum order quantity and lead time are not in it: changing them outdates no file")
    void minimumAndLeadTimeAreNotARule() {
        PrintOption base = screenOneSide();
        PrintOption declared = with(with(base, "minOrderQuantity", 1000), "leadTimeDays", 5);
        PrintOption changed = with(with(base, "minOrderQuantity", 9000), "leadTimeDays", 30);
        assertThat(PrintRuleFingerprint.of(declared)).isEqualTo(PrintRuleFingerprint.of(base))
                .isEqualTo(PrintRuleFingerprint.of(changed));
        assertThat(PrintRuleFingerprint.canonical(changed)).isEqualTo(PrintRuleFingerprint.canonical(base));
    }

    @Test
    @DisplayName("60 and 60.00 are the same frame")
    void scaleDoesNotMatter() {
        PrintOption sixty = option(null, "SCREEN", "ONE_SIDE", 3, new BigDecimal("60"), null, null, null,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        PrintOption sixtyPointZeroZero = option(null, "SCREEN", "ONE_SIDE", 3, new BigDecimal("60.00"), null, null,
                null, new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
        assertThat(PrintRuleFingerprint.of(sixty)).isEqualTo(PrintRuleFingerprint.of(sixtyPointZeroZero));
    }

    @Test
    @DisplayName("Every rule field moves the fingerprint, each one alone")
    void everyFieldMovesIt() {
        PrintOption base = screenOneSide();
        String fingerprint = PrintRuleFingerprint.of(base);
        List<UnaryOperator<PrintOption>> changes = List.of(
                o -> with(o, "methodCode", "OFFSET"),
                o -> with(o, "printLayout", "TWO_SIDES"),
                o -> with(o, "inkMode", "PROCESS"),
                o -> with(o, "maxColours", 4),
                o -> with(o, "whiteInk", false),
                o -> with(o, "whiteCounts", false),
                o -> with(o, "whiteUnderbase", false),
                o -> with(o, "toneMode", "PHOTO"),
                o -> with(o, "minLineMm", new BigDecimal("0.36")),
                o -> with(o, "minTextPt", new BigDecimal("9")),
                o -> with(o, "minReverseLineMm", new BigDecimal("0.51")),
                o -> with(o, "minReverseTextPt", new BigDecimal("11")),
                o -> with(o, "specialInks", false),
                o -> with(o, "overLimitPolicy", "REVIEW"),
                o -> with(o, "taperedCupArtwork", "RECT_MEDIAN"),
                o -> with(o, "frameWidthMm", new BigDecimal("61")),
                o -> with(o, "frameHeightMm", new BigDecimal("50")),
                o -> with(o, "seamMode", "GLUE"),
                o -> with(o, "seamGapMm", new BigDecimal("13")),
                o -> with(o, "safeTopMm", new BigDecimal("4")),
                o -> with(o, "safeBottomMm", new BigDecimal("4")),
                o -> with(o, "safeSideMm", new BigDecimal("4")),
                o -> with(o, "bleedMm", new BigDecimal("0")));
        List<String> moved = changes.stream().map(change -> PrintRuleFingerprint.of(change.apply(base))).toList();
        assertThat(moved).doesNotContain(fingerprint);
        assertThat(moved).doesNotHaveDuplicates();
    }

    /** {@code o} with one field changed, by its record component name. */
    private static PrintOption with(PrintOption o, String field, Object value) {
        var components = PrintOption.class.getRecordComponents();
        Object[] args = new Object[components.length];
        Class<?>[] types = new Class<?>[components.length];
        try {
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                args[i] = components[i].getName().equals(field) ? value : components[i].getAccessor().invoke(o);
            }
            return PrintOption.class.getDeclaredConstructor(types).newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
