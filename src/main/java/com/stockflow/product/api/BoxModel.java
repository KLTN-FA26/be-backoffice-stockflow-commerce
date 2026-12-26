package com.stockflow.product.api;

/**
 * A paper box printed on all six faces (owner decision 2026-12-26): the lid and the base as wide and deep as the box,
 * the front and the back as wide and tall, the two sides as deep and tall. Each face is designed on its own and prints
 * to its edges: no fold and no margin is taken off, unlike a {@link BagModel}; the sheet the workshop die-cuts and folds
 * is the printer's to build (kltn-docs 01 §4.10, owner decision 2026-12-01).
 *
 * <p>The figures are the outside of the closed box, measured on the {@code .glb} as a cup's and a bag's are. What shows
 * when the lid is open (the walls' inner faces, the flaps) is only shape in the file, not part of the model.</p>
 *
 * @param widthMm  the front's width, along X
 * @param depthMm  front to back, along Z
 * @param heightMm base to lid, along Y
 * @param material a print material of shape {@code BOX}, for example {@code kraft-white}
 */
public record BoxModel(double widthMm, double depthMm, double heightMm, String material) implements ProductModel {

    public static final String KIND = "parametric-box";

    @Override
    public String kind() {
        return KIND;
    }
}
