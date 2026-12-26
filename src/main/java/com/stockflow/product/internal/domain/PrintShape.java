package com.stockflow.product.internal.domain;

import java.util.Optional;

/**
 * The shape of product a print product type is about ({@code ck_print_product_types_shape}). A cup prints in frames
 * or all round across a seam; a bag and a box print on their flat faces and have neither.
 */
public enum PrintShape {
    CUP,
    BAG,
    BOX;

    /**
     * The shape of a template model's kind, as {@code product.print_shape_of} answers it in SQL; the two must agree,
     * since the database refuses a manual type whose shape a template contradicts by that function.
     */
    public static Optional<PrintShape> ofKind(String kind) {
        if ("parametric-cup".equals(kind)) {
            return Optional.of(CUP);
        }
        if ("parametric-bag".equals(kind)) {
            return Optional.of(BAG);
        }
        if ("parametric-box".equals(kind)) {
            return Optional.of(BOX);
        }
        return Optional.empty();
    }
}
