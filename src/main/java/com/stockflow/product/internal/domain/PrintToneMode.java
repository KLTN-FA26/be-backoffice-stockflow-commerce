package com.stockflow.product.internal.domain;

/**
 * What tones a print method can render ({@code ck_print_methods_tone_mode}): solid areas only, tints of
 * an ink, or photographic halftones. The preflight reads it to tell a gradient it cannot print.
 */
public enum PrintToneMode {
    SOLID,
    TINT,
    PHOTO
}
