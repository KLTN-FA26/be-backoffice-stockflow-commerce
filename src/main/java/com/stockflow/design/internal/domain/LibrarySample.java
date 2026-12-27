package com.stockflow.design.internal.domain;

import java.util.List;
import java.util.Map;

/**
 * A finished sample of the design library (kltn-docs 12 §4.13 steps 51-53, BR-30): what it is made of and how the
 * studio lays it out on a product. Nobody places anything by hand; the studio does, per product and print method. As a
 * request sends it, so a value may be missing until {@link LibrarySampleRules} has looked.
 *
 * @param placements where it stands among the samples of each kind of product, the lowest first; not offered for a
 *                   kind that is left out
 * @param colours    {@code #RRGGBB} of the four roles: A main, B letters, C light, D second
 * @param nameInk    what the shop's name is printed in, {@code lineInk} the small line under it
 * @param labelFill  only for {@link Layout#LABEL}, as {@code labelStyle} and {@code labelLine}
 * @param spaced     only for {@link Layout#STAND}: the drawings stand apart, not edge to edge
 * @param saySmall   the {@link PieceRole#SAY} drawing is a small picture, not a line of drawn words
 */
public record LibrarySample(Layout layout, Map<Family, Integer> placements, Map<Ink, String> colours, Face face,
                            Ink nameInk, Ink lineInk, LabelStyle labelStyle, Ink labelFill, Ink labelLine,
                            boolean spaced, boolean saySmall, List<Piece> pieces) {

    public enum Layout {
        /** The name on a label over a pattern. */
        LABEL,
        /** The name inside a wreath. */
        RING,
        /** Drawings along the foot, the name above. */
        STAND,
        /** The name on bare stock between two bands. */
        BAND,
        /** The name, with or without a pattern behind. */
        WORDS
    }

    public enum Family {
        CUP, BOWL, BOX, BAG
    }

    /** A role of the sample's colours, or the bare stock (white where the stock is not). */
    public enum Ink {
        A, B, C, D, PAPER
    }

    /** The typefaces the studio can set the name in. */
    public enum Face {
        sans, block, slab, narrow, elegant, bookish, friendly, round, brush, script
    }

    public enum LabelStyle {
        ROUND, PLAQUE
    }

    public enum PieceRole {
        GROUND, FRAME, RING, STAND, BAND, SAY
    }

    /** The room for words in a drawing, in shares of its width; {@code bulge} 2 is an ellipse, more is squarer. */
    public record Room(Double width, Double height, Double bulge) {
    }

    /**
     * One drawing of the sample, or its line of words; the order of the pieces of a role counts.
     *
     * @param inks       what each colour of the piece is printed in, one a slot
     * @param drawingKey {@link LibraryDrawing#key()}; null when the piece is {@code text}
     * @param width      of the drawing, with {@code height}; null when the piece is {@code text}
     * @param room       only for {@link PieceRole#FRAME} and {@link PieceRole#RING}
     * @param text       only for {@link PieceRole#SAY}: a copy of a text template
     */
    public record Piece(PieceRole role, String name, List<Ink> inks, String drawingKey, Double width, Double height,
                        Room room, TextTemplate text) {
    }
}
