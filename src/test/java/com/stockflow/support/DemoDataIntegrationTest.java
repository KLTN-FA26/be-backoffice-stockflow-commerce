package com.stockflow.support;

import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.StorageKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link DemoData} against the seeded database (issue #26). The context starting at all is the first
 * check: the test profile applies {@code db/migration} and {@code db/demo}, as {@code local} does,
 * and Hibernate validates every entity against the result ({@code ddl-auto: validate}).
 *
 * <p>Every query is by id or restricted to rows the seed wrote ({@code created_by = 'flyway'}): the
 * database is shared with every other integration test, and what they commit is not this test's
 * business.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
class DemoDataIntegrationTest {

    private static final List<String> SHELVES = List.of("A01", "A02", "B01");
    private static final List<String> STORAGE_AREAS = List.of("RCV01", "QC01", "PACK01", "DSP01");

    @Autowired JdbcTemplate jdbc;

    private Map<String, Object> row(String sql, Object... args) {
        return jdbc.queryForMap(sql, args);
    }

    @Test
    @DisplayName("demoId is Postgres md5(text)::uuid, which nameUUIDFromBytes is not")
    void demoIdIsPostgresMd5() {
        assertThat(DemoData.demoId("demo:wh:HCM"))
                .isEqualTo(jdbc.queryForObject("select md5('demo:wh:HCM')::uuid", UUID.class));
        assertThat(DemoData.demoId("Khu B - Ly giấy đỏ"))
                .isEqualTo(jdbc.queryForObject("select md5('Khu B - Ly giấy đỏ')::uuid", UUID.class));
        assertThat(UUID.nameUUIDFromBytes("demo:wh:HCM".getBytes(StandardCharsets.UTF_8)))
                .isNotEqualTo(DemoData.WAREHOUSE_HCM);
    }

    @Test
    @DisplayName("the warehouse, its zones, wall and door are the seeded rows")
    void frameRows() {
        assertThat(row("select prefix from warehouse.warehouse where id = ?", DemoData.WAREHOUSE_HCM))
                .containsEntry("prefix", "HCM");
        assertThat(row("select warehouse_id, color from warehouse.zone where id = ?", DemoData.ZONE_HCM_A))
                .containsEntry("warehouse_id", DemoData.WAREHOUSE_HCM).containsEntry("color", "#4F81BD");
        assertThat(row("select warehouse_id, color from warehouse.zone where id = ?", DemoData.ZONE_HCM_B))
                .containsEntry("warehouse_id", DemoData.WAREHOUSE_HCM).containsEntry("color", "#9BBB59");
        assertThat(row("select warehouse_id, type from warehouse.boundary where id = ?", DemoData.WALL_HCM_NORTH))
                .containsEntry("warehouse_id", DemoData.WAREHOUSE_HCM).containsEntry("type", "WALL");
        assertThat(row("select warehouse_id, type from warehouse.boundary where id = ?", DemoData.DOOR_HCM_EAST))
                .containsEntry("warehouse_id", DemoData.WAREHOUSE_HCM).containsEntry("type", "DOOR");
    }

    /** Each of the 3 shelves, 6 levels, 12 bins and their 12 locations, by the helpers' ids. */
    @Test
    @DisplayName("every shelf, level, bin and bin location of HCM is where the helpers say")
    void everyShelfRow() {
        for (String shelf : SHELVES) {
            assertThat(row("select warehouse_id, code from warehouse.shelf where id = ?", DemoData.shelf(shelf)))
                    .containsEntry("warehouse_id", DemoData.WAREHOUSE_HCM).containsEntry("code", shelf);
            for (int index = 1; index <= 2; index++) {
                UUID level = DemoData.level(shelf, index);
                assertThat(row("select shelf_id, level_index from warehouse.shelf_level where id = ?", level))
                        .containsEntry("shelf_id", DemoData.shelf(shelf)).containsEntry("level_index", index);
                for (String bin : List.of("A", "B")) {
                    String code = "HCM-" + shelf + "-" + index + "-" + bin;
                    assertThat(row("select level_id, location_id from warehouse.bin where id = ?", DemoData.bin(code)))
                            .containsEntry("level_id", level).containsEntry("location_id", DemoData.location(code));
                    assertThat(row("select location_code from warehouse.storage_location where id = ?",
                            DemoData.location(code))).containsEntry("location_code", code);
                }
            }
        }
    }

    @Test
    @DisplayName("every area of HCM is where the helpers say; only OFFICE has no location")
    void everyArea() {
        for (String area : STORAGE_AREAS) {
            String code = "HCM-" + area;
            assertThat(row("select warehouse_id, location_id from warehouse.area where id = ?", DemoData.area(area)))
                    .containsEntry("warehouse_id", DemoData.WAREHOUSE_HCM)
                    .containsEntry("location_id", DemoData.location(code));
            assertThat(row("select location_code from warehouse.storage_location where id = ?",
                    DemoData.location(code))).containsEntry("location_code", code);
        }
        assertThat(row("select type, location_id from warehouse.area where id = ?", DemoData.area("OFFICE")))
                .containsEntry("type", "NON_STORAGE").containsEntry("location_id", null);
    }

    @Test
    @DisplayName("a name of the wrong shape is refused, not turned into the id of no row")
    void wrongShapesAreRefused() {
        assertThatThrownBy(() -> DemoData.bin("A01-2-B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DemoData.location("A01-2-B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DemoData.shelf("HCM-A01")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DemoData.area("hcm-qc01")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the demo stock sits on locations of the map: no seeded carton points at a missing code")
    void demoStockIsOnTheMap() {
        assertThat(jdbc.queryForList("""
                SELECT p.location_code FROM inventory.stock_package p
                WHERE p.created_by = 'V20261206000100'
                  AND NOT EXISTS (SELECT 1 FROM warehouse.storage_location l WHERE l.location_code = p.location_code)
                """, String.class)).isEmpty();
        // The carton is the stock (V20261231000600): the demo cups' cartons stand where the seed's stock rows stood.
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT location_code FROM inventory.stock_package WHERE created_by = 'V20261206000100'
                 ORDER BY location_code""", String.class))
                .containsExactly("HCM-A01-2-B", "HCM-A02-1-A", "HCM-B01-1-A", "HCM-QC01");
    }

    /**
     * The printed cups took the furniture's place (V20261206000100): the same bins, carton counts, lots and statuses,
     * so a test that leant on the sofa or the table finds the same shape of stock under a cup SKU.
     *
     * <p>Cartons are placed by their opening ledger line, which is append-only, rather than by where they stand now:
     * the context is shared with every other integration test, and one of them may have picked or moved a carton
     * before this runs. What the seed wrote does not move.</p>
     */
    @Test
    @DisplayName("the cups stand where the furniture stood, in whole cartons, and nothing of the furniture is left")
    void demoStockMatchesTheFurnitureItReplaced() {
        assertThat(seededCartons(DemoData.SKU_STOCKED))
                .containsExactlyInAnyOrderEntriesOf(Map.of("HCM-A01-2-B AVAILABLE", 25, "HCM-A02-1-A AVAILABLE", 8));
        assertThat(seededCartons(DemoData.SKU_QUARANTINED))
                .containsExactlyInAnyOrderEntriesOf(Map.of("HCM-B01-1-A AVAILABLE", 12, "HCM-QC01 QUARANTINE", 30));

        assertThat(jdbc.queryForList("""
                SELECT i.sku || ' ' || p.nominal_qty || ' ' || u.factor
                  FROM inventory.stock_package p
                  JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
                  JOIN inventory.uom_conversions u ON u.id = p.uom_conversion_id
                 WHERE i.sku IN (?, ?) AND p.created_by = 'V20261206000100'
                 GROUP BY 1
                """, String.class, DemoData.SKU_STOCKED, DemoData.SKU_QUARANTINED))
                .as("every seeded carton holds its SKU's carton factor (other classes may add cartons of their own)")
                .containsExactlyInAnyOrder(DemoData.SKU_STOCKED + " 1000 1000", DemoData.SKU_QUARANTINED + " 500 500");

        for (String sku : List.of(DemoData.SKU_STOCKED, DemoData.SKU_QUARANTINED)) {
            Integer ledger = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(p.nominal_qty * ((m.to_location_code IS NOT NULL)::int
                                                         - (m.from_location_code IS NOT NULL)::int)), 0)
                      FROM inventory.stock_movement m
                      JOIN inventory.stock_package p ON p.id = m.stock_package_id WHERE m.sku = ?
                    """, Integer.class, sku);
            Integer onHand = jdbc.queryForObject("SELECT COALESCE(SUM(p.nominal_qty), 0) FROM inventory.stock_package p"
                    + " JOIN inventory.inventory_items i ON i.id = p.inventory_item_id"
                    + " WHERE i.sku = ? AND p.status = 'IN_STOCK'", Integer.class, sku);
            assertThat(ledger).as("ledger of %s", sku).isPositive().isEqualTo(onHand);
        }

        assertThat(jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM inventory.inventory_items WHERE sku LIKE 'SOFA-3S%' OR sku LIKE 'TABLE-OAK%')
                     + (SELECT count(*) FROM product.variants WHERE sku LIKE 'SOFA-3S%' OR sku LIKE 'TABLE-OAK%')
                     + (SELECT count(*) FROM product.products WHERE code LIKE 'SOFA-3S%' OR code LIKE 'TABLE-OAK%')
                     + (SELECT count(*) FROM inventory.stock_movement WHERE sku LIKE 'SOFA-3S%' OR sku LIKE 'TABLE-OAK%')
                     + (SELECT count(*) FROM product.brands WHERE code = 'NHAXINH')
                """, Long.class)).as("rows naming the furniture").isZero();

        assertThat(jdbc.queryForList(
                "SELECT code FROM product.products WHERE status = 'PUBLISHED' AND created_by = 'flyway'", String.class))
                .containsExactlyInAnyOrder("LY-GIAY-DEMO", "HOP-GIAY-DEMO");
        assertThat(row("SELECT code FROM product.products WHERE id = ?", DemoData.PRODUCT_CUP))
                .containsEntry("code", "LY-GIAY-DEMO");
        assertThat(row("SELECT code FROM product.products WHERE id = ?", DemoData.PRODUCT_BOX))
                .containsEntry("code", "HOP-GIAY-DEMO");
        assertThat(row("SELECT product_id FROM product.variants WHERE sku = ?", DemoData.BLANK_CUP))
                .containsEntry("product_id", DemoData.PRODUCT_CUP);

        // Owner decisions Q4, Q5 (V20270105000100): the demo's customer SKUs are rows of product.customer_skus drawn on
        // the blank, no longer variants, and only a customer's SKU has an inventory item - a blank never does.
        for (String sku : List.of(DemoData.SKU_STOCKED, DemoData.SKU_QUARANTINED)) {
            assertThat(row("SELECT v.sku AS source FROM product.customer_skus c JOIN product.variants v ON v.id = "
                    + "c.variant_id WHERE c.sku = ?", sku)).as("%s is a customer's SKU on the blank", sku)
                    .containsEntry("source", DemoData.BLANK_CUP);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM product.variants WHERE sku = ?", Long.class, sku))
                    .as("%s is not a variant", sku).isZero();
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory.inventory_items i
                 WHERE NOT EXISTS (SELECT 1 FROM product.customer_skus c WHERE c.sku = i.sku AND c.variant_id = i.variant_id)
                """, Long.class)).as("items that are not a customer's SKU's, packed as its variant").isZero();
    }

    /** Cartons of a SKU the demo seed put in stock, counted by "location status" of their opening ledger line. */
    private Map<String, Integer> seededCartons(String sku) {
        Map<String, Integer> cartons = new TreeMap<>();
        jdbc.query("""
                SELECT m.to_location_code || ' ' || m.to_status AS place, count(DISTINCT p.id) AS cartons
                  FROM inventory.stock_package p
                  JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
                  JOIN inventory.stock_movement m ON m.stock_package_id = p.id AND m.movement_type = 'RECEIPT'
                                                 AND m.reference_type = 'STOCK_PACKAGE' AND m.reference_id = p.id
                 WHERE i.sku = ? AND m.created_by = 'flyway'
                 GROUP BY 1
                """, rs -> {
            cartons.put(rs.getString("place"), rs.getInt("cartons"));
        }, sku);
        return cartons;
    }

    @Test
    @DisplayName("the demo return photos have keys the storage layer accepts, so a demo return's detail can sign them")
    void demoReturnPhotosHaveKnownKeys() {
        List<String> keys = jdbc.queryForList(
                "SELECT file_key FROM ordering.return_request_evidence WHERE file_key LIKE '%/demo/%'", String.class);
        assertThat(keys).isNotEmpty();
        for (String key : keys) {
            assertThat(StorageKeys.categoryOf(key)).as(key).isEqualTo(FileCategory.RETURN_EVIDENCE);
            // What the return detail does with every photo (FileTransfers.evidenceThumbnailLink); it threw for
            // 'returns/demo/...' and the detail answered 503.
            assertThat(StorageKeys.evidenceCopyOf(key, 256)).as(key).startsWith("evidence-copies/return-evidence/demo/");
        }
    }

    @Test
    @DisplayName("BE-2 re-review N-Q1: every preset vehicle type has a demo rental price per trip, so the quote's "
            + "shipping estimate can suggest the cheapest option; a bigger truck never costs less a trip")
    void everyPresetVehicleTypeIsPriced() {
        List<Map<String, Object>> types = jdbc.queryForList("SELECT code, kind, rental_price FROM "
                + "fulfillment.vehicle_type WHERE is_preset ORDER BY kind, max_payload_kg, code");
        assertThat(types).hasSize(10);
        assertThat(types).allSatisfy(t -> assertThat((java.math.BigDecimal) t.get("rental_price"))
                .as(String.valueOf(t.get("code"))).isNotNull().isPositive());
        List<java.math.BigDecimal> trucks = types.stream().filter(t -> !"CONTAINER".equals(t.get("kind")))
                .map(t -> (java.math.BigDecimal) t.get("rental_price")).toList();
        assertThat(trucks).as("PICKUP, then the box trucks by payload")
                .isSortedAccordingTo(java.math.BigDecimal::compareTo);
    }

    @Test
    @DisplayName("quote rework 18/12: the demo has a pricing request at every step of the flow, each role's queue "
            + "has one, and every routed request carries the fingerprint the application works out")
    void demoPricingRequestsAtEveryStep() {
        Map<String, String> status = new TreeMap<>();
        for (String key : List.of("route", "cost-cps", "cost-moq", "returned", "costed", "draft", "sent", "chain")) {
            status.put(key, jdbc.queryForObject("SELECT status FROM ordering.pricing_request WHERE id = md5(?)::uuid",
                    String.class, "demo:pricing:request:" + key));
        }
        assertThat(status).containsExactlyInAnyOrderEntriesOf(Map.of("route", "AWAITING_ROUTE",
                "cost-cps", "AWAITING_COST", "cost-moq", "AWAITING_COST", "returned", "RETURNED", "costed", "COSTED",
                "draft", "QUOTED", "sent", "QUOTED", "chain", "QUOTED"));
        assertThat(jdbc.queryForObject("SELECT below_moq_note IS NOT NULL FROM ordering.pricing_request "
                + "WHERE id = md5('demo:pricing:request:cost-moq')::uuid", Boolean.class)).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT q.status || '/' || q.price_review FROM ordering.quote q
                 WHERE q.pricing_request_id IN (md5('demo:pricing:request:draft')::uuid,
                                                md5('demo:pricing:request:sent')::uuid,
                                                md5('demo:pricing:request:chain')::uuid)
                 ORDER BY q.quote_number""", String.class))
                .containsExactly("CONVERTED/NONE", "SENT/NONE", "DRAFT/PENDING");
        assertThat(row("""
                SELECT o.status, o.shipping_warehouse_id = rt.warehouse_id AS from_route
                  FROM ordering.customer_order o
                  JOIN ordering.pricing_request r ON r.id = o.pricing_request_id
                  JOIN ordering.pricing_request_route rt ON rt.id = r.current_route_id
                 WHERE o.id = md5('demo:pricing:order:chain')::uuid"""))
                .containsEntry("status", "CONFIRMED").containsEntry("from_route", true);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.route_change_request "
                + "WHERE id = md5('demo:pricing:route-change:chain')::uuid", String.class)).isEqualTo("REQUESTED");
        // The demo seed's own producers, by code: the column stays nullable for producers registered without one
        // (ProducerService.register with no address), which other tests in the same database create and keep.
        assertThat(jdbc.queryForList("SELECT code FROM ordering.producer WHERE code IN ('INDN', 'INLX') "
                + "AND status = 'ACTIVE' AND address IS NOT NULL ORDER BY code", String.class))
                .as("the demo producers are active and have an address").containsExactly("INDN", "INLX");

        for (String key : List.of("cost-cps", "cost-moq", "returned", "costed", "draft", "sent", "chain")) {
            Map<String, Object> request = row("""
                    SELECT r.id, r.batch_count, r.fingerprint, rt.id AS route_id, rt.warehouse_id, r.delivery_line1,
                           r.delivery_line2, r.delivery_ward_code, r.delivery_province_code, r.delivery_country_code
                      FROM ordering.pricing_request r JOIN ordering.pricing_request_route rt ON rt.id = r.current_route_id
                     WHERE r.id = md5(?)::uuid""", "demo:pricing:request:" + key);
            Map<UUID, UUID> producers = new java.util.HashMap<>();
            List<com.stockflow.order.internal.domain.PricingRequestLine> lines = jdbc.query("""
                    SELECT l.*, rl.producer_id FROM ordering.pricing_request_line l
                      JOIN ordering.pricing_request_route_line rl ON rl.pricing_request_line_id = l.id
                     WHERE l.pricing_request_id = ? AND rl.route_id = ?""", (rs, n) -> {
                UUID id = rs.getObject("id", UUID.class);
                producers.put(id, rs.getObject("producer_id", UUID.class));
                return new com.stockflow.order.internal.domain.PricingRequestLine(id, rs.getInt("line_no"),
                        rs.getObject("customer_sku_id", UUID.class), rs.getString("sku"),
                        rs.getObject("design_snapshot_id", UUID.class), rs.getObject("design_id", UUID.class),
                        rs.getObject("uom_conversion_id", UUID.class), rs.getInt("units_per_carton"),
                        rs.getInt("cartons"), List.of((Integer[]) rs.getArray("batch_cartons").getArray()), null);
            }, request.get("id"), request.get("route_id"));
            var address = new com.stockflow.order.internal.domain.PricingDeliveryAddress(null, "x", "x",
                    (String) request.get("delivery_line1"), (String) request.get("delivery_line2"),
                    (String) request.get("delivery_ward_code"), "x", (String) request.get("delivery_province_code"),
                    "x", (String) request.get("delivery_country_code"), null, null);
            assertThat(request.get("fingerprint")).as(key).isEqualTo(com.stockflow.order.internal.domain.PricingFingerprint
                    .of(lines, ((Number) request.get("batch_count")).intValue(), address,
                            (UUID) request.get("warehouse_id"), producers));
        }
    }
}
