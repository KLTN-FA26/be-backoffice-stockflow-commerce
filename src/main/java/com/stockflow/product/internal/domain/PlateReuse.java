package com.stockflow.product.internal.domain;

/** Whether a print method's plates are kept to print again ({@code product.print_methods.plate_reuse}). */
public enum PlateReuse {
    /** Kept by the warehouse that first printed with them, to print again. */
    REUSABLE,
    /** Made again for every run (screens are washed, offset plates are seldom kept); a set never expires. */
    PER_RUN
}
