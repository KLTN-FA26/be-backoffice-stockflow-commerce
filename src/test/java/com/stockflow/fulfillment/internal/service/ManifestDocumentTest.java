package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentSamples;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The handover record of a vehicle - "biên bản bàn giao vận chuyển kiêm bảng kê hàng hoá xếp lên xe" - as a PDF and as a
 * workbook (kltn-docs 09 BR-39, decisions XUAT-MANIFEST-WEB, XUAT-EXCEL, the WF04 set of 05/12/2026): the trip, plan,
 * vehicle, warehouse, plate, driver and waybill at the head; part 1 the orders on the vehicle with their totals; part 2
 * one row per carton type of each order with a subtotal; the vehicle's total and the weight the warehouse confirms; the
 * two signatures; page 2 the cartons by LPN. The workbook says the same in three sheets. Worked by hand on
 * {@link DispatchDocumentFixture}: order 1 has 26 cartons, 16.300 pieces, 246,4 kg, 2,196 m³; order 2 has 16 cartons,
 * 13.000 pieces, 126 kg, 1,584 m³; the vehicle 42 cartons, 29.300 pieces, 372,4 kg, 3,780 m³.
 */
class ManifestDocumentTest {

    private final ManifestDocument document = new ManifestDocument(new DocumentFonts(), DocumentSamples.seller());
    private final ManifestWorkbook workbook = new ManifestWorkbook();

    @Test
    @DisplayName("part 1: one row per order in order-number order with the buyer, its address and contact, and the "
            + "cartons, pieces, gross kg and m³; the trip's total under it")
    void partOneTotalsPerOrder() throws IOException {
        byte[] pdf = DocumentSamples.keep("handover-sample", document.render(DispatchDocumentFixture.manifest(
                "VEHICLE_BOOKED"), DispatchDocumentFixture.manifestNames()));

        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("BIÊN BẢN BÀN GIAO VẬN CHUYỂN",
                "kiêm bảng kê hàng hoá xếp lên xe · Chuyến LD-20261205-0003",
                "Mã số thuế", "0312345678", "Kế hoạch", "LP-20261205-0002 - xe số 1 (TRUCK-1T9)", "Kho xuất hàng",
                "Kho Bình Dương - Số 8 Đường số 6", "Biển số xe", "61C-248.57", "Tài xế", "Trần Văn Lộc - 0908 214 637",
                "Loại xe", "Xe tải thùng kín 1,9 tấn", "Thùng xe · tải trọng", "4,30 × 1,80 × 1,80 m · 1.900 kg",
                "Mã vận đơn", "SFC-BD-261205-003-6", "In lúc", "09:40 ngày 05/12/2026 bởi Đỗ Văn Quản",
                "1. Tổng hợp theo đơn hàng", "Đơn / lô giao", "Bên nhận · địa chỉ giao", "Số thùng", "Số cái",
                "KL cả bì (kg)", "Thể tích (m³)",
                "SO-20261203-000014", "lô giao SO-20261203-000014-S1", "Công ty Cổ phần Chuỗi Cà Phê Mộc An",
                "235 Nguyễn Văn Cừ", "Phạm Thị Thu Hà - 0938 517 204", "26", "16.300", "246,4", "2,196",
                "SO-20261204-000009", "Công ty TNHH Thương mại Dịch vụ Bếp Nhà Sài Gòn", "Lê Quốc Bảo - 0903 661 258",
                "16", "13.000", "126", "1,584",
                "Cộng chuyến", "42", "29.300", "372,4", "3,780");
    }

    @Test
    @DisplayName("part 2: per order one row per carton type - SKU and name, '1.000 cái/thùng' with size and kg per "
            + "carton, cartons, pieces, kg, m³, a box to tick - and a subtotal row; no 'Thùng số', no x/N, no part "
            + "carton")
    void partTwoOneRowPerCartonType() throws IOException {
        byte[] pdf = document.render(DispatchDocumentFixture.manifest("VEHICLE_BOOKED"),
                DispatchDocumentFixture.manifestNames());

        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("2. Chi tiết theo loại thùng",
                "Đơn SO-20261203-000014 · Công ty Cổ phần Chuỗi Cà Phê Mộc An · 26 thùng",
                "Mã hàng (SKU) · tên hàng", "Quy cách đóng gói", "Số thùng", "Tổng cái", "KL (kg)", "m³", "Đủ",
                "Hộp giấy quà tặng 20×20×8 cm in logo Mộc An", "50 cái/thùng", "52×42×45 cm · 9,8 kg/thùng", "6", "300",
                "58,8", "0,590",
                "Ly giấy 12oz in logo Mộc An", "1.000 cái/thùng", "48×38×58 cm · 11,5 kg/thùng", "12", "12.000", "138",
                "1,270",
                "Nắp cầu PET phi 90 in logo Mộc An", "500 cái/thùng", "40×30×35 cm · 6,2 kg/thùng", "8", "4.000", "49,6",
                "0,336",
                "Cộng đơn SO-20261203-000014", "26", "16.300", "246,4", "2,196",
                "Đơn SO-20261204-000009 · Công ty TNHH Thương mại Dịch vụ Bếp Nhà Sài Gòn · 16 thùng",
                "Ly nhựa PP 500 ml in logo Bếp Nhà", "1.000 cái/thùng", "10", "10.000", "96", "1,200",
                "bản thiết kế 2", "500 cái/thùng", "6", "3.000", "30", "0,384",
                "Cộng đơn SO-20261204-000009", "16", "13.000", "126", "1,584");
        assertThat(DocumentSamples.compact(pdf)).contains("LYGIAY12-T1203-0316482915-02",
                "LYPP500-T1204-0317715028-02");
        assertThat(text).doesNotContain("Thùng số", "thùng lẻ", "Thùng lẻ", "Đơn vị vận tải", "/26", "/16",
                "Mã kiện", "Đã lên xe", "BẢN NHÁP", "CHUYẾN ĐÃ HUỶ", "?");
    }

    @Test
    @DisplayName("TỔNG HÀNG TRÊN XE: the cartons, pieces, gross kg and m³ of the whole vehicle, the sentence by which the "
            + "warehouse confirms the loaded weight, the state of the goods to tick, the two signatures")
    void theVehicleTotalAndTheWeightConfirmation() throws IOException {
        String text = DocumentSamples.text(document.render(DispatchDocumentFixture.manifest("VEHICLE_BOOKED"),
                DispatchDocumentFixture.manifestNames()));

        assertThat(text).containsSubsequence("Cộng đơn SO-20261204-000009", "Tổng hàng trên xe", "Số thùng", "Số cái",
                "KL cả bì (kg)", "Thể tích (m³)", "42", "29.300", "372,4", "3,780",
                "Xác nhận khối lượng hàng hoá đã xếp lên xe:", "372,4 kg (khối lượng cả bì, 42 thùng).",
                "Đại diện kho ký dưới đây và ký xác nhận khối lượng này trên Giấy vận tải của bên vận tải.",
                "Đủ 42 thùng, nguyên đai nguyên kiện, mỗi thùng có nhãn.", "Khác:",
                "ĐẠI DIỆN KHO", "TÀI XẾ", "(Ký, ghi rõ họ tên)");
    }

    @Test
    @DisplayName("page 2 lists every carton by its LPN and the code its label carries with its SKU and pieces, order by "
            + "order, labelled 'Phụ lục'; the carton count is the vehicle's")
    void theAnnexListsEveryLpn() throws IOException {
        byte[] pdf = document.render(DispatchDocumentFixture.manifest("VEHICLE_BOOKED"),
                DispatchDocumentFixture.manifestNames());

        int pages = DocumentSamples.pages(pdf);
        int first = 1;
        while (!DocumentSamples.text(pdf, first).contains("DANH SÁCH THÙNG TRÊN XE")) {
            first++;
        }
        assertThat(first).as("the annex opens its own page, after the signatures").isGreaterThan(1);
        assertThat(DocumentSamples.text(pdf, first - 1)).contains("ĐẠI DIỆN KHO", "TÀI XẾ");
        StringBuilder rest = new StringBuilder();
        for (int page = first; page <= pages; page++) {
            rest.append(DocumentSamples.text(pdf, page)).append(' ');
        }
        String annex = rest.toString().replace("- V1", "-V1");
        assertThat(annex).containsSubsequence("DANH SÁCH THÙNG TRÊN XE", "Phụ lục biên bản bàn giao vận chuyển · Chuyến LD-20261205-0003",
                "xe 61C-248.57 · mã vận đơn SFC-BD-261205-003-6 · 42 thùng",
                "Đơn SO-20261203-000014", "Mã thùng (LPN)", "Mã nhãn giao", "LPN-20261204-000101",
                "SO-20261203-000014-C1-V1", "Đơn SO-20261204-000009", "LPN-20261204-000131",
                "SO-20261204-000009-C1-V1", "LPN-20261204-000146", "SO-20261204-000009-C16-V1");
        assertThat(annex.split("LPN-2026").length - 1).as("one line per carton: 26 + 16").isEqualTo(42);
        assertThat(annex).doesNotContain("Thùng số", "/26");
    }

    @Test
    @DisplayName("long text wraps inside its cell: a long SKU, name, buyer and address - nothing over a neighbour or "
            + "outside the margins; the pages stay within the margins")
    void longTextWrapsInsideItsCells() throws IOException {
        var spec = new DispatchDocumentFixture.Spec("LYGIAYHAILOP12OZ-INLOGO-T1203-0316482915-MAUTHIETKE-02",
                "Ly giấy hai lớp 12oz in logo Chuỗi Cà Phê Mộc An bản thiết kế mùa lễ hội cuối năm, nắp cầu PET kèm theo",
                1000, 12, "48", "38", "58", "11.5");
        var shipment = DispatchDocumentFixture.shipment("SO-20261203-000014-S1", "SO-20261203-000014",
                DispatchDocumentFixture.BUYER_1, "Phạm Thị Thu Hà Nguyễn Thị Ngọc Bích", "0938 517 204",
                "Số 235 Nguyễn Văn Cừ, Phường Chợ Quán, Thành phố Hồ Chí Minh, cổng số 3 phía sau kho lạnh, tòa nhà "
                        + "Mộc An Plaza tầng 12", List.of(spec), 100);
        Dispatching.Manifest m = DispatchDocumentFixture.manifest("VEHICLE_BOOKED");
        byte[] pdf = DocumentSamples.keep("handover-long-text", document.render(new Dispatching.Manifest(m.loadCode(),
                m.status(), m.warehouseName(), m.warehouseAddress(), m.vehiclePlate(), m.driverName(), m.driverPhone(),
                null, null, null, null, null, List.of(shipment), 1, 12, new BigDecimal("138"), m.printedAt(),
                m.loadPlanCode(), m.vehicleSeq(), m.vehicleTypeCode(), m.waybillNo(), m.vehicle()),
                new ManifestFiles.Names(java.util.Map.of(spec.sku(), spec.name()), java.util.Map.of(
                        DispatchDocumentFixture.BUYER_1, DocumentSamples.LONG_NAME), "Đỗ Văn Quản")));

        assertThat(DocumentSamples.within(pdf, 20, 15)).as("inside the margins").isTrue();
        assertThat(DocumentSamples.overlaps(pdf)).as("nothing drawn over anything").isEmpty();
        assertThat(DocumentSamples.compact(pdf)).contains("LYGIAYHAILOP12OZ-INLOGO-T1203-0316482915-MAUTHIETKE-02",
                "nắpcầuPETkèmtheo", "tòanhàMộcAnPlazatầng12");
    }

    @Test
    @DisplayName("a long vehicle runs over pages with the header of each table repeated and the signatures whole")
    void overPages() throws IOException {
        List<DispatchDocumentFixture.Spec> many = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            many.add(new DispatchDocumentFixture.Spec("MOC-%02d-PK".formatted(i), "Túi giấy kraft mẫu " + i, 100 + i,
                    3, "40", "30", "30", "5.5"));
        }
        var big = DispatchDocumentFixture.shipment("SO-20261203-000009-S1", "SO-20261203-000009",
                DispatchDocumentFixture.BUYER_1, "Công ty C", "0903", "9 Đường C", many, 0);
        Dispatching.Manifest m = DispatchDocumentFixture.manifest("VEHICLE_BOOKED");
        byte[] pdf = DocumentSamples.keep("handover-40-skus", document.render(new Dispatching.Manifest(m.loadCode(),
                m.status(), m.warehouseName(), m.warehouseAddress(), m.vehiclePlate(), m.driverName(), m.driverPhone(),
                null, null, null, null, null, List.of(big), 1, 120, new BigDecimal("660"), m.printedAt(),
                m.loadPlanCode(), m.vehicleSeq(), m.vehicleTypeCode(), m.waybillNo(), m.vehicle()),
                DispatchDocumentFixture.manifestNames()));

        assertThat(DocumentSamples.pages(pdf)).isGreaterThan(2);
        String all = DocumentSamples.text(pdf);
        assertThat(all).contains("MOC-40-PK", "Cộng đơn SO-20261203-000009", "TÀI XẾ", "ĐẠI DIỆN KHO");
        assertThat(DocumentSamples.overlaps(pdf)).isEmpty();
        assertThat(DocumentSamples.within(pdf, 20, 15)).isTrue();
    }

    @Test
    @DisplayName("what is not on record is left out, not guessed: no vehicle box, no weight, no buyer name")
    void unknownIsLeftOut() throws IOException {
        Dispatching.Manifest m = DispatchDocumentFixture.manifest("VEHICLE_BOOKED");
        var noWeight = new Dispatching.ManifestParcel("SO-9-C1", "SO-9-C1-V1", "LPN-1", "LY12-A-01", 500, null,
                new BigDecimal("60"), new BigDecimal("40"), new BigDecimal("35"), false);
        var shipment = new Dispatching.ManifestShipment("SO-9-S1", "SO-9", "Anh Tài", "0903", "9 Đường C", 1, null,
                List.of(noWeight), null);
        String text = DocumentSamples.text(document.render(new Dispatching.Manifest(m.loadCode(), m.status(),
                m.warehouseName(), m.warehouseAddress(), m.vehiclePlate(), m.driverName(), m.driverPhone(), null, null,
                null, null, null, List.of(shipment), 1, 1, BigDecimal.ZERO, m.printedAt(), m.loadPlanCode(),
                m.vehicleSeq(), m.vehicleTypeCode(), m.waybillNo(), null)));
        assertThat(text).doesNotContain("Loại xe", "Thùng xe · tải trọng", "Xác nhận khối lượng hàng hoá đã xếp")
                .contains("1 thùng", "500 cái/thùng", "60×40×35 cm", "Anh Tài");
    }

    @Test
    @DisplayName("a trip that was called off says so on its manifest")
    void aCancelledTrip() throws IOException {
        assertThat(DocumentSamples.text(document.render(DispatchDocumentFixture.manifest("CANCELLED"))))
                .contains("CHUYẾN ĐÃ HUỶ");
    }

    @Test
    @DisplayName("the workbook: 'Theo đơn' one row per order (buyer, cartons, pieces, kg, m³), 'Theo loại thùng' one row "
            + "per carton type of each order, 'Chi tiết kiện' one per carton by order, lot and number; the title lines "
            + "carry the trip, the vehicle, the waybill and the vehicle's totals")
    void theWorkbook() throws IOException {
        byte[] xlsx = workbook.write(DispatchDocumentFixture.manifest("VEHICLE_BOOKED"),
                DispatchDocumentFixture.manifestNames());

        try (var book = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            assertThat(book.getNumberOfSheets()).isEqualTo(3);
            Sheet orders = book.getSheet("Theo đơn");
            Sheet types = book.getSheet("Theo loại thùng");
            Sheet cartons = book.getSheet("Chi tiết kiện");
            assertThat(orders).isNotNull();
            assertThat(types).isNotNull();
            assertThat(cartons).isNotNull();
            DataFormatter text = new DataFormatter();
            assertThat(text.formatCellValue(orders.getRow(0).getCell(0)))
                    .isEqualTo("Biên bản bàn giao chuyến LD-20261205-0003");
            assertThat(text.formatCellValue(orders.getRow(1).getCell(0))).contains("Xe 61C-248.57",
                    "Mã vận đơn SFC-BD-261205-003-6").doesNotContain("Hãng");
            assertThat(text.formatCellValue(orders.getRow(3).getCell(0)))
                    .isEqualTo("Tổng: 42 thùng · 29.300 cái · 372,4 kg · 3,780 m³");
            Row header = orders.getRow(5);
            assertThat(cells(header)).containsExactly("Mã đơn", "Lô giao", "Bên nhận", "Người nhận", "Điện thoại",
                    "Địa chỉ giao", "Số thùng", "Số cái", "KL cả bì (kg)", "Thể tích (m³)");
            assertThat(cells(orders.getRow(6))).startsWith("SO-20261203-000014", "SO-20261203-000014-S1",
                    "Công ty Cổ phần Chuỗi Cà Phê Mộc An", "Phạm Thị Thu Hà");
            assertThat(orders.getRow(6).getCell(6).getNumericCellValue()).isEqualTo(26);
            assertThat(orders.getRow(6).getCell(7).getNumericCellValue()).isEqualTo(16_300);
            assertThat(orders.getRow(6).getCell(8).getNumericCellValue()).isEqualTo(246.4);
            assertThat(orders.getRow(6).getCell(9).getNumericCellValue()).isEqualTo(2.196);
            assertThat(cells(orders.getRow(7))).startsWith("SO-20261204-000009");
            assertThat(orders.getRow(7).getCell(6).getNumericCellValue()).isEqualTo(16);
            assertThat(orders.getLastRowNum()).isEqualTo(7);

            assertThat(cells(types.getRow(5))).containsExactly("Mã đơn", "SKU", "Tên hàng", "Cái/thùng", "Dài", "Rộng",
                    "Cao (cm)", "KL/thùng (kg)", "Số thùng", "Số cái", "KL cả bì (kg)", "Thể tích (m³)");
            assertThat(types.getLastRowNum()).as("three types of order 1, two of order 2").isEqualTo(10);
            assertThat(cells(types.getRow(6))).startsWith("SO-20261203-000014", "HOPQUA20-T1203-0316482915-01",
                    "Hộp giấy quà tặng 20×20×8 cm in logo Mộc An");
            assertThat(types.getRow(6).getCell(3).getNumericCellValue()).isEqualTo(50);
            assertThat(types.getRow(6).getCell(8).getNumericCellValue()).isEqualTo(6);
            assertThat(types.getRow(6).getCell(9).getNumericCellValue()).isEqualTo(300);
            assertThat(types.getRow(6).getCell(10).getNumericCellValue()).isEqualTo(58.8);
            assertThat(types.getRow(6).getCell(11).getNumericCellValue()).isEqualTo(0.59);
            assertThat(cells(types.getRow(7))).startsWith("SO-20261203-000014", "LYGIAY12-T1203-0316482915-02");
            assertThat(types.getRow(7).getCell(9).getNumericCellValue()).isEqualTo(12_000);
            assertThat(cells(types.getRow(9))).startsWith("SO-20261204-000009", "LYPP500-T1204-0317715028-01");

            assertThat(cells(cartons.getRow(4))).containsExactly("Mã đơn", "Lô giao", "STT", "Mã kiện", "LPN", "SKU",
                    "Số cái", "KL cả bì (kg)", "Dài", "Rộng", "Cao (cm)");
            assertThat(cartons.getLastRowNum()).as("42 cartons under the header").isEqualTo(4 + 42);
            assertThat(cells(cartons.getRow(5))).startsWith("SO-20261203-000014", "SO-20261203-000014-S1", "1",
                    "SO-20261203-000014-C1-V1", "LPN-20261204-000101", "LYGIAY12-T1203-0316482915-02");
        }
    }

    @Test
    @DisplayName("an LPN or a label code stays whole on the annex: a long one is set smaller, never cut over lines - "
            + "'T-01A247456A0670BB9EBB' is extracted as one word (the pack's text is what a person searches)")
    void aLongLpnIsNeverCut() throws IOException {
        var parcel = new Dispatching.ManifestParcel("SO-20261203-000014-C1", "SO-20261203-000014-C1-V1",
                "T-01A247456A0670BB9EBB", "LYGIAY12-T1203-0316482915-02", 2, new BigDecimal("52.5"),
                new BigDecimal("215"), new BigDecimal("95"), new BigDecimal("90"), false);
        var veryLong = new Dispatching.ManifestParcel("SO-20261203-000014-C2", "SO-20261203-000014-C2-V1",
                "LPN-20261204-000000000101", "LYGIAY12-T1203-0316482915-02", 2, new BigDecimal("52.5"),
                new BigDecimal("215"), new BigDecimal("95"), new BigDecimal("90"), false);
        var shipment = new Dispatching.ManifestShipment("S1", "SO-1", "A", "0", "addr", 2, new BigDecimal("105"),
                List.of(parcel, veryLong), null);
        Dispatching.Manifest m = DispatchDocumentFixture.manifest("VEHICLE_BOOKED");
        byte[] pdf = document.render(new Dispatching.Manifest(m.loadCode(), m.status(), m.warehouseName(),
                m.warehouseAddress(), m.vehiclePlate(), m.driverName(), m.driverPhone(), null, null, null, null, null,
                List.of(shipment), 1, 2, new BigDecimal("105"), m.printedAt(), m.loadPlanCode(), m.vehicleSeq(),
                m.vehicleTypeCode(), m.waybillNo(), m.vehicle()));

        String text = DocumentSamples.text(pdf);
        assertThat(text).contains("T-01A247456A0670BB9EBB", "SO-20261203-000014-C1-V1",
                "LPN-20261204-000000000101");
        assertThat(DocumentSamples.overlaps(pdf)).isEmpty();
        assertThat(DocumentSamples.within(pdf, 30, 15)).isTrue();
    }

    private static List<String> cells(Row row) {
        DataFormatter text = new DataFormatter();
        List<String> out = new ArrayList<>();
        row.forEach(cell -> out.add(text.formatCellValue(cell)));
        return out;
    }
}
