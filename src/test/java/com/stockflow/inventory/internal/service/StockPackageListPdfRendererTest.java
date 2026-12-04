package com.stockflow.inventory.internal.service;

import com.google.zxing.BarcodeFormat;
import com.stockflow.common.config.SellerProperties;
import com.stockflow.common.document.DocumentSamples;
import com.stockflow.common.document.SellerLetterhead;
import com.stockflow.common.label.LabelDecoding;
import com.stockflow.common.label.LabelFonts;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The LPN list: a company paper whose every row scans back to its carton's LPN, page after page, with the total and the
 * signatures kept together at its end.
 */
class StockPackageListPdfRendererTest {

    private static final float DPI = 300;
    /** 14 mm margin, then the first page's table head ends at 96 mm and the next pages' at 42 mm; rows are 25 mm. */
    private static final double FIRST_ROW_TOP_MM = 96;
    private static final double NEXT_ROW_TOP_MM = 42;

    /** 14:30 in Vietnam on 1 December 2026. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T07:30:05Z"), ZoneOffset.UTC);

    private static final LabelFonts FONTS = new LabelFonts();

    private final StockPackageListPdfRenderer renderer =
            new StockPackageListPdfRenderer(FONTS, DocumentSamples.seller(), CLOCK);

    private static List<StockPackageLabel> cartons(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> new StockPackageLabel(
                "LPN-20261201-%06d".formatted(i), "LYG12-MOC-01", "Ly giấy 12oz in logo – Cà phê Mộc",
                "LOT-2026-11-0007", i % 2 == 0, 500, "cái")).toList();
    }

    private static BufferedImage row(PDDocument doc, int page, double topMm) throws IOException {
        BufferedImage image = new PDFRenderer(doc).renderImageWithDPI(page, DPI, ImageType.RGB);
        // The number, the QR code and the LPN with its barcode: 14 mm to 105 mm across.
        return image.getSubimage(px(14), px(topMm), px(91), px(25));
    }

    private static int px(double mm) {
        return (int) Math.round(mm / 25.4 * DPI);
    }

    @Test
    void everyRowScansToItsLpnInBothSymbologiesOnEveryPage() throws IOException {
        List<StockPackageLabel> cartons = cartons(20);
        byte[] pdf = DocumentSamples.keep("lpn-list.pdf", renderer.render(cartons, "RCV01", "Nguyễn Văn A"));
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            // 7 rows on the first page, 9 on the next, 4 and the signatures on the last.
            assertThat(doc.getNumberOfPages()).isEqualTo(3);
            BufferedImage first = row(doc, 0, FIRST_ROW_TOP_MM);
            assertThat(LabelDecoding.decode(first, BarcodeFormat.QR_CODE)).isEqualTo("LPN-20261201-000001");
            assertThat(LabelDecoding.decode(first, BarcodeFormat.CODE_128)).isEqualTo("LPN-20261201-000001");
            BufferedImage eighth = row(doc, 1, NEXT_ROW_TOP_MM);
            assertThat(LabelDecoding.decode(eighth, BarcodeFormat.QR_CODE)).isEqualTo("LPN-20261201-000008");
            assertThat(LabelDecoding.decode(eighth, BarcodeFormat.CODE_128)).isEqualTo("LPN-20261201-000008");
            BufferedImage last = row(doc, 2, NEXT_ROW_TOP_MM + 3 * 25);
            assertThat(LabelDecoding.decode(last, BarcodeFormat.QR_CODE)).isEqualTo("LPN-20261201-000020");
        }
    }

    @Test
    void itIsHeadedByTheCompanyDatedAndNumberedAndEndsWithTheTotalAndSignatures() throws IOException {
        try (PDDocument doc = Loader.loadPDF(renderer.render(cartons(20), "RCV01", "Nguyễn Văn A"))) {
            String first = text(doc, 1, 1);
            assertThat(first).contains("CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT", "PHIẾU DANH SÁCH THÙNG HÀNG", "Ngày 01 tháng 12 năm 2026",
                    "DS-20261201-143005", "01/12/2026 14:30", "SF-KHO-03",
                    "Số 268 Đường số 7, Phường Tân Tạo, Thành phố Hồ Chí Minh", "MST: 0312345678",
                    "(028) 3765 0000", "kinhdoanh@baobianphat.example", "Vị trí RCV01", "Nguyễn Văn A",
                    "20 thùng", "1 mã hàng", "LYG12-MOC-01", "LOT-2026-11-0007", "CHƯA ĐẾM", "Trang 1 / 3");
            String last = text(doc, 3, 3);
            assertThat(last).contains("(tiếp theo)", "TỔNG CỘNG", "NGƯỜI LẬP PHIẾU", "THỦ KHO", "NGƯỜI KIỂM TRA",
                    "(Ký, ghi rõ họ tên)", "Nguyễn Văn A", "Trang 3 / 3");
        }
    }

    @Test
    void aFullFirstPageSendsTheTotalOverWithTheSignaturesRatherThanUnderTheFooter() throws IOException {
        try (PDDocument doc = Loader.loadPDF(renderer.render(cartons(7), null, "Nguyễn Văn A"))) {
            assertThat(doc.getNumberOfPages()).isEqualTo(2);
            assertThat(text(doc, 1, 1)).contains("Danh sách LPN đã chọn").doesNotContain("TỔNG CỘNG");
            assertThat(text(doc, 2, 2)).contains("TỔNG CỘNG", "NGƯỜI LẬP PHIẾU");
        }
    }

    @Test
    void aDeploymentWithoutASellerPrintsTheListWithoutTheCompanyLines() throws IOException {
        SellerLetterhead blank = new SellerLetterhead(new SellerProperties(null, null, null, null, null, null, null,
                null, null, null, null, null, null), new DefaultResourceLoader());
        byte[] pdf = new StockPackageListPdfRenderer(FONTS, blank, CLOCK).render(cartons(1), "RCV01", "an");
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(text(doc, 1, 1)).contains("PHIẾU DANH SÁCH THÙNG HÀNG", "LPN-20261201-000001")
                    .doesNotContain("Địa chỉ", "MST");
        }
    }

    private static String text(PDDocument doc, int from, int to) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(from);
        stripper.setEndPage(to);
        return stripper.getText(doc);
    }
}
