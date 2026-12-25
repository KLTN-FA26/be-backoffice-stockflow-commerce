package com.stockflow.product.api;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The fonts the design studio offers, in the order it lists them (product owner, 2026-11-20, FE request BE-18). The
 * list is the system's, not the browser's: a print configuration may narrow it ({@code allowedFontCodes}) only to codes
 * named here, so the back office and the storefront read it from one place instead of each copying the codes.
 *
 * <p>It lives with the print configurations rather than in the design module because saving a configuration checks
 * its fonts against it, and the product module cannot depend on the design module, which depends on it. A code is the
 * stable key a layout's text element and a configuration store; the label is what people read.</p>
 *
 * <p>A font says which faces it really has: the browser thickens or slants a face a font lacks, and a print page with
 * such a text loses its letter outlines. {@code design/font-metrics.json.gz} holds the widths of every font here.</p>
 */
public enum PrintFont {
    BE_VIETNAM_PRO("be-vietnam-pro", "Be Vietnam Pro", true, true),
    MONTSERRAT("montserrat", "Montserrat", true, true),
    ROBOTO_SLAB("roboto-slab", "Roboto Slab", true, false),
    PLAYFAIR_DISPLAY("playfair-display", "Playfair Display", true, true),
    OSWALD("oswald", "Oswald", true, false),
    DANCING_SCRIPT("dancing-script", "Dancing Script", true, false),
    LOBSTER("lobster", "Lobster", false, false),
    PACIFICO("pacifico", "Pacifico", false, false),
    AMATIC_SC("amatic-sc", "Amatic SC", true, false),
    YESEVA_ONE("yeseva-one", "Yeseva One", false, false),
    MALI("mali", "Mali", true, true),
    GREAT_VIBES("great-vibes", "Great Vibes", false, false),
    ALFA_SLAB_ONE("alfa-slab-one", "Alfa Slab One", false, false),
    BUNGEE("bungee", "Bungee", false, false);

    private static final Map<String, PrintFont> BY_CODE = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(PrintFont::code, Function.identity()));

    private final String code;
    private final String label;
    private final boolean bold;
    private final boolean italic;

    PrintFont(String code, String label, boolean bold, boolean italic) {
        this.code = code;
        this.label = label;
        this.bold = bold;
        this.italic = italic;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    /** Whether the font has a bold face of its own (weight 700). */
    public boolean hasBold() {
        return bold;
    }

    /** Whether the font has an italic face of its own. */
    public boolean hasItalic() {
        return italic;
    }

    /** The font of a code, exactly as written, or empty when the system has none. */
    public static Optional<PrintFont> of(String code) {
        return Optional.ofNullable(code).map(BY_CODE::get);
    }

    /** Whether {@code code} names one of these fonts, exactly as written (codes are lower case). */
    public static boolean isKnown(String code) {
        return code != null && BY_CODE.containsKey(code);
    }
}
