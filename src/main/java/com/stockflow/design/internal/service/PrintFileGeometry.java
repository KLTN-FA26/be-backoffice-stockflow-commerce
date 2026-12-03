package com.stockflow.design.internal.service;

import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintConfig;
import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

/**
 * Whether a design's print file is the one the studio renders for its template (plan D2), checked when the design is
 * submitted - so a file the producer could not read never reaches the coordinator - and again when it is approved,
 * before it is stamped ({@link PrintReadyStamp}).
 *
 * <p>The file describes the design: one page per print area, in the template's order - a bag's four sides each on its
 * own page - each page trimmed to exactly the area's flat bounding box, the artwork where the customer placed it. No
 * bleed, no die-cut sheet: the producer builds the print file the press needs from this one (kltn-docs 01 §4.10, 12 §3,
 * owner decision 2026-12-01). The page is measured by its TrimBox: the studio's page (MediaBox) reaches round the
 * product's outline with a white margin so the guides show whole (2026-12-03); a file that declares no TrimBox is
 * measured by its MediaBox, as before, so a file written before then still reads ({@link #trimOf}).</p>
 */
final class PrintFileGeometry {

    /** Points in a millimetre: PDF page sizes are in points. */
    static final float POINTS_PER_MM = 72f / 25.4f;
    /** How far a page may differ from the area it should be: half a millimetre, the studio's rounding and more. */
    private static final float TOLERANCE_PT = 0.5f * POINTS_PER_MM;

    private PrintFileGeometry() {
    }

    /** What one page of the print file must be, in millimetres: its area's flat size. {@code what} names it. */
    record PageFrame(String what, double widthMm, double heightMm) {
    }

    /**
     * Why {@code pdf} is not {@code template}'s print file, or null when it is. PDFBox reads lazily and fails on a
     * damaged file with more than an {@code IOException} - a runtime exception, or a stack overflow on a cyclic
     * structure, as {@code PdfContentPolicy} knows - and any of them means the file is not one the producer can read.
     */
    static String problem(PrintFileCopy pdf, PrintConfig template) {
        try (PDDocument document = pdf.open()) {
            return problem(document, template);
        } catch (IOException | RuntimeException | StackOverflowError unreadable) {
            return "The print file is not a readable PDF";
        }
    }

    /** {@link #problem(PrintFileCopy, PrintConfig)} of a document already open. */
    static String problem(PDDocument document, PrintConfig template) {
        int pages = document.getNumberOfPages();
        if (pages != template.printAreas().size()) {
            return "The print file has " + pages + " page(s); the template has " + template.printAreas().size()
                    + " print area(s)";
        }
        List<PageFrame> frames = frames(template);
        for (int i = 0; i < frames.size(); i++) {
            String problem = pageProblem(document.getPage(i), i + 1, frames.get(i));
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    /** The frame each page of {@code template}'s print file must have: one per print area, in order. */
    static List<PageFrame> frames(PrintConfig template) {
        return template.printAreas().stream().map(area -> frame(template, area)).toList();
    }

    private static PageFrame frame(PrintConfig template, PrintArea area) {
        PrintSurface surface = PrintSurface.of(template.model(), area);
        return new PageFrame("print area " + area.code(), surface.flatWidth(), surface.flatHeight());
    }

    private static String pageProblem(PDPage page, int number, PageFrame frame) {
        PDRectangle trim = trimOf(page);
        if (!near(trim.getWidth(), (float) frame.widthMm() * POINTS_PER_MM)
                || !near(trim.getHeight(), (float) frame.heightMm() * POINTS_PER_MM)) {
            return "Page " + number + " is not the size of " + frame.what();
        }
        return null;
    }

    /**
     * The box the print area is: the page's own TrimBox when it declares one, else its MediaBox. Not PDFBox's
     * {@code getTrimBox()}, which falls back to the CropBox - a crop narrower than the page is no trim.
     */
    static PDRectangle trimOf(PDPage page) {
        return page.getCOSObject().containsKey(COSName.TRIM_BOX) ? page.getTrimBox() : page.getMediaBox();
    }

    private static boolean near(float actual, float expected) {
        return Math.abs(actual - expected) <= TOLERANCE_PT;
    }
}
