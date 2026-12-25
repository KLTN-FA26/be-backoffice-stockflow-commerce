package com.stockflow.design.internal.domain;

import java.util.List;
import java.util.Objects;

/**
 * What the server measured on a design image, coarsely (KE-HOACH §10.1 V5): the studio declares an image's inks and
 * tone, and the server, which must not take a browser's word for it, measures the stored file itself. The figures are
 * an estimate for a reviewer's flag, never a count anyone is charged by.
 *
 * <p>{@link Outcome#UNSURE} is how an odd input ends - an unreadable file, one too large to decode within the bounds,
 * one too small to judge, a format the JDK cannot read: there is then nothing measured ({@code colourCount} 0, no
 * colours, tone {@link ImageTone#UNSURE}) and the reason says why. An analysis never throws on the file it is given.</p>
 *
 * @param format           what the bytes are, sniffed from their content, never from a declared content type
 * @param outcome          whether anything was measured
 * @param reason           why nothing was, {@link UnsureReason#NONE} when something was
 * @param widthPx          the source's width in pixels; 0 for an SVG and when unknown
 * @param heightPx         the source's height in pixels; 0 for an SVG and when unknown
 * @param colourCount      the estimated number of distinct flat inks, near colours merged and anti-aliasing ignored;
 *                         for a continuous image only the flat areas it also has
 * @param dominantColours  those inks as {@code #RRGGBB}, largest share first, at most {@value #MAX_COLOURS_LISTED}
 * @param tone             flat, continuous, or neither for sure
 * @param transparent      whether part of the image is transparent (always for an SVG: what it does not paint is)
 * @param nearWhite        whether it has near-white areas - which on a clear or brown material are a white ink
 * @param whiteBackground  whether it lies on a white ground of its own - which such a material prints as a white box
 */
public record ImageAnalysis(Format format, Outcome outcome, UnsureReason reason, int widthPx, int heightPx,
                            int colourCount, List<String> dominantColours, ImageTone tone, boolean transparent,
                            boolean nearWhite, boolean whiteBackground) {

    /** The most colours listed: more than any spot method prints, few enough to show a reviewer. */
    public static final int MAX_COLOURS_LISTED = 16;

    /** What the bytes are. */
    public enum Format { PNG, JPEG, WEBP, SVG, OTHER }

    /** Whether the image was measured. */
    public enum Outcome { ANALYSED, UNSURE }

    /** Why an image was not measured. */
    public enum UnsureReason {
        NONE,
        /** Not a PNG, a JPEG, a WebP or an SVG. */
        UNSUPPORTED_FORMAT,
        /** Damaged, truncated, or a variant the decoder refuses (an SVG that does not parse). */
        UNREADABLE,
        /** More bytes than the analysis reads. */
        TOO_LARGE,
        /** More pixels than the analysis decodes, however small the file: a decompression bomb looks like this. */
        TOO_MANY_PIXELS,
        /** Too few pixels to tell an ink from an edge. */
        TOO_SMALL,
        /** Nothing in it is painted: fully transparent, or an SVG with no colour at all. */
        NOTHING_PAINTED
    }

    public ImageAnalysis {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(tone, "tone");
        dominantColours = List.copyOf(dominantColours);
        if ((outcome == Outcome.ANALYSED) != (reason == UnsureReason.NONE)) {
            throw new IllegalArgumentException("An analysis has a reason exactly when it measured nothing");
        }
        if (outcome == Outcome.UNSURE && (colourCount != 0 || !dominantColours.isEmpty() || tone != ImageTone.UNSURE)) {
            throw new IllegalArgumentException("An image that was not measured has no colours and no tone");
        }
        if (colourCount < 0 || dominantColours.size() > Math.min(colourCount, MAX_COLOURS_LISTED)) {
            throw new IllegalArgumentException("The colours listed are at most the colours counted");
        }
        if (widthPx < 0 || heightPx < 0) {
            throw new IllegalArgumentException("A size is not negative");
        }
    }

    /** Nothing measured, and why. */
    public static ImageAnalysis unsure(Format format, UnsureReason reason) {
        return unsure(format, reason, 0, 0);
    }

    /** Nothing measured, and why; with the size when it was read before giving up. */
    public static ImageAnalysis unsure(Format format, UnsureReason reason, int widthPx, int heightPx) {
        if (reason == UnsureReason.NONE) {
            throw new IllegalArgumentException("An unsure analysis says why");
        }
        return new ImageAnalysis(format, Outcome.UNSURE, reason, widthPx, heightPx, 0, List.of(), ImageTone.UNSURE,
                false, false, false);
    }

    public boolean analysed() {
        return outcome == Outcome.ANALYSED;
    }
}
