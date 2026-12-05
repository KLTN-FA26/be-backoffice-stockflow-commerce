package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentSamples;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The phiếu xuất kho in the Ministry of Finance's form (Mẫu số 02 - VT, Thông tư 99/2025/TT-BTC): the unit and the form's
 * number at the head, the date under the title, the number and accounts, who receives and for which department, why, from
 * which warehouse, the columns lettered A to D and numbered 1 to 4 with the quantity asked and issued side by side, the
 * row of totals with its crosses, the total in words left blank, and the form's five signatures - the director's too,
 * which the goods receipt voucher (01 - VT) has not.
 */
class IssueVoucherDocumentTest {

    private final IssueVoucherDocument document = new IssueVoucherDocument(new DocumentFonts(),
            DocumentSamples.seller());

    private static IssueVoucherDocument.Facts facts(List<IssueVoucherDocument.Line> lines) {
        return new IssueVoucherDocument.Facts("LD-20261204-0001/SO-20261203-000007", LocalDate.of(2026, 12, 4),
                "Lê Văn Tài", "Xe tải Nhanh - 51C-123.45",
                "Xuất bán theo đơn hàng SO-20261203-000007, hợp đồng số 012/2026/HĐMB-APK-MLC, đợt giao 2",
                "Kho Hồ Chí Minh", "Lô C12, Đường số 3, Phường Tân Tạo, Thành phố Hồ Chí Minh", lines,
                List.of("Biên bản giao nhận SO-20261203-000007-S1", "Biên bản bàn giao LD-20261204-0001"),
                "Phạm Thị Kho", 25, new java.math.BigDecimal("312.5"));
    }

    private static List<IssueVoucherDocument.Line> lines() {
        return List.of(
                new IssueVoucherDocument.Line("Ly giấy 12oz in logo Mộc Lam", "LY12-MLC-01", "Cái", 1_000,
                        List.of("Quy cách: 50 cái/thùng × 20 thùng; lô LOT-1, LOT-2")),
                new IssueVoucherDocument.Line("Ly giấy 16oz hai lớp in logo Mộc Lam", "LY16-MLC-02", "Cái", 500,
                        List.of("Quy cách: 100 cái/thùng × 5 thùng")));
    }

    @Test
    @DisplayName("the voucher keeps the ministry's form: unit and Mẫu số 02 - VT, date, <load>/<order> number, the "
            + "receiver and department, the reason with contract and batch, the warehouse, columns A-D and 1-4, "
            + "quantities asked = issued, crosses in the row of totals, five signatures")
    void theForm() throws IOException {
        byte[] pdf = DocumentSamples.keep("issue-voucher-02vt-sample", document.render(facts(lines())));

        assertThat(DocumentSamples.pages(pdf)).isEqualTo(1);
        assertThat(DocumentSamples.within(pdf, 20, 15)).as("inside the margins").isTrue();
        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("Đơn vị: CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT", "Mẫu số: 02 - VT",
                "(Kèm theo Thông tư số 99/2025/TT-BTC ngày 27 tháng 10 năm 2025 của Bộ trưởng Bộ Tài chính)",
                "PHIẾU XUẤT KHO", "Ngày 04 tháng 12 năm 2026", "Số: LD-20261204-0001/SO-20261203-000007", "Nợ:", "Có:",
                "Họ và tên người nhận hàng: Lê Văn Tài", "Địa chỉ (bộ phận): Xe tải Nhanh - 51C-123.45",
                "Lý do xuất kho: Xuất bán theo đơn hàng SO-20261203-000007, hợp đồng số 012/2026/HĐMB-APK-MLC, "
                        + "đợt giao 2",
                "Xuất tại kho (ngăn lô): Kho Hồ Chí Minh", "Địa điểm: Lô C12",
                "Mã số", "Đơn vị tính", "Số lượng yêu cầu", "Số lượng thực xuất", "Đơn giá", "Thành tiền",
                "A", "B", "C", "D", "1", "2", "3", "4", "Ly giấy 12oz in logo Mộc Lam",
                "Quy cách: 50 cái/thùng × 20 thùng; lô LOT-1, LOT-2",
                "LY12-MLC-01", "Cái", "1.000", "1.000", "Ly giấy 16oz hai lớp", "Quy cách: 100 cái/thùng × 5 thùng",
                "LY16-MLC-02", "500", "500",
                "Cộng", "x", "Tổng số tiền (viết bằng chữ):", "Tổng số thùng: 25 thùng; khối lượng cả bì 312,5 kg",
                "Số chứng từ gốc kèm theo:",
                "Biên bản giao nhận SO-20261203-000007-S1", "Biên bản bàn giao LD-20261204-0001",
                "Ngày 04 tháng 12 năm 2026", "Người lập phiếu", "(Ký, họ tên)", "Phạm Thị Kho", "Người nhận hàng",
                "Lê Văn Tài", "Thủ kho", "Kế toán trưởng", "(Hoặc bộ phận có nhu cầu nhập)", "Giám đốc");
        assertThat(text).as("no price and no total: the warehouse states quantities").doesNotContain("Một triệu", "?");
    }

    @Test
    @DisplayName("what is not known yet is a line to write on, never left out: no driver named, no carrier, a long "
            + "voucher runs over pages with its signatures whole")
    void blanksAndPages() throws IOException {
        List<IssueVoucherDocument.Line> many = new ArrayList<>(lines());
        for (int i = 0; i < 40; i++) {
            many.add(new IssueVoucherDocument.Line("Túi giấy kraft có quai in logo - mẫu " + (i + 1),
                    "TUI-MLC-%02d".formatted(i + 1), "Cái", 200, List.of("2 thùng")));
        }
        var f = facts(many);
        byte[] pdf = document.render(new IssueVoucherDocument.Facts(f.number(), f.dated(), null, "", f.reason(),
                f.warehouseName(), null, many, f.attachments(), null));

        assertThat(DocumentSamples.pages(pdf)).isGreaterThan(1);
        String text = DocumentSamples.text(pdf);
        assertThat(text).contains("Họ và tên người nhận hàng: ....", "Giám đốc", "Thủ kho", "TUI-MLC-40");
    }

    private static List<IssueVoucherDocument.Line> pricedLines() {
        return List.of(
                new IssueVoucherDocument.Line("Ly giấy 12oz in logo Mộc Lam", "LY12-MLC-01", "Cái", 400,
                        List.of("Quy cách: 50 cái/thùng × 8 thùng"), new java.math.BigDecimal("1250.0000")),
                new IssueVoucherDocument.Line("Ly giấy 16oz hai lớp in logo Mộc Lam", "LY16-MLC-02", "Cái", 500,
                        List.of("Quy cách: 100 cái/thùng × 5 thùng"), new java.math.BigDecimal("2000")));
    }

    @Test
    @DisplayName("with prices: the unit price column is the contract's price before VAT, the amount is the units issued on "
            + "this voucher times it (400 of an order of 1.000 here), the Cộng row adds up, the words close it")
    void priced() throws IOException {
        byte[] pdf = DocumentSamples.keep("issue-voucher-02vt-priced-sample", document.render(facts(pricedLines())));

        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("Đơn giá bán (theo HĐ, chưa VAT)", "Thành tiền",
                "LY12-MLC-01", "400", "400", "1.250", "500.000", "LY16-MLC-02", "500", "500", "2.000", "1.000.000",
                "Cộng", "x", "1.500.000", "Tổng số tiền (viết bằng chữ):", "Một triệu năm trăm nghìn đồng chẵn.");
        assertThat(text).as("not the order's whole quantity").doesNotContain("1.250.000");
    }

    @Test
    @DisplayName("receiver and department are two fields on two lines, each with its label")
    void receiverAndDepartmentApart() throws IOException {
        String text = DocumentSamples.text(document.render(facts(lines())));
        assertThat(text).doesNotContain("Lê Văn Tài    Địa chỉ").doesNotContain("Lê Văn Tài Địa chỉ");
        assertThat(text).containsSubsequence("Họ và tên người nhận hàng: Lê Văn Tài", "Địa chỉ (bộ phận): Xe tải");
    }

    @Test
    @DisplayName("one line without a price (not permitted, or two prices for the SKU) leaves the total and the words blank")
    void partlyPriced() throws IOException {
        List<IssueVoucherDocument.Line> mixed = List.of(pricedLines().get(0), lines().get(1));
        String text = DocumentSamples.text(document.render(facts(mixed)));
        assertThat(text).contains("500.000").doesNotContain("đồng chẵn");
    }

    @Test
    @DisplayName("column B names the packing in normal text under the bold name - 'Quy cách: 1.000 cái/thùng × 12 thùng; "
            + "lô ...' - at the table's own size, not as a smaller grey footnote; the line under the table counts the "
            + "cartons and their gross weight")
    void thePackingIsNormalText() throws IOException {
        byte[] pdf = DocumentSamples.keep("issue-voucher-02vt-packing", document.render(facts(lines())));

        float[] sizes = {0, 0};
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            new org.apache.pdfbox.text.PDFTextStripper() {
                @Override
                protected void writeString(String text, List<org.apache.pdfbox.text.TextPosition> positions) {
                    if (text.startsWith("Quy cách: 50 cái/thùng")) {
                        sizes[0] = positions.getFirst().getFontSizeInPt();
                    }
                    if (text.startsWith("LY12-MLC-01")) {
                        sizes[1] = positions.getFirst().getFontSizeInPt();
                    }
                }
            }.getText(doc);
        }
        assertThat(sizes[0]).as("the packing line is found").isPositive();
        assertThat(sizes[0]).as("the same size as the code in column C").isEqualTo(sizes[1]);
        assertThat(DocumentSamples.text(pdf)).containsSubsequence("Tổng số tiền (viết bằng chữ):",
                "Tổng số thùng: 25 thùng; khối lượng cả bì 312,5 kg", "Số chứng từ gốc kèm theo:");
    }

    @Test
    @DisplayName("without a known weight the line under the table counts the cartons only; with no carton counted it is "
            + "not printed")
    void theCartonLine() throws IOException {
        var f = facts(lines());
        String noWeight = DocumentSamples.text(document.render(new IssueVoucherDocument.Facts(f.number(), f.dated(),
                f.receiver(), f.department(), f.reason(), f.warehouseName(), f.warehouseAddress(), f.lines(),
                f.attachments(), f.preparedBy(), 25, null)));
        assertThat(noWeight).contains("Tổng số thùng: 25 thùng").doesNotContain("khối lượng cả bì");
        String none = DocumentSamples.text(document.render(new IssueVoucherDocument.Facts(f.number(), f.dated(),
                f.receiver(), f.department(), f.reason(), f.warehouseName(), f.warehouseAddress(), f.lines(),
                f.attachments(), f.preparedBy())));
        assertThat(none).doesNotContain("Tổng số thùng");
    }

    @Test
    @DisplayName("WF04 sample: an order of three SKUs in 26 cartons - the packing under each name, the amounts, the total "
            + "and its words, then 'Tổng số thùng: 26 thùng; khối lượng cả bì 246,4 kg'; nothing over a neighbour")
    void theWf04Sample() throws IOException {
        byte[] pdf = DocumentSamples.keep("issue-voucher-02vt-wf04-sample",
                document.render(DispatchDocumentFixture.voucher(true)));

        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("Hộp giấy quà tặng 20×20×8 cm in logo Mộc An",
                "Quy cách: 50 cái/thùng × 6 thùng; lô PRD-20261128-0004", "300", "300", "6.800", "2.040.000",
                "Ly giấy 12oz in logo Mộc An", "Quy cách: 1.000 cái/thùng × 12 thùng; lô PRD-20261128-0004", "12.000",
                "12.000", "1.150", "13.800.000", "Nắp cầu PET phi 90 in logo Mộc An",
                "Quy cách: 500 cái/thùng × 8 thùng", "4.000", "4.000", "420", "1.680.000", "Cộng", "17.520.000",
                "Tổng số tiền (viết bằng chữ): Mười bảy triệu năm trăm hai mươi nghìn đồng chẵn.",
                "Tổng số thùng: 26 thùng; khối lượng cả bì 246,4 kg", "Số chứng từ gốc kèm theo:");
        assertThat(DocumentSamples.pages(pdf)).isEqualTo(1);
        assertThat(DocumentSamples.overlaps(pdf)).isEmpty();
    }
}
