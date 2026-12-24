package com.stockflow.design.internal.domain;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * A text template of the design library (kltn-docs 12 §4.13 step 48, BR-28): parts in paint order, each one run of text
 * in one format, and the colours their slots name. As a request sends it, so a value may be missing until
 * {@link TextTemplateRules} has looked.
 *
 * @param colours {@code #RRGGBB}, one a slot
 */
public record TextTemplate(List<String> colours, List<Part> parts) {

    /** The lines of a part start at, are centred on, or end at {@code xMm}. */
    public enum Align {
        left, center, right
    }

    /** A line drawn around the letters, half of it under them. */
    public record Outline(Integer slot, Double widthMm) {
    }

    /**
     * @param xMm the edge the part is aligned to, or its middle when centred, from the cluster's centre
     * @param yMm the middle of the part's lines from the cluster's centre, down
     */
    public record Part(String content, String fontCode, Double sizePt, boolean bold, boolean italic, Align align,
                       Double letterSpacingEm, Double lineHeight, Integer slot, Outline outline, Double xMm,
                       Double yMm) {
    }

    /** The fonts used, sorted, each once. */
    public List<String> fontCodes() {
        return parts.stream().map(Part::fontCode).distinct().sorted().toList();
    }

    /** The same template with its colours written one way, {@code #RRGGBB} in capitals. */
    TextTemplate capitalised() {
        return new TextTemplate(colours == null ? List.of() : colours.stream()
                .map(hex -> hex == null ? "" : hex.toUpperCase(Locale.ROOT)).toList(),
                parts == null ? List.of() : parts.stream().filter(Objects::nonNull).toList());
    }
}
