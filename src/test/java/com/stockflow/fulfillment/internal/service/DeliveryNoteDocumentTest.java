package com.stockflow.fulfillment.internal.service;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentSamples;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The delivery note of a shipment (kltn-docs 09 §4.2; glossary "POD"; the WF04 set of 05/12/2026), set as a record two
 * companies sign and a packing list: our company and the shipment's code beside Quốc hiệu and Tiêu ngữ, the contract and
 * order it is made under, both parties - the buyer with its tax code - the goods one row per carton type (the SKU) with
 * the specification, the cartons, the pieces, the weight and the volume and a blank column for what the receiver counts,
 * the vehicle, and three signature blocks - with dotted lines where a fact is not known yet. The day and hour of the
 * delivery are always written by hand.
 */
class DeliveryNoteDocumentTest {

    private final DeliveryNoteDocument document = new DeliveryNoteDocument(new DocumentFonts(),
            DocumentSamples.seller());

    private static final Instant PRINTED = Instant.parse("2026-12-05T02:40:00Z");

    private static DeliveryNoteDocument.Facts facts(List<DeliveryNoteDocument.Vehicle> vehicles, boolean redelivery,
                                                    List<CartonTypes.Type> goods) {
        DeliveryNoteDocument.Facts base = DispatchDocumentFixture.deliveryNote();
        return new DeliveryNoteDocument.Facts(base.shipmentCode(), base.orderNumber(), base.contractNumber(),
                base.batchSeq(), redelivery, base.warehouseName(), base.warehouseAddress(), base.customerName(),
                base.customerTaxCode(), base.customerAddress(), base.deliveryAddress(), base.recipient(), vehicles,
                goods, PRINTED);
    }

    private static final DeliveryNoteDocument.Vehicle VEHICLE = new DeliveryNoteDocument.Vehicle("LD-20261205-0003",
            "61C-248.57", "Trần Văn Lộc", "0908 214 637", "SFC-BD-261205-003-6");

    @Test
    @DisplayName("one row per carton type: the SKU, its name and lot, the packing (pieces per carton, size, kg per "
            + "carton), the cartons, the pieces, the weight and the volume, a blank column to count in, and the totals "
            + "- the figures of 26 cartons worked out by hand")
    void oneRowPerCartonType() throws IOException {
        byte[] pdf = DocumentSamples.keep("delivery-note-sample", document.render(facts(List.of(VEHICLE), false,
                DispatchDocumentFixture.deliveryNote().goods())));

        String text = DocumentSamples.text(pdf);
        assertThat(text).containsSubsequence("Mã hàng · tên hàng · lô", "Quy cách đóng gói", "Số thùng",
                "Số lượng (cái)", "KL cả bì (kg)", "Thể tích (m³)", "Thực nhận (thùng)",
                // HOPQUA20, LYGIAY12, NAPCAU90 in SKU order, each with its figures: 6 cartons of 50, 12 of 1.000, 8 of 500
                "Hộp giấy quà tặng 20×20×8 cm in logo Mộc An", "Lô: PRD-20261128-0004", "50 cái/thùng",
                "52×42×45 cm · 9,8 kg/thùng", "6", "300", "58,8", "0,590",
                "Ly giấy 12oz in logo Mộc An", "1.000 cái/thùng", "48×38×58 cm · 11,5 kg/thùng", "12", "12.000", "138",
                "1,270", "Nắp cầu PET phi 90 in logo Mộc An", "500 cái/thùng", "40×30×35 cm · 6,2 kg/thùng", "8",
                "4.000", "49,6", "0,336",
                "Tổng cộng", "26", "16.300", "246,4", "2,196");
        assertThat(DocumentSamples.compact(pdf)).contains("LYGIAY12-T1203-0316482915-02",
                "NAPCAU90-T1203-0316482915-03", "HOPQUA20-T1203-0316482915-01");
        assertThat(text).as("no carton of its own: no LPN list, no 'Thùng x/N', no 'Thùng số'")
                .doesNotContain("LPN-", "Thùng số", "/26", "Mã thùng (LPN)").doesNotContain("Đơn giá", "Thành tiền");
        assertThat(DocumentSamples.pages(pdf)).isEqualTo(1);
        assertThat(DocumentSamples.within(pdf, 30, 15)).as("inside the margins").isTrue();
        assertThat(DocumentSamples.overlaps(pdf)).as("nothing drawn over anything").isEmpty();
    }

    @Test
    @DisplayName("the buyer is named with its tax code and registered address, the delivery address and the receiver "
            + "under them; our company with its own tax code and the warehouse the goods leave from")
    void theBuyerWithItsTaxCode() throws IOException {
        String text = DocumentSamples.text(document.render(facts(List.of(VEHICLE), false,
                DispatchDocumentFixture.deliveryNote().goods())));

        assertThat(text).containsSubsequence("BÊN GIAO (BÊN A):", "Mã số thuế", "0312345678", "Kho xuất hàng",
                "Kho Bình Dương - Số 8 Đường số 6", "BÊN NHẬN (BÊN B): Công ty Cổ phần Chuỗi Cà Phê Mộc An",
                "Địa chỉ", "Số 41 Trần Quang Khải", "Mã số thuế", "0316482915", "Địa chỉ giao hàng",
                "235 Nguyễn Văn Cừ", "Người nhận hàng", "Phạm Thị Thu Hà - 0938 517 204");

        DeliveryNoteDocument.Facts none = facts(List.of(), false, DispatchDocumentFixture.deliveryNote().goods());
        String without = DocumentSamples.text(document.render(new DeliveryNoteDocument.Facts(none.shipmentCode(),
                none.orderNumber(), none.contractNumber(), none.batchSeq(), false, none.warehouseName(),
                none.warehouseAddress(), none.customerName(), null, null, none.deliveryAddress(), none.recipient(),
                List.of(), none.goods(), PRINTED)));
        assertThat(without).as("a tax code that is not recorded is left out, not invented")
                .doesNotContain("Số 41 Trần Quang Khải").containsSubsequence("BÊN NHẬN (BÊN B):", "Địa chỉ giao hàng");
        assertThat(without.split("Mã số thuế", -1).length - 1).as("only our own tax code").isEqualTo(1);
    }

    @Test
    @DisplayName("the day and the hour of the delivery are a line to write on, whenever the note is printed, and the "
            + "head carries no date that could contradict it; the print time is a stamp in the foot")
    void theDeliveryDateIsWrittenByHand() throws IOException {
        byte[] pdf = document.render(facts(List.of(VEHICLE), false, DispatchDocumentFixture.deliveryNote().goods()));
        String text = DocumentSamples.text(pdf);

        assertThat(text).contains("Hôm nay, ngày ...... tháng ...... năm 20....., lúc ...... giờ ...... phút, "
                + "tại nơi giao hàng, chúng tôi gồm:");
        assertThat(text).doesNotContain("Thành phố Hồ Chí Minh, ngày 05 tháng 12 năm 2026", "Thời điểm bàn giao");
        assertThat(text).contains("In lúc 09:40 ngày 05/12/2026. Ký xong, chụp hoặc scan biên bản");
    }

    @Test
    @DisplayName("the condition of the goods on receipt: a box for 'Đủ 26 thùng', a box for a difference with a line "
            + "to write it on; the closing words and three signature blocks")
    void theConditionBox() throws IOException {
        String text = DocumentSamples.text(document.render(facts(List.of(VEHICLE), false,
                DispatchDocumentFixture.deliveryNote().goods())));

        assertThat(text).containsSubsequence("Thông tin vận chuyển:",
                "Chuyến LD-20261205-0003: biển số 61C-248.57; tài xế Trần Văn Lộc; điện thoại 0908 214 637;",
                "mã vận đơn SFC-BD-261205-003-6", "Tình trạng hàng hóa khi nhận:",
                "Đủ 26 thùng, đúng quy cách, bao bì nguyên vẹn.", "Có sai khác:", "Bên B xác nhận",
                "Biên bản được lập thành 02 bản", "ĐẠI DIỆN BÊN GIAO", "NGƯỜI VẬN CHUYỂN", "ĐẠI DIỆN BÊN NHẬN",
                "(Ký, ghi rõ họ tên)", "(POD)");
        assertThat(text).contains("CỘNG HÒA XÃ HỘI CHỦ NGHĨA VIỆT NAM", "Độc lập - Tự do - Hạnh phúc",
                "Số: SO-20261203-000014-S1", "Trang 1/").doesNotContain("?");
    }

    @Test
    @DisplayName("long names and addresses wrap inside their cells: a long catalogue name, a long SKU, a long buyer "
            + "and address - nothing is drawn over a neighbour or outside the margins")
    void longTextWrapsInsideItsCells() throws IOException {
        List<CartonTypes.Carton> cartons = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            cartons.add(new CartonTypes.Carton("LYGIAYHAILOP12OZ-INLOGO-T1203-0316482915-MAUTHIETKE-02",
                    "PRD-20261128-0004-LOHANGDAIBATTHUONG", 1000, new BigDecimal("11.5"), new BigDecimal("48"),
                    new BigDecimal("38"), new BigDecimal("58")));
        }
        List<CartonTypes.Type> goods = CartonTypes.named(CartonTypes.group(cartons), Map.of(
                "LYGIAYHAILOP12OZ-INLOGO-T1203-0316482915-MAUTHIETKE-02",
                "Ly giấy hai lớp 12oz in logo Chuỗi Cà Phê Mộc An bản thiết kế mùa lễ hội cuối năm, nắp cầu PET kèm theo"));
        DeliveryNoteDocument.Facts f = facts(List.of(VEHICLE), false, goods);
        byte[] pdf = DocumentSamples.keep("delivery-note-long-text", document.render(new DeliveryNoteDocument.Facts(
                f.shipmentCode(), f.orderNumber(), f.contractNumber(), f.batchSeq(), false, f.warehouseName(),
                f.warehouseAddress(), DocumentSamples.LONG_NAME, f.customerTaxCode(),
                "Số 41 Trần Quang Khải, Phường Tân Định, Quận 1, Thành phố Hồ Chí Minh, Việt Nam (tầng 12, tòa nhà văn "
                        + "phòng Mộc An Plaza)", "Số 235 Nguyễn Văn Cừ, Phường Chợ Quán, Thành phố Hồ Chí Minh, cổng "
                        + "số 3 phía sau kho lạnh", f.recipient(), List.of(VEHICLE), goods, PRINTED)));

        assertThat(DocumentSamples.within(pdf, 30, 15)).as("inside the margins").isTrue();
        assertThat(DocumentSamples.overlaps(pdf)).as("nothing drawn over anything").isEmpty();
        assertThat(DocumentSamples.compact(pdf)).contains("LYGIAYHAILOP12OZ-INLOGO-T1203-0316482915-MAUTHIETKE-02",
                "PRD-20261128-0004-LOHANGDAIBATTHUONG", "nắpcầuPETkèmtheo");
    }

    @Test
    @DisplayName("a note of many SKUs runs over pages with its header repeated and its signatures whole on the last")
    void manySkusRunOver() throws IOException {
        List<CartonTypes.Carton> cartons = new ArrayList<>();
        for (int i = 1; i <= 45; i++) {
            cartons.add(new CartonTypes.Carton("MOC-%02d-PK".formatted(i), "LOT-1", 100 + i, new BigDecimal("5.5"),
                    new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("30")));
        }
        byte[] pdf = DocumentSamples.keep("delivery-note-45-skus", document.render(facts(List.of(VEHICLE), false,
                CartonTypes.group(cartons))));

        int last = DocumentSamples.pages(pdf);
        assertThat(last).isGreaterThan(1);
        assertThat(DocumentSamples.text(pdf, last)).containsSubsequence("MOC-45-PK", "Tổng cộng", "45",
                "ĐẠI DIỆN BÊN NHẬN");
        assertThat(DocumentSamples.text(pdf, 2)).contains("Thực nhận (thùng)");
        assertThat(DocumentSamples.overlaps(pdf)).isEmpty();
    }

    @Test
    @DisplayName("printed before the vehicle is booked: the vehicle, the driver and the waybill are lines to fill in; "
            + "a redelivery says so")
    void beforeTheVehicle() throws IOException {
        String text = DocumentSamples.text(DocumentSamples.keep("delivery-note-before-dispatch",
                document.render(facts(List.of(), true, DispatchDocumentFixture.deliveryNote().goods()))));
        assertThat(text).contains("Xe: biển số ..............................; tài xế ..............................",
                "Giao lại hàng đã hoàn về kho.");
    }

    @Test
    @DisplayName("the shipment's code is printed as a barcode the carrier and the warehouse scan (E20)")
    void codeIsScannable() throws Exception {
        byte[] pdf = document.render(facts(List.of(), false, DispatchDocumentFixture.deliveryNote().goods()));
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            BufferedImage page = new PDFRenderer(doc).renderImageWithDPI(0, 200);
            int[] pixels = page.getRGB(0, 0, page.getWidth(), page.getHeight(), null, 0, page.getWidth());
            var decoded = new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(
                    new RGBLuminanceSource(page.getWidth(), page.getHeight(), pixels))));
            assertThat(decoded.getText()).isEqualTo("SO-20261203-000014-S1");
        }
    }
}
