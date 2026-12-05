package com.stockflow.order.internal.service;

import com.stockflow.common.document.BusinessDocument;
import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.document.SignatureStamps;
import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.domain.ContractSignatures.Method;
import com.stockflow.order.internal.domain.ContractSignatures.Party;
import com.stockflow.order.internal.domain.ContractSignatures.Signature;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 4B-4: the contract drawn as a PDF, in the form of a Vietnamese contract for the sale of goods - the nation's head,
 * the legal bases, both parties, the numbered clauses with their tables, the two signature blocks - every word inside
 * the margins of Nghị định 30 however long the parties' legal names are.
 */
class SalesContractDocumentTest {

    private static final ContractProperties TERMS = new ContractProperties(2, 5, 6, 8);

    private final SalesContractDocument document = new SalesContractDocument(new DocumentFonts(), TERMS, 7);

    private static SalesContractDocument.Facts facts() {
        return facts(new BigDecimal("2750000"), "DRAFT", true, 14, SalesDocumentSamples.LONG_BUYER);
    }

    private static final List<SalesContracts.InstallmentView> PAID_BEFORE = List.of(
            new SalesContracts.InstallmentView(1, "Đặt cọc khi ký hợp đồng", "ON_SIGNING",
                    new BigDecimal("30"), new BigDecimal("825000"), 3, null),
            new SalesContracts.InstallmentView(2, "Thanh toán trước khi giao", "BEFORE_DELIVERY", null,
                    new BigDecimal("1925000"), null, 1));

    private static SalesContractDocument.Facts facts(BigDecimal total, String status, boolean issued,
                                                     Integer returnWindowDays, SalesContracts.Party buyer) {
        return facts(total, status, issued, returnWindowDays, buyer, PAID_BEFORE);
    }

    private static SalesContractDocument.Facts facts(BigDecimal total, String status, boolean issued,
                                                     Integer returnWindowDays, SalesContracts.Party buyer,
                                                     List<SalesContracts.InstallmentView> plan) {
        return facts(total, status, issued, returnWindowDays, buyer, plan, false);
    }

    /** {@code shippingFee}: the order has a SHIPPING_FEE line beside its plate fee (CT1's freight point). */
    private static SalesContractDocument.Facts facts(BigDecimal total, String status, boolean issued,
                                                     Integer returnWindowDays, SalesContracts.Party buyer,
                                                     List<SalesContracts.InstallmentView> plan, boolean shippingFee) {
        OrderLine cups = Order.line(UUID.randomUUID(), new Sku("LY12-ACME-01"), 1000, Money.vnd(2_000), null)
                .withCartons(UUID.randomUUID(), 20, 50).withTax(BigDecimal.TEN);
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 9), 1), UUID.randomUUID(), UUID.randomUUID(),
                List.of(cups), Instant.now());
        List<OrderFee> fees = new java.util.ArrayList<>(List.of(OrderFee.of(UUID.randomUUID(), FeeKind.PLATE_FEE,
                new Sku("LY12-ACME-01"), Money.vnd(500_000), BigDecimal.TEN)));
        if (shippingFee) {
            fees.add(OrderFee.of(UUID.randomUUID(), FeeKind.SHIPPING_FEE, null, Money.vnd(300_000), BigDecimal.TEN));
        }
        order.attachFees(fees);
        SalesContracts.ContractView view = new SalesContracts.ContractView(UUID.randomUUID(), "HD-20261109-000001-1",
                order.id().value(), order.orderNumber().value(), status, SalesDocumentSamples.SELLER, buyer, 2,
                new SalesContracts.Totals(new BigDecimal("2500000"), new BigDecimal("250000"), total, "VND"),
                List.of(new SalesContracts.BatchView(1, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3),
                        new BigDecimal("2200000"), List.of(new SalesContracts.BatchLineView(cups.id(), "LY12-ACME-01",
                        20, 1000)))),
                plan, null, null, null, null, null, null, null, null, null, null, 0, null, returnWindowDays);
        return new SalesContractDocument.Facts(view, order, LocalDate.of(2026, 11, 9),
                SalesDocumentSamples.letterhead(), SalesDocumentSamples.NAMES, issued);
    }

    @Test
    @DisplayName("the copy sent reads as a contract: head, bases, parties, twelve clauses with the goods, delivery and "
            + "payment tables, signature blocks - every glyph inside the margins of Nghị định 30")
    void everyWordOnThePage() throws IOException {
        byte[] pdf = SalesDocumentSamples.keep("contract-long-buyer-name", document.render(facts()));

        float[] extent = SalesDocumentSamples.extent(pdf);
        assertThat(extent[0]).as("left margin, 30 mm").isGreaterThanOrEqualTo(BusinessDocument.mm(30) - 0.5f);
        assertThat(extent[1]).as("right margin, 15 mm")
                .isLessThanOrEqualTo(PDRectangle.A4.getWidth() - BusinessDocument.mm(15) + 0.5f);
        String text = SalesDocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("CỘNG HÒA XÃ HỘI CHỦ NGHĨA VIỆT NAM", "Độc lập - Tự do - Hạnh phúc",
                "HỢP ĐỒNG MUA BÁN HÀNG HÓA", "Số: HD-20261109-000001-1",
                "Căn cứ Bộ luật Dân sự số 91/2015/QH13", "Căn cứ Luật Thương mại số 36/2005/QH11",
                "Căn cứ Đơn đặt hàng số SO-20261109-000001 của Bên B;",
                "Hôm nay, ngày 09 tháng 11 năm 2026, tại Thành phố Hồ Chí Minh, chúng tôi gồm:",
                "BÊN BÁN (BÊN A): CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT", "Mã số thuế", "0312345678",
                "(028) 3765 0000", "0071001234567 tại Ngân hàng TMCP Ngoại thương Việt Nam (Vietcombank) - Chi nhánh "
                        + "Bình Tây", "Ông/Bà Trần Quốc An - Chức vụ: Giám đốc",
                "BÊN MUA (BÊN B): CÔNG TY TRÁCH NHIỆM HỮU HẠN", "MIỀN NAM VIỆT NAM", "Trần Văn Bình",
                "ĐIỀU 1. HÀNG HÓA, SỐ LƯỢNG VÀ GIÁ CẢ", "Ly giấy 12oz in theo thiết kế",
                "Đóng gói: 20 thùng x 50 cái/thùng", "Phí khuôn, bản in",
                "ĐIỀU 2. CHẤT LƯỢNG, QUY CÁCH VÀ MẪU IN", "in mẫu miễn phí 2 lần", "±5%",
                "ĐIỀU 3. BAO BÌ, ĐÓNG GÓI", "ĐIỀU 4. GIAO NHẬN HÀNG HÓA", "Từ 01/12/2026 đến 03/12/2026",
                "LY12-ACME-01: 20 thùng (1.000 cái)", "2.200.000", "ĐIỀU 5. THANH TOÁN",
                "Đặt cọc khi ký hợp đồng", "Trong vòng 3 ngày kể từ ngày ký Hợp đồng", "30%", "825.000",
                "Thanh toán trước khi giao", "(đợt giao 1)", "1.925.000", "ĐIỀU 6. HÓA ĐƠN",
                "Nghị định số 254/2026/NĐ-CP", "ĐIỀU 7. KHIẾU NẠI, ĐỔI TRẢ VÀ BẢO HÀNH", "trong thời hạn 14 ngày",
                "trong thời hạn 6 tháng", "ĐIỀU 8. QUYỀN VÀ NGHĨA VỤ CỦA CÁC BÊN",
                "ĐIỀU 9. PHẠT VI PHẠM VÀ BỒI THƯỜNG THIỆT HẠI", "chịu phạt 8% giá trị phần nghĩa vụ hợp đồng bị vi phạm",
                "Điều 306 Luật Thương mại", "ĐIỀU 10. BẤT KHẢ KHÁNG", "ĐIỀU 11. GIẢI QUYẾT TRANH CHẤP",
                "ĐIỀU 12. HIỆU LỰC HỢP ĐỒNG", "lập thành 02 bản", "ĐẠI DIỆN BÊN A", "GIÁM ĐỐC",
                "(Ký, ghi rõ họ tên, đóng dấu)", "Trần Quốc An", "ĐẠI DIỆN BÊN B", "TỔNG GIÁM ĐỐC",
                "(Ký, ghi rõ họ tên, đóng dấu)", "Trần Văn Bình");
        assertThat(text).contains("Số: HD-20261109-000001-1", "Trang 1/").doesNotContain("VND", "null");
        // The copy the customer signs is drawn while the contract is still DRAFT: it must not say so.
        assertThat(SalesDocumentSamples.watermarkedPages(pdf)).isZero();
    }

    @Test
    @DisplayName("the total in words follows the total; a total not in whole dong leaves out the words, not the PDF")
    void totalInWords() throws IOException {
        String whole = SalesDocumentSamples.text(document.render(facts()));
        // F4: a carton line is priced by the carton, the price of a piece beside it.
        assertThat(whole).containsPattern("≈ [0-9.]+ đ/cái").containsSubsequence("Ly giấy 12oz in theo thiết kế",
                "Thùng", "20");
        assertThat(whole).containsSubsequence("Tổng giá trị Hợp đồng (đã gồm thuế GTGT) 2.750.000",
                "Tổng giá trị Hợp đồng bằng chữ: Hai triệu bảy trăm năm mươi nghìn đồng.", "ĐIỀU 2.");

        String fraction = SalesDocumentSamples.text(document.render(facts(new BigDecimal("2750000.5"), "SENT", true,
                14, SalesDocumentSamples.BUYER)));
        assertThat(fraction).contains("Tổng giá trị Hợp đồng (đã gồm thuế GTGT)").doesNotContain("bằng chữ");
    }

    @Test
    @DisplayName("a draft previewed and a cancelled contract carry their watermark on every page; a sent one none")
    void watermark() throws IOException {
        byte[] draft = SalesDocumentSamples.keep("contract-draft-preview",
                document.render(facts(new BigDecimal("2750000"), "DRAFT", false, 14, SalesDocumentSamples.BUYER)));
        assertThat(SalesDocumentSamples.compact(draft)).contains("BẢNNHÁP");
        assertThat(SalesDocumentSamples.watermarkedPages(draft)).isEqualTo(SalesDocumentSamples.pages(draft));

        assertThat(SalesDocumentSamples.compact(document.render(facts(new BigDecimal("2750000"), "CANCELLED", false,
                14, SalesDocumentSamples.BUYER)))).contains("ĐÃHỦY").doesNotContain("BẢNNHÁP");
        assertThat(SalesDocumentSamples.watermarkedPages(document.render(facts(new BigDecimal("2750000"), "SIGNED",
                false, 14, SalesDocumentSamples.BUYER)))).isZero();
    }

    @Test
    @DisplayName("a clause whose fact is absent is left out and the rest renumbered: no agreed complaint period prints "
            + "the configured one returns apply, no tolerance and no warranty configured print none")
    void clausesFollowTheFacts() throws IOException {
        // MIG-2: a contract without its own period is held to the configured one, so that is the number printed.
        String unset = SalesDocumentSamples.text(document.render(facts(new BigDecimal("2750000"), "SENT", true,
                null, SalesDocumentSamples.BUYER)));
        assertThat(unset).contains("trong thời hạn 7 ngày kể từ ngày giao đợt đó")
                .doesNotContain("trong thời hạn 14 ngày", "Điều 318 Luật Thương mại", "ba tháng");

        SalesContractDocument plain = new SalesContractDocument(new DocumentFonts(), new ContractProperties(2, 0, 0, 0),
                7);
        String text = SalesDocumentSamples.text(plain.render(facts()));
        assertThat(text).doesNotContain("±", "bảo hành chất lượng in", "chịu phạt")
                // 2.3 is now the colour point, not a gap where the tolerance was; clause 9 starts at damages.
                .containsSubsequence("2.2.", "2.3. Màu sắc in theo mẫu in đã duyệt", "2.4.", "ĐIỀU 3.")
                .containsSubsequence("ĐIỀU 9.", "9.1. Ngoài tiền phạt", "9.2.", "ĐIỀU 10.");
    }

    @Test
    @DisplayName("the paper says what the system does: a cancellation refunds in full until the run is printed, the "
            + "tax difference is settled by the invoice, and only a plan paid partly after delivery prints the credit "
            + "condition a refused limit cancels the contract on")
    void paymentTermsFollowTheSystem() throws IOException {
        String paidBefore = SalesDocumentSamples.text(document.render(facts()));
        assertThat(paidBefore)
                .containsSubsequence("ĐIỀU 5. THANH TOÁN", "khoản thanh toán trước, không phải tiền đặt cọc",
                        "hoàn lại toàn bộ số tiền đã nhận, không tính phí", "chỉ được huỷ khi Bên A đồng ý",
                        "không vượt quá giá trị Hợp đồng", "ĐIỀU 6.")
                .contains("phần chênh lệch tiền thuế được thanh toán thêm hoặc hoàn lại theo hóa đơn")
                .doesNotContain("hạn mức công nợ");

        String onCredit = SalesDocumentSamples.text(document.render(facts(new BigDecimal("2750000"), "SENT", true, 14,
                SalesDocumentSamples.BUYER, List.of(
                        new SalesContracts.InstallmentView(1, "Thanh toán khi ký", "ON_SIGNING", new BigDecimal("30"),
                                new BigDecimal("825000"), 3, null),
                        new SalesContracts.InstallmentView(2, "Thanh toán sau giao", "AFTER_DELIVERY", null,
                                new BigDecimal("1925000"), 30, 1)))));
        assertThat(onCredit).containsSubsequence("ĐIỀU 5. THANH TOÁN", "khoản thanh toán trước",
                "Phần thanh toán sau giao hàng có hiệu lực khi Bên A xác nhận hạn mức công nợ của Bên B",
                "Hợp đồng bị huỷ bỏ và Bên A hoàn lại toàn bộ số tiền đã nhận", "ĐIỀU 6.");
    }

    /** The same contract with what Sales agreed beyond the standard terms. */
    private static SalesContractDocument.Facts withAgreement(String specialTerms, Integer penalty, Integer tolerance,
                                                             Integer warranty, SalesContracts.SellerSigner seller,
                                                             SalesContracts.BuyerSigner buyer) {
        SalesContractDocument.Facts base = facts();
        SalesContracts.ContractView v = base.contract();
        SalesContracts.ContractView view = new SalesContracts.ContractView(v.id(), v.contractNumber(), v.orderId(),
                v.orderNumber(), v.status(), v.seller(), v.buyer(), v.freeSampleRounds(), v.totals(),
                v.deliverySchedule(), v.paymentPlan(), v.sentAt(), v.sentBy(), v.signedOn(), v.signedFileName(),
                v.signedAt(), v.signedBy(), v.cancelledAt(), v.cancelledBy(), v.cancellationReason(),
                v.completedAt(), v.version(), v.creditWarning(), v.returnWindowDays(), v.appendixAvailable(),
                v.creditReview(), v.latestCreditReview(), 1, null, false, specialTerms, penalty, tolerance, warranty,
                seller, buyer, null, false, "NONE", null, null, false, false, null, null, null);
        return new SalesContractDocument.Facts(view, base.order(), base.dated(), base.head(), base.names(),
                base.issued());
    }

    @Test
    @DisplayName("the contract's own terms replace the configured ones; special terms are a clause of their own before "
            + "the validity clause, one numbered point for each paragraph; the electronic-signing clause is quoted")
    void agreementIsPrinted() throws IOException {
        byte[] pdf = SalesDocumentSamples.keep("contract-with-agreement", document.render(withAgreement(
                "Bên A thay thế miễn phí thùng hàng bị hỏng khi vận chuyển trong 30 ngày.\n\nBên B được hoãn thanh "
                        + "toán đợt cuối tối đa 7 ngày một lần trong hợp đồng.", 3, 10, 12,
                new SalesContracts.SellerSigner("Lê Thị Cẩm", "Phó giám đốc", "12/UQ-2026"),
                new SalesContracts.BuyerSigner("Đỗ Văn Dũng", "Chủ doanh nghiệp"))));
        String text = SalesDocumentSamples.text(pdf);

        assertThat(text).containsSubsequence("ĐIỀU 2. CHẤT LƯỢNG", "±10%", "ĐIỀU 7. KHIẾU NẠI",
                        "trong thời hạn 12 tháng", "ĐIỀU 9. PHẠT VI PHẠM", "chịu phạt 3% giá trị phần nghĩa vụ",
                        "ĐIỀU 12. THỎA THUẬN KHÁC", "12.1. Bên A thay thế miễn phí thùng hàng bị hỏng",
                        "12.2. Bên B được hoãn thanh toán đợt cuối", "ĐIỀU 13. HIỆU LỰC HỢP ĐỒNG", "lập thành 02 bản",
                        "13.5.", "bằng phương tiện điện tử trên cổng khách hàng",
                        "chữ ký điện tử của mỗi Bên có giá trị như chữ ký trên văn bản giấy",
                        "ĐẠI DIỆN BÊN A", "PHÓ GIÁM ĐỐC", "(Theo giấy uỷ quyền số 12/UQ-2026; ký, ghi rõ họ tên, đóng dấu)",
                        "Lê Thị Cẩm", "ĐẠI DIỆN BÊN B", "CHỦ DOANH NGHIỆP", "Đỗ Văn Dũng")
                .doesNotContain("chịu phạt 8%", "±5%", "trong thời hạn 6 tháng");
    }

    @Test
    @DisplayName("without special terms there is no such clause and the validity clause is still the twelfth; the signers "
            + "default to the legal representatives; the electronic-signing clause is always there")
    void noAgreementNoClause() throws IOException {
        String text = SalesDocumentSamples.text(document.render(facts()));
        assertThat(text).doesNotContain("THỎA THUẬN KHÁC", "uỷ quyền số")
                .containsSubsequence("ĐIỀU 11. GIẢI QUYẾT TRANH CHẤP", "ĐIỀU 12. HIỆU LỰC HỢP ĐỒNG",
                        "bằng phương tiện điện tử trên cổng khách hàng", "Trần Quốc An", "Trần Văn Bình");
        // Standard terms written down are the same paper as none.
        String written = SalesDocumentSamples.text(document.render(withAgreement(null, 8, 5, 6, null, null)));
        assertThat(written).contains("chịu phạt 8% giá trị phần nghĩa vụ", "±5%", "trong thời hạn 6 tháng")
                .doesNotContain("THỎA THUẬN KHÁC");
    }

    @Test
    @DisplayName("the penalty a contract prints cannot pass the 8% of Luật Thương mại Điều 301; the other terms have "
            + "their bounds too")
    void termsAreBounded() {
        assertThatThrownBy(() -> new ContractProperties(2, 5, 6, 9)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("penalty-percent").hasMessageContaining("301");
        assertThatThrownBy(() -> new ContractProperties(2, 11, 6, 8)).hasMessageContaining("quantity-tolerance");
        assertThatThrownBy(() -> new ContractProperties(2, 5, -1, 8)).hasMessageContaining("warranty-months");
        assertThat(new ContractProperties(2, 10, 0, 8).penaltyPercent()).isEqualTo(8);
    }

    @Test
    @DisplayName("a realistic contract: three products, two fees, three deliveries, three instalments - kept to be "
            + "looked at")
    void realisticSample() throws IOException {
        OrderLine cups12 = Order.line(UUID.randomUUID(), new Sku("LY12-MLC-01"), 100_000, Money.vnd(1_250), null)
                .withCartons(UUID.randomUUID(), 100, 1000).withTax(new BigDecimal("8"));
        OrderLine cups16 = Order.line(UUID.randomUUID(), new Sku("LY16-MLC-02"), 30_000, Money.vnd(2_150), null)
                .withCartons(UUID.randomUUID(), 60, 500).withTax(new BigDecimal("8"));
        OrderLine bags = Order.line(UUID.randomUUID(), new Sku("TUI-MLC-03"), 8_000, Money.vnd(4_800), null)
                .withCartons(UUID.randomUUID(), 40, 200).withTax(BigDecimal.TEN);
        OrderAddressSnapshot address = new OrderAddressSnapshot("Nguyễn Minh Khoa", "0909 123 456",
                "Kho trung tâm Mộc Lam, Số 45 Đường Hồng Hà", null, "26734", "Phường Tân Sơn Nhất", "79",
                "Thành phố Hồ Chí Minh", "VN", null);
        Order order = Order.customerDraft(OrderNumber.of(LocalDate.of(2026, 11, 23), 45), UUID.randomUUID(),
                UUID.randomUUID(), List.of(cups12, cups16, bags), Instant.now(), "Nguyễn Minh Khoa",
                "khoa@moclam.example", "0909123456", address, address);
        order.attachFees(List.of(
                OrderFee.of(UUID.randomUUID(), FeeKind.PLATE_FEE, new Sku("LY12-MLC-01"), Money.vnd(1_500_000),
                        new BigDecimal("8")),
                OrderFee.of(UUID.randomUUID(), FeeKind.SHIPPING_FEE, null, Money.vnd(800_000), new BigDecimal("8"))));
        // Goods 227,900,000 + fees 2,300,000 = 230,200,000; VAT 19,184,000; with tax 249,384,000.
        SalesContracts.ContractView view = new SalesContracts.ContractView(UUID.randomUUID(), "HD-20261123-000045-1",
                order.id().value(), order.orderNumber().value(), "SENT", SalesDocumentSamples.SELLER,
                SalesDocumentSamples.BUYER, 2,
                new SalesContracts.Totals(new BigDecimal("230200000"), new BigDecimal("19184000"),
                        new BigDecimal("249384000"), "VND"),
                List.of(new SalesContracts.BatchView(1, LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 17),
                                new BigDecimal("98820000"), List.of(
                                new SalesContracts.BatchLineView(cups12.id(), "LY12-MLC-01", 40, 40_000),
                                new SalesContracts.BatchLineView(cups16.id(), "LY16-MLC-02", 20, 10_000),
                                new SalesContracts.BatchLineView(bags.id(), "TUI-MLC-03", 20, 4_000))),
                        new SalesContracts.BatchView(2, LocalDate.of(2027, 1, 12), LocalDate.of(2027, 1, 12),
                                new BigDecimal("98820000"), List.of(
                                new SalesContracts.BatchLineView(cups12.id(), "LY12-MLC-01", 40, 40_000),
                                new SalesContracts.BatchLineView(cups16.id(), "LY16-MLC-02", 20, 10_000),
                                new SalesContracts.BatchLineView(bags.id(), "TUI-MLC-03", 20, 4_000))),
                        new SalesContracts.BatchView(3, null, null, new BigDecimal("49260000"), List.of(
                                new SalesContracts.BatchLineView(cups12.id(), "LY12-MLC-01", 20, 20_000),
                                new SalesContracts.BatchLineView(cups16.id(), "LY16-MLC-02", 20, 10_000)))),
                List.of(new SalesContracts.InstallmentView(1, "Đặt cọc khi ký hợp đồng", "ON_SIGNING",
                                new BigDecimal("30"), new BigDecimal("74815200"), 3, null),
                        new SalesContracts.InstallmentView(2, "Thanh toán trước đợt giao thứ nhất",
                                "BEFORE_DELIVERY", new BigDecimal("30"), new BigDecimal("74815200"), null, 1),
                        new SalesContracts.InstallmentView(3, "Thanh toán sau khi giao đủ hàng", "AFTER_DELIVERY",
                                new BigDecimal("40"), new BigDecimal("99753600"), 15, 3)),
                Instant.parse("2026-11-23T03:00:00Z"), UUID.randomUUID(), null, null, null, null, null, null, null,
                null, 2, null, 30);
        byte[] pdf = SalesDocumentSamples.keep("contract-sample", document.render(new SalesContractDocument.Facts(
                view, order, LocalDate.of(2026, 11, 23), SalesDocumentSamples.letterhead(),
                SalesDocumentSamples.NAMES, true)));

        String text = SalesDocumentSamples.text(pdf);
        assertThat(text).contains("Địa điểm giao hàng: Kho trung tâm Mộc Lam, Số 45 Đường Hồng Hà, Phường Tân Sơn "
                        + "Nhất, Thành phố Hồ Chí Minh. Người nhận hàng: Nguyễn Minh Khoa, điện thoại +84909123456.",
                "Hàng hóa được giao thành 3 đợt theo lịch sau:", "12/01/2027", "Hai Bên thống nhất sau",
                "Bên B thanh toán giá trị Hợp đồng cho Bên A thành 3 đợt như sau:",
                "Trong vòng 15 ngày kể từ ngày giao hàng (đợt giao 3)", "Tổng cộng 249.384.000",
                "Tổng giá trị Hợp đồng bằng chữ: Hai trăm bốn mươi chín triệu ba trăm tám mươi bốn nghìn đồng.");
        int pages = SalesDocumentSamples.pages(pdf);
        assertThat(text).contains("Trang " + pages + "/" + pages);
    }

    @Test
    @DisplayName("CT1: after the risk point, the freight point - always, with or without a shipping fee line (14 "
            + "BR-36: the three are always printed) - then the changes and the storage points; no clause outside "
            + "ĐIỀU 4 is renumbered")
    void theDeliveryClauseSaysWhatTheShippingFeeCoversAndHowChangesAreAgreed() throws IOException {
        String freight = "Phí vận chuyển nêu tại hợp đồng là trọn gói";
        String changes = "Bên B yêu cầu đổi địa điểm, lịch giao hoặc số đợt giao";
        String storage = "Bên A giữ hàng miễn phí đến hết cửa sổ giao của từng đợt";
        String withFee = SalesDocumentSamples.text(document.render(facts(new BigDecimal("2750000"), "SENT", true, 14,
                SalesDocumentSamples.BUYER, PAID_BEFORE, true))).replaceAll("\\s+", " ");
        int risk = riskPoint(withFee);
        assertThat(withFee).containsSubsequence("ĐIỀU 4. GIAO NHẬN HÀNG HÓA", "4." + risk + ". Quyền sở hữu",
                "4." + (risk + 1) + ". " + freight, "4." + (risk + 2) + ". " + changes,
                "4." + (risk + 3) + ". " + storage, "ĐIỀU 5. THANH TOÁN");

        // No shipping fee line (14 BR-20 allows free shipping): the freight point is printed all the same.
        String without = SalesDocumentSamples.text(document.render(facts())).replaceAll("\\s+", " ");
        assertThat(riskPoint(without)).as("the points before it do not move").isEqualTo(risk);
        assertThat(without).containsSubsequence("4." + risk + ". Quyền sở hữu", "4." + (risk + 1) + ". " + freight,
                "4." + (risk + 2) + ". " + changes, "4." + (risk + 3) + ". " + storage, "ĐIỀU 5. THANH TOÁN",
                "ĐIỀU 6.", "ĐIỀU 7.", "ĐIỀU 8.", "ĐIỀU 9.", "ĐIỀU 10.", "ĐIỀU 11.", "ĐIỀU 12.");
    }

    /** The number of clause 4's risk point, the last point before CT1's. */
    private static int riskPoint(String text) {
        java.util.regex.Matcher risk = java.util.regex.Pattern.compile("4\\.(\\d+)\\. Quyền sở hữu và rủi ro")
                .matcher(text);
        assertThat(risk.find()).as("clause 4 says when the risk passes").isTrue();
        return Integer.parseInt(risk.group(1));
    }

    @Test
    @DisplayName("redelivery spec R4: the failed-delivery point follows the storage point with the contract's own days, "
            + "and a contract without them prints no such point")
    void theFailedDeliveryPointCarriesTheContractsDays() throws IOException {
        SalesContractDocument.Facts base = facts();
        SalesContractDocument.Facts withClause = new SalesContractDocument.Facts(base.contract(), base.order(),
                base.dated(), base.head(), base.names(), base.issued(), 9);

        String printed = SalesDocumentSamples.text(document.render(withClause)).replaceAll("\\s+", " ");
        String without = SalesDocumentSamples.text(document.render(base)).replaceAll("\\s+", " ");

        assertThat(printed).containsSubsequence("Bên A giữ hàng miễn phí",
                "giao hàng không thành công vì lý do từ phía Bên B", "trả lời trong vòng 9 ngày",
                "Quá 9 ngày mà Bên B không trả lời", "ĐIỀU 5.");
        assertThat(without).doesNotContain("giao hàng không thành công vì lý do từ phía Bên B");
    }

    // ---- the stamped copy of a signed contract (owner decision 2026-12-05) -------------------------------------------

    private static Signature signature(
            Party party,
            Method method, String name, String email,
            Instant at) {
        return new Signature(UUID.randomUUID(), 1, party,
                method, name, "Giám đốc", email, UUID.randomUUID(), at, null, null, "0".repeat(64), null, null, null,
                null, null, null, false);
    }

    private static final Instant CUSTOMER_AT = Instant.parse("2026-12-03T02:15:00Z");
    private static final Instant COMPANY_AT = Instant.parse("2026-12-04T08:42:00Z");

    private static Signature customer(
            Method method) {
        return signature(Party.CUSTOMER, method,
                "Trần Thị Bình", "binh@minhphat.vn", CUSTOMER_AT);
    }

    private static Signature company(
            Method method) {
        return signature(Party.COMPANY, method,
                "Nguyễn Văn An", null, COMPANY_AT);
    }

    /** The signature blocks: what follows the seller's heading (the parties' clause names the same people). */
    private static String signingPart(String text) {
        return text.substring(text.lastIndexOf("ĐẠI DIỆN BÊN A"));
    }

    private byte[] stamped(Signature customer,
                           Signature company) {
        var stamps = ContractStamps.of(DocumentParts.bundle(), customer, company);
        return new SignatureStamps(new DocumentFonts())
                .stamp(document.render(facts()), stamps).orElseThrow();
    }

    @Test
    @DisplayName("signed copy: the customer by OTP and the company by the system's certificate each get a stamp in "
            + "their own room - the buyer's says OTP and where the code went - and the captions and names around the rooms go")
    void bothPartiesSignedElectronically() throws IOException {
        var otp = Method.OTP;
        var system = Method.SYSTEM;
        String text = SalesDocumentSamples.text(SalesDocumentSamples.keep("contract-signed-copy",
                stamped(customer(otp), company(system))));

        assertThat(text).containsSubsequence("ĐẠI DIỆN BÊN A", "GIÁM ĐỐC", "ĐẠI DIỆN BÊN B", "TỔNG GIÁM ĐỐC");
        assertThat(text).contains("ĐÃ KÝ Ký bởi: Nguyễn Văn An Ký ngày: 04/12/2026 15:42",
                "ĐÃ KÝ BẰNG OTP Ký bởi: Trần Thị Bình Ký ngày: 03/12/2026 09:15",
                "Mã gửi tới: b•••@minhphat.vn")
                .as("no company line in either box").doesNotContain("Đơn vị:");
        assertThat(signingPart(text)).as("the names printed under the rooms are gone")
                .doesNotContain("Trần Quốc An", "Trần Văn Bình")
                .as("the caption asking for a signature already made").doesNotContain("(Ký, ghi rõ họ tên, đóng dấu)");
        assertThat(text).as("the goods table is the paper's own").contains("LY12-ACME-01: 20 thùng (1.000 cái)");
    }

    @Test
    @DisplayName("signed copy: a party that signed by sending a file gets no stamp and keeps its name under the room")
    void anUploadedSignatureGetsNoStamp() throws IOException {
        var upload = Method.UPLOAD;
        var system = Method.SYSTEM;
        String text = SalesDocumentSamples.text(stamped(customer(upload), company(system)));

        assertThat(signingPart(text)).contains("ĐÃ KÝ Ký bởi: Nguyễn Văn An", "Trần Văn Bình")
                .doesNotContain("BẰNG OTP", "Trần Thị Bình", "Trần Quốc An");
        assertThat(signingPart(text).split(java.util.regex.Pattern.quote("(Ký, ghi rõ họ tên, đóng dấu)"), -1))
                .as("the unstamped buyer keeps its caption").hasSize(2);
        assertThat(ContractStamps.of(DocumentParts.bundle(), customer(Method.OTP),
                company(upload))).containsOnlyKeys(SalesContractDocument.BUYER_BLOCK);
    }

    @Test
    @DisplayName("signed copy: a paper staff recorded (both sides STAFF_RECORDED) gets no stamp at all - its signed file "
            + "is the paper both signed by hand, shown as it is")
    void aRecordedPaperGetsNoStamp() {
        var staff = Method.STAFF_RECORDED;
        var upload = Method.UPLOAD;
        assertThat(ContractStamps.of(DocumentParts.bundle(), customer(staff),
                company(staff))).isEmpty();
        assertThat(ContractStamps.applies(customer(staff), company(staff))).isFalse();
        assertThat(ContractStamps.applies(customer(upload), company(upload))).isFalse();
        assertThat(ContractStamps.masked("binh@minhphat.vn")).isEqualTo("b•••@minhphat.vn");
        assertThat(ContractStamps.masked(null)).isNull();
    }
}
