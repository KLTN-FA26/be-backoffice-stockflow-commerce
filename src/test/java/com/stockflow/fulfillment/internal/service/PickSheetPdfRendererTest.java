package com.stockflow.fulfillment.internal.service;

import com.google.zxing.BarcodeFormat;
import com.stockflow.common.document.DocumentSamples;
import com.stockflow.common.label.LabelDecoding;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.fulfillment.api.FulfillmentTask;
import com.stockflow.fulfillment.api.PickDestination;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The pick sheet: cartons grouped by bin in walking order, and every bin and every carton scanning back to its code in
 * both symbologies, on every page - a bin cut by a page break carrying on, its cell repeated, on the next.
 */
class PickSheetPdfRendererTest {

    private static final float DPI = 300;
    /** The first page's table head ends at 97 mm, the next pages' at 42 mm; rows are 35 mm. */
    private static final double FIRST_ROW_TOP_MM = 97;
    private static final double NEXT_ROW_TOP_MM = 42;
    private static final double ROW_MM = 35;
    /** The bin's merged cell: after the 14 mm margin and the 7 mm number column, 48 mm wide. */
    private static final double BIN_LEFT_MM = 21;
    private static final double BIN_WIDTH_MM = 48;
    /** The carton's QR, then its LPN and barcode: 69 mm to 147 mm across. */
    private static final double CARTON_LEFT_MM = 69;
    private static final double CARTON_WIDTH_MM = 78;

    /** 14:30 in Vietnam on 1 December 2026. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T07:30:05Z"), ZoneOffset.UTC);

    private final PickSheetPdfRenderer renderer =
            new PickSheetPdfRenderer(new LabelFonts(), DocumentSamples.seller(), CLOCK);

    private static FulfillmentTask task(PickDestination destination, String stagingArea, String assignee) {
        return new FulfillmentTask(UUID.randomUUID(), UUID.randomUUID(), "SO-20261128-0042", UUID.randomUUID(),
                assignee == null ? null : UUID.randomUUID(), assignee, "PICKING", "PENDING", null, null, null, null,
                null, null, null, destination, stagingArea, null, null, null, "PK-20261201-0007", "HCM",
                "Kho thành phẩm Bình Tân", null, null);
    }

    private static PickSheets.Carton carton(String bin, int n, int units) {
        return new PickSheets.Carton(bin, "LPN-20261201-%06d".formatted(n), "LYG12-MOC-01",
                "Ly giấy 12oz in logo – Cà phê Mộc", "LOT-2026-11-0007", units);
    }

    /**
     * Walking order A, A, B, B, B, A, B, B, C: the route comes back to A (a top-up), and the sheet still has one stop
     * for it. Regrouped: A 1 2 6 | B 3 4 5 7 8 | C 9 - five rows on the first page (A, then B cut after two), B's
     * last three and C on the second.
     */
    private static List<PickSheets.Carton> walk() {
        List<PickSheets.Carton> cartons = new ArrayList<>();
        String[] bins = {"HCM-A01-1-A", "HCM-A01-1-A", "HCM-A01-2-B", "HCM-A01-2-B", "HCM-A01-2-B", "HCM-A01-1-A",
                "HCM-A01-2-B", "HCM-A01-2-B", "HCM-A02-1-A"};
        for (int i = 0; i < bins.length; i++) {
            cartons.add(carton(bins[i], i + 1, 1000));
        }
        return cartons;
    }

    private static BufferedImage area(PDDocument doc, int page, double leftMm, double topMm, double widthMm,
                                      double heightMm) throws IOException {
        BufferedImage image = new PDFRenderer(doc).renderImageWithDPI(page, DPI, ImageType.RGB);
        return image.getSubimage(px(leftMm), px(topMm), px(widthMm), px(heightMm));
    }

    private static int px(double mm) {
        return (int) Math.round(mm / 25.4 * DPI);
    }

    private static void scansTo(BufferedImage image, String code) {
        assertThat(LabelDecoding.decode(image, BarcodeFormat.QR_CODE)).isEqualTo(code);
        assertThat(LabelDecoding.decode(image, BarcodeFormat.CODE_128)).isEqualTo(code);
    }

    @Test
    void everyBinAndCartonScansToItsCodeInBothSymbologiesWithTheBinsInWalkingOrder() throws IOException {
        PickSheets.Content content = new PickSheets.Content(task(PickDestination.DISPATCH, null, "Nguyễn Văn An"),
                walk());
        byte[] pdf = DocumentSamples.keep("pick-sheet.pdf", renderer.render(content, "Trần Thị Bình"));
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(2);
            // Page 1: stop 1 is A with its three cartons (1, 2 and 6, the one the route came back for).
            scansTo(area(doc, 0, BIN_LEFT_MM, FIRST_ROW_TOP_MM, BIN_WIDTH_MM, 3 * ROW_MM), "HCM-A01-1-A");
            scansTo(area(doc, 0, CARTON_LEFT_MM, FIRST_ROW_TOP_MM, CARTON_WIDTH_MM, ROW_MM), "LPN-20261201-000001");
            scansTo(area(doc, 0, CARTON_LEFT_MM, FIRST_ROW_TOP_MM + 2 * ROW_MM, CARTON_WIDTH_MM, ROW_MM),
                    "LPN-20261201-000006");
            // Then B, cut by the page after two of its five cartons.
            scansTo(area(doc, 0, BIN_LEFT_MM, FIRST_ROW_TOP_MM + 3 * ROW_MM, BIN_WIDTH_MM, 2 * ROW_MM),
                    "HCM-A01-2-B");
            scansTo(area(doc, 0, CARTON_LEFT_MM, FIRST_ROW_TOP_MM + 3 * ROW_MM, CARTON_WIDTH_MM, ROW_MM),
                    "LPN-20261201-000003");
            // Page 2: B again, its cell repeated for its last three cartons, then C.
            scansTo(area(doc, 1, BIN_LEFT_MM, NEXT_ROW_TOP_MM, BIN_WIDTH_MM, 3 * ROW_MM), "HCM-A01-2-B");
            scansTo(area(doc, 1, CARTON_LEFT_MM, NEXT_ROW_TOP_MM + 2 * ROW_MM, CARTON_WIDTH_MM, ROW_MM),
                    "LPN-20261201-000008");
            scansTo(area(doc, 1, BIN_LEFT_MM, NEXT_ROW_TOP_MM + 3 * ROW_MM, BIN_WIDTH_MM, ROW_MM), "HCM-A02-1-A");
            scansTo(area(doc, 1, CARTON_LEFT_MM, NEXT_ROW_TOP_MM + 3 * ROW_MM, CARTON_WIDTH_MM, ROW_MM),
                    "LPN-20261201-000009");
        }
    }

    @Test
    void itIsHeadedByTheCompanyAndTheTaskAndEndsWithTheTotalAndSignatures() throws IOException {
        PickSheets.Content content = new PickSheets.Content(task(PickDestination.DISPATCH, null, "Nguyễn Văn An"),
                walk());
        try (PDDocument doc = Loader.loadPDF(renderer.render(content, "Trần Thị Bình"))) {
            assertThat(text(doc, 1, 1)).contains("CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT", "PHIẾU LẤY HÀNG", "Ngày 01 tháng 12 năm 2026", "PK-20261201-0007",
                    "01/12/2026 14:30", "SF-KHO-04", "MST: 0312345678", "SO-20261128-0042",
                    "Kho thành phẩm Bình Tân", "Xuất thẳng (DISPATCH)", "Nguyễn Văn An", "Trần Thị Bình",
                    "9 thùng", "3 bin", "9.000 cái", "ĐIỂM 1", "ĐIỂM 2", "3 thùng", "5 thùng",
                    "LYG12-MOC-01", "LOT-2026-11-0007", "Trang 1 / 2");
            assertThat(text(doc, 2, 2)).contains("(tiếp theo)", "(tiếp)", "ĐIỂM 3", "TỔNG CỘNG", "NGƯỜI LẬP PHIẾU",
                    "NGƯỜI LẤY HÀNG", "THỦ KHO", "(Ký, ghi rõ họ tên)", "Trang 2 / 2");
        }
    }

    @Test
    void aStagingTaskNamesItsAreaAndAnUnassignedTaskSaysSo() throws IOException {
        PickSheets.Content content = new PickSheets.Content(task(PickDestination.STAGING, "HCM-STG-01", null),
                List.of(carton("HCM-A01-1-A", 1, 500), carton(null, 2, 500)));
        try (PDDocument doc = Loader.loadPDF(renderer.render(content, "Trần Thị Bình"))) {
            assertThat(doc.getNumberOfPages()).isEqualTo(1);
            assertThat(text(doc, 1, 1)).contains("Khu tập kết HCM-STG-01", "(chưa giao)", "CHƯA CÓ VỊ TRÍ",
                    "2 thùng", "2 bin", "1.000 cái", "TỔNG CỘNG", "Trang 1 / 1");
        }
    }

    @Test
    void theCountColumnIsSoCaiPerThungAndTheFullSkuIsWrappedNotCut() throws IOException {
        String sku = "LYGIAY12-T1203-0316482915-02-MAU-XANH-DAC-BIET-2026";
        PickSheets.Content content = new PickSheets.Content(task(PickDestination.DISPATCH, null, null),
                List.of(new PickSheets.Carton("HCM-A01-1-A", "LPN-20261201-000001", sku, "Ly giấy", "LOT-1", 1000)));
        try (PDDocument doc = Loader.loadPDF(renderer.render(content, "Trần Thị Bình"))) {
            String text = text(doc, 1, 1);
            assertThat(text).contains("Số cái/").contains("thùng").doesNotContain("sản phẩm");
            assertThat(text.replaceAll("\\s+", "")).contains(sku);
        }
    }

    private static String text(PDDocument doc, int from, int to) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(from);
        stripper.setEndPage(to);
        return stripper.getText(doc);
    }
}
