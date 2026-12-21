package com.stockflow.product.internal.domain;

/**
 * The base a print material gives the artwork ({@code ck_print_materials_tone}): what decides the two rules that depend
 * on the material, so a new material needs no code (product owner, 2026-12-20).
 */
public enum PrintMaterialTone {
    /** White is the stock: white artwork is no ink there (white paper, white kraft). */
    WHITE,
    /** A light colour barely shows on it: the studio warns (brown kraft). */
    DARK,
    /** Neither: white is an ink, nothing is warned (clear plastics). */
    OTHER
}
