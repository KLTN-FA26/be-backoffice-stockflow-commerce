package com.stockflow.product.api;

/**
 * A paper bag printed on its four sides: front and back as wide as the bag, the two gussets as deep as it, all as tall
 * as the bag less the unprinted bands - the top fold that turns inward and the band along the base. Each side is
 * designed on its own; the flat sheet the workshop die-cuts, glues and folds is the producer's to build (kltn-docs 01
 * §4.10, owner decision 2026-12-01).
 *
 * <p>Every figure is measured on the {@code .glb}, as a cup's are: the two bands are the bag's body above and below the
 * print meshes (kltn-docs 01 §4.10, owner decision 2026-12-03). Handles and other trims are only shapes in the file for
 * the 3D preview, not part of the model.</p>
 *
 * @param widthMm        front and back width
 * @param gussetMm       side depth
 * @param heightMm       height of the body, both bands included
 * @param topFoldMm      the band folded inward at the top
 * @param bottomMarginMm the unprinted band along the base
 * @param material       {@code kraft-brown} or {@code kraft-white}
 */
public record BagModel(double widthMm, double gussetMm, double heightMm, double topFoldMm, double bottomMarginMm,
                       String material) implements ProductModel {

    public static final String KIND = "parametric-bag";

    @Override
    public String kind() {
        return KIND;
    }
}
