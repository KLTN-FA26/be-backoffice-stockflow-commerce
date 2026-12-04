package com.stockflow.design.internal.service;

import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.ProductModel;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The design file a design is submitted and approved with (plan D2; kltn-docs 12 §3, owner decision 2026-12-01): one page
 * per print area - a cup one, a bag four - each page trimmed to its area's flat size, measured by its TrimBox (its
 * MediaBox when it has none); no bleed, no flat sheet. A damaged file is a finding, never a server error, however PDFBox fails on it.
 */
class PrintFileGeometryTest {

    private static final float PT = 72f / 25.4f;

    private static PrintConfig template(ProductModel model, List<PrintArea> areas) {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU-1", "TPL", "Mẫu",
                300, "FULL_COLOR", List.of("image/png"), 20, null, true, model, areas, null, null, 1);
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

    /** A box in millimetres: lower-left x and y, width, height. */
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
        try (PrintFileCopy file = PrintFileCopy.empty()) {
            Files.write(file.path(), bytes);
            return PrintFileGeometry.problem(file, template);
        }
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
        // The flat sheet the bag was printed on before 2026-12-01 is the producer's now.
        assertThat(problemOf(pdf(Page.plain(780, 392)), bag()))
                .isEqualTo("The print file has 1 page(s); the template has 4 print area(s)");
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
}
