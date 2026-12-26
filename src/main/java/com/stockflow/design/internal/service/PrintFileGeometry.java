package com.stockflow.design.internal.service;

import com.stockflow.design.internal.domain.PrintArtwork;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintOption;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;

/**
 * Whether a design's print file is the one the studio renders for its template and print method (plan D2;
 * design-3d-print plan §10.0 N1, N2), checked when the design is submitted - so a file the printer could not read never
 * reaches the coordinator - and again when it is approved, before it is stamped ({@link PrintReadyStamp}).
 *
 * <p>The file describes the design: one page per print area, in the template's order - a bag's four sides and a box's
 * six faces each on its own page - each page trimmed to the artwork the print method asks for ({@link PrintArtwork}:
 * the developed wall's bounding box, or a rectangle along its median circumference) with the artwork where the customer
 * placed it. The page is measured by its TrimBox: the studio's page (MediaBox) reaches round the product's outline with
 * a white margin so the guides show whole (2026-12-03); a file that declares no TrimBox is measured by its MediaBox, as
 * before, so a file written before then still reads ({@link #trimOf}). Where the method has a bleed (N2, owner decision
 * 2026-12-14), the page declares a BleedBox that reaches exactly that far past the trim on every side.</p>
 *
 * <p>What a PDF says of itself and the press needs whatever the standard (Q14 is open): it is not encrypted, and every
 * font it uses is embedded - a font the printer's machine substitutes changes the artwork. Nothing here claims
 * PDF/X conformance: there is no validator for it in the build, and which standard is asked is undecided.</p>
 */
final class PrintFileGeometry {

    /** Points in a millimetre: PDF page sizes are in points. */
    static final float POINTS_PER_MM = 72f / 25.4f;
    /** How far a page may differ from the area it should be: half a millimetre, the studio's rounding and more. */
    static final double TOLERANCE_MM = 0.5;
    private static final float TOLERANCE_PT = (float) TOLERANCE_MM * POINTS_PER_MM;
    /** The deepest nesting of form XObjects walked for fonts: past it a file is a puzzle, not artwork. */
    private static final int MAX_FORM_DEPTH = 12;
    /** The most font names one finding lists. */
    private static final int MAX_FONTS_LISTED = 10;

    /** The file is not a PDF the printer can open, or has the wrong number of pages. */
    static final String INVALID = "PRINT_FILE_INVALID";
    /** A page is not the size of the artwork the method asks for. */
    static final String PAGE_SIZE = "PRINT_FILE_PAGE_SIZE";
    /** A page of a method with a bleed declares none, or one of another width. */
    static final String BLEED = "PRINT_FILE_BLEED";
    /** The file is encrypted. */
    static final String ENCRYPTED = "PRINT_FILE_ENCRYPTED";
    /** A font the file uses is not embedded. */
    static final String FONT_NOT_EMBEDDED = "PRINT_FILE_FONT_NOT_EMBEDDED";

    private PrintFileGeometry() {
    }

    /** Why the file is not the method's print file: a rule code, a sentence and the numbers behind it. */
    record Finding(String rule, String message, Map<String, Object> values) {
        Finding {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }
    }

    /**
     * Every reason {@code pdf} is not {@code template}'s print file under {@code rule}; empty when it is. PDFBox reads
     * lazily and fails on a damaged file with more than an {@code IOException} - a runtime exception, or a stack
     * overflow on a cyclic structure, as {@code PdfContentPolicy} knows - and any of them means the file is not one the
     * printer can read.
     */
    static List<Finding> findings(PrintFileCopy pdf, PrintConfig template, PrintOption rule) {
        try (PDDocument document = pdf.open()) {
            return findings(document, template, rule);
        } catch (IOException | RuntimeException | StackOverflowError unreadable) {
            return List.of(unreadable());
        }
    }

    /** {@link #findings(PrintFileCopy, PrintConfig, PrintOption)} of a document already open. */
    static List<Finding> findings(PDDocument document, PrintConfig template, PrintOption rule) {
        if (document.isEncrypted()) {
            // Refused at upload already (PdfContentPolicy); checked again where the file is used.
            return List.of(new Finding(ENCRYPTED, "The print file is encrypted", Map.of()));
        }
        List<PrintArtwork.Page> pages = PrintArtwork.pages(template, rule);
        int count = document.getNumberOfPages();
        if (count != pages.size()) {
            return List.of(new Finding(INVALID, "The print file has " + count + " page(s); the template has "
                    + pages.size() + " print area(s)", Map.of("expectedPages", pages.size(), "actualPages", count)));
        }
        List<Finding> found = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            PDPage page = document.getPage(i);
            pageFindings(page, i + 1, pages.get(i), found);
            fontFindings(page, i + 1, found);
        }
        return found;
    }

    /** The first finding's sentence, or null: how the stamp refuses a file. */
    static String problem(PDDocument document, PrintConfig template, PrintOption rule) {
        List<Finding> found = findings(document, template, rule);
        return found.isEmpty() ? null : found.get(0).message();
    }

    static Finding unreadable() {
        return new Finding(INVALID, "The print file is not a readable PDF", Map.of());
    }

    private static void pageFindings(PDPage page, int number, PrintArtwork.Page expected, List<Finding> found) {
        PDRectangle trim = trimOf(page);
        if (!near(trim.getWidth(), expected.widthMm()) || !near(trim.getHeight(), expected.heightMm())) {
            Map<String, Object> values = where(number, expected);
            values.put("artwork", expected.form());
            values.put("expectedWidthMm", round(expected.widthMm()));
            values.put("expectedHeightMm", round(expected.heightMm()));
            values.put("actualWidthMm", round(trim.getWidth() / POINTS_PER_MM));
            values.put("actualHeightMm", round(trim.getHeight() / POINTS_PER_MM));
            values.put("toleranceMm", TOLERANCE_MM);
            found.add(new Finding(PAGE_SIZE, "Page " + number + " is not the size of print area "
                    + expected.surfaceCode(), values));
            // The bleed is measured from the trim: from a wrong trim it says nothing more.
            return;
        }
        if (expected.bleedMm() <= 0) {
            return;
        }
        boolean declared = page.getCOSObject().containsKey(COSName.BLEED_BOX);
        // PDFBox clips the BleedBox to the MediaBox: bleed past the paper is no bleed.
        PDRectangle bleed = declared ? page.getBleedBox() : null;
        if (bleed == null || !bleedsBy(trim, bleed, expected.bleedMm())) {
            Map<String, Object> values = where(number, expected);
            values.put("bleedMm", round(expected.bleedMm()));
            values.put("expectedWidthMm", round(expected.widthMm() + 2 * expected.bleedMm()));
            values.put("expectedHeightMm", round(expected.heightMm() + 2 * expected.bleedMm()));
            values.put("actualWidthMm", bleed == null ? null : round(bleed.getWidth() / POINTS_PER_MM));
            values.put("actualHeightMm", bleed == null ? null : round(bleed.getHeight() / POINTS_PER_MM));
            values.put("toleranceMm", TOLERANCE_MM);
            found.add(new Finding(BLEED, "Page " + number + " does not bleed " + round(expected.bleedMm())
                    + " mm past print area " + expected.surfaceCode(), values));
        }
    }

    /** Whether {@code bleed} reaches {@code bleedMm} past every side of {@code trim}, within the tolerance. */
    private static boolean bleedsBy(PDRectangle trim, PDRectangle bleed, double bleedMm) {
        return near(trim.getLowerLeftX() - bleed.getLowerLeftX(), bleedMm)
                && near(trim.getLowerLeftY() - bleed.getLowerLeftY(), bleedMm)
                && near(bleed.getUpperRightX() - trim.getUpperRightX(), bleedMm)
                && near(bleed.getUpperRightY() - trim.getUpperRightY(), bleedMm);
    }

    private static void fontFindings(PDPage page, int number, List<Finding> found) {
        Set<String> missing = new TreeSet<>();
        walkFonts(page.getResources(), 0, Collections.newSetFromMap(new IdentityHashMap<>()), missing);
        if (!missing.isEmpty()) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("page", number);
            values.put("fonts", missing.stream().limit(MAX_FONTS_LISTED).toList());
            found.add(new Finding(FONT_NOT_EMBEDDED, "Page " + number + " uses a font that is not embedded: "
                    + String.join(", ", missing.stream().limit(MAX_FONTS_LISTED).toList()), values));
        }
    }

    /**
     * The names of the fonts {@code resources} and the forms it draws use without embedding them. A Type 3 font is
     * drawn by the file itself and counts as embedded (PDFBox answers so).
     */
    private static void walkFonts(PDResources resources, int depth, Set<Object> seen, Set<String> missing) {
        if (resources == null || depth > MAX_FORM_DEPTH || !seen.add(resources.getCOSObject())) {
            return;
        }
        try {
            for (COSName name : resources.getFontNames()) {
                PDFont font = resources.getFont(name);
                if (font != null && !font.isEmbedded()) {
                    missing.add(font.getName() == null ? name.getName() : font.getName());
                }
            }
            for (COSName name : resources.getXObjectNames()) {
                PDXObject object = resources.getXObject(name);
                if (object instanceof PDFormXObject form) {
                    walkFonts(form.getResources(), depth + 1, seen, missing);
                }
            }
        } catch (IOException damaged) {
            throw new IllegalStateException("The print file's resources cannot be read", damaged);
        }
    }

    private static Map<String, Object> where(int number, PrintArtwork.Page expected) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("page", number);
        values.put("surfaceCode", expected.surfaceCode());
        return values;
    }

    /**
     * The box the print area is: the page's own TrimBox when it declares one, else its MediaBox. Not PDFBox's
     * {@code getTrimBox()}, which falls back to the CropBox - a crop narrower than the page is no trim.
     */
    static PDRectangle trimOf(PDPage page) {
        return page.getCOSObject().containsKey(COSName.TRIM_BOX) ? page.getTrimBox() : page.getMediaBox();
    }

    private static boolean near(float actualPt, double expectedMm) {
        return Math.abs(actualPt - (float) expectedMm * POINTS_PER_MM) <= TOLERANCE_PT;
    }

    private static double round(double mm) {
        return Math.round(mm * 100) / 100.0;
    }
}
