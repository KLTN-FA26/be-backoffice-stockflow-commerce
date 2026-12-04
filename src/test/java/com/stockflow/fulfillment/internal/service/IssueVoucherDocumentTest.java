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
                "Phạm Thị Kho");
    }

    private static List<IssueVoucherDocument.Line> lines() {
        return List.of(
                new IssueVoucherDocument.Line("Ly giấy 12oz in logo Mộc Lam", "LY12-MLC-01", "Cái", 1_000,
                        List.of("20 thùng; lô LOT-1, LOT-2")),
                new IssueVoucherDocument.Line("Ly giấy 16oz hai lớp in logo Mộc Lam", "LY16-MLC-02", "Cái", 500,
                        List.of("5 thùng")));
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
                "A", "B", "C", "D", "1", "2", "3", "4", "Ly giấy 12oz in logo Mộc Lam", "20 thùng; lô LOT-1, LOT-2",
                "LY12-MLC-01", "Cái", "1.000", "1.000", "Ly giấy 16oz hai lớp", "LY16-MLC-02", "500", "500",
                "Cộng", "x", "Tổng số tiền (viết bằng chữ):", "Số chứng từ gốc kèm theo:",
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
}
