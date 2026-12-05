package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.loadplanning.CargoPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.loadplanning.Orientation;
import com.stockflow.fulfillment.internal.domain.loadplanning.PlacementValidator;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The loads a loading sheet is checked against, from the one the owner chose the design on (two orders, mock-two) to
 * the ones that break a layout: a full 5-tonne truck, many orders and SKUs, names far longer than a column, cartons too
 * small to carry a number, turned cartons, a nearly empty pickup and a carton list over several pages.
 *
 * <p>The placements are what the planner could have made - wall by wall from the front, each wall in rows from the
 * left, rows stacked from the floor - and the loading order is the planner's own ({@link LoadPlanner#loadSequence}), so
 * the numbers on the drawings mean what they mean in production.</p>
 */
final class LoadingSheetScenarios {

    static final Instant PRINTED = Instant.parse("2026-12-05T13:40:00Z");

    static final Layout.Dims PICKUP = new Layout.Dims(1500, 1140, 1050);
    static final Layout.Dims TRUCK_2T5 = new Layout.Dims(4300, 1800, 1800);
    static final Layout.Dims TRUCK_5T = new Layout.Dims(5200, 2050, 2050);

    /** A whole scenario: what the service would hand the sheet. */
    record Scenario(String name, LoadingSheetDocument.Facts facts) {
    }

    /** {@code count} cartons of one SKU of one order, laid {@code orientation}. */
    record Group(String order, String shipment, String sku, String product, int units, int l, int w, int h,
                 String kg, int count, Orientation orientation, boolean rotatable) {

        Group(String order, String sku, String product, int units, int l, int w, int h, String kg, int count) {
            this(order, order + "-S1", sku, product, units, l, w, h, kg, count, Orientation.LWH, true);
        }

        Group turned(Orientation to) {
            return new Group(order, shipment, sku, product, units, l, w, h, kg, count, to, true);
        }

        Group fixed() {
            return new Group(order, shipment, sku, product, units, l, w, h, kg, count, Orientation.LWH, false);
        }
    }

    private LoadingSheetScenarios() {
    }

    static List<Scenario> all() {
        return List.of(oneSku(), twoOrders(), fourOrders(), dense(), longText(), tiny(), turned(), nearlyEmpty(),
                manyPages(), interleaved());
    }

    /** The real LP-20261204-0002: three cartons of one SKU in a pickup (mock-real). */
    static Scenario oneSku() {
        return scenario("one-sku", "Pickup truck (xe bán tải)", PICKUP, "800", List.of(),
                List.of(new Group("SO-20261204-000001", "LYGIAY12-T1201-0318912343-07", "Ly giấy 12oz in logo (test 01/12)",
                        1000, 480, 380, 580, "11.5", 3)), Map.of("SO-20261204-000001", MINH), BOOKED);
    }

    /**
     * The design's own load (mock-two): the 26-carton wall of LP-20261204-0001 and three cartons of a second order
     * behind it, in the 2.5-tonne truck.
     */
    static Scenario twoOrders() {
        List<Placed> placed = new ArrayList<>();
        Group tuil = new Group("SO-20261030-700096", "TUIL-HNH",
                "Túi giấy xi măng in logo - cỡ L - Công ty TNHH Bánh Bèo Huế Thương", 500, 500, 350, 300, "10", 26);
        Group ly = new Group("SO-20261204-000001", "LYGIAY12-T1201-0318912343-07", "Ly giấy 12oz in logo (test 01/12)",
                1000, 480, 380, 580, "11.5", 3);
        for (int i = 0; i < 25; i++) {
            placed.add(new Placed(tuil, (i % 5) * 350, (i / 5) * 300, 0, Orientation.LWH));
        }
        placed.add(new Placed(tuil, 0, 1500, 0, Orientation.LWH));
        for (int i = 0; i < 3; i++) {
            placed.add(new Placed(ly, i * 380, 0, 500, Orientation.LWH));
        }
        Facts f = BOOKED.with("LP-20261205-0001", "LD-20261205-0001", "AB-CH-AC", "AB-123-123", "Nguyễn Văn Quyết",
                "0933113112");
        return new Scenario("two-orders", facts(f, "Box truck 2.5 t (xe tải 2,5 tấn)", 1, TRUCK_2T5, "2500",
                List.of(), placed, Map.of("SO-20261030-700096", THUONG, "SO-20261204-000001", MINH)));
    }

    /** Four orders of three SKUs each in a 5-tonne truck with its ceiling corners reserved. */
    static Scenario fourOrders() {
        List<Group> groups = new ArrayList<>();
        String[][] skus = {{"LY-GIAY-12OZ-TRANG", "Ly giấy 12oz trắng"}, {"HOP-COM-1000ML", "Hộp cơm giấy 1000 ml"},
                {"TUI-KRAFT-M", "Túi giấy kraft cỡ M"}};
        int[][] sizes = {{600, 400, 400}, {500, 400, 350}, {450, 350, 300}};
        Map<String, Recipient> recipients = new LinkedHashMap<>();
        for (int o = 0; o < 4; o++) {
            String order = "SO-20261205-00010" + (o + 1);
            recipients.put(order, new Recipient("Khách hàng số " + (o + 1),
                    (12 + o) + " Nguyễn Huệ, Phường Sài Gòn, TP. Hồ Chí Minh"));
            for (int s = 0; s < 3; s++) {
                groups.add(new Group(order, skus[s][0], skus[s][1], 500 * (s + 1), sizes[s][0], sizes[s][1],
                        sizes[s][2], "12.5", 4 + (o + s) % 4));
            }
        }
        List<Layout.Block> gussets = List.of(new Layout.Block(0, 1900, 0, 150, 150, 5200),
                new Layout.Block(1900, 1900, 0, 150, 150, 5200));
        // Packed under the reserved corners, as the planner keeps clear of them.
        return new Scenario("four-orders", facts(BOOKED, "Xe tải 5 tấn", 2, TRUCK_5T, "5000", gussets,
                pack(new Layout.Dims(TRUCK_5T.l(), TRUCK_5T.w(), 1900), groups), recipients));
    }

    /** 96 cartons filling most of a 5-tonne truck: numbers only where a carton has room for one. */
    static Scenario dense() {
        return scenario("dense-96", "Xe tải 5 tấn", TRUCK_5T, "5000", List.of(),
                List.of(new Group("SO-20261205-000201", "GHE-AN-ACME-01", "Ghế ăn Acme gỗ sồi", 2, 600, 400, 400,
                                "18", 60),
                        new Group("SO-20261205-000201", "BAN-AN-ACME-02", "Bàn ăn Acme 4 chỗ", 1, 600, 400, 400,
                                "24", 36)),
                Map.of("SO-20261205-000201", new Recipient("Công ty Nội thất Acme",
                        "45 Đường số 7, Phường Tân Tạo, TP. Hồ Chí Minh")), BOOKED);
    }

    /** Every free text far longer than its place: names, addresses, SKUs, a plate, a driver, a warehouse. */
    static Scenario longText() {
        String longSku = "LYGIAY16-T1201-0318912343-07-IN-LOGO-HAI-MAU-NAP-CAU-KRAFT-XUAT-KHAU";
        String longProduct = "Ly giấy 16oz hai lớp in logo hai màu có nắp cầu và ống hút giấy kraft dành cho chuỗi "
                + "cửa hàng cà phê mang đi - đóng gói xuất khẩu";
        Recipient longRecipient = new Recipient(
                "CÔNG TY TRÁCH NHIỆM HỮU HẠN THƯƠNG MẠI DỊCH VỤ SẢN XUẤT BAO BÌ GIẤY VÀ NHỰA MIỀN NAM VIỆT NAM",
                "Lô B2-15, Đường số 10, Khu công nghiệp Tân Đông Hiệp B mở rộng giai đoạn 2, Phường Tân Đông Hiệp, "
                        + "Thành phố Hồ Chí Minh");
        Facts f = new Facts("LP-20261205-0099", "LD-20261205-0099", "WB-20261205-ABCDEFGH-123456789",
                "51C-246.80 / 51R-999.99 (rơ moóc)", "Nguyễn Trần Hoàng Phương Bảo Ngọc Thiên Long",
                "0912 345 678 - 0987 654 321",
                "Kho thành phẩm Khu công nghiệp Tân Đông Hiệp B mở rộng giai đoạn hai - Bình Dương cũ");
        return new Scenario("long-text", facts(f, "Xe tải thùng kín 5 tấn có bửng nâng hạ thủy lực (thuê ngoài, "
                        + "hợp đồng khung 2026)", 3, TRUCK_5T, "5000", List.of(),
                pack(TRUCK_5T, List.of(new Group("SO-20261205-8115101", "SO-20261205-8115101-S1", longSku,
                                longProduct, 1000, 600, 400, 400, "14.25", 9, Orientation.LWH, true),
                        new Group("SO-20261205-8115102", "SO-20261205-8115102-S1", "TUI-HNH", "Túi giấy", 500, 500,
                                350, 300, "10", 4, Orientation.LWH, true))),
                Map.of("SO-20261205-8115101", longRecipient, "SO-20261205-8115102",
                        new Recipient("Hồ Thị Thương", "21 Chi Lăng, Phường Phú Xuân, TP. Huế"))));
    }

    /** Cartons of 40 x 30 x 30 cm six high in a 2.5-tonne truck: too small for a number each. */
    static Scenario tiny() {
        return scenario("tiny-6-high", "Box truck 2.5 t (xe tải 2,5 tấn)", TRUCK_2T5, "2500", List.of(),
                List.of(new Group("SO-20261205-000301", "NAP-LY-90", "Nắp ly 90 mm", 2000, 400, 300, 300, "4.5",
                                108),
                        new Group("SO-20261205-000301", "ONG-HUT-6MM", "Ống hút giấy 6 mm", 5000, 300, 200, 300,
                                "3", 30)),
                Map.of("SO-20261205-000301", MINH), BOOKED);
    }

    /** Cartons laid other than as measured, and cartons that may not turn. */
    static Scenario turned() {
        return scenario("turned", "Box truck 2.5 t (xe tải 2,5 tấn)", TRUCK_2T5, "2500", List.of(),
                List.of(new Group("SO-20261205-000401", "TUIL-HNH", "Túi giấy xi măng", 500, 500, 350, 300, "10", 8)
                                .turned(Orientation.WLH),
                        new Group("SO-20261205-000401", "HOP-PIZZA-12", "Hộp pizza 12 inch", 100, 320, 320, 600,
                                "6", 6).turned(Orientation.HWL),
                        new Group("SO-20261205-000401", "LY-THUY-TINH", "Ly thủy tinh (không xoay)", 24, 400, 300,
                                350, "9", 5).fixed()),
                Map.of("SO-20261205-000401", THUONG), BOOKED);
    }

    /** One carton in a pickup. */
    static Scenario nearlyEmpty() {
        return scenario("pickup-1", "Pickup truck (xe bán tải)", PICKUP, "800", List.of(),
                List.of(new Group("SO-20261205-000501", "LYGIAY12-T1201-0318912343-07", "Ly giấy 12oz in logo",
                        1000, 480, 380, 580, "11.5", 1)), Map.of("SO-20261205-000501", MINH), BOOKED);
    }

    /** 220 cartons of two orders: the carton list runs over several pages. */
    static Scenario manyPages() {
        return scenario("many-pages", "Xe tải 5 tấn", TRUCK_5T, "5000", List.of(),
                List.of(new Group("SO-20261205-000601", "HOP-COM-1000ML", "Hộp cơm giấy 1000 ml", 300, 450, 350,
                                300, "7", 120),
                        new Group("SO-20261205-000602", "LY-GIAY-12OZ-TRANG", "Ly giấy 12oz trắng", 1000, 450, 350,
                                300, "9.5", 100)),
                Map.of("SO-20261205-000601", THUONG, "SO-20261205-000602", MINH), BOOKED);
    }

    /** Two SKUs of different heights alternating carton by carton: many short loading steps. */
    static Scenario interleaved() {
        List<Group> groups = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            groups.add(new Group("SO-20261205-000701", "THUNG-A", "Thùng A", 100, 600, 400, 400, "10", 2));
            groups.add(new Group("SO-20261205-000702", "THUNG-B", "Thùng B", 50, 600, 400, 400, "8", 2));
        }
        return scenario("interleaved", "Xe tải 5 tấn", TRUCK_5T, "5000", List.of(), groups,
                Map.of("SO-20261205-000701", MINH, "SO-20261205-000702", THUONG), BOOKED);
    }

    // ---- building -----------------------------------------------------------------------------------------------

    record Recipient(String name, String address) {
    }

    /** The vehicle's booking. */
    record Facts(String plan, String load, String waybill, String plate, String driver, String phone,
                 String warehouse) {

        Facts with(String plan, String load, String waybill, String plate, String driver, String phone) {
            return new Facts(plan, load, waybill, plate, driver, phone, warehouse);
        }
    }

    static final Facts BOOKED = new Facts("LP-20261205-0002", "LD-20261205-0002", "ABC-ABC", "51C-246.80",
            "Tú", "0123123", "Kho Bình Dương");
    static final Recipient MINH = new Recipient("Nguyễn Hoàng Minh", "86 Lê Thánh Tôn, Phường Sài Gòn, TP. Hồ Chí Minh");
    static final Recipient THUONG = new Recipient("Hồ Thị Thương", "21 Chi Lăng, Phường Phú Xuân, TP. Huế");

    private record Placed(Group group, int x, int y, int z, Orientation orientation) {
    }

    private static Scenario scenario(String name, String type, Layout.Dims inner, String payload,
                                     List<Layout.Block> gussets, List<Group> groups, Map<String, Recipient> recipients,
                                     Facts booking) {
        return new Scenario(name, facts(booking, type, 1, inner, payload, gussets, pack(inner, groups), recipients));
    }

    /**
     * Wall by wall from the front: a wall is rows across from the left wall, rows stacked from the floor; a carton
     * that fits nowhere in the wall starts the next. Plain, and never two cartons in one place.
     */
    private static List<Placed> pack(Layout.Dims inner, List<Group> groups) {
        List<Placed> out = new ArrayList<>();
        int wallZ = 0;
        int wallDepth = 0;
        int rowY = 0;
        int rowHeight = 0;
        int x = 0;
        for (Group g : groups) {
            int[] e = g.orientation().extents(cargo(g));
            int w = e[0];
            int h = e[1];
            int d = e[2];
            for (int i = 0; i < g.count(); i++) {
                if (x + w > inner.w()) {
                    x = 0;
                    rowY += rowHeight;
                    rowHeight = 0;
                }
                if (rowY + h > inner.h()) {
                    wallZ += wallDepth;
                    wallDepth = 0;
                    rowY = 0;
                    rowHeight = 0;
                    x = 0;
                }
                if (wallZ + d > inner.l()) {
                    throw new IllegalArgumentException("scenario does not fit the vehicle");
                }
                out.add(new Placed(g, x, rowY, wallZ, g.orientation()));
                x += w;
                rowHeight = Math.max(rowHeight, h);
                wallDepth = Math.max(wallDepth, d);
            }
        }
        return out;
    }

    private static CargoPackage cargo(Group g) {
        return new CargoPackage("c", null, g.l(), g.w(), g.h(), new BigDecimal(g.kg()), g.rotatable(), g.sku(), null,
                null, false);
    }

    private static LoadingSheetDocument.Facts facts(Facts booking, String type, int vehicleCount, Layout.Dims inner,
                                                    String payload, List<Layout.Block> gussets, List<Placed> placed,
                                                    Map<String, Recipient> recipients) {
        List<PlacementValidator.Item> items = new ArrayList<>();
        for (Placed p : placed) {
            items.add(PlacementValidator.Item.of(cargo(p.group()), p.x(), p.y(), p.z(), p.orientation()));
        }
        int[] sequence = LoadPlanner.loadSequence(items);
        List<Layout.Box> boxes = new ArrayList<>();
        Map<String, LoadingSheetDocument.Carton> cartons = new LinkedHashMap<>();
        Map<String, Integer> perOrder = new LinkedHashMap<>();
        long volume = 0;
        BigDecimal weight = BigDecimal.ZERO;
        for (int i = 0; i < placed.size(); i++) {
            Placed p = placed.get(i);
            Group g = p.group();
            PlacementValidator.Item item = items.get(i);
            int n = perOrder.merge(g.order(), 1, Integer::sum);
            String ref = UUID.nameUUIDFromBytes((booking.plan() + "/" + i).getBytes()).toString();
            String label = g.order() + "-C" + n;
            boxes.add(new Layout.Box(item.x(), item.y(), item.z(), item.w(), item.h(), item.d(), ref, null, label,
                    g.sku(), null, new Layout.Dims(g.l(), g.w(), g.h()), p.orientation().code(), g.rotatable(),
                    new BigDecimal(g.kg()), sequence[i]));
            cartons.put(ref, new LoadingSheetDocument.Carton("LPN-20261205-%07d".formatted(7009600 + i + 1), label,
                    g.order(), g.shipment(), g.product(), g.units()));
            volume += (long) g.l() * g.w() * g.h();
            weight = weight.add(new BigDecimal(g.kg()));
        }
        Map<String, LoadingSheetDocument.Order> orders = new LinkedHashMap<>();
        recipients.forEach((order, r) -> orders.put(order, new LoadingSheetDocument.Order(order, r.name(),
                r.address())));
        Layout layout = new Layout(1, "TRUCK", UUID.nameUUIDFromBytes(type.getBytes()), inner,
                new BigDecimal(payload), gussets, boxes, volume, weight, BigDecimal.ZERO, BigDecimal.ZERO);
        return new LoadingSheetDocument.Facts(booking.plan(), booking.load(), type, vehicleCount, booking.warehouse(),
                booking.waybill(), booking.plate(), booking.driver(), booking.phone(), layout, cartons, orders,
                PRINTED);
    }
}
