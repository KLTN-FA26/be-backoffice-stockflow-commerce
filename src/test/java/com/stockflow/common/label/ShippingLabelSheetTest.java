package com.stockflow.common.label;

import com.google.zxing.BarcodeFormat;
import com.stockflow.common.label.ShippingLabelSheet.ShippingLabel;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The shipping label of a carton (team plan 4C-6; kltn-docs 08 §4.3 step 6): one 100 x 150 mm page per carton, what a
 * scanner reads back from it, and a label that still prints for any text a customer typed.
 */
class ShippingLabelSheetTest {

    private static final float DPI = 200f;
    private final LabelFonts fonts = new LabelFonts();

    private static ShippingLabel label(String lpn, String address, boolean rotatable) {
        return new ShippingLabel("SO-20261113-0001", lpn, "SO-20261113-0001-C1", "SO-20261113-0001-C1-V1", 1,
                "LY-GIAY-DEMO-12OZ-XANH", "Ly giấy 12oz in logo Mộc An", "PRD-20261128-0004", 1000,
                new BigDecimal("11.500"), new BigDecimal("48"), new BigDecimal("38"), new BigDecimal("58"), rotatable,
                "Nguyen Van An", "0900000001", address, "Phường Sài Gòn", "Thành phố Hồ Chí Minh", "Kho TP.HCM",
                "1 Đường Số 7, Phường Tân Thuận, TP.HCM");
    }

    private static ShippingLabel label(String lpn) {
        return label(lpn, "12 Lê Lợi, Phường Sài Gòn, TP.HCM, VN", true);
    }

    private static String text(byte[] pdf, int page) throws IOException {
        try (PDDocument document = Loader.loadPDF(pdf)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            return stripper.getText(document);
        }
    }

    private static BufferedImage render(byte[] pdf, int page) throws IOException {
        try (PDDocument document = Loader.loadPDF(pdf)) {
            return new PDFRenderer(document).renderImageWithDPI(page, DPI);
        }
    }

    @Test
    @DisplayName("one label is one page of 100 x 150 mm; N labels are N pages in the order given")
    void aPagePerLabel() throws IOException {
        byte[] one = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000001")));
        assertThat(new String(one, 0, 5, java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        try (PDDocument document = Loader.loadPDF(one)) {
            assertThat(document.getNumberOfPages()).isOne();
            assertThat(document.getPage(0).getMediaBox().getWidth()).isCloseTo(100 / 25.4f * 72, org.assertj.core.data.Offset.offset(0.5f));
            assertThat(document.getPage(0).getMediaBox().getHeight()).isCloseTo(150 / 25.4f * 72, org.assertj.core.data.Offset.offset(0.5f));
        }

        List<ShippingLabel> labels = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            labels.add(label("LPN-20261113-00000" + i));
        }
        byte[] many = ShippingLabelSheet.render(fonts, labels);
        try (PDDocument document = Loader.loadPDF(many)) {
            assertThat(document.getNumberOfPages()).isEqualTo(7);
        }
        for (int i = 1; i <= 7; i++) {
            assertThat(text(many, i)).contains("LPN-20261113-00000" + i);
        }
    }

    @Test
    @DisplayName("no label is nothing to print: IllegalArgumentException (the service refuses first)")
    void noLabels() {
        assertThatThrownBy(() -> ShippingLabelSheet.render(fonts, List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the QR code and the Code 128 barcode both read back as the label code with its version; the LPN is small text")
    void theSymbolsCarryTheLabelCode() throws IOException {
        byte[] pdf = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000042")));
        BufferedImage page = render(pdf, 0);
        assertThat(LabelDecoding.decode(page, BarcodeFormat.QR_CODE)).isEqualTo("SO-20261113-0001-C1-V1");
        assertThat(LabelDecoding.decode(page, BarcodeFormat.CODE_128)).isEqualTo("SO-20261113-0001-C1-V1");
        assertThat(text(pdf, 1)).contains("LPN: LPN-20261113-000042").contains("SO-20261113-0001-C1-V1");
    }

    @Test
    @DisplayName("the label carries the big destination, units per carton, SKU, name, lot, size, gross weight, origin; no x/N, no dim weight")
    void theWordsOnTheLabel() throws IOException {
        byte[] pdf = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000001")));
        String text = text(pdf, 1);
        assertThat(text).contains("SO-20261113-0001").contains("Nguyen Van An").contains("0900000001")
                .contains("LY-GIAY-DEMO-12OZ-XANH").contains("Ly giấy 12oz in logo Mộc An")
                .contains("SÀI GÒN").contains("THÀNH PHỐ HỒ CHÍ MINH").contains("GIAO ĐẾN / SHIP TO")
                .contains("NGƯỜI GỬI / FROM – RETURN TO").contains("1.000 CÁI / THÙNG")
                .contains("Lô PRD-20261128-0004").contains("48×38×58 cm").contains("KL cả bì 11,5 kg")
                .contains("Sản xuất tại Việt Nam / Made in Vietnam").contains("LPN: LPN-20261113-000001");
        assertThat(text).as("a rotatable carton has no this-way-up words").doesNotContain("HƯỚNG LÊN TRÊN")
                .doesNotContain("QUY ĐỔI").doesNotContain("DIM.").doesNotContain("Thùng ");
        assertThat(text).doesNotContainPattern("\\d+\\s*/\\s*\\d+ ?(thùng|carton)");
    }

    @Test
    @DisplayName("a carton that must not be turned shows the ISO 780 symbol (vector) and its words; a rotatable one does not")
    void aNonRotatableCarton() throws IOException {
        byte[] flagged = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000001", "1 Le Loi", false)));
        byte[] plain = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000001", "1 Le Loi", true)));
        assertThat(text(flagged, 1)).contains("HƯỚNG LÊN TRÊN – KHÔNG LẬT NGƯỢC").contains("THIS WAY UP – DO NOT ROTATE");
        assertThat(text(plain, 1)).doesNotContain("HƯỚNG LÊN TRÊN");
        // Vector: the symbol is paths, not an image.
        try (PDDocument d = Loader.loadPDF(flagged)) {
            assertThat(d.getPage(0).getResources().getXObjectNames()).isEmpty();
        }
    }

    @Test
    @DisplayName("ward and province: the order's structured fields win; odd wards keep what identifies them")
    void destinationFromStructuredFields() {
        assertThat(ShippingLabelSheet.destination("Phường Chợ Quán", "Thành phố Hồ Chí Minh", "x, y, z"))
                .isEqualTo(new ShippingLabelSheet.Destination("CHỢ QUÁN", "THÀNH PHỐ HỒ CHÍ MINH"));
        assertThat(ShippingLabelSheet.destination("Xã Tân Thạnh Đông", "Tây Ninh", null).ward()).isEqualTo("TÂN THẠNH ĐÔNG");
        assertThat(ShippingLabelSheet.destination("Thị trấn Củ Chi", "TP.HCM", null).ward()).isEqualTo("CỦ CHI");
        assertThat(ShippingLabelSheet.destination("Phường 5", "TP.HCM", null).ward()).as("a number alone says nothing")
                .isEqualTo("PHƯỜNG 5");
        assertThat(ShippingLabelSheet.destination("  ", "Hà Nội", null)).isEqualTo(
                new ShippingLabelSheet.Destination(null, "HÀ NỘI"));
    }

    @Test
    @DisplayName("ward and province from the address text only when the order has no structured fields")
    void destinationFromText() {
        assertThat(ShippingLabelSheet.destination(null, null, "235 Nguyễn Văn Cừ, Phường Chợ Quán, TP. Hồ Chí Minh"))
                .isEqualTo(new ShippingLabelSheet.Destination("CHỢ QUÁN", "TP. HỒ CHÍ MINH"));
        assertThat(ShippingLabelSheet.destination(null, null, "12 Lê Lợi, Phường Sài Gòn, TP.HCM, 700000, VN"))
                .isEqualTo(new ShippingLabelSheet.Destination("SÀI GÒN", "TP.HCM"));
        assertThat(ShippingLabelSheet.destination(null, null, "12 Lê Lợi, TP.HCM"))
                .as("only a street and a province: no ward").isEqualTo(new ShippingLabelSheet.Destination(null, "TP.HCM"));
        assertThat(ShippingLabelSheet.destination(null, null, "Số 1, Ấp 3, Xã Bình Mỹ, Tây Ninh").ward())
                .isEqualTo("BÌNH MỸ");
        assertThat(ShippingLabelSheet.destination(null, null, "Hà Nội")).isEqualTo(
                new ShippingLabelSheet.Destination(null, "HÀ NỘI"));
        assertThat(ShippingLabelSheet.destination(null, null, null)).isEqualTo(new ShippingLabelSheet.Destination(null, null));
    }

    @Test
    @DisplayName("Vietnamese names and addresses are drawn with their diacritics")
    void vietnameseText() throws IOException {
        byte[] pdf = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000001")));
        assertThat(text(pdf, 1)).contains("Lê Lợi").contains("Sài Gòn").contains("Đường Số 7");
    }

    private static ShippingLabel stress(boolean rotatable) {
        String longAddress = ("Số 1234567 đường Nguyễn Thị Minh Khai nối dài, khu phố 12, phường Tân Hưng Thuận, "
                + "thành phố Hồ Chí Minh, gần ngã tư giao với đường tỉnh lộ 15, cạnh kho hàng màu xanh, "
                + "gọi cho anh Tâm trước khi giao, không giao giờ nghỉ trưa, ").repeat(6);
        return new ShippingLabel("SO-20261113-0001-VERY-LONG-ORDER", "LPN-20261113-000007", "SO-20261113-0001-C1",
                "SO-20261113-0001-C1-V1", 1,
                "LYGIAY12-T1203-0316482915-02-MAU-XANH-DAC-BIET-KHO-LON-2026-ABCDEFGHIJKLMNOPQRSTUVWXYZ-0123456789",
                "Ly giấy 12oz in logo Mộc An phiên bản đặc biệt dành cho khách hàng thân thiết dịp cuối năm 2026 " +
                        "kèm nắp đậy và ống hút giấy", "PRD-20261128-0004-RẤT-DÀI-LÔ-ĐẶC-BIỆT", 1234567,
                new BigDecimal("123.456"), new BigDecimal("148"), new BigDecimal("138"), new BigDecimal("158"), rotatable,
                "Công ty Trách nhiệm hữu hạn Một thành viên Thương mại Dịch vụ Sản xuất Xuất nhập khẩu Phát triển Bao bì "
                        + "Xanh Miền Nam Việt Nam", "0938 517 204 / 0909 111 222 / 0908 333 444", longAddress,
                "Phường Tân Hưng Thuận Đông Nam Bộ Phát Triển Mới", "Thành phố Hồ Chí Minh trực thuộc Trung ương",
                "CÔNG TY TNHH STOCKFLOW COMMERCE – Kho Bình Dương Sóng Thần",
                "Số 8 Đường số 6, KCN Sóng Thần 1, Phường Dĩ An, TP. Hồ Chí Minh, gần cầu vượt Sóng Thần, cổng số 3, "
                        + "đối diện trạm xăng, gọi bảo vệ trước khi vào kho");
    }

    /** A text line's box on the page, in mm from the top-left: the baseline, the em above it and a descender below. */
    private record Line(String text, double left, double right, double top, double bottom) {
        boolean meets(double l, double t, double w, double h) {
            return left < l + w && right > l && top < t + h && bottom > t;
        }

        boolean meets(Line o) {
            return left < o.right && right > o.left && top < o.bottom && bottom > o.top;
        }
    }

    private static List<Line> lines(byte[] pdf, int page) throws IOException {
        List<Line> lines = new ArrayList<>();
        try (PDDocument document = Loader.loadPDF(pdf)) {
            PDFTextStripper stripper = new PDFTextStripper() {
                @Override
                protected void writeString(String string, List<TextPosition> positions) {
                    double left = Double.MAX_VALUE;
                    double right = 0;
                    double top = Double.MAX_VALUE;
                    double bottom = 0;
                    for (TextPosition p : positions) {
                        double size = p.getFontSizeInPt() / 72 * 25.4;
                        double baseline = p.getYDirAdj() / 72 * 25.4;
                        left = Math.min(left, p.getXDirAdj() / 72 * 25.4);
                        right = Math.max(right, (p.getXDirAdj() + p.getWidthDirAdj()) / 72 * 25.4);
                        top = Math.min(top, baseline - 0.8 * size);
                        bottom = Math.max(bottom, baseline + 0.2 * size);
                    }
                    lines.add(new Line(string, left, right, top, bottom));
                }
            };
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            stripper.getText(document);
        }
        return lines;
    }

    @Test
    @DisplayName("worst-case texts: no two text boxes intersect, none touches a symbol or leaves the page margins")
    void noTextOverlapsEvenWithVeryLongTexts() throws IOException {
        for (boolean rotatable : new boolean[]{true, false}) {
            List<List<ShippingLabelSheet.Box>> symbols = new ArrayList<>();
            byte[] pdf = ShippingLabelSheet.render(fonts, List.of(stress(rotatable)), symbols);
            List<Line> lines = lines(pdf, 1);
            assertThat(lines).hasSizeGreaterThan(10);
            for (int i = 0; i < lines.size(); i++) {
                Line a = lines.get(i);
                assertThat(a.left()).as(a.text()).isGreaterThanOrEqualTo(3.5);
                assertThat(a.right()).as(a.text()).isLessThanOrEqualTo(96.5);
                assertThat(a.bottom()).as(a.text()).isLessThanOrEqualTo(146.5);
                for (int j = i + 1; j < lines.size(); j++) {
                    assertThat(a.meets(lines.get(j))).as("'%s' vs '%s'", a.text(), lines.get(j).text()).isFalse();
                }
                for (var symbol : symbols.get(0)) {
                    assertThat(a.meets(symbol.left(), symbol.top(), symbol.width(), symbol.height()))
                            .as("'%s' vs %s", a.text(), symbol.what()).isFalse();
                }
            }
            assertThat(text(pdf, 1)).contains("SO-20261113-0001-C1-V1").contains("123,456 kg");
            try (PDDocument document = Loader.loadPDF(pdf)) {
                assertThat(document.getNumberOfPages()).as("never spills onto a second page").isOne();
            }
        }
    }

    @Test
    @DisplayName("the QR code and the barcode keep their size and place whatever the texts, and still scan")
    void symbolsKeepTheirSize() throws IOException {
        List<List<ShippingLabelSheet.Box>> normal = new ArrayList<>();
        List<List<ShippingLabelSheet.Box>> worst = new ArrayList<>();
        byte[] a = ShippingLabelSheet.render(fonts, List.of(label("LPN-20261113-000001")), normal);
        byte[] b = ShippingLabelSheet.render(fonts, List.of(stress(false)), worst);
        var barcodeA = normal.get(0).stream().filter(s -> s.what().equals("barcode")).findFirst().orElseThrow();
        var barcodeB = worst.get(0).stream().filter(s -> s.what().equals("barcode")).findFirst().orElseThrow();
        assertThat(barcodeB).isEqualTo(barcodeA);
        assertThat(barcodeA.height()).isEqualTo(20);
        var qrB = worst.get(0).stream().filter(s -> s.what().equals("qr")).findFirst().orElseThrow();
        assertThat(qrB.width()).isEqualTo(24);
        assertThat(qrB.height()).isEqualTo(24);
        for (byte[] pdf : List.of(a, b)) {
            BufferedImage page = render(pdf, 0);
            assertThat(LabelDecoding.decode(page, BarcodeFormat.QR_CODE)).isEqualTo("SO-20261113-0001-C1-V1");
            assertThat(LabelDecoding.decode(page, BarcodeFormat.CODE_128)).isEqualTo("SO-20261113-0001-C1-V1");
        }
    }

    @Test
    @DisplayName("a character neither font has (emoji, CJK) is replaced, never thrown at mid-render; blank and null texts print")
    void undrawableCharacters() throws IOException {
        ShippingLabel odd = new ShippingLabel("SO-1", "LPN-20261113-000009", "SO-1-C1", "SO-1-C1-V3", 3, null, null, null, 1,
                null, null, null, null, true, "Khách 😀 田中", null, "Địa chỉ \u0007 🚀", null, null, null, null);
        byte[] pdf = ShippingLabelSheet.render(fonts, List.of(odd));
        String text = text(pdf, 1);
        assertThat(text).contains("Khách").contains("?").doesNotContain("😀");
        assertThat(LabelDecoding.decode(render(pdf, 0), BarcodeFormat.QR_CODE)).isEqualTo("SO-1-C1-V3");
    }
}
