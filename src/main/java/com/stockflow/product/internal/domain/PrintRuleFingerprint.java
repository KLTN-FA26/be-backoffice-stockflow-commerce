package com.stockflow.product.internal.domain;

import com.stockflow.product.api.PrintOption;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.StringJoiner;

/**
 * The fingerprint of an effective print rule (data design d, plan §10 V1): a design's exported file records the
 * fingerprint of the option it was drawn under, and stays current while the template's option still has it. It
 * replaces a "rules version" per method, which outdated every design of a method when one variant's exception changed
 * and none when a variant moved to another product type.
 *
 * <h2>The canonical string ({@code print-rule/1})</h2>
 *
 * <p>The values below joined by {@code |}, in this order, the first being the literal prefix {@code print-rule/1}
 * (24 segments in all). The keys are those of {@link PrintOption} and of the frozen {@code print_rule} JSON:</p>
 *
 * <pre>
 * print-rule/1 | methodCode | printLayout | inkMode | maxColours | whiteInk | whiteCounts | whiteUnderbase |
 * toneMode | minLineMm | minTextPt | minReverseLineMm | minReverseTextPt | specialInks | overLimitPolicy |
 * taperedCupArtwork | frameWidthMm | frameHeightMm | seamMode | seamGapMm | safeTopMm | safeBottomMm |
 * safeSideMm | bleedMm
 * </pre>
 *
 * <p>These are the 22 numbered fields of data design d; its row 20 carries two values, {@code safeTopMm} and
 * {@code safeBottomMm}, and both are in. {@code frameHeightMm} is the value declared, not cut to the band.</p>
 *
 * <p>How each value is written - the SQL twin ({@code product.print_rule_fingerprint(jsonb)}) must write the same:</p>
 * <ul>
 *   <li>a length in mm or pt: exactly two decimals, as {@code value::numeric(10,2)::text} ({@code 60} and
 *       {@code 60.00} are both {@code 60.00}, {@code 0.1} is {@code 0.10}); half-up rounding beyond two decimals, which
 *       stored values never have;</li>
 *   <li>{@code maxColours}: the integer, as {@code value::int::text} ({@code 6});</li>
 *   <li>a boolean: {@code true} or {@code false}, as {@code value::boolean::text};</li>
 *   <li>an enumeration and the method code: its name as is ({@code DRY_OFFSET}, {@code FULL_WRAP});</li>
 *   <li>an absent value (no frame, no seam): {@code -}. In SQL write {@code coalesce(..., '-')} for every
 *       segment: {@code concat_ws} skips a NULL instead of writing it, which would shift the positions.</li>
 * </ul>
 *
 * <p>The fingerprint is {@code sha256} of the string's UTF-8 bytes as 64 lower-case hex digits, as
 * {@code encode(sha256(convert_to(s, 'UTF8')), 'hex')}. Example: SCREEN on a paper cup, one side, 60 mm frame, 3 mm
 * margins and bleed is {@code print-rule/1|SCREEN|ONE_SIDE|SPOT|3|true|true|true|SOLID|0.35|8.00|0.50|10.00|true|
 * BLOCK|FLAT_DEVELOPED|60.00|-|-|-|3.00|3.00|3.00|3.00}.</p>
 *
 * <p>Not in it: the names, the customer note, the sort order, the minimum order quantity and the lead time (shown to
 * people, never checked against a drawing), the status (an INACTIVE method is refused on its own),
 * the product type (moving a variant to another type that gives the same rule redraws nothing), the sources, and the
 * template and its print version (compared on their own). When the list of fields changes the prefix becomes
 * {@code print-rule/2}, and every file waiting for review is then outdated on purpose.</p>
 */
public final class PrintRuleFingerprint {

    public static final String PREFIX = "print-rule/1";
    private static final String ABSENT = "-";

    private PrintRuleFingerprint() {
    }

    /** The canonical string of {@code option}; its own {@code fingerprint} is not read. */
    public static String canonical(PrintOption option) {
        StringJoiner s = new StringJoiner("|");
        s.add(PREFIX);
        s.add(text(option.methodCode()));
        s.add(text(option.printLayout()));
        s.add(text(option.inkMode()));
        s.add(Integer.toString(option.maxColours()));
        s.add(Boolean.toString(option.whiteInk()));
        s.add(Boolean.toString(option.whiteCounts()));
        s.add(Boolean.toString(option.whiteUnderbase()));
        s.add(text(option.toneMode()));
        s.add(number(option.minLineMm()));
        s.add(number(option.minTextPt()));
        s.add(number(option.minReverseLineMm()));
        s.add(number(option.minReverseTextPt()));
        s.add(Boolean.toString(option.specialInks()));
        s.add(text(option.overLimitPolicy()));
        s.add(text(option.taperedCupArtwork()));
        s.add(number(option.frameWidthMm()));
        s.add(number(option.frameHeightMm()));
        s.add(text(option.seamMode()));
        s.add(number(option.seamGapMm()));
        s.add(number(option.safeTopMm()));
        s.add(number(option.safeBottomMm()));
        s.add(number(option.safeSideMm()));
        s.add(number(option.bleedMm()));
        return s.toString();
    }

    /** {@code sha256_hex} of {@link #canonical}. */
    public static String of(PrintOption option) {
        return sha256(canonical(option));
    }

    static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Every Java runtime has SHA-256", impossible);
        }
    }

    private static String number(BigDecimal value) {
        return value == null ? ABSENT : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String text(String value) {
        return value == null ? ABSENT : value;
    }
}
