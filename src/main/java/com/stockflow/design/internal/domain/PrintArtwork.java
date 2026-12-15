package com.stockflow.design.internal.domain;

import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintOption;
import java.math.BigDecimal;
import java.util.List;

/**
 * What each page of a design's print file must be under its print method (design-3d-print plan §10.0 N1, N2; tasks 4.6,
 * 4.7): one page per print area, in the template's order, trimmed to the artwork's form and carrying the method's bleed
 * round it.
 *
 * <ul>
 *   <li>The form of a tapered cup's artwork is the method's {@code taperedCupArtwork}: {@code FLAT_DEVELOPED} is the
 *       unrolled wall's bounding box, as the studio has always rendered it; {@code RECT_MEDIAN} is a rectangle as wide
 *       as the wall's median circumference and as tall as the band, which the producer bends to the cone himself. Both
 *       come from {@link PrintSurface} - the bounding box, and the band's surface extent the frames of
 *       {@code PrintFrames} are drawn on - so the file and the preflight measure one geometry.</li>
 *   <li>A bag's face and a straight cup's wall are rectangles: both forms are the same page.</li>
 *   <li>The bleed is the method's {@code bleedMm} past the trim on every side, only on a page the layout prints: a bag
 *       face that a one- or two-sided layout leaves blank has nothing to bleed ({@code PrintFrames#printed}).</li>
 * </ul>
 *
 * <p>Pages stay one per print area for every bag layout: the four-face imposition sheet is the producer's until owner
 * question N4 is answered, so nothing here asks a file for one.</p>
 */
public final class PrintArtwork {

    /** The developed wall's bounding box: the studio's page since 2026-12-01, and the form without a print method. */
    public static final String FLAT_DEVELOPED = "FLAT_DEVELOPED";
    /** A rectangle along the median circumference, for a producer that bends the artwork himself (N1). */
    public static final String RECT_MEDIAN = "RECT_MEDIAN";

    private PrintArtwork() {
    }

    /**
     * One page of the print file.
     *
     * @param surfaceCode the print area it is
     * @param printed     whether the layout prints on that area
     * @param form        the artwork form measured: the method's for a tapered cup, {@link #FLAT_DEVELOPED} otherwise
     * @param widthMm     the trim's width
     * @param heightMm    the trim's height
     * @param bleedMm     how far past the trim the artwork must reach on every side; 0 for none
     */
    public record Page(String surfaceCode, boolean printed, String form, double widthMm, double heightMm,
                       double bleedMm) {
    }

    /** The pages of {@code template}'s print file under {@code rule}; {@code rule} null measures the developed form. */
    public static List<Page> pages(PrintConfig template, PrintOption rule) {
        return template.printAreas().stream().map(area -> page(template, area, rule)).toList();
    }

    private static Page page(PrintConfig template, PrintArea area, PrintOption rule) {
        PrintSurface surface = PrintSurface.of(template.model(), area);
        if (rule == null) {
            return new Page(area.code(), true, FLAT_DEVELOPED, surface.flatWidth(), surface.flatHeight(), 0);
        }
        boolean printed = PrintFrames.of(rule, template.model(), area, surface).printed();
        double bleed = printed ? mm(rule.bleedMm()) : 0;
        if (surface.sector() && RECT_MEDIAN.equals(rule.taperedCupArtwork())) {
            return new Page(area.code(), printed, RECT_MEDIAN, surface.around(), surface.band(), bleed);
        }
        return new Page(area.code(), printed, FLAT_DEVELOPED, surface.flatWidth(), surface.flatHeight(), bleed);
    }

    private static double mm(BigDecimal value) {
        return value == null ? 0 : value.doubleValue();
    }
}
