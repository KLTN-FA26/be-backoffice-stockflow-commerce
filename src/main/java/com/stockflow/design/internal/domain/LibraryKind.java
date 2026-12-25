package com.stockflow.design.internal.domain;

/**
 * What the design library keeps (kltn-docs 12 §4.13): a repeating background or an element placed like an image, both
 * read from an SVG, or a text template, composed in the back office.
 */
public enum LibraryKind {
    BACKGROUND,
    ELEMENT,
    TEXT;

    /** Whether an item of this kind is a drawing read from an SVG. */
    public boolean isDrawn() {
        return this != TEXT;
    }
}
