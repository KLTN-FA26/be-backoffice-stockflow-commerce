package com.stockflow.common.document;

import com.stockflow.common.document.BusinessDocument.Block;
import com.stockflow.common.document.BusinessDocument.Layout;
import com.stockflow.common.document.BusinessDocument.Paragraph;
import com.stockflow.common.document.BusinessDocument.Signatures;
import com.stockflow.common.document.BusinessDocument.Signer;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The "signed" stamp drawn in a marked signature room: only in the rooms asked for, the name under a stamped room
 * taken away and every other one kept, the marks themselves invisible, and nothing stamped on a paper without them.
 */
class SignatureStampsTest {

    private static final DocumentFonts FONTS = new DocumentFonts();
    private final SignatureStamps stamps = new SignatureStamps(FONTS);

    private static final SignatureStamps.Stamp SELLER = new SignatureStamps.Stamp("ĐÃ KÝ",
            List.of(new SignatureStamps.Line("Ký bởi:", "Nguyễn Văn An"),
                    new SignatureStamps.Line("Ký ngày:", "04/12/2026 15:42")));
    private static final SignatureStamps.Stamp BUYER = new SignatureStamps.Stamp("ĐÃ KÝ BẰNG OTP",
            List.of(new SignatureStamps.Line("Ký bởi:", "Trần Thị Bình"),
                    new SignatureStamps.Line("Ký ngày:", "03/12/2026 09:15"),
                    new SignatureStamps.Line("Mã gửi tới:", "b•••@minhphat.vn")));

    private static byte[] paper(boolean marked) {
        Signatures signatures = new Signatures(null, List.of(
                new Signer("ĐẠI DIỆN BÊN A", "GIÁM ĐỐC", "(Ký, ghi rõ họ tên, đóng dấu)", "Lê Hữu Phước"),
                new Signer("ĐẠI DIỆN BÊN B", "GIÁM ĐỐC", "(Ký, ghi rõ họ tên, đóng dấu)", "Đỗ Thị Quỳnh")));
        List<Block> blocks = List.of(Paragraph.of("Điều 12. Hợp đồng có hiệu lực kể từ ngày ký."),
                marked ? signatures.markedForStamps("(Ký, ghi rõ họ tên, đóng dấu)") : signatures);
        return BusinessDocument.draw(FONTS, Layout.official("Số: 1", null, "Trang %d/%d", null), "t", blocks);
    }

    private static String text(byte[] pdf) throws IOException {
        try (PDDocument document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }

    @Test
    @DisplayName("the marks are invisible: a marked paper reads and looks exactly as an unmarked one")
    void marksAreInvisible() throws IOException {
        byte[] marked = paper(true);
        byte[] plain = paper(false);
        assertThat(text(marked)).isEqualTo(text(plain));
        try (PDDocument a = Loader.loadPDF(marked); PDDocument b = Loader.loadPDF(plain)) {
            BufferedImage left = new PDFRenderer(a).renderImageWithDPI(0, 50);
            BufferedImage right = new PDFRenderer(b).renderImageWithDPI(0, 50);
            for (int x = 0; x < left.getWidth(); x++) {
                for (int y = 0; y < left.getHeight(); y++) {
                    assertThat(left.getRGB(x, y)).isEqualTo(right.getRGB(x, y));
                }
            }
        }
    }

    @Test
    @DisplayName("a stamp only in the room asked for; its caption and name are taken away, the other block's stay")
    void onlyTheSignedPartyIsStamped() throws IOException {
        byte[] paper = paper(true);
        byte[] stamped = stamps.stamp(paper, Map.of(1, BUYER)).orElseThrow();

        String text = text(stamped);
        assertThat(text).contains("ĐÃ KÝ BẰNG OTP", "Ký bởi: Trần Thị Bình", "Ký ngày: 03/12/2026 09:15",
                "Mã gửi tới: b•••@minhphat.vn", "ĐẠI DIỆN BÊN B", "ĐẠI DIỆN BÊN A", "Lê Hữu Phước")
                .as("the buyer's printed name went: the stamp names who signed").doesNotContain("Đỗ Thị Quỳnh")
                .doesNotContain("Nguyễn Văn An");
        assertThat(text.split("ĐÃ KÝ", -1)).as("one stamp").hasSize(2);
        assertThat(text.split(java.util.regex.Pattern.quote("(Ký, ghi rõ họ tên, đóng dấu)"), -1))
                .as("the caption stays over the unsigned room only").hasSize(2);
        assertThat(text(paper)).as("the paper it was made from is untouched").contains("Đỗ Thị Quỳnh")
                .doesNotContain("ĐÃ KÝ");
    }

    @Test
    @DisplayName("both parties stamped: both captions and names taken away")
    void bothStamped() throws IOException {
        byte[] stamped = stamps.stamp(paper(true), Map.of(0, SELLER, 1, BUYER)).orElseThrow();
        String text = text(stamped);
        assertThat(text).contains("ĐÃ KÝ", "Ký bởi: Nguyễn Văn An", "ĐÃ KÝ BẰNG OTP", "Ký bởi: Trần Thị Bình",
                "ĐẠI DIỆN BÊN A", "ĐẠI DIỆN BÊN B", "GIÁM ĐỐC")
                .doesNotContain("Lê Hữu Phước", "Đỗ Thị Quỳnh", "(Ký, ghi rõ họ tên, đóng dấu)");
        assertThat(FONTS.canDraw('•')).as("the mask is drawn as dots, not question marks").isTrue();
    }

    @Test
    @DisplayName("a caption naming the authorization the signer signs under states a fact: a stamp leaves it")
    void anAuthorizationCaptionStays() throws IOException {
        String authorized = "(Theo giấy uỷ quyền số 01/2026/UQ; ký, ghi rõ họ tên, đóng dấu)";
        Signatures signatures = new Signatures(null, List.of(
                new Signer("ĐẠI DIỆN BÊN A", "PHÓ GIÁM ĐỐC", authorized, "Lê Hữu Phước"),
                new Signer("ĐẠI DIỆN BÊN B", "GIÁM ĐỐC", "(Ký, ghi rõ họ tên, đóng dấu)", "Đỗ Thị Quỳnh")))
                .markedForStamps("(Ký, ghi rõ họ tên, đóng dấu)");
        byte[] paper = BusinessDocument.draw(FONTS, Layout.official("Số: 1", null, "Trang %d/%d", null), "t",
                List.of(Paragraph.of("Điều 12."), signatures));

        String text = text(stamps.stamp(paper, Map.of(0, SELLER, 1, BUYER)).orElseThrow());
        assertThat(text).contains("Theo giấy uỷ quyền số 01/2026/UQ").doesNotContain("Lê Hữu Phước", "Đỗ Thị Quỳnh",
                "(Ký, ghi rõ họ tên, đóng dấu)");
    }

    @Test
    @DisplayName("nothing to stamp on a paper drawn without marks, nor when no stamp is asked for")
    void unmarkedPaper() {
        assertThat(stamps.stamp(paper(false), Map.of(0, SELLER))).isEmpty();
        assertThat(stamps.stamp(paper(true), Map.of())).isEmpty();
        assertThat(stamps.stamp(paper(true), Map.of(5, SELLER))).as("no such block").isEmpty();
    }
}
