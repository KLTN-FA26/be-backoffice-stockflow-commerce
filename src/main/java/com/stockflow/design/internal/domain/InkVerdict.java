package com.stockflow.design.internal.domain;

/**
 * Whether what the studio declared for an image agrees with what the server measured (KE-HOACH §4.3, §10.1 V5).
 * {@link #SUSPECT} and {@link #UNSURE} both send a person to look ("Cần soát"); only {@link #CONSISTENT} lets the
 * declaration stand on its own.
 */
public enum InkVerdict {
    CONSISTENT,
    /** The declaration hides something the measurement sees: fewer inks, or flat where the image is continuous. */
    SUSPECT,
    /** Neither can be told: the image was not measured, or measured as neither flat nor continuous for sure. */
    UNSURE
}
