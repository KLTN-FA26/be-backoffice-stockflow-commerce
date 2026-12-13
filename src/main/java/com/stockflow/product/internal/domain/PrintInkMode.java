package com.stockflow.product.internal.domain;

/**
 * How a print method lays colour down ({@code ck_print_methods_ink_mode}): spot inks only, process
 * colour (CMYK), or process plus spot inks.
 */
public enum PrintInkMode {
    SPOT,
    PROCESS,
    PROCESS_SPOT
}
