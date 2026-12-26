package com.stockflow.design.internal.service;

import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.api.ProductModel;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The design file a design is submitted and approved with (plan D2; kltn-docs 12 §3, owner decision 2026-12-01): one page
 * per print area - a cup one, a bag four, a box six - each page trimmed to its area's flat size, measured by its
 * TrimBox (its MediaBox when it has none); no bleed, no flat sheet. A damaged file is a finding, never a server error,
 * however PDFBox fails on it.
 */
class PrintFileGeometryTest {

    private static final float PT = 72f / 25.4f;

    private static PrintConfig template(ProductModel model, List<PrintArea> areas) {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU-1", "TPL", "Mẫu",
                300, List.of("image/png"), 20, null, true, model, areas, null, null, 1);
    }

    /** The 12 oz cup: the wall a sector closing once round the cup, 269.39 x 117.43 mm. */
    static PrintConfig cup() {
        return template(new CupModel(90, 60, 110, 3, 6, 8, "paper-white"), List.of(new PrintArea("BODY", "Thân ly",
                0, 0, 269.39, 117.43, new PrintAreaShape.AnnularSector(230.04, 327.05, 0.84894), "body")));
    }

    /** A bag: W 260, g 120, H 320, T 40 - every side 280 mm tall. */
    static PrintConfig bag() {
        return template(new BagModel(260, 120, 320, 40, 0, "kraft-brown"), List.of(
                new PrintArea("FRONT", "Mặt trước", 0, 0, 260, 280, new PrintAreaShape.Rect(), "front"),
                new PrintArea("BACK", "Mặt sau", 0, 0, 260, 280, new PrintAreaShape.Rect(), "back"),
                new PrintArea("LEFT", "Hông trái", 0, 0, 120, 280, new PrintAreaShape.Rect(), "left"),
                new PrintArea("RIGHT", "Hông phải", 0, 0, 120, 280, new PrintAreaShape.Rect(), "right")));
    }

    /** A box: W 200, D 150, H 80 - the lid and the base 200 x 150, the walls 80 mm tall. */
    static PrintConfig box() {
        return template(new BoxModel(200, 150, 80, "kraft-white"), List.of(
                new PrintArea("TOP", "Mặt nắp", 0, 0, 200, 150, new PrintAreaShape.Rect(), "top"),
                new PrintArea("FRONT", "Mặt trước", 0, 0, 200, 80, new PrintAreaShape.Rect(), "front"),
                new PrintArea("BACK", "Mặt sau", 0, 0, 200, 80, new PrintAreaShape.Rect(), "back"),
                new PrintArea("LEFT", "Mặt trái", 0, 0, 150, 80, new PrintAreaShape.Rect(), "left"),
                new PrintArea("RIGHT", "Mặt phải", 0, 0, 150, 80, new PrintAreaShape.Rect(), "right"),
                new PrintArea("BOTTOM", "Mặt đáy", 0, 0, 200, 150, new PrintAreaShape.Rect(), "bottom")));
    }

    /** A rectangle of a page in millimetres: lower-left x and y, width, height. */
    record Mm(double x, double y, double width, double height) {
        PDRectangle pt() {
            return new PDRectangle((float) x * PT, (float) y * PT, (float) width * PT, (float) height * PT);
        }
    }

    /** A page: {@code media}, and {@code bleed} and {@code trim} when not null. */
    record Page(Mm media, Mm bleed, Mm trim) {
        static Page plain(double widthMm, double heightMm) {
            return new Page(new Mm(0, 0, widthMm, heightMm), null, null);
        }
    }

    static byte[] pdf(Page... pages) throws Exception {
        try (var document = new PDDocument()) {
            for (Page page : pages) {
                PDPage pdfPage = new PDPage(page.media().pt());
                if (page.bleed() != null) {
                    pdfPage.setBleedBox(page.bleed().pt());
                }
                if (page.trim() != null) {
                    pdfPage.setTrimBox(page.trim().pt());
                }
                document.addPage(pdfPage);
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    private static String problemOf(byte[] bytes, PrintConfig template) throws Exception {
        List<PrintFileGeometry.Finding> found = findingsOf(bytes, template, null);
        return found.isEmpty() ? null : found.get(0).message();
    }

    static List<PrintFileGeometry.Finding> findingsOf(byte[] bytes, PrintConfig template, PrintOption rule)
            throws Exception {
        try (PrintFileCopy file = PrintFileCopy.empty()) {
            Files.write(file.path(), bytes);
            return PrintFileGeometry.findings(file, template, rule);
        }
    }

    /** A print rule of {@code layout}, drawn as {@code artwork}, with {@code bleedMm} of bleed; the rest screen printing's. */
    static PrintOption rule(String layout, String artwork, String bleedMm) {
        return new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "SCREEN", "In lụa", null, layout, "SPOT", 3, true,
                true, true, "SOLID", null, null, null, null, true, "BLOCK", artwork,
                "TWO_SIDES".equals(layout) || "ONE_SIDE".equals(layout) ? new BigDecimal("60") : null, null,
                "FULL_WRAP".equals(layout) ? "GAP" : null, "FULL_WRAP".equals(layout) ? new BigDecimal("10") : null,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal(bleedMm), UUID.randomUUID(), "TYPE",
                "Type", Map.of(), "f".repeat(64));
    }

    private static PrintSurface wall() {
        PrintConfig cup = cup();
        return PrintSurface.of(cup.model(), cup.printAreas().get(0));
    }

    @Test
    void aPageIsItsPrintAreasSize() throws Exception {
        PrintSurface wall = wall();
        assertThat(wall.flatWidth()).isCloseTo(269.39, org.assertj.core.api.Assertions.within(0.01));
        assertThat(wall.flatHeight()).isCloseTo(117.43, org.assertj.core.api.Assertions.within(0.01));

        assertThat(problemOf(pdf(Page.plain(wall.flatWidth(), wall.flatHeight())), cup())).isNull();
        assertThat(problemOf(pdf(Page.plain(wall.flatWidth() + 1, wall.flatHeight())), cup()))
                .isEqualTo("Page 1 is not the size of print area BODY");
        // Within half a millimetre is the studio's rounding.
        assertThat(problemOf(pdf(Page.plain(wall.flatWidth() + 0.4, wall.flatHeight() - 0.4)), cup())).isNull();
    }

    @Test
    void aPageWithBleedAndMarginAsBeforeIsNotTheAreasSize() throws Exception {
        PrintSurface wall = wall();
        // The page the studio rendered before 2026-12-01: blank paper and a slug strip round a bleed box.
        Page before = new Page(new Mm(-5, -14, wall.flatWidth() + 16, wall.flatHeight() + 25),
                new Mm(0, 0, wall.flatWidth() + 6, wall.flatHeight() + 6), null);
        assertThat(problemOf(pdf(before), cup())).isEqualTo("Page 1 is not the size of print area BODY");
        // A declared TrimBox is what is measured: one smaller than the area is refused.
        Page boxed = new Page(new Mm(0, 0, wall.flatWidth(), wall.flatHeight()), new Mm(0, 0, 10, 10),
                new Mm(1, 1, 5, 5));
        assertThat(problemOf(pdf(boxed), cup())).isEqualTo("Page 1 is not the size of print area BODY");
    }

    @Test
    void aRoomyPageTrimmedToTheAreaIsTheAreasSize() throws Exception {
        PrintSurface wall = wall();
        // The studio's page since 2026-12-03: the product's outline and a 5 mm margin round the area, trimmed to it.
        Mm area = new Mm(0, 0, wall.flatWidth(), wall.flatHeight());
        Page roomy = new Page(new Mm(-7.5, -12.3, wall.flatWidth() + 15, wall.flatHeight() + 24.6), area, area);
        assertThat(problemOf(pdf(roomy), cup())).isNull();
    }

    @Test
    void aCupsFileIsOnePagePerPrintArea() throws Exception {
        PrintSurface wall = wall();
        Page page = Page.plain(wall.flatWidth(), wall.flatHeight());

        assertThat(problemOf(pdf(page, page), cup())).isEqualTo("The print file has 2 page(s); the template has 1 "
                + "print area(s)");
    }

    @Test
    void aBagsFileIsOnePagePerSide() throws Exception {
        Page wide = Page.plain(260, 280);
        Page narrow = Page.plain(120, 280);

        assertThat(problemOf(pdf(wide, wide, narrow, narrow), bag())).isNull();
        assertThat(problemOf(pdf(wide, narrow, narrow, narrow), bag()))
                .isEqualTo("Page 2 is not the size of print area BACK");
        // The flat sheet the bag was printed on before 2026-12-01 is the printer's now.
        assertThat(problemOf(pdf(Page.plain(780, 392)), bag()))
                .isEqualTo("The print file has 1 page(s); the template has 4 print area(s)");
    }

    @Test
    void aBoxesFileIsOnePagePerFaceInTheTemplatesOrder() throws Exception {
        Page lid = Page.plain(200, 150);
        Page wide = Page.plain(200, 80);
        Page narrow = Page.plain(150, 80);

        assertThat(problemOf(pdf(lid, wide, wide, narrow, narrow, lid), box())).isNull();
        // The four walls of the template a box had before: the lid and the base are missing.
        assertThat(problemOf(pdf(wide, wide, narrow, narrow), box()))
                .isEqualTo("The print file has 4 page(s); the template has 6 print area(s)");
        assertThat(problemOf(pdf(wide, wide, narrow, narrow, lid, lid), box()))
                .isEqualTo("Page 1 is not the size of print area TOP");
        assertThat(findingsOf(pdf(lid, wide, wide, narrow, narrow, lid), box(),
                rule("FULL_WRAP", "RECT_MEDIAN", "0"))).as("no cone to bend").isEmpty();
    }

    @Test
    void aDamagedFileIsAFindingNotAnError() throws Exception {
        assertThat(problemOf("not a pdf".getBytes(), bag())).isEqualTo("The print file is not a readable PDF");
        // The page tree claims pages it does not have: PDFBox fails on reaching one with a runtime exception.
        byte[] lying;
        try (var document = new PDDocument()) {
            document.addPage(new PDPage(new PDRectangle(260 * PT, 280 * PT)));
            document.getPages().getCOSObject().setInt(COSName.COUNT, 4);
            var out = new ByteArrayOutputStream();
            document.save(out);
            lying = out.toByteArray();
        }
        assertThat(problemOf(lying, bag())).isEqualTo("The print file is not a readable PDF");
    }

    @Test
    void theTemporaryFileIsGoneOnceClosed() throws Exception {
        java.nio.file.Path path;
        try (PrintFileCopy file = PrintFileCopy.empty()) {
            path = file.path();
            assertThat(path).exists();
        }
        assertThat(path).doesNotExist();
    }

    // ---- the artwork form and the bleed of the print method (tasks 4.6, 4.7; plan §10.0 N1, N2) ----

    /** A page whose TrimBox is {@code widthMm} x {@code heightMm} and whose BleedBox and MediaBox reach {@code bleedMm} round it. */
    static Page bled(double widthMm, double heightMm, double bleedMm) {
        Mm whole = new Mm(-bleedMm, -bleedMm, widthMm + 2 * bleedMm, heightMm + 2 * bleedMm);
        return new Page(whole, whole, new Mm(0, 0, widthMm, heightMm));
    }

    private static List<String> rules(List<PrintFileGeometry.Finding> found) {
        return found.stream().map(PrintFileGeometry.Finding::rule).toList();
    }

    @Test
    void aTaperedCupDrawnAsARectangleIsTheMedianCircumferenceByTheBand() throws Exception {
        PrintSurface wall = wall();
        PrintOption rect = rule("FULL_WRAP", "RECT_MEDIAN", "0");
        // The band's own surface extent, the one the layout's frames are drawn on.
        assertThat(wall.around()).isCloseTo(wall.uTo() - wall.uFrom(), org.assertj.core.api.Assertions.within(1e-9));
        assertThat(wall.around()).isLessThan(wall.flatWidth());

        assertThat(findingsOf(pdf(Page.plain(wall.around(), wall.band())), cup(), rect)).isEmpty();
        List<PrintFileGeometry.Finding> fan = findingsOf(pdf(Page.plain(wall.flatWidth(), wall.flatHeight())), cup(),
                rect);
        assertThat(rules(fan)).containsExactly("PRINT_FILE_PAGE_SIZE");
        assertThat(fan.get(0).values()).containsEntry("page", 1).containsEntry("surfaceCode", "BODY")
                .containsEntry("artwork", "RECT_MEDIAN")
                .containsEntry("expectedWidthMm", Math.round(wall.around() * 100) / 100.0)
                .containsEntry("expectedHeightMm", Math.round(wall.band() * 100) / 100.0)
                .containsEntry("toleranceMm", 0.5);
        assertThat((double) fan.get(0).values().get("actualWidthMm"))
                .isCloseTo(wall.flatWidth(), org.assertj.core.api.Assertions.within(0.02));

        // The developed form is today's page, exactly: the fan's box passes, the rectangle does not.
        PrintOption developed = rule("FULL_WRAP", "FLAT_DEVELOPED", "0");
        assertThat(findingsOf(pdf(Page.plain(wall.flatWidth(), wall.flatHeight())), cup(), developed)).isEmpty();
        assertThat(findingsOf(pdf(Page.plain(wall.around(), wall.band())), cup(), developed).get(0).values())
                .containsEntry("artwork", "FLAT_DEVELOPED");
    }

    @Test
    void aBagOrAStraightCupIsTheSamePageInEitherForm() throws Exception {
        Page wide = Page.plain(260, 280);
        Page narrow = Page.plain(120, 280);
        assertThat(findingsOf(pdf(wide, wide, narrow, narrow), bag(), rule("FULL_WRAP", "RECT_MEDIAN", "0")))
                .isEmpty();
        PrintConfig straight = template(new CupModel(80, 80, 100, 3, 5, 5, "pet-clear"), List.of(new PrintArea("BODY",
                "Thân ly", 0, 0, 251, 90, new PrintAreaShape.Rect(), "body")));
        PrintSurface wall = PrintSurface.of(straight.model(), straight.printAreas().get(0));
        assertThat(findingsOf(pdf(Page.plain(wall.flatWidth(), wall.flatHeight())), straight,
                rule("FULL_WRAP", "RECT_MEDIAN", "0"))).isEmpty();
    }

    @Test
    void aMethodWithABleedAsksForABleedBoxThatFarRoundTheTrim() throws Exception {
        PrintSurface wall = wall();
        PrintOption bleeding = rule("ONE_SIDE", "FLAT_DEVELOPED", "3");

        assertThat(findingsOf(pdf(bled(wall.flatWidth(), wall.flatHeight(), 3)), cup(), bleeding)).isEmpty();
        // Within the half millimetre, as the trim.
        assertThat(findingsOf(pdf(bled(wall.flatWidth(), wall.flatHeight(), 3.4)), cup(), bleeding)).isEmpty();

        // The studio's page of today: the BleedBox is the trim.
        Mm area = new Mm(0, 0, wall.flatWidth(), wall.flatHeight());
        List<PrintFileGeometry.Finding> none = findingsOf(pdf(new Page(area, area, area)), cup(), bleeding);
        assertThat(rules(none)).containsExactly("PRINT_FILE_BLEED");
        assertThat(none.get(0).values()).containsEntry("bleedMm", 3.0)
                .containsEntry("expectedWidthMm", Math.round((wall.flatWidth() + 6) * 100) / 100.0);
        assertThat((double) none.get(0).values().get("actualWidthMm"))
                .isCloseTo(wall.flatWidth(), org.assertj.core.api.Assertions.within(0.02));
        // No BleedBox at all: nothing to measure.
        List<PrintFileGeometry.Finding> undeclared = findingsOf(pdf(Page.plain(wall.flatWidth(), wall.flatHeight())),
                cup(), bleeding);
        assertThat(rules(undeclared)).containsExactly("PRINT_FILE_BLEED");
        assertThat(undeclared.get(0).values().get("actualWidthMm")).isNull();
        // A bleed of another width, and one cut short by the paper (PDFBox clips the BleedBox to the MediaBox).
        assertThat(rules(findingsOf(pdf(bled(wall.flatWidth(), wall.flatHeight(), 2)), cup(), bleeding)))
                .containsExactly("PRINT_FILE_BLEED");
        Page clipped = new Page(area, new Mm(-3, -3, wall.flatWidth() + 6, wall.flatHeight() + 6), area);
        assertThat(rules(findingsOf(pdf(clipped), cup(), bleeding))).containsExactly("PRINT_FILE_BLEED");
        // Without a bleed the BleedBox is not asked about.
        assertThat(findingsOf(pdf(new Page(area, area, area)), cup(), rule("ONE_SIDE", "FLAT_DEVELOPED", "0")))
                .isEmpty();
    }

    @Test
    void aRectangularArtworkBleedsRoundTheRectangle() throws Exception {
        PrintSurface wall = wall();
        PrintOption rect = rule("FULL_WRAP", "RECT_MEDIAN", "3");
        assertThat(findingsOf(pdf(bled(wall.around(), wall.band(), 3)), cup(), rect)).isEmpty();
        // A wrong trim is the finding; the bleed is not measured from it.
        assertThat(rules(findingsOf(pdf(bled(wall.flatWidth(), wall.flatHeight(), 3)), cup(), rect)))
                .containsExactly("PRINT_FILE_PAGE_SIZE");
    }

    @Test
    void aBagBleedsOnlyOnTheFacesItsLayoutPrints() throws Exception {
        Page frontBled = bled(260, 280, 3);
        Page wide = Page.plain(260, 280);
        Page narrow = Page.plain(120, 280);

        // One side: the front alone; the blank faces need no bleed, and still a page each (no imposition sheet, N4).
        assertThat(findingsOf(pdf(frontBled, wide, narrow, narrow), bag(), rule("ONE_SIDE", "FLAT_DEVELOPED", "3")))
                .isEmpty();
        List<PrintFileGeometry.Finding> twoSides = findingsOf(pdf(frontBled, wide, narrow, narrow), bag(),
                rule("TWO_SIDES", "FLAT_DEVELOPED", "3"));
        assertThat(rules(twoSides)).containsExactly("PRINT_FILE_BLEED");
        assertThat(twoSides.get(0).values()).containsEntry("page", 2).containsEntry("surfaceCode", "BACK");
        // All round: every face.
        assertThat(findingsOf(pdf(frontBled, bled(260, 280, 3), bled(120, 280, 3), bled(120, 280, 3)), bag(),
                rule("FULL_WRAP", "FLAT_DEVELOPED", "3"))).isEmpty();
        assertThat(findingsOf(pdf(frontBled, bled(260, 280, 3), narrow, narrow), bag(),
                rule("FULL_WRAP", "FLAT_DEVELOPED", "3"))).extracting(f -> f.values().get("surfaceCode"))
                .containsExactly("LEFT", "RIGHT");
        // The page count is the template's whatever the layout.
        List<PrintFileGeometry.Finding> front = findingsOf(pdf(frontBled), bag(),
                rule("ONE_SIDE", "FLAT_DEVELOPED", "3"));
        assertThat(rules(front)).containsExactly("PRINT_FILE_INVALID");
        assertThat(front.get(0).values()).containsEntry("expectedPages", 4).containsEntry("actualPages", 1);
    }

    @Test
    void aBoxBleedsOnlyOnTheFacesItsLayoutPrints() throws Exception {
        Page lid = bled(200, 150, 3);
        Page front = bled(200, 80, 3);
        Page wide = Page.plain(200, 80);
        Page narrow = Page.plain(150, 80);
        Page base = Page.plain(200, 150);

        assertThat(findingsOf(pdf(lid, wide, wide, narrow, narrow, base), box(),
                rule("ONE_SIDE", "FLAT_DEVELOPED", "3"))).isEmpty();
        assertThat(findingsOf(pdf(lid, wide, wide, narrow, narrow, base), box(),
                rule("TWO_SIDES", "FLAT_DEVELOPED", "3"))).extracting(f -> f.values().get("surfaceCode"))
                .containsExactly("FRONT");
        assertThat(findingsOf(pdf(lid, front, wide, narrow, narrow, base), box(),
                rule("FULL_WRAP", "FLAT_DEVELOPED", "3"))).extracting(f -> f.values().get("surfaceCode"))
                .containsExactly("BACK", "LEFT", "RIGHT", "BOTTOM");
        assertThat(findingsOf(pdf(lid, front, front, bled(150, 80, 3), bled(150, 80, 3), lid), box(),
                rule("FULL_WRAP", "FLAT_DEVELOPED", "3"))).isEmpty();
    }

    // ---- what a PDF says of itself (task 4.5) ----

    @Test
    void anEncryptedFileIsRefused() throws Exception {
        PrintSurface wall = wall();
        byte[] locked;
        try (var document = new PDDocument()) {
            document.addPage(new PDPage(Page.plain(wall.flatWidth(), wall.flatHeight()).media().pt()));
            var policy = new StandardProtectionPolicy("owner", "", new AccessPermission());
            policy.setEncryptionKeyLength(128);
            document.protect(policy);
            var out = new ByteArrayOutputStream();
            document.save(out);
            locked = out.toByteArray();
        }
        assertThat(rules(findingsOf(locked, cup(), null))).containsExactly("PRINT_FILE_ENCRYPTED");
    }

    @Test
    void everyFontTheFileUsesIsEmbeddedOnThePageOrInAForm() throws Exception {
        PrintSurface wall = wall();
        assertThat(findingsOf(withText(wall, false, false), cup(), null)).isEmpty();
        List<PrintFileGeometry.Finding> onPage = findingsOf(withText(wall, true, false), cup(), null);
        assertThat(rules(onPage)).containsExactly("PRINT_FILE_FONT_NOT_EMBEDDED");
        assertThat(onPage.get(0).values()).containsEntry("page", 1).containsEntry("fonts", List.of("Helvetica"));
        assertThat(rules(findingsOf(withText(wall, true, true), cup(), null)))
                .containsExactly("PRINT_FILE_FONT_NOT_EMBEDDED");
    }

    /**
     * One wall-sized page with a line of text: in an embedded subset of Noto Sans, or else in Helvetica, which a PDF
     * may name without embedding; drawn on the page, or inside a form XObject the page draws.
     */
    private static byte[] withText(PrintSurface wall, boolean standard14, boolean inForm) throws Exception {
        try (var document = new PDDocument()) {
            PDPage page = new PDPage(Page.plain(wall.flatWidth(), wall.flatHeight()).media().pt());
            document.addPage(page);
            PDFont font;
            if (standard14) {
                font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            } else {
                try (InputStream ttf = PrintFileGeometryTest.class.getResourceAsStream("/fonts/NotoSans-Regular.ttf")) {
                    font = PDType0Font.load(document, ttf);
                }
            }
            if (inForm) {
                var form = new PDFormXObject(document);
                form.setBBox(new PDRectangle(100, 20));
                form.setResources(new PDResources());
                try (var content = new org.apache.pdfbox.pdmodel.PDFormContentStream(form)) {
                    content.beginText();
                    content.setFont(font, 10);
                    content.newLineAtOffset(5, 5);
                    content.showText("Coffee");
                    content.endText();
                }
                try (var content = new PDPageContentStream(document, page)) {
                    content.drawForm(form);
                }
            } else {
                try (var content = new PDPageContentStream(document, page)) {
                    text(content, font);
                }
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    private static void text(PDPageContentStream content, PDFont font) throws Exception {
        content.beginText();
        content.setFont(font, 10);
        content.newLineAtOffset(5, 5);
        content.showText("Coffee");
        content.endText();
    }
}
