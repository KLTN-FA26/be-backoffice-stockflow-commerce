package com.stockflow.product.internal.domain;

/**
 * How a cup printed all round meets itself ({@code ck_print_method_rules_seam}): a gap left unprinted, an
 * overlap, or a glued flap. Only a cup printed {@link PrintLayout#FULL_WRAP} has one.
 */
public enum SeamMode {
    GAP,
    OVERLAP,
    GLUE
}
