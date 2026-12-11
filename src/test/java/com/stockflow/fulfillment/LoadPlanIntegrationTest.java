package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.OrderCancelled;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.Await;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TripCrews;
import jakarta.persistence.EntityManager;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Load plans (SCRUM-287 PR D; kltn-docs 09 §4.2, §5, BR-09..BR-15) through the real filter chain, permission aspect,
 * solver and database: candidates, calculation, the FE #71 layout, manual edits checked whole (BR-11, KIT_SPLIT),
 * per-vehicle recalculation, LP-4 and BR-13 at acknowledgement and confirmation, PLANNED dispatch loads, reopening
 * (LP-11) and BR-14, BR-09 under concurrency, an order cancelled out of a plan, permissions and warehouse scope.
 *
 * <p>Its own context, hence its own database: packed orders keep their goods.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S",
        "stockflow.test.context=load-plan",
        "stockflow.upload-inspection.enabled=false"})
class LoadPlanIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(15);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String ORDERS = "/api/v1/orders";
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";

    @Autowired MockMvc mvc;
    private CartonStationSupport.Parts parts;
    @MockitoBean JwtDecoder decoder;
    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID coordinator;
    private UUID sales;
    private UUID manager;
    private UUID picker;
    private UUID dispatcher;
    private UUID dispatcherElsewhere;
    private UUID customerUser;
    private UUID truck5t;
    private UUID pickup;
    private UUID elsewhere;

    @BeforeEach
    void setUp() {
        parts = new CartonStationSupport.Parts(this::packer, tx, jdbc, json);
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        sales = staff("SALES_STAFF");
        manager = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        elsewhere = tx.execute(s -> otherWarehouse());
        dispatcherElsewhere = staff("WAREHOUSE_STAFF", elsewhere);
        customerUser = staff("CUSTOMER");
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        pickup = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'PICKUP'", UUID.class);
    }

    // ---- fixtures ----------------------------------------------------------------------------

    private UUID otherWarehouse() {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id,
                ReferenceRows.warehousePrefix("E"));
        return id;
    }

    private UUID staff(String role, UUID... warehouses) {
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

    private String token(UUID user, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    private ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", token(user, role)));
    }

    private ResultActions dispatch(MockHttpServletRequestBuilder request) throws Exception {
        return as(dispatcher, "WAREHOUSE_STAFF", request);
    }

    private ResultActions oc(MockHttpServletRequestBuilder request) throws Exception {
        return as(coordinator, "WAREHOUSE_MANAGER", request);
    }

    private ResultActions packer(MockHttpServletRequestBuilder request) throws Exception {
        return as(picker, "WAREHOUSE_STAFF", request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content);
    }

    /**
     * A paid order of {@code cartons} cartons for the customer, released at HCM (every order is a full truckload): a
     * contract's order, one carton of two pieces each (14 BR-08), its sealed cartons held at HCM and picked one by
     * one by their LPN (4C).
     */
    private OrderSummary ftlOrder(int cartons, UUID customer) throws Exception {
        return ftlOrder(cartons, customer, ConfirmedOrders.paidOnSigning());
    }

    /** The same, its contract paying as {@code plan} says; the installments on signing are paid. */
    private OrderSummary ftlOrder(int cartons, UUID customer, List<SalesContracts.Installment> plan) throws Exception {
        CustomerSkuRows.Issued issued = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, issued.sku(), 2 * cartons);
        ConfirmedOrders.Signed signed = confirmedOrders().signed(customer, plan,
                ConfirmedOrders.Line.cartons(issued, cartons, 6_000_000));
        return confirmedOrders().release(confirmedOrders().pay(signed).orderId(), HCM, coordinator);
    }

    private ConfirmedOrders confirmedOrders;

    private ConfirmedOrders confirmedOrders() {
        if (confirmedOrders == null) {
            confirmedOrders = new ConfirmedOrders(context);
        }
        return confirmedOrders;
    }

    private final java.util.Map<UUID, CustomerSkuRows.Issued> cupSkus = new java.util.HashMap<>();

    /**
     * The customer's own SKU, handling like the demo cup, sold in cartons of two (a contract's lines are only ever the
     * customer's, 14 BR-04), its carton the big one the layouts below were measured with (215 x 95 x 90 cm, 52.5 kg).
     */
    private CustomerSkuRows.Issued cupOf(UUID customer) {
        return cupSkus.computeIfAbsent(customer, c -> {
            CustomerSkuRows.Issued issued = CustomerSkuRows.like(jdbc, tx, entityManager, c, DemoData.SKU_STOCKED, 2);
            CartonStationSupport.giveCartonsASize(tx, jdbc, issued.sku());
            return issued;
        });
    }

    private OrderSummary ftlOrder(int cartons) throws Exception {
        return ftlOrder(cartons, DemoData.CUSTOMER_ID);
    }
    /** The order picked and packed at the check station, one shipment of all its cartons. Returns the shipment and task. */
    private UUID[] packed(OrderSummary order) throws Exception {
        UUID task = UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + order.orderId()
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId").asText());
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan "
                        + "FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        // The check station (4C-6): start, scan the LPN of every picked carton, label, complete: one shipment.
        UUID shipment = CartonStationSupport.ship(this::packer, jdbc, json, task, null);
        return new UUID[] {shipment, task};
    }

    private JsonNode create(String requestBody) throws Exception {
        return data(dispatch(body(post(PLANS), requestBody)).andExpect(status().isCreated()));
    }

    private static String createBody(UUID requestId, List<UUID> shipments, List<UUID> types) {
        return "{\"requestId\":\"" + requestId + "\",\"warehouseId\":\"" + HCM + "\",\"shipmentIds\":" + ids(shipments)
                + ",\"vehicleTypeIds\":" + ids(types) + ",\"selectionMode\":\"SINGLE_TYPE\"}";
    }

    private static String ids(List<UUID> ids) {
        return ids.stream().map(id -> "\"" + id + "\"").reduce((a, b) -> a + "," + b).map(s -> "[" + s + "]")
                .orElse("[]");
    }

    private static String version(JsonNode plan) {
        return "{\"expectedVersion\":" + plan.path("version").asLong() + "}";
    }

    private static String reason(JsonNode plan, String why) {
        return "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"reason\":\"" + why + "\"}";
    }

    private JsonNode step(JsonNode plan, String path, String content) throws Exception {
        return data(dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + path), content))
                .andExpect(status().isOk()));
    }

    /** A box of a placements edit: LWH, so w = width, h = height, d = length. */
    private static String box(String ref, int x, int y, int z, int w, int h, int d) {
        return "{\"ref\":\"" + ref + "\",\"xMm\":" + x + ",\"yMm\":" + y + ",\"zMm\":" + z + ",\"wMm\":" + w
                + ",\"hMm\":" + h + ",\"dMm\":" + d + ",\"orientation\":\"LWH\"}";
    }

    private static String edit(JsonNode plan, List<String> boxes, List<String> tray) {
        return "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"vehicles\":[{\"seq\":1,\"boxes\":["
                + String.join(",", boxes) + "]}],\"tray\":[" + String.join(",", tray.stream().map(t -> "\"" + t + "\"")
                .toList()) + "]}";
    }

    private static Map<String, Integer> codes(JsonNode error) {
        Map<String, Integer> out = new LinkedHashMap<>();
        error.path("fieldErrors").forEach(f -> out.merge(f.path("field").asText() + ":" + f.path("code").asText(), 1,
                Integer::sum));
        return out;
    }

    // ---- the whole flow ----------------------------------------------------------------------

    @Test
    @DisplayName("candidates → plan (idempotent) → calculation → FE #71 layout → manual edits refused (UNSUPPORTED, "
            + "incomplete, stale version) and accepted → one vehicle recalculated → LP-4 at acknowledgement and "
            + "confirmation → BR-13 → CONFIRMED with a PLANNED dispatch load, the left-behind carton free again → "
            + "piece check → reopened (load cancelled, LP-11) → BR-14 once a vehicle loads → cancelled")
    void theWholeFlow() throws Exception {
        // Every shipping carton is a picked LPN carton (4C-6, 4C-7): order A has two, order B one.
        OrderSummary orderA = ftlOrder(2);
        OrderSummary orderB = ftlOrder(1);
        // The orders of these fixtures carry no delivery address; give them one before the first label locks it (17 BR-16).
        for (OrderSummary order : List.of(orderA, orderB)) {
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE ordering.customer_order
                       SET shipping_recipient_name = 'Lê Quốc Việt', shipping_phone = '+84901000003',
                           shipping_line1 = '88 Hai Bà Trưng', shipping_ward_code = '27139',
                           shipping_ward_name = 'Phường Tân Định', shipping_province_code = '79',
                           shipping_province_name = 'Thành phố Hồ Chí Minh', shipping_country_code = 'VN'
                     WHERE id = ?""", order.orderId()));
        }
        // The coordinator's advisory estimate of order A before packing (PR EST); order B has none.
        String estimateId = data(oc(body(post(BASE + "/load-estimates"), "{\"sources\":[{\"type\":\"ORDER\",\"id\":\""
                + orderA.orderId() + "\"}],\"vehicleTypeIds\":[\"" + truck5t + "\"]}")).andExpect(status().isCreated()))
                .path("id").asText();
        UUID shipmentA = packed(orderA)[0];
        UUID shipmentB = packed(orderB)[0];
        // Candidates: whole shipments waiting for dispatch with their cartons, sizes in mm (LP-5, LP2-1).
        JsonNode candidates = data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM))
                .andExpect(status().isOk()));
        Map<String, JsonNode> byShipment = new LinkedHashMap<>();
        candidates.forEach(c -> byShipment.put(c.path("shipmentId").asText(), c));
        assertThat(byShipment).containsKeys(shipmentA.toString(), shipmentB.toString());
        assertThat(byShipment.get(shipmentA.toString()).path("packageCount").asInt()).isEqualTo(2);
        assertThat(byShipment.get(shipmentA.toString()).path("allowPartialShipment").asBoolean()).isFalse();
        // What a dispatcher knows the shipment by (S16-2, S16-4): the customer, the delivery province and the product
        // next to its SKU - the same facts the delivery note of the shipment shows.
        String customerName = jdbc.queryForObject("SELECT full_name FROM customer.customer WHERE id = ?",
                String.class, DemoData.CUSTOMER_ID);
        String sku = cupOf(DemoData.CUSTOMER_ID).sku();
        String productName = jdbc.queryForObject("SELECT name FROM product.customer_skus WHERE sku = ?", String.class, sku);
        for (UUID shipment : List.of(shipmentA, shipmentB)) {
            JsonNode candidate = byShipment.get(shipment.toString());
            assertThat(candidate.path("customerName").asText()).isEqualTo(customerName);
            assertThat(candidate.path("deliveryProvinceName").asText()).isEqualTo("Thành phố Hồ Chí Minh");
            candidate.path("packages").forEach(parcel -> {
                assertThat(parcel.path("partName").asText()).isEqualTo(sku);
                assertThat(parcel.path("productName").asText()).isEqualTo(productName).isNotBlank();
            });
        }
        JsonNode bigCarton = byShipment.get(shipmentB.toString()).path("packages").get(0);
        assertThat(bigCarton.path("lengthMm").asInt()).isEqualTo(2150);
        assertThat(bigCarton.path("widthMm").asInt()).isEqualTo(950);
        assertThat(bigCarton.path("heightMm").asInt()).isEqualTo(900);

        // A plan, idempotent by its request id.
        UUID requestId = UUID.randomUUID();
        JsonNode plan = create(createBody(requestId, List.of(shipmentA, shipmentB), List.of(truck5t)));
        assertThat(plan.path("status").asText()).isEqualTo("DRAFT");
        assertThat(plan.path("code").asText()).startsWith("LP-");
        assertThat(plan.path("packageCount").asInt()).isEqualTo(3);
        plan.path("packages").forEach(parcel -> assertThat(parcel.path("productName").asText()).isEqualTo(productName));
        assertThat(create(createBody(requestId, List.of(shipmentA, shipmentB), List.of(truck5t)))
                .path("loadPlanId").asText()).isEqualTo(plan.path("loadPlanId").asText());
        String id = plan.path("loadPlanId").asText();

        // Calculation: PLANNED, every carton placed on one 5 t truck.
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("status").asText()).isEqualTo("PLANNED");
        assertThat(plan.path("vehicles")).hasSize(1);
        assertThat(plan.path("placedCount").asInt()).isEqualTo(3);
        assertThat(plan.path("unplacedCount").asInt()).isZero();
        assertThat(plan.path("solverMeta").path("algorithm").asText()).isNotBlank();

        // The layout, exactly the FE #71 contract.
        JsonNode layout = data(dispatch(get(PLANS + "/" + id + "/vehicles/1/layout")).andExpect(status().isOk()));
        assertThat(layout.path("seq").asInt()).isEqualTo(1);
        assertThat(layout.path("code").asText()).isEqualTo("TRUCK-5T");
        assertThat(layout.path("innerMm").path("l").asInt()).isEqualTo(5200);
        assertThat(layout.path("innerMm").path("w").asInt()).isEqualTo(2050);
        assertThat(layout.path("innerMm").path("h").asInt()).isEqualTo(2050);
        assertThat(layout.path("maxPayloadKg").decimalValue()).isEqualByComparingTo("5000");
        assertThat(layout.path("gussets").isArray()).isTrue();
        assertThat(layout.path("boxes")).hasSize(3);
        assertThat(layout.path("usedWeightKg").decimalValue()).isEqualByComparingTo("157.5");
        assertThat(layout.path("usedVolumeMm3").asLong()).isPositive();
        JsonNode anyBox = layout.path("boxes").get(0);
        // The shared Layout of PR EST (Layouts.of): the FE #71 fields, plus loadSequence and the fill percentages.
        // Null fields are left out by the API's mapper; the FE schema defaults sourceRef and kitGroup to null.
        assertThat(anyBox.fieldNames()).toIterable().contains("xMm", "yMm", "zMm", "wMm", "hMm", "dMm", "ref",
                "label", "partName", "origMm", "orientation", "rotatable", "weightKg", "loadSequence");
        assertThat(anyBox.hasNonNull("sourceRef")).as("a shipping carton has no source line").isFalse();
        assertThat(layout.path("boxes").findValuesAsText("kitGroup")).as("no kits any more (4C-7)").isEmpty();
        assertThat(layout.path("volumeFillPct").decimalValue()).isPositive();
        assertThat(anyBox.path("label").asText()).isNotBlank();
        assertThat(anyBox.path("orientation").asText()).isIn("LWH", "LHW", "WLH", "WHL", "HLW", "HWL");
        assertThat(data(dispatch(get(PLANS + "/" + id + "/layouts")).andExpect(status().isOk()))).hasSize(1);
        dispatch(get(PLANS + "/" + id + "/vehicles/2/layout")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_VEHICLE_NOT_FOUND"));

        // The loading sheet PDF is final only once the plan is confirmed (09 §4.2 step 5, §5.3): while it is PLANNED the
        // vehicle can still be edited and recalculated, so the PDF is refused; a plan that does not exist is 404.
        dispatch(get(PLANS + "/" + id + "/vehicles/1/loading-sheet.pdf")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_PLAN_TRANSITION"));
        dispatch(get(PLANS + "/" + UUID.randomUUID() + "/vehicles/1/loading-sheet.pdf"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_NOT_FOUND"));

        // Which carton is which: order A's two, order B's one (the plan lists every shipment's cartons).
        List<String> cartonsOfA = new ArrayList<>();
        String carton = null;
        for (JsonNode p : plan.path("packages")) {
            assertThat(p.hasNonNull("kitGroupId")).isFalse();
            if (p.path("shipmentId").asText().equals(shipmentB.toString())) {
                carton = p.path("packageId").asText();
            } else {
                cartonsOfA.add(p.path("packageId").asText());
            }
        }
        assertThat(cartonsOfA).hasSize(2);
        assertThat(carton).isNotNull();

        // A known floor layout: order A's two cartons side by side, order B's carton behind them.
        String carton1 = box(cartonsOfA.get(0), 0, 0, 0, 950, 900, 2150);
        String carton2 = box(cartonsOfA.get(1), 950, 0, 0, 950, 900, 2150);
        String cartonOnFloor = box(carton, 0, 0, 2150, 950, 900, 2150);
        String cartonFloating = box(carton, 0, 10, 2150, 950, 900, 2150);

        // BR-11: a box 10 mm in the air is UNSUPPORTED - refused, nothing changed.
        JsonNode refused = body(dispatch(body(put(PLANS + "/" + id + "/placements"), edit(plan,
                List.of(carton1, carton2, cartonFloating), List.of())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("PLACEMENT_RULE_VIOLATION")));
        assertThat(codes(refused)).containsKey(carton + ":UNSUPPORTED");
        // Every package exactly once.
        dispatch(body(put(PLANS + "/" + id + "/placements"), edit(plan, List.of(carton1, carton2), List.of())))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        assertThat(data(dispatch(get(PLANS + "/" + id)).andExpect(status().isOk())).path("version").asLong())
                .as("nothing changed").isEqualTo(plan.path("version").asLong());

        // A valid edit: the carton of order B goes to the tray (MANUAL).
        JsonNode edited = data(dispatch(body(put(PLANS + "/" + id + "/placements"), edit(plan,
                List.of(carton1, carton2), List.of(carton)))).andExpect(status().isOk()));
        assertThat(edited.path("version").asLong()).isGreaterThan(plan.path("version").asLong());
        assertThat(edited.path("unplacedCount").asInt()).isEqualTo(1);
        String cartonId = carton;
        assertThat(edited.path("packages")).filteredOn(p -> p.path("packageId").asText().equals(cartonId))
                .singleElement().satisfies(p -> {
                    assertThat(p.path("unplacedReason").asText()).isEqualTo("MANUAL");
                    assertThat(p.path("vehicleSeq").isNumber()).isFalse();
                });
        // A stale version is refused.
        dispatch(body(put(PLANS + "/" + id + "/placements"), edit(plan, List.of(carton1, carton2, cartonOnFloor),
                List.of()))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        plan = edited;

        // One vehicle recalculated with the carton taken back from the tray.
        plan = step(plan, "/vehicles/1/recalculation", "{\"expectedVersion\":" + plan.path("version").asLong()
                + ",\"addPackageIds\":[\"" + carton + "\"]}");
        assertThat(plan.path("unplacedCount").asInt()).isZero();
        assertThat(plan.path("placedCount").asInt()).isEqualTo(3);

        // Back to the floor layout with the carton on the tray.
        plan = data(dispatch(body(put(PLANS + "/" + id + "/placements"), edit(plan,
                List.of(carton1, carton2), List.of(carton)))).andExpect(status().isOk()));

        // LP-4: order B does not allow partial shipments - acknowledging or confirming its left-behind carton is 409.
        dispatch(body(post(PLANS + "/" + id + "/unplaced-acknowledgement"), version(plan)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(orderB.orderNumber()));
        dispatch(body(post(PLANS + "/" + id + "/confirmation"), version(plan)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"));

        // Sales allows it; BR-13: still to be acknowledged first.
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", orderB.orderId()));
        dispatch(body(post(PLANS + "/" + id + "/confirmation"), version(plan)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_UNPLACED_NOT_ACKNOWLEDGED"));
        plan = step(plan, "/unplaced-acknowledgement", "{\"expectedVersion\":" + plan.path("version").asLong()
                + ",\"note\":\"carton goes on the next truck\"}");
        assertThat(plan.path("unplacedAcknowledgement").path("note").asText()).isEqualTo("carton goes on the next truck");

        // Confirmed: one PLANNED dispatch load for the vehicle; the carton is free again.
        plan = step(plan, "/confirmation", version(plan));
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(plan.path("packageCount").asInt()).isEqualTo(2);
        assertThat(plan.path("vehicles").get(0).path("load").path("status").asText()).isEqualTo("PLANNED");
        UUID vehicleId = UUID.fromString(plan.path("vehicles").get(0).path("loadPlanVehicleId").asText());
        Map<String, Object> load = jdbc.queryForMap("SELECT id, status, code, waybill_no FROM "
                + "fulfillment.dispatch_load WHERE load_plan_vehicle_id = ?", vehicleId);
        assertThat(load).containsEntry("status", "PLANNED");
        // 09 BR-24 (XR-2): the trip is given its trip code at confirmation, with its Luhn digit; no waybill number.
        assertThat((String) load.get("code")).matches("SFC-[A-Z0-9]+-\\d{6}-\\d{3,}-\\d");
        assertThat(com.stockflow.fulfillment.internal.domain.TripCode.isValid((String) load.get("code"))).isTrue();
        assertThat(load.get("waybill_no")).isNull();
        assertThat(jdbc.queryForObject("SELECT release_reason FROM fulfillment.load_plan_package WHERE package_id = "
                + "?::uuid", String.class, carton)).isEqualTo("LEFT_BEHIND");
        JsonNode again = data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()));
        assertThat(again).filteredOn(c -> c.path("shipmentId").asText().equals(shipmentB.toString())).singleElement()
                .satisfies(c -> assertThat(c.path("packageCount").asInt()).isEqualTo(1));
        assertThat(again).noneMatch(c -> c.path("shipmentId").asText().equals(shipmentA.toString()));
        // BR-14: locked.
        dispatch(body(put(PLANS + "/" + id + "/placements"), edit(plan, List.of(carton1, carton2), List.of())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_PLAN_TRANSITION"));

        // Confirmed: the sheet is a real PDF (content type, file name) with the vehicle, its dispatch load, the totals and
        // every placed carton's label with its order, from the stored placements.
        JsonNode confirmedLayout = data(dispatch(get(PLANS + "/" + id + "/vehicles/1/layout"))
                .andExpect(status().isOk()));
        String confirmedSheet = pdfText(dispatch(get(PLANS + "/" + id + "/vehicles/1/loading-sheet.pdf"))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString(
                        "loading-sheet-" + plan.path("code").asText() + "-vehicle1.pdf")))
                .andReturn().getResponse().getContentAsByteArray());
        assertThat(confirmedSheet).contains("PHIẾU XẾP HÀNG", plan.path("code").asText(), (String) load.get("code"),
                "Số thùng", "Khối lượng", "Thể tích", "HÀNG TRÊN XE", "2 thùng", "Trang 1/", orderA.orderNumber());
        assertThat(confirmedLayout.path("boxes")).hasSize(2);
        // Each carton once in the list, by its LPN and the short form of its label code after the order number
        // ("· C1"); a code longer than its column is broken over two lines of the cell, so it is looked for without
        // the break.
        String unbroken = confirmedSheet.replace(" ", "");
        confirmedLayout.path("boxes").forEach(box -> {
            String label = box.path("label").asText();
            assertThat(unbroken).contains("·" + label.substring(label.lastIndexOf('-') + 1));
        });
        plan.path("packages").forEach(parcel -> {
            if (parcel.path("vehicleSeq").asInt() == 1 && !parcel.path("lpn").isNull()) {
                assertThat(unbroken).contains(parcel.path("lpn").asText());
            }
        });
        dispatch(get(PLANS + "/" + id + "/vehicles/2/loading-sheet.pdf")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_VEHICLE_NOT_FOUND"));

        // The piece check: in = placed + unplaced, per shipment and order.
        JsonNode check = data(dispatch(get(PLANS + "/" + id + "/reconciliation")).andExpect(status().isOk()));
        assertThat(check.path("pieceCheck").path("packagesIn").asInt()).isEqualTo(3);
        assertThat(check.path("pieceCheck").path("placed").asInt()).isEqualTo(2);
        assertThat(check.path("pieceCheck").path("unplaced").asInt()).isEqualTo(1);
        assertThat(check.path("pieceCheck").path("leftBehind").asInt()).isEqualTo(1);
        assertThat(check.path("pieceCheck").path("balanced").asBoolean()).isTrue();
        assertThat(check.path("shipments")).hasSize(2);
        assertThat(check.path("orders")).filteredOn(o -> o.path("code").asText().equals(orderB.orderNumber()))
                .singleElement().satisfies(o -> {
                    assertThat(o.path("leftBehind").asInt()).isEqualTo(1);
                    assertThat(o.path("placed").asInt()).isZero();
                });
        // Against the CURRENT estimates: order A's compared, order B has none - listed, not compared. Two orders share
        // the truck: vehicle counts are not compared (each estimate planned its order alone), only reported.
        JsonNode vs = check.path("vsEstimate");
        assertThat(vs.path("estimateIds").get(0).asText()).isEqualTo(estimateId);
        assertThat(vs.path("notEstimated")).hasSize(1);
        assertThat(vs.path("notEstimated").get(0).asText()).isEqualTo(orderB.orderId().toString());
        List<String> flags = new ArrayList<>();
        vs.path("flags").forEach(f -> flags.add(f.asText()));
        assertThat(flags).contains("NO_ESTIMATE").doesNotContain("MORE_VEHICLES", "FEWER_VEHICLES");
        assertThat(vs.path("vehiclesCompared").asBoolean()).isFalse();
        assertThat(vs.path("vehiclesByType")).isEmpty();
        assertThat(vs.path("orders")).singleElement().satisfies(o -> {
            assertThat(o.path("orderId").asText()).isEqualTo(orderA.orderId().toString());
            assertThat(o.path("vehiclesByType")).isNotEmpty();
        });
        assertThat(vs.path("cartonsByLine")).filteredOn(l -> l.path("orderLineId").asText()
                .equals(orderA.lines().getFirst().lineId().toString())).singleElement().satisfies(l -> {
                    assertThat(l.path("actual").asInt()).isEqualTo(2);
                    assertThat(l.path("estimated").asLong()).isPositive();
                });
        // Only order A's cartons are weighed against its estimate: 2 x 52.5, not order B's carton.
        assertThat(vs.path("weightKg").path("actual").decimalValue()).isEqualByComparingTo("105");
        assertThat(vs.path("volumeMm3").path("estimated").decimalValue()).isPositive();

        // Reopened (LP-11): the PLANNED load is cancelled with the reason.
        dispatch(body(post(PLANS + "/" + id + "/reopening"), "{\"expectedVersion\":" + plan.path("version").asLong()
                + "}")).andExpect(status().isBadRequest());
        plan = step(plan, "/reopening", reason(plan, "the 5 t truck is not available"));
        assertThat(plan.path("status").asText()).isEqualTo("PLANNED");
        assertThat(jdbc.queryForMap("SELECT status, cancel_reason FROM fulfillment.dispatch_load WHERE id = ?",
                load.get("id"))).containsEntry("status", "CANCELLED")
                .satisfies(row -> assertThat((String) row.get("cancel_reason")).contains("the 5 t truck is not available"));

        // Confirmed again; once its vehicle is loading, neither reopened nor cancelled (BR-14). Nothing reaches LOADING
        // any more (XR-2: an assigned trip locks the plan at its handover), so this is a trip loaded before the change.
        plan = step(plan, "/confirmation", version(plan));
        UUID loadId = jdbc.queryForObject("SELECT id FROM fulfillment.dispatch_load WHERE load_plan_vehicle_id = ? AND "
                + "status = 'PLANNED'", UUID.class, vehicleId);
        dispatch(post(BASE + "/loads/" + loadId + "/loading-start")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        tx.executeWithoutResult(s -> TripCrews.loadingOfBefore(jdbc, loadId, "51C-123.45", "Tai", "WB-" + loadId));
        dispatch(get(BASE + "/loads/" + loadId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("LOADING"));
        dispatch(body(post(PLANS + "/" + id + "/reopening"), reason(plan, "x"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_LOADING_STARTED"));
        dispatch(body(post(PLANS + "/" + id + "/cancellation"), reason(plan, "x"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_LOADING_STARTED"));

        // Not loading after all: cancelled - the parcels are free, the load cancelled. Back to PLANNED by hand, its
        // booking of before with it - history written on purpose (fulfillment.replay_history, V20270329000100).
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL fulfillment.replay_history = 'on'");
            jdbc.update("UPDATE fulfillment.dispatch_load SET status = 'PLANNED', loading_started_at = NULL, "
                    + "loading_started_by = NULL, booked_at = NULL, booked_by = NULL, waybill_no = NULL, "
                    + "vehicle_plate = NULL, driver_name = NULL, driver_phone = NULL WHERE id = ?", loadId);
        });
        plan = step(plan, "/cancellation", reason(plan, "customer will collect"));
        assertThat(plan.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.dispatch_load WHERE id = ?", String.class,
                loadId)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_package WHERE load_plan_id = "
                + "?::uuid AND active", Integer.class, id)).isZero();
        JsonNode free = data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()));
        assertThat(free).filteredOn(c -> c.path("shipmentId").asText().equals(shipmentA.toString())).singleElement()
                .satisfies(c -> assertThat(c.path("packageCount").asInt()).isEqualTo(2));
        assertThat(data(dispatch(get(PLANS + "?warehouseId=" + HCM + "&status=CANCELLED")).andExpect(status().isOk()))
                .path("items").findValuesAsText("loadPlanId")).contains(id);
    }

    // ---- BR-09 -------------------------------------------------------------------------------

    @Test
    @DisplayName("BR-09: two plans claiming one shipment at once - exactly one wins, the other is 409 "
            + "LOAD_PLAN_PACKAGE_TAKEN; the database refuses a second live row too; cancelling frees the parcel")
    void oneParcelOneLivePlan() throws Exception {
        UUID shipment = packed(ftlOrder(1))[0];
        JsonNode first = create(createBody(UUID.randomUUID(), List.of(), List.of(truck5t)));
        JsonNode second = create(createBody(UUID.randomUUID(), List.of(), List.of(truck5t)));
        String input = ",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\"" + truck5t + "\"]}";
        List<String> tokens = List.of(token(dispatcher, "WAREHOUSE_STAFF"), token(manager, "WAREHOUSE_MANAGER"));
        List<JsonNode> plans = List.of(first, second);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            int n = i;
            Callable<Integer> claim = () -> {
                go.await();
                return mvc.perform(put(PLANS + "/" + plans.get(n).path("loadPlanId").asText() + "/inputs")
                        .header("Authorization", tokens.get(n)).contentType("application/json")
                        .content("{\"expectedVersion\":" + plans.get(n).path("version").asLong() + input))
                        .andReturn().getResponse().getStatus();
            };
            results.add(pool.submit(claim));
        }
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_package lp JOIN fulfillment.package p "
                + "ON p.id = lp.package_id WHERE p.shipment_id = ? AND lp.active", Integer.class, shipment)).isEqualTo(1);

        JsonNode winner = statuses.get(0) == 200 ? first : second;
        JsonNode loser = winner == first ? second : first;
        winner = data(dispatch(get(PLANS + "/" + winner.path("loadPlanId").asText())).andExpect(status().isOk()));
        loser = data(dispatch(get(PLANS + "/" + loser.path("loadPlanId").asText())).andExpect(status().isOk()));
        dispatch(body(put(PLANS + "/" + loser.path("loadPlanId").asText() + "/inputs"), "{\"expectedVersion\":"
                + loser.path("version").asLong() + input)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PACKAGE_TAKEN"));

        // The partial unique index is the net under the service.
        UUID packageId = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ?", UUID.class,
                shipment);
        String loserId = loser.path("loadPlanId").asText();
        Throwable byHand = catchThrowable(() -> jdbc.update("""
                INSERT INTO fulfillment.load_plan_package (id, load_plan_id, package_id, shipment_id, active, added_at)
                VALUES (gen_random_uuid(), ?::uuid, ?, ?, TRUE, NOW())""", loserId, packageId, shipment));
        assertThat(byHand).hasMessageContaining("uk_load_plan_package_active");

        step(winner, "/cancellation", reason(winner, "plan merged"));
        JsonNode taken = data(dispatch(body(put(PLANS + "/" + loserId + "/inputs"), "{\"expectedVersion\":"
                + loser.path("version").asLong() + input)).andExpect(status().isOk()));
        assertThat(taken.path("packageCount").asInt()).isEqualTo(1);
    }

    // ---- order cancellation, frozen parcels -------------------------------------------------

    @Test
    @DisplayName("a parcel in a plan is frozen (409 PACKAGE_IN_LOAD_PLAN; the trigger refuses it too); its order "
            + "cancelled out of a confirmed plan: the parcel leaves the plan, the plan goes back to PLANNED and its "
            + "PLANNED load is cancelled, the carton is REMOVED (ORDER_CANCELLED) and the shipment cancelled")
    void anOrderCancelledOutOfAConfirmedPlan() throws Exception {
        OrderSummary cancelled = ftlOrder(1);
        UUID[] doomed = packed(cancelled);
        UUID[] kept = packed(ftlOrder(1));
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(doomed[0], kept[0]), List.of(truck5t)));
        plan = step(plan, "/calculation", version(plan));
        plan = step(plan, "/confirmation", version(plan));
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        String id = plan.path("loadPlanId").asText();
        UUID parcel = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ?", UUID.class,
                doomed[0]);
        UUID loadId = jdbc.queryForObject("SELECT l.id FROM fulfillment.dispatch_load l JOIN fulfillment.load_plan_vehicle v "
                + "ON v.id = l.load_plan_vehicle_id WHERE v.load_plan_id = ?::uuid", UUID.class, id);

        // The repack station's taking apart and reopening are gone (4C-7: 404); the freeze is the trigger's now.
        packer(delete(BASE + "/tasks/" + doomed[1] + "/packages/" + parcel)).andExpect(status().isNotFound());
        packer(post(BASE + "/tasks/" + doomed[1] + "/packages/" + parcel + "/reopening")).andExpect(status().isNotFound());
        Throwable byHand = catchThrowable(() -> jdbc.update(
                "UPDATE fulfillment.package SET height_cm = 10 WHERE id = ?", parcel));
        assertThat(byHand).hasMessageContaining("tg_package_in_load_plan");
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.dispatch_load WHERE id = ?", String.class,
                loadId)).isEqualTo("PLANNED");

        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(cancelled.orderId(),
                cancelled.orderNumber(), DemoData.CUSTOMER_ID, "PACKED", "OTHER", "test", BigDecimal.ZERO,
                BigDecimal.ZERO, "VND", coordinator, Instant.now())));
        Await.until("the order's parcel leaves the plan", ASYNC, () -> "ORDER_CANCELLED".equals(jdbc.queryForObject(
                "SELECT release_reason FROM fulfillment.load_plan_package WHERE package_id = ?", String.class, parcel)));
        JsonNode after = data(dispatch(get(PLANS + "/" + id)).andExpect(status().isOk()));
        assertThat(after.path("status").asText()).isEqualTo("PLANNED");
        assertThat(after.path("packageCount").asInt()).isEqualTo(1);
        assertThat(after.path("placedCount").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT status, cancel_reason FROM fulfillment.dispatch_load WHERE id = ?", loadId))
                .containsEntry("status", "CANCELLED");
        assertThat(jdbc.queryForMap("SELECT status, removal_reason, shipment_id FROM fulfillment.package WHERE id = ?",
                parcel)).as("the carton of a cancelled shipment is removed with it, in no shipment")
                .containsEntry("status", "REMOVED").containsEntry("removal_reason", "ORDER_CANCELLED")
                .containsEntry("shipment_id", null);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class, doomed[0]))
                .isEqualTo("CANCELLED");
        // Review of #161 ("bỏ kiện & tính lại"): the vehicle that lost the parcel is flagged; the plan is confirmed only
        // once it is recalculated.
        assertThat(after.path("vehicles").get(0).path("needsRecalculation").asBoolean()).isTrue();
        dispatch(body(post(PLANS + "/" + id + "/confirmation"), version(after))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_NEEDS_RECALCULATION"));
        after = step(after, "/vehicles/1/recalculation", version(after));
        assertThat(after.path("vehicles").get(0).path("needsRecalculation").asBoolean()).isFalse();
        assertThat(step(after, "/confirmation", version(after)).path("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("review of #161, LP-4 across plans: an order that may not ship in parts, with a second shipment in no "
            + "plan, is refused at acknowledgement and confirmation (409 ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED); with both "
            + "its shipments in the plan it is confirmed")
    void anOrderLeavesWholeWithItsPlan() throws Exception {
        OrderSummary order = ftlOrder(2);
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", order.orderId()));
        // Packed in two shipments while Sales allowed it: one carton, then the other.
        UUID task = UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + order.orderId()
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId").asText());
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan "
                        + "FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        List<UUID> shipments = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            shipments.add(parts.ship(task, 1));
        }
        // Sales withdraws it: the order now leaves whole.
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = FALSE WHERE id = ?", order.orderId()));

        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(shipments.get(0)), List.of(truck5t)));
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("unplacedCount").asInt()).as("nothing left on the tray").isZero();
        String id = plan.path("loadPlanId").asText();
        dispatch(body(post(PLANS + "/" + id + "/unplaced-acknowledgement"), version(plan)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"));
        dispatch(body(post(PLANS + "/" + id + "/confirmation"), version(plan))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(order.orderNumber()));

        plan = data(dispatch(body(put(PLANS + "/" + id + "/inputs"), "{\"expectedVersion\":" + plan.path("version")
                .asLong() + ",\"shipmentIds\":" + ids(shipments) + ",\"vehicleTypeIds\":[\"" + truck5t + "\"]}"))
                .andExpect(status().isOk()));
        plan = step(plan, "/calculation", version(plan));
        assertThat(step(plan, "/confirmation", version(plan)).path("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("review of #161: claiming takes the order's task lock first, as the order cancellation does - a claim "
            + "waits while a cancellation holds it; a cancellation after the claim releases the parcel before voiding "
            + "it, and the listener does not trip over tg_package_in_load_plan")
    void claimAndOrderCancellationDoNotInterleave() throws Exception {
        OrderSummary order = ftlOrder(1);
        UUID[] packedShipment = packed(order);
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(), List.of(truck5t)));
        String token = token(dispatcher, "WAREHOUSE_STAFF");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<?> holder = pool.submit(() -> tx.executeWithoutResult(s -> {
            jdbc.queryForList("SELECT id FROM fulfillment.pick WHERE order_id = ? FOR UPDATE", order.orderId());
            locked.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        locked.await();
        long version = plan.path("version").asLong();
        Future<Integer> claim = pool.submit(() -> mvc.perform(put(PLANS + "/" + plan.path("loadPlanId").asText()
                + "/inputs").header("Authorization", token).contentType("application/json").content(
                "{\"expectedVersion\":" + version + ",\"shipmentIds\":[\"" + packedShipment[0]
                        + "\"],\"vehicleTypeIds\":[\"" + truck5t + "\"]}")).andReturn().getResponse().getStatus());
        Thread.sleep(1500);
        assertThat(claim.isDone()).as("the claim waits for the order's task lock").isFalse();
        release.countDown();
        holder.get();
        assertThat(claim.get()).isEqualTo(200);
        pool.shutdown();

        UUID parcel = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ?", UUID.class,
                packedShipment[0]);
        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(order.orderId(), order.orderNumber(),
                DemoData.CUSTOMER_ID, "PACKED", "OTHER", "test", BigDecimal.ZERO, BigDecimal.ZERO, "VND", coordinator,
                Instant.now())));
        // A labelled carton is not voided: the order cannot be cancelled once it is (08 BR-04), so this path only cleans up
        // what a cancellation written around that rule leaves - the shipment is cancelled, the carton leaves the plan.
        Await.until("the carton leaves the plan", ASYNC, () -> "ORDER_CANCELLED".equals(jdbc.queryForObject(
                "SELECT release_reason FROM fulfillment.load_plan_package WHERE package_id = ?", String.class, parcel)));
        assertThat(jdbc.queryForObject("SELECT release_reason FROM fulfillment.load_plan_package WHERE package_id = ?",
                String.class, parcel)).isEqualTo("ORDER_CANCELLED");
    }

    @Test
    @DisplayName("what fits no vehicle type is unplaced with its reason (a big carton on a pickup is TOO_LARGE); a PLANNED "
            + "plan whose inputs change goes back to DRAFT with no vehicle")
    void unplacedReasonsAndInputs() throws Exception {
        UUID shipment = packed(ftlOrder(1))[0];
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(shipment), List.of(pickup)));
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("status").asText()).isEqualTo("PLANNED");
        assertThat(plan.path("vehicles")).isEmpty();
        assertThat(plan.path("packages").get(0).path("unplacedReason").asText()).isEqualTo("TOO_LARGE");
        dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + "/confirmation"), version(plan)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_EMPTY"));

        plan = data(dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/inputs"), "{\"expectedVersion\":"
                + plan.path("version").asLong() + ",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\""
                + truck5t + "\"],\"selectionMode\":\"FEWEST_VEHICLES\"}")).andExpect(status().isOk()));
        assertThat(plan.path("status").asText()).isEqualTo("DRAFT");
        assertThat(plan.path("selectionMode").asText()).isEqualTo("FEWEST_VEHICLES");
        assertThat(plan.path("vehicles")).isEmpty();
        assertThat(plan.path("packages").get(0).path("unplacedReason").isTextual()).as("cleared").isFalse();
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("placedCount").asInt()).isEqualTo(1);
    }

    // ---- who may -----------------------------------------------------------------------------

    @Test
    @DisplayName("permissions and warehouse scope: the coordinator reads but does not plan (403); Sales and a customer "
            + "403; warehouse staff of another warehouse get OUT_OF_DATA_SCOPE for this warehouse's plans and candidates")
    void whoMay() throws Exception {
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(), List.of(truck5t)));
        String url = PLANS + "/" + plan.path("loadPlanId").asText();
        oc(get(url)).andExpect(status().isOk());
        oc(get(PLANS)).andExpect(status().isOk());
        as(sales, "SALES_STAFF", body(post(PLANS), createBody(UUID.randomUUID(), List.of(), List.of())))
                .andExpect(status().isForbidden());
        as(sales, "SALES_STAFF", body(post(url + "/calculation"), version(plan))).andExpect(status().isForbidden());
        as(sales, "SALES_STAFF", get(url)).andExpect(status().isForbidden());
        as(customerUser, "CUSTOMER", get(PLANS)).andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(url)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(url + "/vehicles/1/layout")).andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(url + "/vehicles/1/loading-sheet.pdf"))
                .andExpect(status().isForbidden());
        as(sales, "SALES_STAFF", get(url + "/vehicles/1/loading-sheet.pdf")).andExpect(status().isForbidden());
        as(customerUser, "CUSTOMER", get(url + "/vehicles/1/loading-sheet.pdf")).andExpect(status().isForbidden());
        oc(get(url + "/vehicles/1/loading-sheet.pdf")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_PLAN_TRANSITION"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(url + "/cancellation"), reason(plan, "x")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(BASE + "/load-plan-candidates?warehouseId=" + HCM))
                .andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(PLANS), createBody(UUID.randomUUID(), List.of(),
                List.of()))).andExpect(status().isForbidden());
        assertThat(data(as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(PLANS)).andExpect(status().isOk()))
                .path("items").findValuesAsText("loadPlanId")).doesNotContain(plan.path("loadPlanId").asText());
        dispatch(get(PLANS + "/" + UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_NOT_FOUND"));
        as(manager, "WAREHOUSE_MANAGER", body(post(url + "/cancellation"), reason(plan, "not needed")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));
    }

    // ---- previews: "tính thử rồi mới lưu" (XEP-THU) -----------------------------------------------

    @Autowired com.stockflow.fulfillment.internal.repository.LoadPlanPreviewJpaRepository previewRows;

    /** A PLANNED plan of two orders' cartons, one of them (order B's) put on the tray by hand: a layout a calculation changes. */
    private record Edited(JsonNode plan, UUID shipmentA, UUID shipmentB, List<String> cartonsOfA, String cartonB,
                          String sku) { }

    private Edited editedPlan() throws Exception {
        UUID shipmentA = packed(ftlOrder(2))[0];
        UUID shipmentB = packed(ftlOrder(1))[0];
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(shipmentA, shipmentB), List.of(truck5t)));
        plan = step(plan, "/calculation", version(plan));
        List<String> cartonsOfA = new ArrayList<>();
        String cartonB = null;
        for (JsonNode p : plan.path("packages")) {
            if (p.path("shipmentId").asText().equals(shipmentB.toString())) {
                cartonB = p.path("packageId").asText();
            } else {
                cartonsOfA.add(p.path("packageId").asText());
            }
        }
        // The floor layout of the whole flow: order A's two cartons side by side, order B's one on the tray.
        plan = data(dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/placements"), edit(plan,
                List.of(box(cartonsOfA.get(0), 0, 0, 0, 950, 900, 2150), box(cartonsOfA.get(1), 950, 0, 0, 950, 900,
                        2150)), List.of(cartonB)))).andExpect(status().isOk()));
        assertThat(plan.path("unplacedCount").asInt()).isEqualTo(1);
        return new Edited(plan, shipmentA, shipmentB, cartonsOfA, cartonB, cupOf(DemoData.CUSTOMER_ID).sku());
    }

    private String planUrl(JsonNode plan) {
        return PLANS + "/" + plan.path("loadPlanId").asText();
    }

    private JsonNode preview(JsonNode plan, String requestBody) throws Exception {
        return data(dispatch(body(post(planUrl(plan) + "/previews"), requestBody)).andExpect(status().isOk()));
    }

    private JsonNode accept(JsonNode plan, JsonNode preview) throws Exception {
        return data(dispatch(body(post(planUrl(plan) + "/previews/" + preview.path("previewId").asText()
                + "/acceptance"), "{\"expectedVersion\":" + preview.path("baseVersion").asLong() + "}"))
                .andExpect(status().isOk()));
    }

    private JsonNode current(JsonNode plan) throws Exception {
        return data(dispatch(get(planUrl(plan))).andExpect(status().isOk()));
    }

    /** Every row a calculation or an edit of the plan writes, whole: any change at all makes two of these differ. */
    private Map<String, Object> rowsOf(JsonNode plan, UUID... shipments) {
        UUID id = UUID.fromString(plan.path("loadPlanId").asText());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("header", jdbc.queryForMap("SELECT * FROM fulfillment.load_plan WHERE id = ?", id));
        out.put("types", jdbc.queryForList("SELECT * FROM fulfillment.load_plan_vehicle_type WHERE load_plan_id = ? "
                + "ORDER BY id", id));
        out.put("vehicles", jdbc.queryForList("SELECT * FROM fulfillment.load_plan_vehicle WHERE load_plan_id = ? "
                + "ORDER BY id", id));
        out.put("placements", jdbc.queryForList("SELECT * FROM fulfillment.load_placement WHERE load_plan_id = ? "
                + "ORDER BY id", id));
        out.put("members", jdbc.queryForList("SELECT * FROM fulfillment.load_plan_package WHERE load_plan_id = ? "
                + "ORDER BY id", id));
        for (UUID shipment : shipments) {
            out.put("cartons of " + shipment, jdbc.queryForList("SELECT * FROM fulfillment.package WHERE shipment_id = ? "
                    + "ORDER BY id", shipment));
        }
        return out;
    }

    /** What the screen draws of a plan: the vehicles, and every carton's place or reason. */
    private static Map<String, String> shown(JsonNode plan) {
        Map<String, String> out = new LinkedHashMap<>();
        plan.path("vehicles").forEach(v -> out.put("vehicle " + v.path("seq").asInt(), v.path("vehicleTypeId").asText()
                + " n=" + v.path("packageCount").asInt() + " vol=" + v.path("usedVolumeMm3").asLong() + " kg="
                + v.path("usedWeightKg").decimalValue().stripTrailingZeros().toPlainString()));
        plan.path("packages").forEach(p -> out.put("package " + p.path("packageId").asText(), "seq="
                + p.path("vehicleSeq").asText("-") + " reason=" + p.path("unplacedReason").asText("-")));
        return out;
    }

    private static Map<String, String> drawn(JsonNode layouts) {
        Map<String, String> out = new LinkedHashMap<>();
        layouts.forEach(l -> l.path("boxes").forEach(b -> out.put(b.path("ref").asText(), "vehicle " + l.path("seq").asInt()
                + " " + b.path("xMm").asInt() + "," + b.path("yMm").asInt() + "," + b.path("zMm").asInt() + " "
                + b.path("wMm").asInt() + "x" + b.path("hMm").asInt() + "x" + b.path("dMm").asInt() + " "
                + b.path("orientation").asText())));
        return out;
    }

    @Test
    @DisplayName("XEP-THU: a whole-plan preview shows the new layout and writes nothing; saving it stores exactly "
            + "that layout, audited; it can be saved once")
    void aWholePlanPreviewIsShownThenSaved() throws Exception {
        Edited e = editedPlan();
        JsonNode plan = e.plan();
        Map<String, Object> before = rowsOf(plan, e.shipmentA(), e.shipmentB());

        JsonNode preview = preview(plan, version(plan));

        // Shown: every carton on the vehicle, the tray empty - not what is stored.
        assertThat(preview.path("kind").asText()).isEqualTo("PLAN");
        assertThat(preview.path("vehicleSeq").isNumber()).isFalse();
        assertThat(preview.path("baseVersion").asLong()).isEqualTo(plan.path("version").asLong());
        assertThat(Instant.parse(preview.path("expiresAt").asText())).isAfter(Instant.now().plus(Duration.ofMinutes(25)))
                .isBefore(Instant.now().plus(Duration.ofMinutes(31)));
        JsonNode shownPlan = preview.path("plan");
        assertThat(shownPlan.path("status").asText()).isEqualTo("PLANNED");
        assertThat(shownPlan.path("version").asLong()).isEqualTo(plan.path("version").asLong());
        assertThat(shownPlan.path("placedCount").asInt()).isEqualTo(3);
        assertThat(shownPlan.path("unplacedCount").asInt()).isZero();
        assertThat(shownPlan.path("vehicles")).hasSize(1);
        assertThat(shownPlan.path("vehicles").get(0).path("load").isMissingNode()
                || shownPlan.path("vehicles").get(0).path("load").isNull()).isTrue();
        assertThat(preview.path("layouts")).hasSize(1);
        assertThat(preview.path("layouts").get(0).path("boxes")).hasSize(3);
        assertThat(shownPlan.path("solverMeta").path("algorithm").asText()).isNotBlank();

        // Nothing of the plan was written: not the header or its version, not a vehicle, a placement, a member, a carton.
        assertThat(rowsOf(plan, e.shipmentA(), e.shipmentB())).isEqualTo(before);
        JsonNode stored = current(plan);
        assertThat(stored.path("version").asLong()).isEqualTo(plan.path("version").asLong());
        assertThat(stored.path("unplacedCount").asInt()).isEqualTo(1);
        assertThat(shown(stored)).isEqualTo(shown(plan));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_preview WHERE load_plan_id = ?::uuid",
                Long.class, plan.path("loadPlanId").asText())).isEqualTo(1);

        // Saved: the plan is the preview's, version moved, calculated by whoever saved it.
        JsonNode saved = accept(plan, preview);
        assertThat(saved.path("status").asText()).isEqualTo("PLANNED");
        assertThat(saved.path("version").asLong()).isGreaterThan(plan.path("version").asLong());
        assertThat(shown(saved)).isEqualTo(shown(shownPlan));
        assertThat(shown(current(plan))).isEqualTo(shown(shownPlan));
        assertThat(drawn(data(dispatch(get(planUrl(plan) + "/layouts")).andExpect(status().isOk()))))
                .isEqualTo(drawn(preview.path("layouts")));
        assertThat(saved.path("solverMeta").path("algorithm").asText()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT calculated_by FROM fulfillment.load_plan WHERE id = ?::uuid", UUID.class,
                plan.path("loadPlanId").asText())).isEqualTo(dispatcher);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_preview WHERE load_plan_id = ?::uuid",
                Long.class, plan.path("loadPlanId").asText())).isZero();

        // Once only; and the audit trail says what was saved.
        dispatch(body(post(planUrl(plan) + "/previews/" + preview.path("previewId").asText() + "/acceptance"),
                "{\"expectedVersion\":" + saved.path("version").asLong() + "}")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PREVIEW_NOT_FOUND"));
        Map<String, Object> audit = jdbc.queryForMap("""
                SELECT action, outcome, details FROM platform.audit_log
                 WHERE resource_type = 'load-plan' AND resource_id = ? AND outcome = 'SUCCESS' AND details LIKE ?""",
                plan.path("loadPlanId").asText(), "%" + preview.path("previewId").asText() + "%");
        assertThat(audit).containsEntry("action", "TRANSITION").containsEntry("outcome", "SUCCESS");
        JsonNode auditDetails = json.readTree((String) audit.get("details"));
        assertThat(auditDetails.path("kind").asText()).isEqualTo("PLAN");
        assertThat(auditDetails.path("vehicles").asInt()).isEqualTo(1);
        assertThat(auditDetails.path("unplaced").asInt()).isZero();
        assertThat(auditDetails.path("previewId").asText()).isEqualTo(preview.path("previewId").asText());
    }

    @Test
    @DisplayName("XEP-THU: a preview is stale once the plan moved - 409 OPTIMISTIC_LOCK with the version it was made on, "
            + "LOAD_PLAN_PREVIEW_STALE with the new one - and saving it then writes nothing; a DRAFT plan is previewed too")
    void aPreviewGoesStaleWhenThePlanMoves() throws Exception {
        Edited e = editedPlan();
        JsonNode plan = e.plan();
        JsonNode preview = preview(plan, version(plan));
        // Somebody else puts the carton on the vehicle's other side meanwhile: the plan's version moves.
        JsonNode moved = step(plan, "/vehicles/1/recalculation", "{\"expectedVersion\":" + plan.path("version").asLong()
                + ",\"addPackageIds\":[\"" + e.cartonB() + "\"]}");
        Map<String, Object> before = rowsOf(moved, e.shipmentA(), e.shipmentB());

        dispatch(body(post(planUrl(plan) + "/previews/" + preview.path("previewId").asText() + "/acceptance"),
                "{\"expectedVersion\":" + preview.path("baseVersion").asLong() + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        dispatch(body(post(planUrl(plan) + "/previews/" + preview.path("previewId").asText() + "/acceptance"),
                "{\"expectedVersion\":" + moved.path("version").asLong() + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PREVIEW_STALE"));
        assertThat(rowsOf(moved, e.shipmentA(), e.shipmentB())).isEqualTo(before);
        // A preview asked on the old version is refused outright.
        dispatch(body(post(planUrl(plan) + "/previews"), version(plan))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        // A DRAFT plan (shipments chosen, never calculated) is previewed and saved the same way.
        UUID shipment = packed(ftlOrder(1))[0];
        JsonNode draft = create(createBody(UUID.randomUUID(), List.of(shipment), List.of(truck5t)));
        JsonNode draftPreview = preview(draft, version(draft));
        assertThat(current(draft).path("status").asText()).isEqualTo("DRAFT");
        assertThat(current(draft).path("vehicles")).isEmpty();
        assertThat(accept(draft, draftPreview).path("status").asText()).isEqualTo("PLANNED");
    }

    @Test
    @DisplayName("XEP-THU: a preview with new inputs changes nothing - the plan keeps its shipments, mode, PLANNED "
            + "status, vehicles, and the new cartons keep their measures - until it is saved, when all of it applies at once")
    void aPreviewWithInputsAppliesTheInputsOnlyWhenSaved() throws Exception {
        UUID shipmentA = packed(ftlOrder(2))[0];
        UUID shipmentB = packed(ftlOrder(1))[0];
        String sku = cupOf(DemoData.CUSTOMER_ID).sku();
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(shipmentA), List.of(truck5t)));
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("vehicles")).hasSize(1);
        // 08 edge case: the carton spec is corrected after the check - order B's free cartons take it as they join a
        // plan, order A's, held by this one, keep the size their layout was computed from.
        CartonStationSupport.correctCartonSize(tx, jdbc, sku, "200", "90", "80", "50");
        Map<String, Object> before = rowsOf(plan, shipmentA, shipmentB);
        String inputs = "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"inputs\":{\"shipmentIds\":["
                + "\"" + shipmentA + "\",\"" + shipmentB + "\"],\"vehicleTypeIds\":[\"" + truck5t
                + "\"],\"selectionMode\":\"FEWEST_VEHICLES\"}}";

        JsonNode preview = preview(plan, inputs);

        assertThat(preview.path("kind").asText()).isEqualTo("PLAN_WITH_INPUTS");
        JsonNode shownPlan = preview.path("plan");
        assertThat(shownPlan.path("status").asText()).isEqualTo("PLANNED");
        assertThat(shownPlan.path("packageCount").asInt()).isEqualTo(3);
        assertThat(shownPlan.path("selectionMode").asText()).isEqualTo("FEWEST_VEHICLES");
        assertThat(shownPlan.path("shipments")).hasSize(2);
        assertThat(shownPlan.path("version").asLong()).isEqualTo(plan.path("version").asLong());
        // Drawn with the corrected size, which the saved plan's cartons of order B do not have yet.
        JsonNode cartonOfB = null;
        for (JsonNode p : shownPlan.path("packages")) {
            if (p.path("shipmentId").asText().equals(shipmentB.toString())) {
                cartonOfB = p;
            }
        }
        assertThat(cartonOfB).isNotNull();
        assertThat(cartonOfB.path("lengthMm").asInt()).isEqualTo(2000);
        assertThat(cartonOfB.path("widthMm").asInt()).isEqualTo(900);
        assertThat(cartonOfB.path("heightMm").asInt()).isEqualTo(800);
        // Nothing written: the plan, its rows, the parcels it was offered - their measures included.
        assertThat(rowsOf(plan, shipmentA, shipmentB)).isEqualTo(before);
        JsonNode stored = current(plan);
        assertThat(stored.path("status").asText()).isEqualTo("PLANNED");
        assertThat(stored.path("selectionMode").asText()).isEqualTo("SINGLE_TYPE");
        assertThat(stored.path("packageCount").asInt()).isEqualTo(2);
        assertThat(stored.path("vehicles")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_package lp JOIN fulfillment.package p "
                + "ON p.id = lp.package_id WHERE p.shipment_id = ? AND lp.active", Integer.class, shipmentB)).isZero();
        assertThat(jdbc.queryForObject("SELECT length_cm FROM fulfillment.package WHERE shipment_id = ?",
                BigDecimal.class, shipmentB)).isEqualByComparingTo("215");

        // Another plan takes order B first: saving this preview is refused whole (BR-09), the preview stays.
        JsonNode rival = create(createBody(UUID.randomUUID(), List.of(shipmentB), List.of(truck5t)));
        dispatch(body(post(planUrl(plan) + "/previews/" + preview.path("previewId").asText() + "/acceptance"),
                "{\"expectedVersion\":" + preview.path("baseVersion").asLong() + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PACKAGE_TAKEN"));
        assertThat(rowsOf(plan, shipmentA)).isEqualTo(Map.of("header", before.get("header"), "types", before.get("types"),
                "vehicles", before.get("vehicles"), "placements", before.get("placements"), "members",
                before.get("members"), "cartons of " + shipmentA, before.get("cartons of " + shipmentA)));
        step(rival, "/cancellation", reason(rival, "plan of order B is made again below"));

        // Free again: saved - inputs, new measures and layout together; nobody saw a DRAFT in between.
        JsonNode saved = accept(plan, preview);
        assertThat(saved.path("status").asText()).isEqualTo("PLANNED");
        assertThat(saved.path("selectionMode").asText()).isEqualTo("FEWEST_VEHICLES");
        assertThat(saved.path("packageCount").asInt()).isEqualTo(3);
        assertThat(saved.path("placedCount").asInt()).isEqualTo(3);
        assertThat(shown(saved)).isEqualTo(shown(shownPlan));
        assertThat(jdbc.queryForObject("SELECT length_cm FROM fulfillment.package WHERE shipment_id = ?",
                BigDecimal.class, shipmentB)).isEqualByComparingTo("200");
        assertThat(jdbc.queryForList("SELECT DISTINCT length_cm FROM fulfillment.package WHERE shipment_id = ?",
                BigDecimal.class, shipmentA)).singleElement().satisfies(l -> assertThat(l).isEqualByComparingTo("215"));
        JsonNode auditDetails = json.readTree(jdbc.queryForObject("""
                SELECT details FROM platform.audit_log WHERE resource_type = 'load-plan' AND resource_id = ?
                   AND outcome = 'SUCCESS' AND details LIKE ?""", String.class, plan.path("loadPlanId").asText(),
                "%" + preview.path("previewId").asText() + "%"));
        assertThat(auditDetails.path("kind").asText()).isEqualTo("PLAN_WITH_INPUTS");
    }

    @Test
    @DisplayName("XEP-THU: a vehicle preview puts the tray's carton in and shows the whole plan, writing nothing; "
            + "saving it stores that vehicle as shown")
    void aVehiclePreviewIsShownThenSaved() throws Exception {
        Edited e = editedPlan();
        JsonNode plan = e.plan();
        Map<String, Object> before = rowsOf(plan, e.shipmentA(), e.shipmentB());
        String request = "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"addPackageIds\":[\""
                + e.cartonB() + "\"]}";

        JsonNode preview = data(dispatch(body(post(planUrl(plan) + "/vehicles/1/previews"), request))
                .andExpect(status().isOk()));

        assertThat(preview.path("kind").asText()).isEqualTo("VEHICLE");
        assertThat(preview.path("vehicleSeq").asInt()).isEqualTo(1);
        assertThat(preview.path("baseVersion").asLong()).isEqualTo(plan.path("version").asLong());
        assertThat(preview.path("plan").path("placedCount").asInt()).isEqualTo(3);
        assertThat(preview.path("plan").path("unplacedCount").asInt()).isZero();
        assertThat(preview.path("layouts")).hasSize(1);
        assertThat(rowsOf(plan, e.shipmentA(), e.shipmentB())).isEqualTo(before);
        assertThat(current(plan).path("unplacedCount").asInt()).isEqualTo(1);

        JsonNode saved = accept(plan, preview);
        assertThat(saved.path("unplacedCount").asInt()).isZero();
        assertThat(shown(saved)).isEqualTo(shown(preview.path("plan")));
        assertThat(drawn(data(dispatch(get(planUrl(plan) + "/layouts")).andExpect(status().isOk()))))
                .isEqualTo(drawn(preview.path("layouts")));
        // The refusals of the direct recalculation: a vehicle that is not there, a carton not on the tray.
        dispatch(body(post(planUrl(plan) + "/vehicles/7/previews"), version(saved))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_VEHICLE_NOT_FOUND"));
        dispatch(body(post(planUrl(plan) + "/vehicles/1/previews"), "{\"expectedVersion\":"
                + saved.path("version").asLong() + ",\"addPackageIds\":[\"" + e.cartonB() + "\"]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("XEP-THU: discard is 204 twice and only touches the caller's own preview; another user cannot save "
            + "it (404); an expired one cannot be saved and the purge deletes it, not the live ones")
    void discardingOwnershipAndExpiry() throws Exception {
        Edited e = editedPlan();
        JsonNode plan = e.plan();
        String url = planUrl(plan);

        JsonNode mine = preview(plan, version(plan));
        String mineUrl = url + "/previews/" + mine.path("previewId").asText();
        // The manager of the same warehouse is not the creator: 404 to save, a silent 204 to discard, nothing touched.
        oc(body(post(mineUrl + "/acceptance"), "{\"expectedVersion\":" + mine.path("baseVersion").asLong() + "}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PREVIEW_NOT_FOUND"));
        oc(delete(mineUrl)).andExpect(status().isNoContent());
        assertThat(previewRows.existsById(UUID.fromString(mine.path("previewId").asText()))).isTrue();
        // Their own does not disturb mine: one live preview per plan and user.
        JsonNode theirs = data(oc(body(post(url + "/previews"), version(plan))).andExpect(status().isOk()));
        assertThat(previewRows.existsById(UUID.fromString(mine.path("previewId").asText()))).isTrue();
        // A second of mine replaces my first.
        JsonNode second = preview(plan, version(plan));
        assertThat(previewRows.existsById(UUID.fromString(mine.path("previewId").asText()))).isFalse();
        dispatch(body(post(mineUrl + "/acceptance"), "{\"expectedVersion\":" + mine.path("baseVersion").asLong() + "}"))
                .andExpect(status().isNotFound());

        // Expired: not saved, and the purge deletes it - only it.
        String secondId = second.path("previewId").asText();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.load_plan_preview SET created_at = NOW() - INTERVAL "
                + "'2 hours', expires_at = NOW() - INTERVAL '1 hour' WHERE id = ?::uuid", secondId));
        dispatch(body(post(url + "/previews/" + secondId + "/acceptance"), "{\"expectedVersion\":"
                + second.path("baseVersion").asLong() + "}")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PREVIEW_NOT_FOUND"));
        Integer purged = tx.execute(s -> previewRows.deleteExpired(Instant.now()));
        assertThat(purged).isGreaterThanOrEqualTo(1);
        assertThat(previewRows.existsById(UUID.fromString(secondId))).isFalse();
        assertThat(previewRows.existsById(UUID.fromString(theirs.path("previewId").asText()))).isTrue();

        // Discard: 204, twice, and the plan is as it was.
        Map<String, Object> before = rowsOf(plan, e.shipmentA(), e.shipmentB());
        JsonNode third = preview(plan, version(plan));
        String thirdUrl = url + "/previews/" + third.path("previewId").asText();
        dispatch(delete(thirdUrl)).andExpect(status().isNoContent());
        dispatch(delete(thirdUrl)).andExpect(status().isNoContent());
        assertThat(previewRows.existsById(UUID.fromString(third.path("previewId").asText()))).isFalse();
        assertThat(rowsOf(plan, e.shipmentA(), e.shipmentB())).isEqualTo(before);
        // A plan that does not exist is not a success.
        dispatch(delete(PLANS + "/" + UUID.randomUUID() + "/previews/" + UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_NOT_FOUND"));
    }

    @Test
    @DisplayName("XEP-THU permissions: the four preview calls need fulfillment-load-plans:UPDATE (Sales, a customer: 403) "
            + "and the plan's warehouse (another warehouse's staff: OUT_OF_DATA_SCOPE)")
    void whoMayPreview() throws Exception {
        JsonNode plan = create(createBody(UUID.randomUUID(), List.of(), List.of(truck5t)));
        String url = planUrl(plan);
        UUID anyPreview = UUID.randomUUID();
        for (var caller : List.of(Map.entry(sales, "SALES_STAFF"), Map.entry(customerUser, "CUSTOMER"))) {
            as(caller.getKey(), caller.getValue(), body(post(url + "/previews"), version(plan))).andExpect(status().isForbidden());
            as(caller.getKey(), caller.getValue(), body(post(url + "/vehicles/1/previews"), version(plan)))
                    .andExpect(status().isForbidden());
            as(caller.getKey(), caller.getValue(), body(post(url + "/previews/" + anyPreview + "/acceptance"), version(plan)))
                    .andExpect(status().isForbidden());
            as(caller.getKey(), caller.getValue(), delete(url + "/previews/" + anyPreview)).andExpect(status().isForbidden());
        }
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(url + "/previews"), version(plan)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(url + "/vehicles/1/previews"), version(plan)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", delete(url + "/previews/" + anyPreview)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        // Nothing to calculate yet is the direct calculation's refusal too.
        dispatch(body(post(url + "/previews"), version(plan))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_EMPTY"));
        dispatch(body(post(PLANS + "/" + UUID.randomUUID() + "/previews"), "{\"expectedVersion\":0}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_NOT_FOUND"));
        dispatch(body(post(url + "/previews"), "{}")).andExpect(status().isBadRequest());
    }

    private static String pdfText(byte[] pdf) throws Exception {
        try (var document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }
}
