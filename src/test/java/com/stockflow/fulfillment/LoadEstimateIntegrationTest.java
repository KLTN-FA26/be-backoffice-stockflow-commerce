package com.stockflow.fulfillment;

import com.stockflow.support.StockedSkus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.internal.service.LoadEstimates;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SCRUM-287 PR EST: the advisory load estimate through the real filter chain, permission aspect, resolver, planner and
 * database (design v2 §2-§5; LP2-1 to LP2-5, LP2-10). A released order with a pallet-unit SKU (the default shipping
 * unit, with a remainder carton), a table shipped one to a carton and an item whose carton is never declared: blocked
 * with 422 naming that item; once its carton is, estimated into the viewer's Layout contract, repeatably, superseding the
 * previous estimate. Who may estimate is decided by permission codes and the warehouse scope alone: the warehouse
 * manager of the order's warehouse (Sales lost {@code fulfillment-load-estimates:*} with V20270130000100).
 *
 * <p>The secured context with the upload scanner off ({@link SecuredProductionReceiptTest}): an estimate of one delivery
 * batch needs a signed contract, and signing stores the scan, which no ClamAV inspects in a test.</p>
 */
@SecuredProductionReceiptTest
class LoadEstimateIntegrationTest {

    private static final String BASE = "/api/v1/fulfillment/load-estimates";
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired LoadEstimates loadEstimates;

    private SecuredMvc http;
    /** A warehouse manager of HCM: who estimates the orders of these tests. */
    private UUID coordinator;
    private UUID manager;
    private UUID managerElsewhere;
    private UUID staff;
    private UUID customer;
    private UUID container;

    private String palletSku;
    private String tableSku;
    private String bareSku;
    private UUID bareItem;
    private UUID order;
    private Map<String, UUID> lineOf;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        coordinator = user("WAREHOUSE_MANAGER", HCM);
        manager = user("WAREHOUSE_MANAGER", HCM);
        UUID elsewhere = tx.execute(s -> otherWarehouse());
        managerElsewhere = user("WAREHOUSE_MANAGER", elsewhere);
        staff = user("WAREHOUSE_STAFF", HCM);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        container = tx.execute(s -> vehicleType("ACTIVE"));

        palletSku = tx.execute(s -> ownSku());
        tableSku = tx.execute(s -> ownSku());
        bareSku = tx.execute(s -> ownSku());
        tx.executeWithoutResult(s -> {
            // 24 on a pallet of 181 kg, 120 x 100 x 150 cm, flagged.
            jdbc.update("""
                    INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                        weight_kg, length_cm, width_cm, height_cm, active, created_by)
                    SELECT ?, i.variant_id, 'PALLET', 24, 181, 120, 100, 150, TRUE, 'test'
                    FROM inventory.inventory_items i WHERE i.sku = ?""", Identifiers.newId(), palletSku);
            // A table, one to a carton of 160 x 90 x 75 cm, 45 kg.
            carton(tableSku, "TABLE", 1, "45", "160", "90", "75");
        });
        bareItem = jdbc.queryForObject("SELECT id FROM inventory.inventory_items WHERE sku = ?", UUID.class, bareSku);
        order = tx.execute(s -> order("READY_TO_FULFILL", Map.of(palletSku, 30, tableSku, 3, bareSku, 2)));
        lineOf = new HashMap<>();
        jdbc.query("SELECT sku, id FROM ordering.order_line WHERE order_id = ?",
                rs -> { lineOf.put(rs.getString(1), rs.getObject(2, UUID.class)); }, order);
    }

    // ---- fixtures ------------------------------------------------------------------------------------------------

    /**
     * A SKU of the customer's, on a catalogue variant of its own (an order names only a customer's SKU, 14 BR-04),
     * with the item its order made (owner decision Q5): its cartons are declared on that variant.
     */
    private String ownSku() {
        ReferenceRows.ProductRow product = ReferenceRows.product(entityManager);
        String sku = product.sku() + "-C";
        StockedSkus.customerSkuOf(jdbc, customer, product.productId(), product.variantId(), sku,
                "Estimate fixture");
        return sku;
    }

    private UUID otherWarehouse() {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id,
                ReferenceRows.warehousePrefix("E"));
        return id;
    }

    private UUID user(String role, UUID... warehouses) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            for (UUID warehouse : warehouses) {
                jdbc.update("""
                        INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                        VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, warehouse);
            }
        });
        return user;
    }

    /** Its own 40-foot high cube, so no other test's edits of the presets reach this one. */
    private UUID vehicleType(String status) {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO fulfillment.vehicle_type (id, code, name, kind, inner_length_mm, inner_width_mm,
                    inner_height_mm, gusset_mm, max_payload_kg, available_count, is_preset, status, created_at)
                VALUES (?, ?, 'Estimate test 40HC', 'CONTAINER', 12032, 2352, 2698, 150, 26500, 3, FALSE, ?, NOW())""",
                id, "EST" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT), status);
        // BR-12 (XR-1): three of it at every warehouse an estimate may ship from.
        com.stockflow.support.Fleet.giveEveryWarehouse(jdbc, id, 3);
        return id;
    }

    /** A placed order in {@code status} with these lines; released to HCM when the status says it was. */
    private UUID order(String status, Map<String, Integer> lines) {
        UUID id = Identifiers.newId();
        boolean released = !Set.of("DRAFT", "PENDING_PAYMENT", "CONFIRMED", "ON_HOLD").contains(status);
        jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                    currency, placed_at, contract_signed_at, released_at, released_by, warehouse_id,
                    shipped_at, hold_reason, version, created_at)
                VALUES (?, ?, ?, ?, ?, 1000, 'VND', NOW(), CASE WHEN ?::text = 'CONFIRMED' THEN NOW() END, ?, ?, ?, ?,
                        CASE WHEN ? = 'ON_HOLD' THEN 'CREDIT' END, 0, NOW())""",
                id, "SO-20261022-" + java.util.concurrent.ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L), customer, Identifiers.newId(), status, status,
                released ? java.sql.Timestamp.from(java.time.Instant.now()) : null, released ? coordinator : null,
                released ? HCM : null,
                status.equals("SHIPPED") ? java.sql.Timestamp.from(java.time.Instant.now()) : null, status);
        new java.util.TreeMap<>(lines).forEach((sku, quantity) -> jdbc.update("""
                INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency)
                VALUES (?, ?, ?, ?, 1000, 'VND')""", Identifiers.newId(), id, sku, quantity));
        return id;
    }

    /** The SKU's one carton unit, the one it ships in; a null measure is one nobody declared. */
    private void carton(String sku, String code, int factor, String kg, String length, String width, String height) {
        jdbc.update("""
                INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                    weight_kg, length_cm, width_cm, height_cm, active, created_by)
                SELECT ?, i.variant_id, ?, ?, ?::numeric, ?::numeric, ?::numeric, ?::numeric, TRUE, 'test'
                FROM inventory.inventory_items i WHERE i.sku = ?""", Identifiers.newId(), code, factor, kg, length,
                width, height, sku);
    }

    /** The bare item gets its carton: one unit to a carton of 30 x 20 x 10 cm, 1.2 kg. */
    private void measureTheBareItem() {
        tx.executeWithoutResult(s -> carton(bareSku, "CTN", 1, "1.2", "30", "20", "10"));
    }

    private String body(UUID source, String type, UUID... types) {
        return bodyFor(source, type, null, types);
    }

    private String bodyFor(UUID source, String type, UUID warehouse, UUID... types) {
        StringBuilder ids = new StringBuilder();
        for (UUID t : types) {
            ids.append(ids.isEmpty() ? "" : ",").append('"').append(t).append('"');
        }
        return """
                {"sources":[{"type":"%s","id":"%s"}],%s"vehicleTypeIds":[%s],"selectionMode":"SINGLE_TYPE"}"""
                .formatted(type, source, warehouse == null ? "" : "\"warehouseId\":\"" + warehouse + "\",", ids);
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, user, request);
    }

    private ResultActions estimate(Role role, UUID user, String body) throws Exception {
        return as(role, user, post(BASE).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    // ---- tests ---------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("LP2-3: an item whose carton is never declared blocks only its line: estimated without it, listed "
            + "in missing")
    void missingPackagingBlocksOnlyThatLine() throws Exception {
        JsonNode estimate = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, body(order, "ORDER", container))
                .andExpect(status().isCreated()));

        assertThat(estimate.path("incomplete").asBoolean()).isTrue();
        assertThat(estimate.path("missing")).hasSize(1);
        JsonNode missing = estimate.path("missing").get(0);
        assertThat(missing.path("orderLineId").asText()).isEqualTo(lineOf.get(bareSku).toString());
        assertThat(missing.path("sku").asText()).isEqualTo(bareSku);
        assertThat(missing.path("inventoryItemId").asText()).isEqualTo(bareItem.toString());
        assertThat(json.convertValue(missing.path("missingFields"), List.class))
                .containsExactly("lengthCm", "widthCm", "heightCm", "weightKg");
        assertThat(estimate.path("lines")).extracting(l -> l.path("sku").asText())
                .containsExactlyInAnyOrder(palletSku, tableSku);
        assertThat(estimate.path("vehicles").get(0).path("boxes")).hasSize(2 + 3);
        // Stored with the estimate: GET answers the same.
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "?sourceType=ORDER&sourceId=" + order))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.incomplete").value(true))
                .andExpect(jsonPath("$.data.missing[0].inventoryItemId").value(bareItem.toString()));
        assertThat(jdbc.queryForObject("SELECT incomplete FROM fulfillment.load_estimate WHERE source_id = ?",
                Boolean.class, order)).isTrue();
    }

    @Test
    @DisplayName("LP2-3: when no line resolves, 422 naming each item; only the fields really missing; nothing stored")
    void noLineResolvesIsRefused() throws Exception {
        String weightless = tx.execute(s -> ownSku());
        UUID weightlessItem = jdbc.queryForObject("SELECT id FROM inventory.inventory_items WHERE sku = ?", UUID.class,
                weightless);
        tx.executeWithoutResult(s -> carton(weightless, "CTN", 1, null, "30", "20", "10"));
        UUID unmeasured = tx.execute(s -> order("READY_TO_FULFILL", Map.of(bareSku, 2, weightless, 1)));

        estimate(Role.WAREHOUSE_MANAGER, coordinator, body(unmeasured, "ORDER", container))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_PACKAGING_MISSING"))
                .andExpect(jsonPath("$.fieldErrors.length()").value(2))
                .andExpect(jsonPath("$.fieldErrors[?(@.field=='inventoryItems[" + bareItem + "]')].code")
                        .value("PackagingMissing"))
                .andExpect(jsonPath("$.fieldErrors[?(@.field=='inventoryItems[" + weightlessItem + "]')].message")
                        .value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.endsWith(
                                "has no weightKg on its carton unit"))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, unmeasured)).isZero();
    }

    @Test
    @DisplayName("only what is still to ship: units shipped, units on a shipment the carrier brought back (WF-05 Q-7, "
            + "RTM-RETURNED: never sent again on this order) and units closed out are not loaded again")
    void remainingUnitsOnly() throws Exception {
        measureTheBareItem();
        UUID partial = tx.execute(s -> order("PARTIALLY_FULFILLED", Map.of(palletSku, 30, tableSku, 3, bareSku, 2)));
        Map<String, UUID> lines = new HashMap<>();
        jdbc.query("SELECT sku, id FROM ordering.order_line WHERE order_id = ?",
                rs -> { lines.put(rs.getString(1), rs.getObject(2, UUID.class)); }, partial);
        // PACK-EARLY: 24 pallet units and every measured item went out. A shipment the carrier brought back still holds
        // its table until its return receipt closes it (WF-05 Q-7): it is never loaded again on this order.
        UUID shipped = com.stockflow.support.ShipmentRows.ready(jdbc, tx, partial, Identifiers.newId());
        UUID returned = com.stockflow.support.ShipmentRows.ready(jdbc, tx, partial, Identifiers.newId());
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at)
                    VALUES (?, ?, 'HANDED_OVER', 1000, NOW())""", shipped, partial);
            jdbc.update("""
                    INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, outcome_at)
                    VALUES (?, ?, 'RETURNED', 1000, NOW(), NOW())""", returned, partial);
            jdbc.update("INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity) VALUES (?, ?, 24)",
                    shipped, lines.get(palletSku));
            jdbc.update("INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity) VALUES (?, ?, 2)",
                    shipped, lines.get(bareSku));
            jdbc.update("INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity) VALUES (?, ?, 1)",
                    returned, lines.get(tableSku));
            // One table closed out of the order (#150).
            jdbc.update("UPDATE ordering.order_line SET cancelled_quantity = 1 WHERE id = ?", lines.get(tableSku));
        });

        JsonNode estimate = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, body(partial, "ORDER", container))
                .andExpect(status().isCreated()));

        Map<String, JsonNode> bySku = new HashMap<>();
        estimate.path("lines").forEach(l -> bySku.put(l.path("sku").asText(), l));
        assertThat(bySku).containsOnlyKeys(palletSku, tableSku);
        assertThat(bySku.get(palletSku).path("quantity").asInt()).isEqualTo(6);
        assertThat(bySku.get(palletSku).path("cartons").asInt()).isEqualTo(1);
        assertThat(bySku.get(palletSku).path("partial").path("units").asInt()).isEqualTo(6);
        assertThat(bySku.get(tableSku).path("quantity").asInt()).as("3 ordered, 1 closed out, 1 brought back")
                .isEqualTo(1);
        assertThat(estimate.path("vehicles").get(0).path("boxes")).hasSize(1 + 1);
        assertThat(estimate.path("incomplete").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("09 §4.0 step 1 (RTM-ESTWH): a CONFIRMED order with no shipping warehouse chosen is refused "
            + "LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN; once Sales chose it, the estimate is of that warehouse, within the "
            + "caller's scope")
    void confirmedOrderNeedsItsTargetWarehouse() throws Exception {
        measureTheBareItem();
        UUID confirmed = tx.execute(s -> order("CONFIRMED", Map.of(palletSku, 30)));
        estimate(Role.WAREHOUSE_MANAGER, coordinator, body(confirmed, "ORDER", container))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN"));
        estimate(Role.WAREHOUSE_MANAGER, manager, bodyFor(confirmed, "ORDER", HCM, container))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, confirmed)).isZero();

        // Sales chooses its shipping warehouse (17 §4.2), as ShippingWarehouseService#choose records it.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET shipping_warehouse_id = ?, "
                + "shipping_warehouse_chosen_at = NOW(), shipping_warehouse_chosen_by = ? WHERE id = ?", HCM,
                coordinator, confirmed));
        estimate(Role.WAREHOUSE_MANAGER, coordinator, bodyFor(confirmed, "ORDER", UUID.randomUUID(), container))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].code").value("WarehouseMismatch"));
        estimate(Role.WAREHOUSE_MANAGER, managerElsewhere, body(confirmed, "ORDER", container))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));

        JsonNode estimate = data(estimate(Role.WAREHOUSE_MANAGER, manager, body(confirmed, "ORDER", container))
                .andExpect(status().isCreated()));
        assertThat(estimate.path("warehouseId").asText()).isEqualTo(HCM.toString());
        as(Role.WAREHOUSE_MANAGER, managerElsewhere, get(BASE + "/" + estimate.path("id").asText()))
                .andExpect(status().isForbidden());

        // A released order keeps its own warehouse.
        estimate(Role.WAREHOUSE_MANAGER, coordinator, bodyFor(order, "ORDER", UUID.randomUUID(), container))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].code").value("WarehouseMismatch"));
    }

    @Test
    @DisplayName("an order cancelled while it was planned: 409 under its row lock, and nothing is saved")
    void orderChangedDuringTheSolveIsNotSaved() throws Exception {
        measureTheBareItem();
        javax.sql.DataSource dataSource = jdbc.getDataSource();
        try (java.sql.Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("SELECT id FROM ordering.customer_order WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, order);
                lock.executeQuery();
            }
            java.util.concurrent.CompletableFuture<ResultActions> request = java.util.concurrent.CompletableFuture
                    .supplyAsync(() -> {
                        try {
                            return estimate(Role.WAREHOUSE_MANAGER, coordinator, body(order, "ORDER", container));
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    });
            // The request has read and planned; it now waits for the order's row lock.
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
            // (pg_stat_activity.query is cut at 1 kB, before the FROM of Hibernate's long select: look at the lock.)
            while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted AND pid <> pg_backend_pid()",
                    Integer.class) == 0) {
                if (request.isDone()) {
                    throw new AssertionError("the request did not wait for the order's lock: "
                            + request.join().andReturn().getResponse().getContentAsString());
                }
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(50);
            }
            try (var cancel = holder.prepareStatement("""
                    UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason = 'test',
                        cancellation_reason_code = 'OTHER' WHERE id = ?""")) {
                cancel.setObject(1, order);
                cancel.executeUpdate();
            }
            holder.commit();
            request.get(30, java.util.concurrent.TimeUnit.SECONDS)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE"));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, order)).isZero();
    }

    @Test
    @DisplayName("pallet with a remainder, a table to a carton, a measured item: lines and the viewer's Layout")
    void estimatesIntoTheLayoutContract() throws Exception {
        measureTheBareItem();
        JsonNode estimate = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, body(order, "ORDER", container))
                .andExpect(status().isCreated()));

        assertThat(estimate.path("status").asText()).isEqualTo("CURRENT");
        assertThat(estimate.path("sourceType").asText()).isEqualTo("ORDER");
        assertThat(estimate.path("sourceId").asText()).isEqualTo(order.toString());
        assertThat(estimate.path("warehouseId").asText()).isEqualTo(HCM.toString());
        assertThat(estimate.path("missing")).isEmpty();
        assertThat(estimate.path("incomplete").asBoolean()).isFalse();
        Map<String, JsonNode> lines = new HashMap<>();
        estimate.path("lines").forEach(l -> lines.put(l.path("sku").asText(), l));
        assertThat(lines).hasSize(3);

        JsonNode pallet = lines.get(palletSku);
        assertThat(pallet.path("orderLineId").asText()).isEqualTo(lineOf.get(palletSku).toString());
        assertThat(pallet.path("rule").asText()).isEqualTo("DEFAULT_SHIPPING_UNIT");
        assertThat(pallet.path("uom").asText()).isEqualTo("PALLET");
        assertThat(pallet.path("factor").asInt()).isEqualTo(24);
        assertThat(pallet.path("cartons").asInt()).isEqualTo(2);
        assertThat(pallet.path("partial").path("units").asInt()).isEqualTo(6);
        // LP2-4: the pallet's weight pro rata, 181 x 6 / 24 (no unit weight on record, V20261215000100).
        assertThat(pallet.path("partial").path("weightKg").decimalValue()).isEqualByComparingTo("45.25");
        assertThat(pallet.path("dimsMm").path("l").asInt()).isEqualTo(1200);
        assertThat(pallet.path("dimsMm").path("w").asInt()).isEqualTo(1000);
        assertThat(pallet.path("dimsMm").path("h").asInt()).isEqualTo(1500);
        assertThat(pallet.path("weightKg").decimalValue()).isEqualByComparingTo("181");
        assertThat(pallet.path("kitParts").asInt()).isEqualTo(1);

        JsonNode table = lines.get(tableSku);
        assertThat(table.path("rule").asText()).isEqualTo("DEFAULT_SHIPPING_UNIT");
        assertThat(table.path("kitParts").asInt()).as("no kits since the item lost its boxes").isEqualTo(1);
        assertThat(table.path("cartons").asInt()).isEqualTo(3);
        assertThat(table.hasNonNull("partial")).isFalse();
        assertThat(lines.get(bareSku).path("rule").asText()).isEqualTo("DEFAULT_SHIPPING_UNIT");

        assertThat(estimate.path("unplaced")).isEmpty();
        assertThat(estimate.path("vehicles")).hasSize(1);
        JsonNode vehicle = estimate.path("vehicles").get(0);
        assertThat(vehicle.path("seq").asInt()).isEqualTo(1);
        assertThat(vehicle.path("vehicleTypeId").asText()).isEqualTo(container.toString());
        assertThat(vehicle.path("innerMm").path("l").asInt()).isEqualTo(12032);
        assertThat(vehicle.path("maxPayloadKg").decimalValue()).isEqualByComparingTo("26500");
        assertThat(vehicle.path("gussets")).hasSize(2);
        JsonNode boxes = vehicle.path("boxes");
        assertThat(boxes).hasSize(2 + 3 + 2);
        Set<String> refs = new HashSet<>();
        for (JsonNode box : boxes) {
            refs.add(box.path("ref").asText());
            for (String field : List.of("xMm", "yMm", "zMm", "wMm", "hMm", "dMm", "label", "partName", "origMm",
                    "orientation", "rotatable", "weightKg")) {
                assertThat(box.has(field)).as(field).isTrue();
            }
            String line = box.path("sourceRef").asText();
            assertThat(box.path("ref").asText()).startsWith(line + "#");
            assertThat(box.hasNonNull("kitGroup")).as("no box is part of a kit").isFalse();
        }
        assertThat(refs).hasSize(7);
        assertThat(vehicle.path("usedWeightKg").decimalValue())
                .isEqualByComparingTo("363.65"); // 181 + 45.25 + 3 * 45 + 2 * 1.2
        JsonNode meta = estimate.path("meta");
        assertThat(meta.path("seed").asLong()).isZero();
        assertThat(meta.path("budgetExhausted").asBoolean()).isFalse();
        assertThat(meta.path("placedBoxes").asInt()).isEqualTo(7);

        // GET by id answers what the POST did.
        JsonNode read = data(as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "/" + estimate.path("id").asText()))
                .andExpect(status().isOk()));
        assertThat(read).isEqualTo(estimate);
    }

    @Test
    @DisplayName("the fixed seed: estimating again gives the same layout, and supersedes the earlier estimate")
    void repeatableAndSuperseding() throws Exception {
        measureTheBareItem();
        JsonNode first = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, body(order, "ORDER", container))
                .andExpect(status().isCreated()));
        JsonNode second = data(estimate(Role.WAREHOUSE_MANAGER, manager, body(order, "ORDER", container))
                .andExpect(status().isCreated()));

        assertThat(second.path("id")).isNotEqualTo(first.path("id"));
        assertThat(second.path("vehicles")).isEqualTo(first.path("vehicles"));
        assertThat(second.path("lines")).isEqualTo(first.path("lines"));

        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "/" + first.path("id").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUPERSEDED"));
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "?sourceType=ORDER&sourceId=" + order))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(second.path("id").asText()))
                .andExpect(jsonPath("$.data.status").value("CURRENT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ? AND "
                + "status = 'CURRENT'", Integer.class, order)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, order)).isEqualTo(2);
    }

    @Test
    @DisplayName("the database keeps one current estimate per source")
    void oneCurrentPerSource() {
        measureTheBareItem();
        String insert = """
                INSERT INTO fulfillment.load_estimate (id, source_type, source_id, warehouse_id, mode, status, created_at)
                VALUES (?, 'ORDER', ?, ?, 'SINGLE_TYPE', 'CURRENT', NOW())""";
        tx.executeWithoutResult(s -> jdbc.update(insert, Identifiers.newId(), order, HCM));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                        jdbc.update(insert, Identifiers.newId(), order, HCM)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("DRAFT, PENDING_PAYMENT, ON_HOLD, SHIPPED: 409; an unknown order or transfer id is 404")
    void eligibility() throws Exception {
        measureTheBareItem();
        for (String status : List.of("DRAFT", "PENDING_PAYMENT", "ON_HOLD", "SHIPPED")) {
            UUID refused = tx.execute(s -> order(status, Map.of(palletSku, 1)));
            estimate(Role.WAREHOUSE_MANAGER, coordinator, bodyFor(refused, "ORDER", HCM, container))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE"));
        }
        UUID confirmed = tx.execute(s -> order("CONFIRMED", Map.of(palletSku, 1)));
        // Transfers between warehouses were removed: TRANSFER is no source type any more.
        estimate(Role.WAREHOUSE_MANAGER, coordinator, body(UUID.randomUUID(), "TRANSFER", container))
                .andExpect(status().isBadRequest());
        estimate(Role.WAREHOUSE_MANAGER, coordinator, body(UUID.randomUUID(), "ORDER", container))
                .andExpect(status().isNotFound());
        UUID retired = tx.execute(s -> vehicleType("INACTIVE"));
        estimate(Role.WAREHOUSE_MANAGER, coordinator, body(order, "ORDER", retired))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("VEHICLE_TYPE_INACTIVE"));
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "/" + UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_NOT_FOUND"));
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "?sourceType=ORDER&sourceId=" + confirmed))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_NOT_FOUND"));
    }

    @Test
    @DisplayName("permission codes decide who estimates; a manager of another warehouse neither estimates nor reads")
    void permissionsAndScope() throws Exception {
        measureTheBareItem();
        String body = body(order, "ORDER", container);
        estimate(Role.WAREHOUSE_STAFF, staff, body).andExpect(status().isForbidden());
        estimate(Role.CUSTOMER, tx.execute(s -> ReferenceRows.user(entityManager)), body)
                .andExpect(status().isForbidden());
        estimate(Role.WAREHOUSE_MANAGER, managerElsewhere, body).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));

        String id = data(estimate(Role.WAREHOUSE_MANAGER, manager, body).andExpect(status().isCreated()))
                .path("id").asText();
        as(Role.WAREHOUSE_MANAGER, managerElsewhere, get(BASE + "/" + id)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(Role.WAREHOUSE_MANAGER, managerElsewhere, get(BASE + "?sourceType=ORDER&sourceId=" + order))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(Role.WAREHOUSE_STAFF, staff, get(BASE + "/" + id)).andExpect(status().isForbidden());
        as(Role.SYSTEM_ADMIN, tx.execute(s -> ReferenceRows.user(entityManager)), get(BASE + "/" + id))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("HOP-DONG-API-2 LE: a delivery batch is estimated beside the whole order - one CURRENT per (order, "
            + "batch), both read back by their own key, re-estimating a batch supersedes only it; a batch not of the "
            + "order is 404 DELIVERY_BATCH_NOT_FOUND, a batch in delivery 409 LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE")
    void perDeliveryBatch() throws Exception {
        UUID buyer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, buyer, 10);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 40, width_cm = 30, "
                + "height_cm = 30, weight_kg = 5 WHERE id = ?", sku.uomConversionId()));
        ConfirmedOrders contracts = new ConfirmedOrders(context);
        UUID signed = contracts.pay(contracts.signedInBatches(buyer, 2,
                ConfirmedOrders.Line.cartons(sku, 4, 40_000))).orderId();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET shipping_warehouse_id = ?, "
                + "shipping_warehouse_chosen_at = NOW(), shipping_warehouse_chosen_by = ? WHERE id = ?", HCM,
                coordinator, signed));
        List<UUID> batches = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? AND c.status <> 'CANCELLED' ORDER BY b.seq""", UUID.class, signed);
        assertThat(batches).hasSize(2);
        UUID first = batches.get(0);
        UUID second = batches.get(1);

        JsonNode ofFirst = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, batchBody(signed, first, container))
                .andExpect(status().isCreated()));
        assertThat(ofFirst.path("deliveryBatchId").asText()).isEqualTo(first.toString());
        assertThat(ofFirst.path("deliveryBatchSeq").asInt()).isEqualTo(1);
        assertThat(ofFirst.path("lines")).singleElement().satisfies(l -> assertThat(l.path("quantity").asInt())
                .as("the batch's 2 cartons of 10, of the order's 4").isEqualTo(20));
        JsonNode whole = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, body(signed, "ORDER", container))
                .andExpect(status().isCreated()));
        assertThat(whole.hasNonNull("deliveryBatchId")).as("the whole order names no batch").isFalse();
        assertThat(whole.path("lines").get(0).path("quantity").asInt()).isEqualTo(40);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ? AND "
                + "status = 'CURRENT'", Integer.class, signed)).as("the batch's and the whole order's").isEqualTo(2);

        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "?sourceType=ORDER&sourceId=" + signed
                + "&deliveryBatchId=" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(ofFirst.path("id").asText()));
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "?sourceType=ORDER&sourceId=" + signed))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(whole.path("id").asText()));
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "?sourceType=ORDER&sourceId=" + signed
                + "&deliveryBatchId=" + second)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_NOT_FOUND"));
        as(Role.WAREHOUSE_MANAGER, coordinator, get(BASE + "/order-state?orderId=" + signed + "&deliveryBatchId="
                + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current.id").value(ofFirst.path("id").asText()));
        // A load plan's reconciliation reads the whole order's estimate, and two CURRENT rows do not trouble it.
        assertThat(WithCurrentUser.call(contracts.sales(), com.stockflow.common.security.DataScope.ALL,
                () -> loadEstimates.currentOfOrders(List.of(signed))).get(signed).id().toString())
                .isEqualTo(whole.path("id").asText());

        JsonNode again = data(estimate(Role.WAREHOUSE_MANAGER, coordinator, batchBody(signed, first, container))
                .andExpect(status().isCreated()));
        assertThat(jdbc.queryForList("SELECT id::text || ':' || status FROM fulfillment.load_estimate WHERE "
                + "source_id = ? ORDER BY created_at, id", String.class, signed)).containsExactly(
                ofFirst.path("id").asText() + ":SUPERSEDED", whole.path("id").asText() + ":CURRENT",
                again.path("id").asText() + ":CURRENT");

        estimate(Role.WAREHOUSE_MANAGER, coordinator, batchBody(signed, UUID.randomUUID(), container))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_BATCH_NOT_FOUND"));
        estimate(Role.WAREHOUSE_MANAGER, coordinator, batchBody(order, first, container))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_BATCH_NOT_FOUND"));

        // Batch 1 released and handed over in part (its window opened today; batch 2's has not): in delivery, no longer
        // estimated. Written as the release and the handover leave them; those flows are tested on their own.
        UUID shipment = com.stockflow.support.ShipmentRows.ready(jdbc, tx, signed, Identifiers.newId());
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, signed);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.delivery_batch_release (delivery_batch_id, order_id, seq, warehouse_id,
                        released_at, released_by)
                    VALUES (?, ?, 1, ?, NOW(), ?)""", first, signed, HCM, coordinator);
            jdbc.update("""
                    INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, delivery_batch_id)
                    VALUES (?, ?, 'HANDED_OVER', 1000, NOW(), ?)""", shipment, signed, first);
            jdbc.update("INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity) VALUES (?, ?, 10)",
                    shipment, line);
        });
        estimate(Role.WAREHOUSE_MANAGER, coordinator, batchBody(signed, first, container))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE"));

        // The database keeps one current estimate per (order, batch), the whole order being one more key.
        String insert = """
                INSERT INTO fulfillment.load_estimate (id, source_type, source_id, warehouse_id, mode, status,
                    delivery_batch_id, delivery_batch_seq, created_at)
                VALUES (?, 'ORDER', ?, ?, 'SINGLE_TYPE', 'CURRENT', ?, 1, NOW())""";
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                        jdbc.update(insert, Identifiers.newId(), signed, HCM, first)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    private String batchBody(UUID source, UUID batch, UUID... types) {
        StringBuilder ids = new StringBuilder();
        for (UUID t : types) {
            ids.append(ids.isEmpty() ? "" : ",").append('"').append(t).append('"');
        }
        return """
                {"sources":[{"type":"ORDER","id":"%s","deliveryBatchId":"%s"}],"vehicleTypeIds":[%s],\
                "selectionMode":"SINGLE_TYPE"}""".formatted(source, batch, ids);
    }
}
