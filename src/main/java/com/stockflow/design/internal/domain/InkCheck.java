package com.stockflow.design.internal.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The comparison of an image element's declared inks and tone with the server's measurement of the image, and why it
 * came out as it did: the reviewer's flag later names the image and both figures (KE-HOACH §4.3).
 *
 * <p>The rule only ever catches an <i>under</i>-declaration, the one that would let a design pass a colour limit it
 * does not meet. Declaring more inks than measured, or continuous for a flat image, asks for the harder print and
 * hides nothing. A measured count may exceed the declared one by {@value #COUNT_TOLERANCE}: the studio merges near
 * colours by CIEDE2000, the server by a coarser RGB distance, and the two may draw one border differently.</p>
 *
 * @param verdict        consistent, suspect, or unsure
 * @param cause          why
 * @param declaredInks   distinct valid colours the client declared (invalid entries are not inks)
 * @param measuredInks   the inks the server counted; 0 when nothing was measured
 */
public record InkCheck(InkVerdict verdict, Cause cause, int declaredInks, int measuredInks) {

    public static final int COUNT_TOLERANCE = 1;

    /** Why a verdict came out as it did. */
    public enum Cause {
        /** Measured flat, and no more inks than declared beyond the tolerance. */
        MATCHES,
        /** Declared continuous: the harder print, nothing hidden. */
        DECLARED_CONTINUOUS,
        /** Measured flat with more inks than declared beyond the tolerance. */
        FEWER_INKS_DECLARED,
        /** Declared flat, measured continuous: a photo or gradient passed off as spot inks. */
        DECLARED_FLAT_MEASURED_CONTINUOUS,
        /** The image was not measured (see {@link ImageAnalysis#reason()}). */
        NOT_MEASURABLE,
        /** Measured as neither flat nor continuous for sure, or measured continuous where the client was unsure. */
        MEASURED_TONE_UNSURE
    }

    public InkCheck {
        Objects.requireNonNull(verdict, "verdict");
        Objects.requireNonNull(cause, "cause");
    }

    /**
     * Compares a declaration with a measurement.
     *
     * @param declaredInks the element's {@code inks}, as hex; null, blank, malformed and repeated entries count once
     *                     or not at all
     * @param declaredTone the element's {@code tone}; null is {@link ImageTone#UNSURE}
     * @param measured     the server's analysis of the same image
     */
    public static InkCheck judge(List<String> declaredInks, ImageTone declaredTone, ImageAnalysis measured) {
        Objects.requireNonNull(measured, "measured");
        ImageTone declared = declaredTone == null ? ImageTone.UNSURE : declaredTone;
        int declaredCount = distinctInks(declaredInks);
        if (!measured.analysed()) {
            return new InkCheck(InkVerdict.UNSURE, Cause.NOT_MEASURABLE, declaredCount, 0);
        }
        int measuredCount = measured.colourCount();
        if (declared == ImageTone.FLAT && measured.tone() == ImageTone.CONTINUOUS) {
            return new InkCheck(InkVerdict.SUSPECT, Cause.DECLARED_FLAT_MEASURED_CONTINUOUS, declaredCount,
                    measuredCount);
        }
        if (declared == ImageTone.CONTINUOUS) {
            return new InkCheck(InkVerdict.CONSISTENT, Cause.DECLARED_CONTINUOUS, declaredCount, measuredCount);
        }
        if (measured.tone() != ImageTone.FLAT) {
            return new InkCheck(InkVerdict.UNSURE, Cause.MEASURED_TONE_UNSURE, declaredCount, measuredCount);
        }
        if (measuredCount > declaredCount + COUNT_TOLERANCE) {
            return new InkCheck(InkVerdict.SUSPECT, Cause.FEWER_INKS_DECLARED, declaredCount, measuredCount);
        }
        return new InkCheck(InkVerdict.CONSISTENT, Cause.MATCHES, declaredCount, measuredCount);
    }

    /** Distinct declared colours; two declared colours closer than the analysis' tolerance are one ink, as there. */
    private static int distinctInks(List<String> declared) {
        if (declared == null) {
            return 0;
        }
        List<HexColour> inks = new ArrayList<>();
        for (String value : declared) {
            HexColour.parse(value).ifPresent(colour -> {
                if (inks.stream().noneMatch(ink -> ink.distance(colour) <= RasterAnalysis.TOLERANCE)) {
                    inks.add(colour);
                }
            });
        }
        return inks.size();
    }
}
