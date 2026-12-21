package com.stockflow.product.api;

/**
 * The material a template's model is made of, as the rules that depend on it read it (product owner, 2026-12-20:
 * materials are data, {@code product.print_materials}). A design reads the base, never the code.
 *
 * @param code         what the model names on its print meshes ({@code stock:<code>})
 * @param name         what the customer and the shop read
 * @param tone         {@code WHITE} (white is the stock: white artwork is no ink), {@code DARK} (light colours barely
 *                     show) or {@code OTHER}
 * @param customerNote shown to the customer in the studio, or null
 */
public record PrintMaterialFacts(String code, String name, String tone, String customerNote) {

    /** A code the catalogue does not know: named by its code, neither white nor dark. */
    public static PrintMaterialFacts unknown(String code) {
        return new PrintMaterialFacts(code, code, "OTHER", null);
    }

    /** White is the stock: white artwork is no ink there. */
    public boolean white() {
        return "WHITE".equals(tone);
    }

    /** A light colour barely shows on it. */
    public boolean dark() {
        return "DARK".equals(tone);
    }
}
