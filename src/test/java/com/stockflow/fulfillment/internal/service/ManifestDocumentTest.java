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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The manifest of a vehicle as a PDF and as a workbook (kltn-docs 09 BR-39, decisions XUAT-MANIFEST-WEB, XUAT-EXCEL):
 * the trip, plan, vehicle, warehouse, carrier, plate, driver and waybill at the head; the cartons grouped by order in
 * order-number order, each by the code its label carries with its LPN under it; the totals; the three signatures; no
 * "loaded" column and no draft banner; a cancelled trip says so. The workbook says the same in two sheets.
 */
class ManifestDocumentTest {

    private final ManifestDocument document = new ManifestDocument(new DocumentFonts(), DocumentSamples.seller());
    private final ManifestWorkbook workbook = new ManifestWorkbook();

    private static Dispatching.ManifestParcel parcel(String code, int version, String lpn, String sku, int units,
                                                     String kg) {
        return new Dispatching.ManifestParcel(code, "%s-V%d".formatted(code, version), lpn, sku, units, new BigDecimal(kg),
                new BigDecimal("60"), new BigDecimal("40"), new BigDecimal("35.5"), false);
    }

    /** Two orders, the later number first in the list; the first has two shipments. */
    private static Dispatching.Manifest manifest(String status) {
        var s1 = new Dispatching.ManifestShipment("SO-2-S1", "SO-20261203-000002", "Công ty B", "0902 222 222",
                "2 Đường B, Phường 2, Thành phố Hồ Chí Minh", 1, new BigDecimal("12.5"),
                List.of(parcel("SO-2-C1", 1, "LPN-000004", "LY16-B-02", 400, "12.5")));
        var s2 = new Dispatching.ManifestShipment("SO-1-S2", "SO-20261203-000001", "Công ty A", "0901 111 111",
                "1 Đường A, Phường 1, Thành phố Hồ Chí Minh", 1, new BigDecimal("13"),
                List.of(parcel("SO-1-C3", 2, "LPN-000003", "LY12-A-01", 500, "13")));
        var s3 = new Dispatching.ManifestShipment("SO-1-S1", "SO-20261203-000001", "Công ty A", "0901 111 111",
                "1 Đường A, Phường 1, Thành phố Hồ Chí Minh", 2, new BigDecimal("26"),
                List.of(parcel("SO-1-C1", 1, "LPN-000001", "LY12-A-01", 500, "13"),
                        parcel("SO-1-C2", 1, "LPN-000002", "LY12-A-01", 500, "13")));
        return new Dispatching.Manifest("LD-20261204-0001", status, "Kho Hồ Chí Minh", "Lô C12, Tân Tạo", "XTN",
                "Xe tải Nhanh", "Anh Nhanh", "0909 000 000", "51C-123.45", "Lê Văn Tài", "0912 345 678", null, null,
                null, null, null, List.of(s1, s2, s3), 3, 4, new BigDecimal("64.5"),
                Instant.parse("2026-12-04T03:30:00Z"), "LP-20261204-0001", 2, "TRUCK-5T", "WB-0042");
    }

    @Test
    @DisplayName("the PDF: head, orders in order-number order each with its cartons by label code and LPN, per-order and "
            + "overall totals, three signatures; no 'loaded' column, no draft banner")
    void thePdf() throws IOException {
        byte[] pdf = DocumentSamples.keep("manifest-sample", document.render(manifest("VEHICLE_BOOKED")));

        assertThat(DocumentSamples.pages(pdf)).isLessThanOrEqualTo(2);
        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("BIÊN BẢN BÀN GIAO HÀNG CHO HÃNG VẬN CHUYỂN", "Chuyến: LD-20261204-0001",
                "Kế hoạch", "LP-20261204-0001 - xe số 2 (TRUCK-5T)", "Kho xuất hàng", "Kho Hồ Chí Minh - Lô C12",
                "Hãng vận chuyển", "Xe tải Nhanh - Anh Nhanh, 0909 000 000", "Biển số xe", "51C-123.45", "Tài xế",
                "Lê Văn Tài - 0912 345 678", "Mã vận đơn", "WB-0042", "In lúc",
                "Đơn hàng SO-20261203-000001", "Lô giao", "SO-1-S1, SO-1-S2", "Người nhận", "Công ty A", "Điện thoại",
                "Địa chỉ giao", "1 Đường A", "Mã kiện", "SO-1-C1-V1", "LPN-000001", "LY12-A-01", "500", "13",
                "60 x 40 x 35,5", "SO-1-C2-V1", "SO-1-C3-V2", "Cộng: 3 kiện · 39 kg",
                "Đơn hàng SO-20261203-000002", "SO-2-C1-V1", "LPN-000004", "Cộng: 1 kiện · 12,5 kg",
                "Tổng cộng", "Số lô", "3", "Số kiện", "4", "Tổng cân nặng", "51,5 kg",
                "ĐẠI DIỆN KHO", "ĐẠI DIỆN HÃNG VẬN CHUYỂN", "TÀI XẾ", "(Ký, ghi rõ họ tên)");
        assertThat(text).doesNotContain("Đã lên xe", "BẢN NHÁP", "CHUYẾN ĐÃ HUỶ", "?");
    }

    @Test
    @DisplayName("a trip that was called off says so on its manifest")
    void aCancelledTrip() throws IOException {
        assertThat(DocumentSamples.text(document.render(manifest("CANCELLED")))).contains("CHUYẾN ĐÃ HUỶ");
    }

    @Test
    @DisplayName("a long manifest runs over pages, its signatures whole on the last")
    void overPages() throws IOException {
        List<Dispatching.ManifestParcel> many = new ArrayList<>();
        for (int i = 1; i <= 90; i++) {
            many.add(parcel("SO-9-C" + i, 1, "LPN-%06d".formatted(i), "LY12-A-01", 100, "10"));
        }
        var big = new Dispatching.ManifestShipment("SO-9-S1", "SO-20261203-000009", "Công ty C", "0903", "9 Đường C", 90,
                new BigDecimal("900"), many);
        Dispatching.Manifest m = manifest("VEHICLE_BOOKED");
        byte[] pdf = document.render(new Dispatching.Manifest(m.loadCode(), m.status(), m.warehouseName(),
                m.warehouseAddress(), m.carrierCode(), m.carrierName(), m.carrierContactName(), m.carrierContactPhone(),
                m.vehiclePlate(), m.driverName(), m.driverPhone(), null, null, null, null, null, List.of(big), 1, 90,
                new BigDecimal("900"), m.printedAt(), m.loadPlanCode(), m.vehicleSeq(), m.vehicleTypeCode(),
                m.waybillNo()));

        assertThat(DocumentSamples.pages(pdf)).isGreaterThan(1);
        assertThat(DocumentSamples.text(pdf)).contains("SO-9-C90-V1", "Cộng: 90 kiện · 900 kg", "TÀI XẾ");
    }

    @Test
    @DisplayName("the workbook: 'Theo đơn' one row per order (cartons, weight) and 'Chi tiết kiện' one per carton by "
            + "order, lot and number; the title lines name the trip, the vehicle, the carrier and the waybill")
    void theWorkbook() throws IOException {
        byte[] xlsx = workbook.write(manifest("VEHICLE_BOOKED"));

        try (var book = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            assertThat(book.getNumberOfSheets()).isEqualTo(2);
            Sheet orders = book.getSheet("Theo đơn");
            Sheet cartons = book.getSheet("Chi tiết kiện");
            assertThat(orders).isNotNull();
            assertThat(cartons).isNotNull();
            DataFormatter text = new DataFormatter();
            assertThat(text.formatCellValue(orders.getRow(0).getCell(0))).isEqualTo("Biên bản bàn giao chuyến LD-20261204-0001");
            assertThat(text.formatCellValue(orders.getRow(1).getCell(0))).contains("Xe 51C-123.45", "Hãng Xe tải Nhanh",
                    "Mã vận đơn WB-0042");
            Row header = orders.getRow(4);
            assertThat(cells(header)).containsExactly("Mã đơn", "Lô giao", "Người nhận", "Điện thoại", "Địa chỉ giao",
                    "Số kiện", "Cân nặng (kg)");
            assertThat(cells(orders.getRow(5))).startsWith("SO-20261203-000001", "SO-1-S1, SO-1-S2", "Công ty A");
            assertThat(orders.getRow(5).getCell(5).getNumericCellValue()).isEqualTo(3);
            assertThat(orders.getRow(5).getCell(6).getNumericCellValue()).isEqualTo(39);
            assertThat(cells(orders.getRow(6))).startsWith("SO-20261203-000002");
            assertThat(orders.getLastRowNum()).isEqualTo(6);

            assertThat(cells(cartons.getRow(4))).containsExactly("Mã đơn", "Lô giao", "STT", "Mã kiện", "LPN", "SKU",
                    "Số cái", "Cân nặng (kg)", "Dài", "Rộng", "Cao (cm)");
            assertThat(cartons.getLastRowNum()).as("four cartons under the header").isEqualTo(8);
            assertThat(cells(cartons.getRow(5))).startsWith("SO-20261203-000001", "SO-1-S1", "1", "SO-1-C1-V1",
                    "LPN-000001", "LY12-A-01");
            assertThat(cells(cartons.getRow(7))).startsWith("SO-20261203-000001", "SO-1-S2", "1", "SO-1-C3-V2");
            assertThat(cells(cartons.getRow(8))).startsWith("SO-20261203-000002", "SO-2-S1", "1", "SO-2-C1-V1");
        }
    }

    private static List<String> cells(Row row) {
        DataFormatter text = new DataFormatter();
        List<String> out = new ArrayList<>();
        row.forEach(cell -> out.add(text.formatCellValue(cell)));
        return out;
    }
}
