package com.stockflow.design.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.design.internal.domain.DesignSnapshotPrint;
import com.stockflow.design.internal.domain.PrintArtwork;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentSamples;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.internal.domain.DesignSnapshotArtifact;
import com.stockflow.design.internal.domain.DesignSnapshotAsset;
import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.design.internal.entity.DesignSnapshotJpaEntity;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.ProductModel;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * What an approval produces besides the snapshot row (kltn-docs 12 §4.5, plan D2/D3): the design file stamped - every
 * box the whole page, each page one print area, no bleed (owner decision 2026-12-01) - and its PDF/X identification,
 * only when it fits the template; the production instruction in Vietnamese; and a
 * snapshot checksum that covers the layout and the images without changing for a snapshot of the staff workflow.
 */
class ApprovalFilesTest {

    private static final float PT = 72f / 25.4f;

    private static PrintConfig template(ProductModel model, List<PrintArea> areas) {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "CUP-12", "CUP12-BODY",
                "Ly 12oz", 300, List.of("image/png"), 20, null, true, model, areas, null, null, 3);
    }

    /** A bag (W 260, g 120, H 320, T 40): its sides 260 x 280 and 120 x 280 mm. */
    private static PrintConfig bag() {
        return PrintFileGeometryTest.bag();
    }

    /** A bag's file: one page per side, FRONT, BACK, LEFT, RIGHT, each its side's size. */
    private static byte[] bagSides() throws Exception {
        return pdf(new double[] {260, 280}, new double[] {260, 280}, new double[] {120, 280},
                new double[] {120, 280});
    }

    private static PrintConfig cup() {
        return template(new CupModel(90, 60, 110, 3, 6, 8, "paper-white"), List.of(
                new PrintArea("BODY", "Thân ly", 0, 0, 280, 104, new PrintAreaShape.Rect(), "body")));
    }

    /** The print file's pages of {@code template} in {@code form}, as {@link PrintArtwork#pages} gives them. */
    private static List<PrintArtwork.Page> pages(PrintConfig template, String form) {
        return pages(template, form, 0);
    }

    private static List<PrintArtwork.Page> pages(PrintConfig template, String form, double bleedMm) {
        return template.printAreas().stream().map(area -> {
            boolean rect = PrintArtwork.RECT_MEDIAN.equals(form) && PrintSurface.of(template.model(), area).sector();
            PrintSurface surface = PrintSurface.of(template.model(), area, form);
            return new PrintArtwork.Page(area.code(), true, rect ? PrintArtwork.RECT_MEDIAN : PrintArtwork.FLAT_DEVELOPED,
                    surface.flatWidth(), surface.flatHeight(), bleedMm);
        }).toList();
    }

    private static String mm(double value) {
        return String.format(java.util.Locale.ROOT, "%.1f", value).replace('.', ',');
    }

    private static byte[] pdf(double[]... pagesMm) throws Exception {
        try (var document = new PDDocument()) {
            for (double[] page : pagesMm) {
                document.addPage(new PDPage(new PDRectangle((float) page[0] * PT, (float) page[1] * PT)));
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    private static final PrintOutputIntentProperties INTERIM = new PrintOutputIntentProperties(null, null, null, null);

    /** {@code pdf} stamped for {@code template}, through files on disk as the approval does. */
    private static byte[] stamped(byte[] pdf, PrintConfig template, String title) throws Exception {
        return stamped(pdf, template, null, title);
    }

    private static byte[] stamped(byte[] pdf, PrintConfig template, com.stockflow.product.api.PrintOption rule,
                                  String title) throws Exception {
        try (PrintFileCopy in = PrintFileCopy.empty(); PrintFileCopy out = PrintFileCopy.empty()) {
            Files.write(in.path(), pdf);
            new PrintReadyStamp(INTERIM).stamp(in, template, rule, title, out);
            return Files.readAllBytes(out.path());
        }
    }

    @Test
    void aPrintFileThatFitsIsStampedWithItsBoxesAndThePdfxIdentification() throws Exception {
        byte[] stamped = stamped(bagSides(), bag(), "Print file CUP12-BODY");

        try (PDDocument document = Loader.loadPDF(stamped)) {
            double[] widths = {260, 260, 120, 120};
            for (int i = 0; i < 4; i++) {
                PDPage page = document.getPage(i);
                // The page is the side: trim and bleed are all of it.
                PDRectangle trim = page.getTrimBox();
                assertThat((double) trim.getLowerLeftX()).isCloseTo(0, within(0.01));
                assertThat((double) trim.getLowerLeftY()).isCloseTo(0, within(0.01));
                assertThat((double) trim.getWidth()).isCloseTo(widths[i] * PT, within(0.01));
                assertThat((double) trim.getHeight()).isCloseTo(280 * PT, within(0.01));
                assertThat(page.getCOSObject().containsKey(COSName.BLEED_BOX)).isTrue();
                assertThat((double) page.getBleedBox().getWidth()).isCloseTo(widths[i] * PT, within(0.01));
            }
            assertThat(document.getDocumentInformation().getCustomMetadataValue("GTS_PDFXVersion")).isEqualTo("PDF/X-4");
            assertThat(document.getDocumentInformation().getTrapped()).isEqualTo("False");
            assertThat(new String(document.getDocumentCatalog().getMetadata().toByteArray(),
                    java.nio.charset.StandardCharsets.UTF_8)).contains("<pdfxid:GTS_PDFXVersion>PDF/X-4");
            // C-1: one PDF/X output intent, the interim sRGB profile until the printer's (B35) is configured.
            var intents = document.getDocumentCatalog().getOutputIntents();
            assertThat(intents).hasSize(1);
            assertThat(intents.get(0).getCOSObject().getCOSName(COSName.S).getName()).isEqualTo("GTS_PDFX");
            assertThat(intents.get(0).getOutputConditionIdentifier()).isEqualTo("sRGB IEC61966-2.1");
            assertThat(intents.get(0).getRegistryName()).isEqualTo("http://www.color.org");
            assertThat(intents.get(0).getDestOutputIntent().getInt(COSName.N)).isEqualTo(3);
        }
    }

    @Test
    void onACupTheTrimBoxIsTheWholePageTheWallsBoundingBox() throws Exception {
        PrintConfig cup = cup();
        PrintSurface wall = PrintSurface.of(cup.model(), cup.printAreas().get(0));
        byte[] stamped = stamped(pdf(new double[] {wall.flatWidth(), wall.flatHeight()}), cup, "Print file");

        try (PDDocument document = Loader.loadPDF(stamped)) {
            PDRectangle trim = document.getPage(0).getTrimBox();
            assertThat((double) trim.getLowerLeftX()).isCloseTo(0, within(0.01));
            assertThat((double) trim.getWidth()).isCloseTo(wall.flatWidth() * PT, within(0.01));
            assertThat((double) trim.getHeight()).isCloseTo(wall.flatHeight() * PT, within(0.01));
        }
    }

    @Test
    void aRoomyPageKeepsItsTrimOnTheAreaAndShowsWhole() throws Exception {
        // The studio's page since 2026-12-03: margin and guides round the wall, trimmed to it (kltn-docs 12 §3).
        PrintConfig cup = cup();
        PrintSurface wall = PrintSurface.of(cup.model(), cup.printAreas().get(0));
        byte[] original;
        try (var document = new PDDocument()) {
            var page = new PDPage(new PDRectangle(-5 * PT, -9 * PT, (float) (wall.flatWidth() + 10) * PT,
                    (float) (wall.flatHeight() + 18) * PT));
            page.setTrimBox(new PDRectangle((float) wall.flatWidth() * PT, (float) wall.flatHeight() * PT));
            document.addPage(page);
            var out = new ByteArrayOutputStream();
            document.save(out);
            original = out.toByteArray();
        }

        try (PDDocument document = Loader.loadPDF(stamped(original, cup, "x"))) {
            PDPage page = document.getPage(0);
            assertThat((double) page.getTrimBox().getLowerLeftX()).isCloseTo(0, within(0.01));
            assertThat((double) page.getTrimBox().getWidth()).isCloseTo(wall.flatWidth() * PT, within(0.01));
            assertThat((double) page.getBleedBox().getWidth()).isCloseTo(wall.flatWidth() * PT, within(0.01));
            assertThat((double) page.getCropBox().getLowerLeftX()).isCloseTo(-5 * PT, within(0.01));
            assertThat((double) page.getCropBox().getWidth()).isCloseTo((wall.flatWidth() + 10) * PT, within(0.01));
        }
    }

    @Test
    void aCropBoxTighterThanThePageAndAnArtBoxDoNotSurviveTheStamp() throws Exception {
        byte[] original;
        try (var document = new PDDocument()) {
            for (double width : new double[] {260, 260, 120, 120}) {
                var page = new PDPage(new PDRectangle((float) width * PT, 280 * PT));
                page.setCropBox(new PDRectangle(3 * PT, 3 * PT, 100 * PT, 280 * PT));
                page.setArtBox(new PDRectangle(10 * PT, 10 * PT, 100 * PT, 100 * PT));
                document.addPage(page);
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            original = out.toByteArray();
        }

        try (PDDocument document = Loader.loadPDF(stamped(original, bag(), "x"))) {
            for (PDPage page : document.getPages()) {
                assertThat((double) page.getCropBox().getWidth()).isCloseTo(page.getMediaBox().getWidth(),
                        within(0.01));
                assertThat((double) page.getCropBox().getHeight()).isCloseTo(280 * PT, within(0.01));
                assertThat(page.getCOSObject().containsKey(COSName.ART_BOX)).isFalse();
            }
        }
    }

    /** Task 4.6, N2: under a method with a bleed the stamp keeps the file's BleedBox, and refuses a file without it. */
    @Test
    void underABleedTheStampKeepsTheBleedBoxAndRefusesAFileWithoutOne() throws Exception {
        var front = PrintFileGeometryTest.rule("ONE_SIDE", "FLAT_DEVELOPED", "3");
        byte[] original;
        try (var document = new PDDocument()) {
            for (double width : new double[] {260, 260, 120, 120}) {
                var page = new PDPage(new PDRectangle(-3 * PT, -3 * PT, (float) (width + 6) * PT, 286 * PT));
                page.setTrimBox(new PDRectangle((float) width * PT, 280 * PT));
                page.setBleedBox(page.getMediaBox());
                document.addPage(page);
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            original = out.toByteArray();
        }
        try (PDDocument document = Loader.loadPDF(stamped(original, bag(), front, "x"))) {
            PDPage page = document.getPage(0);
            assertThat((double) page.getTrimBox().getWidth()).isCloseTo(260 * PT, within(0.01));
            assertThat((double) page.getBleedBox().getLowerLeftX()).isCloseTo(-3 * PT, within(0.01));
            assertThat((double) page.getBleedBox().getWidth()).isCloseTo(266 * PT, within(0.01));
        }
        assertThatThrownBy(() -> stamped(bagSides(), bag(), front, "x"))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.DESIGN_PRINT_FILE_INVALID);
    }

    @Test
    void aPrintFileThatDoesNotFitIsRefusedRatherThanStamped() throws Exception {
        assertThatThrownBy(() -> stamped(pdf(new double[] {206, 306}), bag(), "x"))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.DESIGN_PRINT_FILE_INVALID);
        assertThatThrownBy(() -> stamped(pdf(new double[] {210, 297}, new double[] {206, 306}), bag(), "x"))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.DESIGN_PRINT_FILE_INVALID);
        assertThatThrownBy(() -> stamped("not a pdf".getBytes(), bag(), "x"))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.DESIGN_PRINT_FILE_INVALID);
        // A page tree claiming a page it does not have: PDFBox fails with a runtime exception, never a 500 here.
        byte[] lying;
        try (var document = new PDDocument()) {
            document.addPage(new PDPage(new PDRectangle(206 * PT, 306 * PT)));
            document.getPages().getCOSObject().setInt(COSName.COUNT, 2);
            var out = new ByteArrayOutputStream();
            document.save(out);
            lying = out.toByteArray();
        }
        assertThatThrownBy(() -> stamped(lying, bag(), "x"))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.DESIGN_PRINT_FILE_INVALID);
    }

    @Test
    void theProductionInstructionStatesTheJobInVietnamese() throws Exception {
        var carton = new UomConversion(UUID.randomUUID(), "CUP-12", "CARTON", 50, new BigDecimal("4.2"),
                new BigDecimal("60"), new BigDecimal("40"), new BigDecimal("35"), true, 0);
        String layout = """
                {"schemaVersion":2,"print":{"methodCode":"SCREEN","layout":"FULL_WRAP","inks":[
                  {"hex":"#D82C35","name":"Đỏ","ref":"PMS 186 C"},{"hex":"#FFFFFF","name":"Trắng","white":true}]}}""";
        byte[] sheet = new ProductionInstructionSheet(new DocumentFonts(), DocumentSamples.seller(), INTERIM,
                new ObjectMapper()).render(new ProductionInstructionSheet.Facts(
                "CUP12-0312345678-01", "Ly giấy 12oz", "CUP-12", cup(), carton, "a".repeat(64), "b".repeat(64),
                UUID.randomUUID(), "Trần Điều Phối", Instant.parse("2026-11-08T03:00:00Z"), 1,
                new DesignSnapshotPrint("SCREEN", "FULL_WRAP", 2, 3, null, "{}"), "In lụa", layout, pages(cup(), PrintArtwork.RECT_MEDIAN)));

        try (PDDocument document = Loader.loadPDF(sheet)) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("HƯỚNG DẪN SẢN XUẤT IN", "CUP12-0312345678-01", "Ly giấy 12oz", "CARTON 50",
                    "Thân ly", "PDF/X-4", "IEC61966-2.1", "10:00", "CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT",
                    "NGƯỜI LẬP", "BỘ PHẬN SẢN XUẤT", "NGƯỜI DUYỆT");
            // Task 3.3: the method, layout and confirmed colours, and the inks of the layout; the template's colour mode went with print_color.
            assertThat(text.replaceAll("\\s+", " ")).contains("In lụa - quấn toàn thân - 2 màu đã xác nhận, 3 bản/khung",
                    "Đỏ #D82C35 PMS 186 C; Trắng #FFFFFF", "Độ phân giải tối thiểu").doesNotContain("Duyệt vượt");
            // The approver by name, never an account id (FE rule 17b).
            assertThat(text).contains("Người duyệt", "Trần Điều Phối").doesNotContain("Tài khoản duyệt");
            // Owner decision N1: the shop is told the wall comes as a rectangle it bends, and by how much it stretches.
            assertThat(text.replaceAll("\\s+", " ")).contains("Dạng file in thân ly",
                    "Chữ nhật 235,6 x 97,0 mm theo đường giữa thân ly: nhà in tự bẻ cong theo thân ly côn khi chế bản",
                    "gần miệng to hơn khoảng 18%, gần đáy nhỏ hơn khoảng 17%");
            // The areas table gives the print file's page, the same rectangle - not the area as configured (280 x 104).
            assertThat(text.replaceAll("\\s+", " ")).contains("Khổ file in (mm)", "BODY Thân ly 235,6 x 97,0")
                    .doesNotContain("280,0 x 104,0");
            DocumentSamples.keep("production-instruction-sample", sheet);
        }
    }

    /** Under FLAT_DEVELOPED the tapered wall comes as its sector, printed flat and formed: nothing to bend. */
    @Test
    void theProductionInstructionOfAFlatDevelopedCupSaysTheSectorIsFormedAsPrinted() throws Exception {
        byte[] sheet = new ProductionInstructionSheet(new DocumentFonts(), DocumentSamples.seller(), INTERIM,
                new ObjectMapper()).render(new ProductionInstructionSheet.Facts(
                "CUP12-0312345678-02", "Ly giấy 12oz", "CUP-12", cup(), null, "a".repeat(64), "b".repeat(64),
                UUID.randomUUID(), "Trần Điều Phối", Instant.parse("2026-11-08T03:00:00Z"), 1,
                new DesignSnapshotPrint("OFFSET", "FULL_WRAP", 4, 4, null, "{}"), "In offset",
                "{\"schemaVersion\":1}", pages(cup(), PrintArtwork.FLAT_DEVELOPED, 3)));

        try (PDDocument document = Loader.loadPDF(sheet)) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).contains("Dạng file in thân ly", "Hình quạt trải phẳng của thân ly")
                    .doesNotContain("Chữ nhật", "bẻ cong theo");
            // The areas table gives the sector's bounding box, the page the developed print file is.
            PrintSurface sector = PrintSurface.of(cup().model(), cup().printAreas().get(0));
            // The method's bleed stands beside the trim: the file's page is that much larger on every side.
            assertThat(text).contains("BODY Thân ly " + mm(sector.flatWidth()) + " x " + mm(sector.flatHeight())
                    + " + tràn 3,0 mm mỗi cạnh");
        }
    }

    /** For a bag, the instruction states its four sides; the flat sheet, bleed and margins are the printer's. */
    @Test
    void theProductionInstructionOfABagStatesItsSidesAndNoFlatSheet() throws Exception {
        byte[] sheet = new ProductionInstructionSheet(new DocumentFonts(), DocumentSamples.seller(), INTERIM,
                new ObjectMapper()).render(new ProductionInstructionSheet.Facts(
                "BAG-0312345678-01", "Túi giấy M", "BAG-M", bag(), null, "a".repeat(64), "b".repeat(64),
                UUID.randomUUID(), "Trần Điều Phối", Instant.parse("2026-11-18T03:00:00Z"), 4,
                new DesignSnapshotPrint("DRY_OFFSET", "TWO_SIDES", 7, 7, "Logo needs seven spot colours", "{}"),
                "In offset khô", "{\"schemaVersion\":1}", pages(bag(), PrintArtwork.RECT_MEDIAN)));

        try (PDDocument document = Loader.loadPDF(sheet)) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).contains("Mặt trước", "Mặt sau", "Hông trái", "Hông phải");
            assertThat(text).doesNotContain("Tấm trải phẳng", "Lề tràn", "Lề an toàn", "Dạng file in");
            // A layout declaring no inks lists none; the reason a design over the limit was approved is printed.
            assertThat(text).contains("In offset khô - hai mặt - 7 màu đã xác nhận, 7 bản/khung",
                    "Duyệt vượt giới hạn màu", "Logo needs seven spot colours").doesNotContain("Mực in");
        }
    }

    /** A box: every face by the name the template gives it, and the layout in a box's words, not a cup's. */
    @Test
    void theProductionInstructionOfABoxListsItsSixFacesAndSaysAllSixArePrinted() throws Exception {
        PrintConfig box = PrintFileGeometryTest.box();
        byte[] sheet = new ProductionInstructionSheet(new DocumentFonts(), DocumentSamples.seller(), INTERIM,
                new ObjectMapper()).render(new ProductionInstructionSheet.Facts(
                "BOX-0312345678-01", "Hộp bánh M", "BOX-M", box, null, "a".repeat(64), "b".repeat(64),
                UUID.randomUUID(), "Trần Điều Phối", Instant.parse("2026-12-26T03:00:00Z"), 1,
                new DesignSnapshotPrint("OFFSET", "FULL_WRAP", 4, 4, null, "{}"), "In offset",
                "{\"schemaVersion\":1}", pages(box, PrintArtwork.FLAT_DEVELOPED, 3)));

        try (PDDocument document = Loader.loadPDF(DocumentSamples.keep("production-instruction-box-sample", sheet))) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).containsSubsequence("TOP Mặt nắp 200,0 x 150,0", "FRONT Mặt trước 200,0 x 80,0",
                    "BACK Mặt sau 200,0 x 80,0", "LEFT Mặt trái 150,0 x 80,0", "RIGHT Mặt phải 150,0 x 80,0",
                    "BOTTOM Mặt đáy 200,0 x 150,0");
            assertThat(text).contains("In offset - cả sáu mặt - 4 màu đã xác nhận, 4 bản/khung")
                    .doesNotContain("quấn toàn thân", "Dạng file in");
        }
    }

    @Test
    void theSnapshotChecksumCoversTheLayoutAndImagesOnlyWhenThereIsALayout() {
        var manifest = List.of(new DesignSnapshotArtifact(UUID.randomUUID(), DesignArtifactRole.CUSTOMER_PREVIEW,
                "design-renders/p.png", "p.png", "image/png", 10, "c".repeat(64)));
        var image = new DesignSnapshotAsset(UUID.randomUUID(), "design-assets/a.png", "a.png", "image/png", 10,
                "d".repeat(64), 100, 100);

        String staffWorkflow = DesignSnapshotJpaEntity.manifestChecksum(manifest);
        assertThat(DesignSnapshotJpaEntity.checksumOf(manifest, null, List.of())).isEqualTo(staffWorkflow);
        String withLayout = DesignSnapshotJpaEntity.checksumOf(manifest, "e".repeat(64), List.of(image));
        assertThat(withLayout).isNotEqualTo(staffWorkflow);
        assertThat(DesignSnapshotJpaEntity.checksumOf(manifest, "f".repeat(64), List.of(image))).isNotEqualTo(withLayout);
        var changedImage = new DesignSnapshotAsset(image.assetId(), image.storageKey(), image.originalName(),
                image.contentType(), image.sizeBytes(), "0".repeat(64), 100, 100);
        assertThat(DesignSnapshotJpaEntity.checksumOf(manifest, "e".repeat(64), List.of(changedImage)))
                .isNotEqualTo(withLayout);
    }
}
