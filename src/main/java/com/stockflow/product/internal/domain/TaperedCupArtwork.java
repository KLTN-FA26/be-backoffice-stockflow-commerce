package com.stockflow.product.internal.domain;

/**
 * The artwork shape a print method wants for a tapered cup ({@code ck_print_methods_tapered}; owner
 * decision N1): the unrolled sector the system has always exported, or a rectangle along the median circumference that
 * the press curves itself.
 */
public enum TaperedCupArtwork {
    FLAT_DEVELOPED,
    RECT_MEDIAN
}
