package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.LayoutPreflight.Issue;
import com.stockflow.design.internal.domain.LayoutPreflight.Level;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintColor;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.api.ProductModel;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The colours a design counts under its print method, and the inks the method refuses (design-3d-print plan §4.2,
 * §4.3; §10.1 V5, V12, V19). The count is the entries of the layout's ink list - never a number the browser states -
 * read by the method's rules:
 *
 * <ul>
 *   <li>white on a white material (white paper, white kraft) is the material left bare, not an ink: neither counted
 *       nor refused. On any other material it is a white ink: refused ({@code WHITE_NOT_AVAILABLE}) by a method with
 *       none, else counted only when the method counts white ({@code whiteCounts}). An ink is white when the studio
 *       flags it, or when its colour reads as white whatever the flag says;</li>
 *   <li>a white underbase is one more plate, and one more colour only when the method counts white; it needs a method
 *       that lays one ({@code UNDERBASE_NOT_AVAILABLE});</li>
 *   <li>a process method ({@code PROCESS}, {@code PROCESS_SPOT}) prints a continuous image, or more than four solid
 *       inks, as the four process colours, plus each ink marked spot on {@code PROCESS_SPOT}; one to four solid inks
 *       are that many plates. {@code PROCESS} has no spot ink to mark ({@code INK_NOT_ALLOWED});</li>
 *   <li>a special ink (metallic, fluorescent) needs a method that takes one ({@code INK_NOT_ALLOWED}); where taken, a
 *       person checks it ({@code SPECIAL_INK}, REVIEW);</li>
 *   <li>a black-only template (V12, until the "print colour" setting is decided in wave 5) wins over the method: one
 *       colour, black, no white, and over it the design is refused whatever the method's policy.</li>
 * </ul>
 *
 * <p>Over the limit is {@code COLOR_COUNT_EXCEEDED}: refused under a method whose policy is {@code BLOCK}, sent to the
 * coordinator flagged under {@code REVIEW} (§4.3) - unless it is over {@link #MOST_COLOURS}, which no method prints and
 * no approval can record ({@code ck_design_snapshot_colours}): sent on, it could be neither approved nor fixed by the
 * coordinator, so it is refused whatever the policy.</p>
 */
final class PrintColours {

    /** The process colours a continuous image or many solid inks print as. */
    static final int PROCESS_COLOURS = 4;

    /** The most colours any design is printed in: a method's limit is 1-12, and a snapshot records at most 12. */
    static final int MOST_COLOURS = 12;

    /** The materials white is left bare on (§4.2): it is no ink there. */
    static final Set<String> WHITE_MATERIALS = Set.of("paper-white", "kraft-white");

    private PrintColours() {
    }

    /**
     * What was counted.
     *
     * @param colours the colours the design counts under the method's white rules
     * @param plates  the plates or screens it takes, white and the underbase included
     * @param limit   the colours allowed: the method's, or 1 on a black-only template
     */
    record Count(int colours, int plates, int limit) {
    }

    /**
     * Counts {@code block}'s inks under {@code rule} on {@code model}, adding to {@code issues} what the method refuses.
     *
     * @param continuousImage whether a visible image is declared continuous
     */
    static Count count(DesignDocumentRules.PrintBlock block, PrintOption rule, ProductModel model, boolean blackOnly,
                       boolean continuousImage, List<Issue> issues) {
        boolean whiteMaterial = WHITE_MATERIALS.contains(material(model));
        boolean whiteInk = rule.whiteInk() && !blackOnly;
        int limit = blackOnly ? Math.min(1, rule.maxColours()) : rule.maxColours();
        int solid = 0;
        int spot = 0;
        int white = 0;
        for (DesignDocumentRules.Ink ink : block.inks()) {
            if (blackOnly && !PrintColor.BLACK.equalsIgnoreCase(ink.hex()) && !(whiteMaterial && isWhite(ink))) {
                issues.add(new Issue("COLOR_NOT_ALLOWED", Level.BLOCK, null, null,
                        "Ink " + ink.hex() + " is not black: this template prints black only", hex(ink)));
            }
            if (isWhite(ink)) {
                if (whiteMaterial) {
                    continue;
                }
                if (!whiteInk) {
                    issues.add(new Issue("WHITE_NOT_AVAILABLE", Level.BLOCK, null, null,
                            "White ink " + ink.hex() + " cannot be printed by this method on this material",
                            hex(ink)));
                }
                white++;
            } else {
                solid++;
                if (ink.spot()) {
                    spot++;
                    if ("PROCESS".equals(rule.inkMode())) {
                        issues.add(new Issue("INK_NOT_ALLOWED", Level.BLOCK, null, null, "Ink " + ink.hex()
                                + " is marked as a spot colour; this method prints process colours only",
                                values("hex", ink.hex(), "reason", "SPOT")));
                    }
                }
            }
            if (ink.special()) {
                issues.add(rule.specialInks() && !blackOnly
                        ? new Issue("SPECIAL_INK", Level.REVIEW, null, null,
                                "Ink " + ink.hex() + " is a special ink: the coordinator checks it", hex(ink))
                        : new Issue("INK_NOT_ALLOWED", Level.BLOCK, null, null,
                                "Ink " + ink.hex() + " is a special ink, which this method does not print",
                                values("hex", ink.hex(), "reason", "SPECIAL")));
            }
        }
        int underbase = 0;
        if (block.underbase()) {
            if (!rule.whiteUnderbase() || blackOnly) {
                issues.add(new Issue("UNDERBASE_NOT_AVAILABLE", Level.BLOCK, null, null,
                        "This method lays no white underbase: turn it off", Map.of()));
            }
            underbase = 1;
        }
        int base = solid;
        if (!"SPOT".equals(rule.inkMode()) && (continuousImage || solid > PROCESS_COLOURS)) {
            base = PROCESS_COLOURS + ("PROCESS_SPOT".equals(rule.inkMode()) ? spot : 0);
        }
        int colours = base + (rule.whiteCounts() ? white + underbase : 0);
        int plates = base + white + underbase;
        if (colours > limit) {
            boolean refuse = blackOnly || !"REVIEW".equals(rule.overLimitPolicy()) || colours > MOST_COLOURS;
            issues.add(new Issue("COLOR_COUNT_EXCEEDED", refuse ? Level.BLOCK : Level.REVIEW, null, null,
                    colours + " colours; the print method allows " + limit,
                    values("counted", colours, "limit", limit)));
        }
        return new Count(colours, plates, limit);
    }

    /** White by the studio's flag, or by its colour: the server does not take the flag's word for it. */
    static boolean isWhite(DesignDocumentRules.Ink ink) {
        return ink.white() || HexColour.parse(ink.hex()).map(HexColour::nearWhite).orElse(false);
    }

    /** Whether {@code hex} is one of the layout's white inks, or reads as white. */
    static boolean isWhite(DesignDocumentRules.PrintBlock block, Object hex) {
        if (!(hex instanceof String colour)) {
            return false;
        }
        if (HexColour.parse(colour).map(HexColour::nearWhite).orElse(false)) {
            return true;
        }
        return block != null && block.inks().stream()
                .anyMatch(ink -> ink.white() && ink.hex().equalsIgnoreCase(colour));
    }

    private static String material(ProductModel model) {
        return switch (model) {
            case CupModel cup -> cup.material();
            case BagModel bag -> bag.material();
        };
    }

    private static Map<String, Object> hex(DesignDocumentRules.Ink ink) {
        return Map.of("hex", ink.hex());
    }

    static Map<String, Object> values(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
