package com.stockflow.fulfillment.internal.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One vehicle of two orders as the WF04 papers (handover record, delivery note, stock-issue voucher) are tested and
 * sampled on: order 1 holds three SKUs in 26 cartons, order 2 two SKUs in 16. Every figure is worked out by hand in the
 * tests - 42 cartons, 29.300 pieces, 372,4 kg, 3,780 m³ on the vehicle.
 */
final class DispatchDocumentFixture {

    /** A SKU's carton: the pieces in it, its size in cm, its gross weight, and how many cartons are on the vehicle. */
    record Spec(String sku, String name, int perCarton, int cartons, String l, String w, String h, String kg) {
    }

    static final UUID BUYER_1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
    static final UUID BUYER_2 = UUID.fromString("00000000-0000-0000-0000-000000000002");

    static final List<Spec> ORDER_1 = List.of(
            new Spec("LYGIAY12-T1203-0316482915-02", "Ly giấy 12oz in logo Mộc An", 1000, 12, "48", "38", "58", "11.5"),
            new Spec("NAPCAU90-T1203-0316482915-03", "Nắp cầu PET phi 90 in logo Mộc An", 500, 8, "40", "30", "35",
                    "6.2"),
            new Spec("HOPQUA20-T1203-0316482915-01", "Hộp giấy quà tặng 20×20×8 cm in logo Mộc An", 50, 6, "52", "42",
                    "45", "9.8"));
    static final List<Spec> ORDER_2 = List.of(
            new Spec("LYPP500-T1204-0317715028-01", "Ly nhựa PP 500 ml in logo Bếp Nhà", 1000, 10, "50", "40", "60",
                    "9.6"),
            new Spec("LYPP500-T1204-0317715028-02", "Ly nhựa PP 500 ml in logo Bếp Nhà (bản thiết kế 2)", 500, 6, "50",
                    "40", "32", "5.0"));

    static final String WAREHOUSE = "Kho Bình Dương";
    static final String WAREHOUSE_ADDRESS = "Số 8 Đường số 6, KCN Sóng Thần 1, Phường Dĩ An, TP. Hồ Chí Minh";

    private DispatchDocumentFixture() {
    }

    static Map<String, String> names() {
        Map<String, String> names = new java.util.HashMap<>();
        for (Spec s : concat()) {
            names.put(s.sku(), s.name());
        }
        return names;
    }

    private static List<Spec> concat() {
        List<Spec> all = new ArrayList<>(ORDER_1);
        all.addAll(ORDER_2);
        return all;
    }

    /** The shipment of an order: one parcel per carton, in label-code order, LPNs counting up from {@code lpnFrom}. */
    static Dispatching.ManifestShipment shipment(String code, String order, UUID customer, String contact, String phone,
                                                 String address, List<Spec> specs, int lpnFrom) {
        List<Dispatching.ManifestParcel> parcels = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        int n = 0;
        for (Spec s : specs) {
            for (int i = 0; i < s.cartons(); i++) {
                n++;
                parcels.add(new Dispatching.ManifestParcel(order + "-C" + n, order + "-C" + n + "-V1",
                        "LPN-20261204-%06d".formatted(lpnFrom + n), s.sku(), s.perCarton(), new BigDecimal(s.kg()),
                        new BigDecimal(s.l()), new BigDecimal(s.w()), new BigDecimal(s.h()), false));
                total = total.add(new BigDecimal(s.kg()));
            }
        }
        return new Dispatching.ManifestShipment(code, order, contact, phone, address, parcels.size(), total, parcels,
                customer);
    }

    static Dispatching.Manifest manifest(String status) {
        var s1 = shipment("SO-20261203-000014-S1", "SO-20261203-000014", BUYER_1, "Phạm Thị Thu Hà", "0938 517 204",
                "235 Nguyễn Văn Cừ, Phường Chợ Quán, TP. Hồ Chí Minh", ORDER_1, 100);
        var s2 = shipment("SO-20261204-000009-S1", "SO-20261204-000009", BUYER_2, "Lê Quốc Bảo", "0903 661 258",
                "18 Đường số 7, KDC Him Lam, Phường Tân Hưng, TP. Hồ Chí Minh", ORDER_2, 130);
        // The later order first in the list: the papers sort by order number.
        return new Dispatching.Manifest("LD-20261205-0003", status, WAREHOUSE, WAREHOUSE_ADDRESS, "61C-248.57",
                "Trần Văn Lộc", "0908 214 637", null, null, null, null, null, List.of(s2, s1), 2, 42,
                new BigDecimal("372.4"), Instant.parse("2026-12-05T02:40:00Z"), "LP-20261205-0002", 1, "TRUCK-1T9",
                "SFC-BD-261205-003-6", new Dispatching.VehicleView(UUID.randomUUID(), "TRUCK-1T9",
                "Xe tải thùng kín 1,9 tấn", "TRUCK", 4300, 1800, 1800, new BigDecimal("1900")));
    }

    static ManifestFiles.Names manifestNames() {
        return new ManifestFiles.Names(names(), Map.of(BUYER_1, "Công ty Cổ phần Chuỗi Cà Phê Mộc An", BUYER_2,
                "Công ty TNHH Thương mại Dịch vụ Bếp Nhà Sài Gòn"), "Đỗ Văn Quản");
    }

    static List<CartonTypes.Carton> cartons(List<Spec> specs, String lot) {
        List<CartonTypes.Carton> out = new ArrayList<>();
        for (Spec s : specs) {
            for (int i = 0; i < s.cartons(); i++) {
                out.add(new CartonTypes.Carton(s.sku(), lot, s.perCarton(), new BigDecimal(s.kg()), new BigDecimal(s.l()),
                        new BigDecimal(s.w()), new BigDecimal(s.h())));
            }
        }
        return out;
    }

    static DeliveryNoteDocument.Facts deliveryNote() {
        return new DeliveryNoteDocument.Facts("SO-20261203-000014-S1", "SO-20261203-000014", "HD-20261203-000014-1", 1,
                false, WAREHOUSE, WAREHOUSE_ADDRESS, "Công ty Cổ phần Chuỗi Cà Phê Mộc An", "0316482915",
                "Số 41 Trần Quang Khải, Phường Tân Định, TP. Hồ Chí Minh",
                "235 Nguyễn Văn Cừ, Phường Chợ Quán, TP. Hồ Chí Minh", "Phạm Thị Thu Hà - 0938 517 204",
                List.of(new DeliveryNoteDocument.Vehicle("LD-20261205-0003", "61C-248.57", "Trần Văn Lộc",
                        "0908 214 637", "SFC-BD-261205-003-6")),
                CartonTypes.named(CartonTypes.group(cartons(ORDER_1, "PRD-20261128-0004")), names()),
                Instant.parse("2026-12-05T02:40:00Z"));
    }

    static IssueVoucherDocument.Facts voucher(boolean priced) {
        List<IssueVoucherDocument.Line> lines = new ArrayList<>();
        for (Spec s : ORDER_1.stream().sorted(java.util.Comparator.comparing(Spec::sku)).toList()) {
            long units = (long) s.perCarton() * s.cartons();
            String price = s.perCarton() == 1000 ? "1150" : s.perCarton() == 500 ? "420" : "6800";
            lines.add(new IssueVoucherDocument.Line(s.name(), s.sku(), "Cái", units,
                    List.of("Quy cách: %s cái/thùng × %d thùng; lô PRD-20261128-0004".formatted(
                            com.stockflow.common.document.DocumentFormats.number(s.perCarton()), s.cartons())),
                    priced ? new BigDecimal(price) : null));
        }
        return new IssueVoucherDocument.Facts("LD-20261205-0003/SO-20261203-000014", LocalDate.of(2026, 12, 5),
                "Trần Văn Lộc", "Xe 61C-248.57",
                "Xuất bán theo đơn hàng SO-20261203-000014, hợp đồng số HD-20261203-000014-1, đợt giao 1", WAREHOUSE,
                WAREHOUSE_ADDRESS, lines, List.of("Biên bản giao nhận SO-20261203-000014-S1",
                "Biên bản bàn giao vận chuyển LD-20261205-0003"), "Đỗ Văn Quản", 26, new BigDecimal("246.4"));
    }
}
