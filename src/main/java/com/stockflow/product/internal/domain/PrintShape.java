package com.stockflow.product.internal.domain;

import java.util.Optional;
import java.util.Set;

/**
 * The shape of product a print product type is about ({@code ck_print_product_types_shape}). A cup prints in frames
 * or all round across a seam; a bag prints on its flat sides and has neither.
 */
public enum PrintShape {
    CUP,
    BAG;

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
        return Optional.empty();
    }

    /** The model materials of this shape: the code's list, which the database only checks the format of. */
    public Set<String> materials() {
        return this == CUP ? PrintConfigRules.CUP_MATERIALS : PrintConfigRules.BAG_MATERIALS;
    }
}
