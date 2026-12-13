package com.stockflow.design.internal.domain;

import java.util.Locale;

/**
 * Whether an image prints as flat inks or as continuous tone (KE-HOACH §4.2, §4.4): the same three words the studio
 * writes on an image element ({@code tone: flat | continuous | unsure}) and the server measures. A flat image is a set
 * of spot inks the producer can count; a continuous one (a photo, a gradient) only prints by process colour, so a spot
 * method with only solid inks cannot take it. {@link #UNSURE} is an honest answer, not an error: a logo with a drop
 * shadow or heavy JPEG compression sits between the two, and a person looks at it (§4.3, "Cần soát").
 */
public enum ImageTone {
    FLAT,
    CONTINUOUS,
    UNSURE;

    /**
     * What a client declared, read leniently: anything that is not one of the three words, or nothing, is
     * {@link #UNSURE} - a declaration the server cannot read must never pass for a flat one.
     */
    public static ImageTone fromDeclared(String declared) {
        if (declared == null) {
            return UNSURE;
        }
        return switch (declared.trim().toLowerCase(Locale.ROOT)) {
            case "flat" -> FLAT;
            case "continuous" -> CONTINUOUS;
            default -> UNSURE;
        };
    }
}
