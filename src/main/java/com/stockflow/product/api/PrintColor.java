package com.stockflow.product.api;

/**
 * What a design on a template may print in (kltn-docs 01 §4.10, owner decision 2026-12-02): any colour, or black ink
 * only. It replaces the colour mode and colour count a template carried before. Black only binds the colours a design
 * sets - text, its outline, a drawing's strokes, the background - and never an uploaded image, which is left as the
 * customer made it for the Production Coordinator to judge at review (kltn-docs 12 §4.4). Stored by {@link #name()}.
 */
public enum PrintColor {
    FULL_COLOR,
    BLACK_ONLY;

    /** The one colour a black-only design may set; there is no white, the unprinted part is the product's own. */
    public static final String BLACK = "#000000";

    /** Whether {@code value} names a print colour. */
    public static boolean isKnown(String value) {
        for (PrintColor color : values()) {
            if (color.name().equals(value)) {
                return true;
            }
        }
        return false;
    }
}
