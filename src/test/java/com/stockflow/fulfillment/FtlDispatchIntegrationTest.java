package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.OrderCancelled;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.Await;
import com.stockflow.order.internal.domain.WindowChangeReason;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.ChatRows;
import com.stockflow.support.WithCurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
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
import java.time.LocalDate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-truckload dispatch per vehicle (SCRUM-392; kltn-docs 09 §4.2 step 5, §5, BR-14, BR-15; LP-3, LP-11, LP2-1 and
 * the PR E guidance of the #161 review) through the real filter chain, permission aspect, solver and database: one
 * shipment across two vehicles booked, loaded, scanned (a wrong vehicle's parcel refused, a missing kit part blocking)
 * and signed one by one - the shipment handed over at the last signature and the plan DISPATCHED; booking cancelled
 * before and refused after loading; reopening cancels booked vehicles; an order cancelled while its vehicle loads; a
 * shipment split at confirmation; permissions and warehouse scope.
 *
 * <p>Its own context, hence its own database.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S",
        "stockflow.test.context=ftl-dispatch",
        // 3-2: waybill files are scanned as every upload is; no ClamAV runs in tests.
        "stockflow.upload-inspection.enabled=false"})
class FtlDispatchIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(15);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String ORDERS = "/api/v1/orders";
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    private static final String LOADS = BASE + "/loads";

    @Autowired MockMvc mvc;
    private CartonStationSupport.Parts parts;
    @MockitoBean JwtDecoder decoder;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.stockflow.common.storage.StagedUploads staged;
    @Autowired com.stockflow.common.storage.FileTransfers transfers;
    @Autowired OrderService orders;
    @Autowired CustomerService customers;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID coordinator;
    private UUID sales;
    private UUID picker;
    private UUID dispatcher;
    private UUID elsewhereWarehouse;
    private UUID dispatcherElsewhere;
    private UUID truck5t;
    private UUID truck1t25;
    private UUID ghn;
    private UUID ghtk;

    @BeforeEach
    void setUp() {
        com.stockflow.support.OutcomeEvidenceUploads.acceptAsPdf(staged, transfers);
        parts = new CartonStationSupport.Parts(this::packer, tx, jdbc, json);
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        sales = staff("SALES_STAFF");
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        elsewhereWarehouse = tx.execute(s -> otherWarehouse());
        dispatcherElsewhere = staff("WAREHOUSE_STAFF", elsewhereWarehouse);
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        truck1t25 = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-1T25'",
                UUID.class);
        // Truck hirers of the test's own: the parcel carriers are retired (V20261108001300).
        ghn = tx.execute(s -> ReferenceRows.truckCarrier(entityManager, "Xe tải Nhanh"));
        ghtk = tx.execute(s -> ReferenceRows.truckCarrier(entityManager, "Xe tải Tiết Kiệm"));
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

    /** What the retired order coordinator did for the customer - cancelling an order, say - Sales does now. */
    private ResultActions sales(MockHttpServletRequestBuilder request) throws Exception {
        return as(sales, "SALES_STAFF", request);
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

    /** A JSON body; an outcome that needs evidence gets one upload (decision 2026-12-04, OutcomeEvidenceUploads). */
    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content)
                .with(com.stockflow.support.OutcomeEvidenceUploads.attached());
    }

    /**
     * The order's goods, as whole sealed cartons of its SKU's carton unit: an order is given whole cartons only (team
     * plan 4C-2), so loose units would not be allocated and the order would draw on the shared demo cartons.
     * Received long ago, so the allocator hands them out first (FIFO).
     */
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
     * customer's, 14 BR-04), its carton the big one the truck maths below were measured with (215 x 95 x 90 cm,
     * 52.5 kg).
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
    private UUID[] packed(OrderSummary order, boolean kits) throws Exception {
        UUID task = picked(order);
        // The check station (4C-6): start, scan the LPN of every picked carton, label, complete: one shipment.
        UUID shipment = CartonStationSupport.ship(this::packer, jdbc, json, task, null);
        return new UUID[] {shipment, task};
    }

    /** The order's task created, every carton picked to dispatch: the task PICKED, at the check station. */
    private UUID picked(OrderSummary order) throws Exception {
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
        return task;
    }

    private static String ids(List<UUID> ids) {
        return ids.stream().map(id -> "\"" + id + "\"").reduce((a, b) -> a + "," + b).map(s -> "[" + s + "]")
                .orElse("[]");
    }

    private JsonNode plan(List<UUID> shipments, UUID type) throws Exception {
        return data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\"" + HCM
                + "\",\"shipmentIds\":" + ids(shipments) + ",\"vehicleTypeIds\":[\"" + type
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isCreated()));
    }

    private JsonNode step(JsonNode plan, String path, String content) throws Exception {
        return data(dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + path), content))
                .andExpect(status().isOk()));
    }

    private static String version(JsonNode plan) {
        return "{\"expectedVersion\":" + plan.path("version").asLong() + "}";
    }

    /** A plan of these shipments on this vehicle type, calculated and confirmed. */
    private JsonNode confirmed(List<UUID> shipments, UUID type) throws Exception {
        JsonNode plan = plan(shipments, type);
        plan = step(plan, "/calculation", version(plan));
        plan = step(plan, "/confirmation", version(plan));
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        return plan;
    }

    private String loadOf(JsonNode plan, int seq) {
        for (JsonNode v : plan.path("vehicles")) {
            if (v.path("seq").asInt() == seq) {
                return v.path("load").path("loadId").asText();
            }
        }
        throw new AssertionError("no vehicle " + seq);
    }

    private JsonNode load(String loadId) throws Exception {
        return data(dispatch(get(LOADS + "/" + loadId)).andExpect(status().isOk()));
    }

    /** Booked with the carrier's waybill number (3-2: required before the handover), one per load. */
    private JsonNode book(String loadId, UUID carrier, String plate) throws Exception {
        return data(dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + carrier + "\""
                + (plate == null ? "" : ",\"vehiclePlate\":\"" + plate + "\"") + ",\"driverName\":\"Tai\""
                + ",\"waybillNo\":\"WB-" + loadId + "\"}"))
                .andExpect(status().isOk()));
    }

    private ResultActions scanOnto(String loadId, String label) throws Exception {
        return dispatch(body(post(LOADS + "/" + loadId + "/scans"), "{\"scanId\":\"" + UUID.randomUUID()
                + "\",\"packageCode\":\"" + label + "\"}"));
    }

    /** Prints the load's document pack and confirms the handover, every document ticked (09 §4.2 step 8). */
    private ResultActions handOver(String loadId) throws Exception {
        return HandoverFlow.confirm(this::dispatch, LOADS, loadId);
    }

    /** The pack as the dispatcher prints it: the PDF's bytes. */
    private byte[] printed(String loadId) throws Exception {
        return HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andReturn().getResponse().getContentAsByteArray();
    }

    /** The labels of the parcels a load shows (those its plan placed on the vehicle). */
    private static List<String> labels(JsonNode load) {
        List<String> out = new ArrayList<>();
        load.path("shipments").forEach(s -> s.path("packages").forEach(p -> out.add(p.path("labelCode").asText())));
        return out;
    }

    private String shipmentStatus(UUID shipment) {
        return jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class, shipment);
    }

    private String planStatus(JsonNode plan) {
        return jdbc.queryForObject("SELECT status FROM fulfillment.load_plan WHERE id = ?::uuid", String.class,
                plan.path("loadPlanId").asText());
    }

    // ---- LP-3: one shipment, two vehicles ----------------------------------------------------

    @Test
    @DisplayName("LP-3 / BR-15: one shipment of two kits on two 1.25 t trucks - both vehicles on its manifest; loading "
            + "before booking 409; booking cancelled and booked again; BR-14 once loading; a parcel of vehicle 2 "
            + "scanned onto vehicle 1 (a legacy scan) is PACKAGE_NOT_IN_LOAD naming vehicle 2; an order on hold blocks "
            + "vehicle 1 though nothing is handed over there; vehicle 1 confirmed: the shipment still waits; vehicle 2, "
            + "only booked, confirmed: HANDED_OVER, order SHIPPED, plan DISPATCHED")
    void oneShipmentAcrossTwoVehicles() throws Exception {
        OrderSummary order = ftlOrder(2);
        UUID shipment = packed(order, true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);

        // Confirmation opened both vehicles' manifests with the shipment, each listing its own carton.
        JsonNode first = load(v1);
        JsonNode second = load(v2);
        for (JsonNode l : List.of(first, second)) {
            assertThat(l.path("status").asText()).isEqualTo("PLANNED");
            assertThat(l.path("loadPlanCode").asText()).isEqualTo(plan.path("code").asText());
            assertThat(l.path("vehicleTypeCode").asText()).isEqualTo("TRUCK-1T25");
            assertThat(l.path("shipments")).singleElement().satisfies(s -> assertThat(s.path("shipmentId").asText())
                    .isEqualTo(shipment.toString()));
            assertThat(l.path("expectedPackageCount").asInt()).isEqualTo(1);
        }
        assertThat(first.path("vehicleSeq").asInt()).isEqualTo(1);
        assertThat(labels(first)).doesNotContainAnyElementsOf(labels(second));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load_shipment WHERE shipment_id = ? "
                + "AND active", Integer.class, shipment)).isEqualTo(2);

        // Booking (09 §4.2 step 5); loading only once booked.
        dispatch(post(LOADS + "/" + v1 + "/loading-start")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        JsonNode booked = book(v1, ghn, "51C-111.11");
        assertThat(booked.path("status").asText()).isEqualTo("VEHICLE_BOOKED");
        assertThat(booked.path("carrierCode").asText())
                .isEqualTo(jdbc.queryForObject("SELECT code FROM fulfillment.carrier WHERE id = ?", String.class, ghn));
        assertThat(booked.path("vehiclePlate").asText()).isEqualTo("51C-111.11");
        assertThat(booked.hasNonNull("bookedAt")).isTrue();
        book(v2, ghn, null);
        JsonNode unbooked = data(dispatch(body(post(LOADS + "/" + v2 + "/booking-cancellation"),
                "{\"reason\":\"GHN has no second truck\"}")).andExpect(status().isOk()));
        assertThat(unbooked.path("status").asText()).isEqualTo("PLANNED");
        assertThat(unbooked.path("bookingCancelReason").asText()).isEqualTo("GHN has no second truck");
        assertThat(unbooked.hasNonNull("carrierId")).isFalse();
        book(v2, ghtk, "51C-222.22");

        // Vehicle 1 arrives: loading - the plan is locked (BR-14), its booking no longer cancelled.
        JsonNode loading = data(dispatch(post(LOADS + "/" + v1 + "/loading-start")).andExpect(status().isOk()));
        assertThat(loading.path("status").asText()).isEqualTo("LOADING");
        // Who started loading and who booked are named, and the warehouse by code: the screen shows no UUID.
        assertThat(loading.path("loadingStartedByName").asText()).isEqualTo("test-" + dispatcher);
        assertThat(loading.path("bookedByName").asText()).isEqualTo("test-" + dispatcher);
        assertThat(loading.path("warehouseCode").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT prefix FROM warehouse.warehouse WHERE id = ?", String.class, HCM));
        JsonNode now = data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
        assertThat(now.path("warehouseName").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT name FROM warehouse.warehouse WHERE id = ?", String.class, HCM));
        dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + "/reopening"), "{\"expectedVersion\":"
                + now.path("version").asLong() + ",\"reason\":\"x\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_LOADING_STARTED"));
        dispatch(body(post(LOADS + "/" + v1 + "/booking-cancellation"), "{\"reason\":\"x\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));

        // 09 edge "quét nhầm kiện của xe khác": refused, naming the vehicle and load it belongs on.
        String vehicle2Parcel = labels(second).getFirst();
        JsonNode wrong = body(scanOnto(v1, vehicle2Parcel).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_IN_LOAD")));
        assertThat(wrong.path("message").asText()).contains("vehicle 2").contains(second.path("code").asText());
        Map<String, String> fields = new HashMap<>();
        wrong.path("fieldErrors").forEach(f -> fields.put(f.path("field").asText(), f.path("message").asText()));
        assertThat(fields).containsEntry("vehicleSeq", "2").containsEntry("loadCode", second.path("code").asText());

        // A vehicle that was LOADING before the change may still have its cartons scanned (the legacy scan stays until
        // it is removed); nothing requires it any more: the handover takes the parcels the plan placed on the vehicle.
        List<String> mine = labels(first);
        scanOnto(v1, mine.getFirst()).andExpect(status().isOk());
        assertThat(load(v1).path("shipments").get(0).path("packages")).anySatisfy(p -> {
            assertThat(p.path("labelCode").asText()).isEqualTo(mine.getFirst());
            assertThat(p.path("loadedByName").asText()).as("who scanned it on").isEqualTo("test-" + dispatcher);
        });

        // The per-vehicle manifest: only this vehicle's parcels.
        JsonNode manifest = data(dispatch(get(LOADS + "/" + v1 + "/manifest")).andExpect(status().isOk()));
        assertThat(manifest.path("vehicleSeq").asInt()).isEqualTo(1);
        assertThat(manifest.path("loadPlanCode").asText()).isEqualTo(plan.path("code").asText());
        assertThat(manifest.path("packageCount").asInt()).isEqualTo(1);
        assertThat(manifest.path("shipments").get(0).path("orderNumber").asText()).isEqualTo(order.orderNumber());
        assertThat(manifest.path("shipments").get(0).path("packages").findValuesAsText("labelCode"))
                .containsExactlyInAnyOrderElementsOf(mine);

        // The order's gate runs at every vehicle (LP-3): on hold, vehicle 1 is refused though it completes nothing.
        // 4B-8 (09 BR-18): the vehicle is refused whole, the held order named with why.
        orders.putOnHold(order.orderId(), HoldReason.PAYMENT, "check the transfer", coordinator);
        handOver(v1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_HANDOVER_BLOCKED"))
                .andExpect(jsonPath("$.details.orders[0].orderId").value(order.orderId().toString()))
                .andExpect(jsonPath("$.details.orders[0].reasonCode").value("ORDER_INVALID_TRANSITION"));
        orders.resolveHold(order.orderId(), "transfer found", coordinator);

        // Vehicle 1 signed: it left, the shipment still waits for vehicle 2, the order is not shipped.
        JsonNode left = data(handOver(v1).andExpect(status().isOk()));
        assertThat(left.path("status").asText()).isEqualTo("DISPATCHED");
        assertThat(shipmentStatus(shipment)).isEqualTo("READY_TO_DISPATCH");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PACKED);
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        handOver(v1).andExpect(status().isOk());    // again: answered as it is

        // Vehicle 2: booked only, nothing scanned - confirmed by its documents: the shipment is handed over with it, the
        // order shipped, the plan dispatched.
        assertThat(data(handOver(v2).andExpect(status().isOk())).path("status").asText()).isEqualTo("DISPATCHED");
        Map<String, Object> handed = jdbc.queryForMap("SELECT status, load_id, carrier_id FROM "
                + "fulfillment.shipment WHERE id = ?", shipment);
        assertThat(handed).containsEntry("status", "HANDED_OVER").containsEntry("load_id", UUID.fromString(v2))
                .containsEntry("carrier_id", ghtk);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
        assertThat(data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()))
                .hasNonNull("dispatchedAt")).isTrue();

        // The list shows each vehicle with its plan.
        JsonNode rows = data(dispatch(get(LOADS + "?warehouseId=" + HCM + "&search=" + first.path("code").asText()))
                .andExpect(status().isOk()));
        assertThat(rows.path("items")).singleElement().satisfies(r -> {
            assertThat(r.path("loadPlanCode").asText()).isEqualTo(plan.path("code").asText());
            assertThat(r.path("vehicleSeq").asInt()).isEqualTo(1);
            assertThat(r.path("warehouseName").asText()).isEqualTo(now.path("warehouseName").asText());
        });
    }

    // ---- LP-11 -------------------------------------------------------------------------------

    @Test
    @DisplayName("LP-11: reopening a plan cancels its booked vehicle with the reason; confirmed again, a new PLANNED "
            + "load carries the shipment and is booked again; the cancelled load is not booked again")
    void reopeningCancelsBookings() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-333.33");

        JsonNode now = data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
        plan = step(now, "/reopening", "{\"expectedVersion\":" + now.path("version").asLong()
                + ",\"reason\":\"the truck is a 2.5 t, not a 5 t\"}");
        assertThat(plan.path("status").asText()).isEqualTo("PLANNED");
        Map<String, Object> cancelled = jdbc.queryForMap("SELECT status, cancel_reason, carrier_id FROM "
                + "fulfillment.dispatch_load WHERE id = ?::uuid", loadId);
        assertThat(cancelled).containsEntry("status", "CANCELLED").containsEntry("carrier_id", ghn);
        assertThat((String) cancelled.get("cancel_reason")).contains("the truck is a 2.5 t, not a 5 t");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load_shipment WHERE load_id = "
                + "?::uuid AND active", Integer.class, loadId)).isZero();
        // The cancelled load stays cancelled: the dispatcher books the new one.
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn + "\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));

        plan = step(plan, "/confirmation", version(plan));
        String again = loadOf(plan, 1);
        assertThat(again).isNotEqualTo(loadId);
        assertThat(load(again).path("shipments")).singleElement().satisfies(s -> assertThat(s.path("shipmentId")
                .asText()).isEqualTo(shipment.toString()));
        assertThat(book(again, ghn, null).path("status").asText()).isEqualTo("VEHICLE_BOOKED");
    }

    // ---- the waybill number (3-2; 09 §4.4, BR-23, BR-24, BR-28) --------------------------------

    private ResultActions waybill(UUID user, String role, String loadId, String number, String reason)
            throws Exception {
        return as(user, role, body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"" + number + "\""
                + (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}"));
    }

    private static byte[] onePagePdf() throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument();
             var out = new java.io.ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("3-2: a load leaves only with its carrier's waybill number; the number is unique within its carrier among "
            + "live loads; after the vehicle left only the warehouse manager corrects it, with a reason; every change "
            + "is in the history, and the number is on the load, the list and the manifest")
    void theWaybillNumber() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        String loadId = loadOf(plan, 1);
        // No carrier booked yet: there is no carrier's number to record.
        waybill(dispatcher, "WAREHOUSE_STAFF", loadId, "WB-EARLY", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));

        // Booked without a number, loaded, signed: refused until the number is recorded (BR-23).
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"vehiclePlate\":\"51C-777.77\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waybillNo").doesNotExist());
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isOk());
        for (String label : labels(load(loadId))) {
            scanOnto(loadId, label).andExpect(status().isOk());
        }
        handOver(loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_WAYBILL_MISSING"));

        // Another live load of the same carrier has the number: refused, naming it.
        String other = historyLoad("51C-OTHER");
        String taken = jdbc.queryForObject("SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                String.class, other);
        waybill(dispatcher, "WAREHOUSE_STAFF", loadId, taken, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("WAYBILL_DUPLICATE"));
        String number = "WB-" + loadId;
        waybill(dispatcher, "WAREHOUSE_STAFF", loadId, number, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waybillNo").value(number))
                .andExpect(jsonPath("$.data.carrierConnectionType").doesNotExist());
        // The number is there; the driver's name is not: refused (WF4-DRIVER) until typed with the number.
        handOver(loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DRIVER_MISSING"));
        as(dispatcher, "WAREHOUSE_STAFF", body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"" + number
                + "\",\"driverName\":\"Tai\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.driverName").value("Tai"));
        handOver(loadId).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        dispatch(get(LOADS + "/" + loadId + "/manifest")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waybillNo").value(number));
        assertThat(loadsPage("&search=" + number).path("items")).singleElement()
                .satisfies(row -> assertThat(row.path("waybillNo").asText()).isEqualTo(number));

        // After the vehicle left: a correction - the warehouse manager's, with a reason (BR-24).
        waybill(dispatcher, "WAREHOUSE_STAFF", loadId, number + "-FIX", "the carrier sent another")
                .andExpect(status().isForbidden());
        UUID manager = staff("WAREHOUSE_MANAGER", HCM);
        waybill(manager, "WAREHOUSE_MANAGER", loadId, number + "-FIX", null).andExpect(status().isBadRequest());
        // The plate and driver are on the signed manifest: a correction changes the number only.
        as(manager, "WAREHOUSE_MANAGER", body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"" + number
                + "-FIX\",\"driverName\":\"Someone else\",\"reason\":\"the carrier sent another\"}"))
                .andExpect(status().isBadRequest());
        waybill(manager, "WAREHOUSE_MANAGER", loadId, number + "-FIX", "the carrier sent another")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.waybillNo").value(number + "-FIX"));

        JsonNode history = data(dispatch(get(LOADS + "/" + loadId + "/waybill-history")).andExpect(status().isOk()));
        assertThat(history).hasSize(2);
        assertThat(history.get(0).hasNonNull("oldWaybillNo")).isFalse();
        assertThat(history.get(0).path("newWaybillNo").asText()).isEqualTo(number);
        assertThat(history.get(0).path("source").asText()).isEqualTo("MANUAL");
        assertThat(history.get(0).path("changedBy").asText()).isEqualTo(dispatcher.toString());
        assertThat(history.get(1).path("newWaybillNo").asText()).isEqualTo(number + "-FIX");
        assertThat(history.get(1).path("changedBy").asText()).isEqualTo(manager.toString());
        assertThat(history.get(1).path("reason").asText()).isEqualTo("the carrier sent another");
    }

    @Test
    @DisplayName("3-2: a number given at booking is recorded; a cancelled booking takes it with it (the history keeps "
            + "it) and frees it; waybill files are kept with a live "
            + "load and not with a cancelled one")
    void waybillWithTheBooking() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        String loadId = loadOf(plan, 1);
        String number = "WB-" + loadId;
        assertThat(book(loadId, ghn, "51C-888.88").path("waybillNo").asText()).isEqualTo(number);
        dispatch(body(post(LOADS + "/" + loadId + "/booking-cancellation"), "{\"reason\":\"xe không tới\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.waybillNo").doesNotExist());
        JsonNode history = data(dispatch(get(LOADS + "/" + loadId + "/waybill-history")).andExpect(status().isOk()));
        assertThat(history).hasSize(2);
        assertThat(history.get(1).path("oldWaybillNo").asText()).isEqualTo(number);
        assertThat(history.get(1).hasNonNull("newWaybillNo")).isFalse();
        assertThat(history.get(1).path("reason").asText()).contains("xe không tới");
        // Booked again, a blank number is no number; then given again.
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"waybillNo\":\" \"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waybillNo").doesNotExist());
        assertThat(book(loadId, ghn, "51C-888.88").path("waybillNo").asText()).isEqualTo(number);

        // The carrier's waybill file, kept with the load and fetched by a short-lived link.
        var file = new org.springframework.mock.web.MockMultipartFile("file", "van-don.pdf", "application/pdf",
                onePagePdf());
        JsonNode kept = data(as(dispatcher, "WAREHOUSE_STAFF", org.springframework.test.web.servlet.request
                .MockMvcRequestBuilders.multipart(LOADS + "/" + loadId + "/waybill-files").file(file))
                .andExpect(status().isCreated()));
        assertThat(kept.path("fileName").asText()).isEqualTo("van-don.pdf");
        assertThat(kept.path("uploadedByName").asText()).isEqualTo("test-" + dispatcher);
        assertThat(data(dispatch(get(LOADS + "/" + loadId + "/waybill-files")).andExpect(status().isOk())))
                .singleElement().satisfies(f -> {
                    assertThat(f.path("fileId").asText()).isEqualTo(kept.path("fileId").asText());
                    assertThat(f.path("uploadedByName").asText()).isEqualTo("test-" + dispatcher);
                });
        // The file is found and the link asked of the store; the local store of the tests signs none (MinIO's
        // integration tests cover signing), so it answers STORAGE_ERROR rather than a link.
        dispatch(get(LOADS + "/" + loadId + "/waybill-files/" + kept.path("fileId").asText() + "/download-url"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.errorCode").value("STORAGE_ERROR"));
        dispatch(get(LOADS + "/" + loadId + "/waybill-files/" + UUID.randomUUID() + "/download-url"))
                .andExpect(status().isNotFound());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(LOADS + "/" + loadId + "/waybill-files"))
                .andExpect(status().isForbidden());

        // Reopened, the plan cancels the load: its files are history, it takes no new one (RTM-WAYBILLFILE).
        JsonNode now = data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
        step(now, "/reopening", "{\"expectedVersion\":" + now.path("version").asLong() + ",\"reason\":\"đổi xe\"}");
        as(dispatcher, "WAREHOUSE_STAFF", org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(LOADS + "/" + loadId + "/waybill-files").file(file)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_BOOKED"));
    }

    private ResultActions importing(UUID user, String role, String path, String csv) throws Exception {
        var file = new org.springframework.mock.web.MockMultipartFile("file", "van-don.csv", "application/vnd.ms-excel",
                ("\uFEFFMã chuyến,Mã vận đơn,Biển số,Tên tài xế,Điện thoại tài xế\r\n" + csv)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return as(user, role, org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/waybill-imports" + forCaller(user, path)).file(file));
    }

    /** The import is made for a warehouse (RTM-WBIMPORT-WH): the caller's own. */
    private String forCaller(UUID user, String path) {
        return withWarehouse(user.equals(dispatcherElsewhere) ? elsewhereWarehouse : HCM, path);
    }

    private static String withWarehouse(UUID warehouse, String path) {
        return path + (path.contains("?") ? "&" : "?") + "warehouseId=" + warehouse;
    }

    /** A vehicle of its own plan, booked with {@code carrier} and no waybill number: its load. */
    private JsonNode bookedWithoutNumber(UUID carrier) throws Exception {
        String loadId = loadOf(confirmed(List.of(packed(ftlOrder(1), false)[0]), truck5t), 1);
        return data(dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + carrier
                + "\",\"vehiclePlate\":\"51C-100.00\"}")).andExpect(status().isOk()));
    }

    @Test
    @DisplayName("3-3: a file of waybill numbers is previewed without writing, then imported - its valid lines "
            + "applied, the others kept with their reason, the file kept with the loads it applied to - and a "
            + "second file overwrites; a load of another warehouse is a refused line, not a refused file")
    void waybillNumbersFromAFile() throws Exception {
        JsonNode first = bookedWithoutNumber(ghn);
        JsonNode second = bookedWithoutNumber(ghn);
        String one = first.path("code").asText();
        String two = second.path("code").asText();
        String other = historyLoad("51C-HELD");
        String held = jdbc.queryForObject("SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                String.class, other);
        String number = "WB-IMP-" + first.path("loadId").asText();
        String csv = one + "," + number + ",51C-111.11,Tài,0900\r\n"
                + two + "," + held + "\r\n"
                + "LD-NOPE," + number + "-X\r\n"
                + "," + number + "-Y\r\n";

        JsonNode preview = data(importing(dispatcher, "WAREHOUSE_STAFF", "/preview", csv).andExpect(status().isOk()));
        assertThat(preview.path("importId").isMissingNode() || preview.path("importId").isNull()).isTrue();
        assertThat(preview.path("rowsTotal").asInt()).isEqualTo(4);
        assertThat(preview.path("rowsApplied").asInt()).isEqualTo(1);
        assertThat(preview.path("lines").findValuesAsText("outcome")).containsExactly("NEW", "ERROR", "ERROR",
                "ERROR");
        assertThat(preview.path("lines").get(1).path("problem").asText()).isEqualTo("DUPLICATE_IN_CARRIER");
        assertThat(preview.path("lines").get(1).path("holderCode").asText()).isNotBlank();
        assertThat(preview.path("lines").get(2).path("problem").asText()).isEqualTo("LOAD_NOT_FOUND");
        assertThat(preview.path("lines").get(3).path("problem").asText()).isEqualTo("MISSING_FIELDS");
        assertThat(load(first.path("loadId").asText()).has("waybillNo")
                && !load(first.path("loadId").asText()).path("waybillNo").isNull()).isFalse();
        // The warehouse is chosen when importing (RTM-WBIMPORT-WH): required, known, one the caller is assigned to.
        var csvFile = new org.springframework.mock.web.MockMultipartFile("file", "van-don.csv", "text/csv",
                ("a,b\r\n" + one + "," + number + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        dispatch(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/waybill-imports/preview").file(csvFile)).andExpect(status().isBadRequest());
        dispatch(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/waybill-imports/preview" + withWarehouse(UUID.randomUUID(), "")).file(csvFile))
                .andExpect(status().isNotFound());
        dispatch(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/waybill-imports/preview" + withWarehouse(elsewhereWarehouse, "")).file(csvFile))
                .andExpect(status().isForbidden());
        // A load of another warehouse than the chosen one: the same reason in the preview and after the import.
        JsonNode otherPreview = data(importing(dispatcherElsewhere, "WAREHOUSE_STAFF", "/preview", csv)
                .andExpect(status().isOk()));
        JsonNode otherApplied = data(importing(dispatcherElsewhere, "WAREHOUSE_STAFF", "", csv)
                .andExpect(status().isCreated()));
        assertThat(otherPreview.path("lines").get(0).path("problem").asText()).isEqualTo("LOAD_OUT_OF_SCOPE");
        assertThat(otherApplied.path("lines").get(0).path("problem").asText())
                .isEqualTo(otherPreview.path("lines").get(0).path("problem").asText());
        // The picker offers only the caller's own warehouses (RTM-WBIMPORT-WH).
        assertThat(data(dispatch(get(BASE + "/waybill-imports/warehouses")).andExpect(status().isOk()))
                .findValuesAsText("warehouseId")).containsExactly(HCM.toString());
        assertThat(data(as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(BASE + "/waybill-imports/warehouses"))
                .andExpect(status().isOk())).findValuesAsText("warehouseId"))
                .containsExactly(elsewhereWarehouse.toString());
        // Another warehouse's dispatcher sees the same lines refused as out of scope, not the loads.
        JsonNode elsewhere = data(importing(dispatcherElsewhere, "WAREHOUSE_STAFF", "/preview", csv)
                .andExpect(status().isOk()));
        assertThat(elsewhere.path("lines").get(0).path("problem").asText()).isEqualTo("LOAD_OUT_OF_SCOPE");
        assertThat(elsewhere.path("lines").get(0).hasNonNull("loadId")).isFalse();

        JsonNode imported = data(importing(dispatcher, "WAREHOUSE_STAFF", "", csv).andExpect(status().isCreated()));
        String importId = imported.path("importId").asText();
        assertThat(imported.path("rowsApplied").asInt()).isEqualTo(1);
        assertThat(imported.path("rowsRejected").asInt()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT warehouse_id FROM fulfillment.waybill_import WHERE id = ?::uuid",
                UUID.class, importId)).isEqualTo(HCM);
        JsonNode now = load(first.path("loadId").asText());
        assertThat(now.path("waybillNo").asText()).isEqualTo(number);
        assertThat(now.path("vehiclePlate").asText()).isEqualTo("51C-111.11");
        assertThat(now.path("driverName").asText()).isEqualTo("Tài");
        JsonNode history = data(dispatch(get(LOADS + "/" + first.path("loadId").asText() + "/waybill-history"))
                .andExpect(status().isOk()));
        assertThat(history).singleElement().satisfies(h -> {
            assertThat(h.path("source").asText()).isEqualTo("FILE");
            assertThat(h.path("reason").asText()).contains("van-don.csv").contains("line 2");
        });
        assertThat(data(dispatch(get(LOADS + "/" + first.path("loadId").asText() + "/waybill-files"))
                .andExpect(status().isOk()))).singleElement()
                .satisfies(f -> assertThat(f.path("contentType").asText()).isEqualTo("text/csv"));
        assertThat(data(dispatch(get(LOADS + "/" + second.path("loadId").asText() + "/waybill-files"))
                .andExpect(status().isOk()))).isEmpty();
        JsonNode importRead = data(dispatch(get(BASE + "/waybill-imports/" + importId)).andExpect(status().isOk()));
        assertThat(importRead.path("lines")).hasSize(4);
        assertThat(importRead.path("uploadedByName").asText()).isEqualTo("test-" + dispatcher);
        JsonNode importRows = data(dispatch(get(BASE + "/waybill-imports")).andExpect(status().isOk())).path("items");
        assertThat(importRows.findValuesAsText("importId")).contains(importId);
        importRows.forEach(r -> {
            if (r.path("importId").asText().equals(importId)) {
                assertThat(r.path("uploadedByName").asText()).isEqualTo("test-" + dispatcher);
            }
        });
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(BASE + "/waybill-imports/" + importId))
                .andExpect(status().isNotFound());

        // A second file: the first load would get another number ("sẽ ghi đè"), the second its first one. The
        // overwrite applies only once the dispatcher confirms the line the preview showed (BR-25).
        String csv2 = one + "," + number + "-2\r\n" + two + ",WB-IMP2-" + second.path("loadId").asText() + "\r\n";
        assertThat(data(importing(dispatcher, "WAREHOUSE_STAFF", "/preview", csv2).andExpect(status().isOk()))
                .path("lines").findValuesAsText("outcome")).containsExactly("OVERWRITE", "NEW");
        JsonNode unconfirmed = data(importing(dispatcher, "WAREHOUSE_STAFF", "", csv2)
                .andExpect(status().isCreated()));
        assertThat(unconfirmed.path("lines").findValuesAsText("outcome")).containsExactly("ERROR", "NEW");
        assertThat(unconfirmed.path("lines").get(0).path("problem").asText()).isEqualTo("OVERWRITE_NOT_CONFIRMED");
        assertThat(load(first.path("loadId").asText()).path("waybillNo").asText()).isEqualTo(number);
        JsonNode again = data(importing(dispatcher, "WAREHOUSE_STAFF", "?overwriteLines=2", csv2)
                .andExpect(status().isCreated()));
        assertThat(again.path("lines").findValuesAsText("outcome")).containsExactly("OVERWRITE", "SAME");
        assertThat(load(first.path("loadId").asText()).path("waybillNo").asText()).isEqualTo(number + "-2");
        // The second load's line changed nothing the second time: no second copy of the file is kept with it.
        assertThat(data(dispatch(get(LOADS + "/" + second.path("loadId").asText() + "/waybill-files"))
                .andExpect(status().isOk()))).hasSize(1);

        // Not the template's table: refused whole.
        importing(dispatcher, "WAREHOUSE_STAFF", "/preview", "").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("WAYBILL_IMPORT_INVALID_FILE"));
        sales(get(BASE + "/waybill-imports/template")).andExpect(status().isForbidden());
        byte[] template = dispatch(get(BASE + "/waybill-imports/template")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(template[0]).isEqualTo((byte) 0xEF);
        assertThat(new String(template, java.nio.charset.StandardCharsets.UTF_8).split(",")).hasSize(5);
    }

    private ResultActions importingFile(UUID user, String role, String path, String name, String type, byte[] bytes)
            throws Exception {
        var file = new org.springframework.mock.web.MockMultipartFile("file", name, type, bytes);
        return as(user, role, org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/waybill-imports" + forCaller(user, path)).file(file));
    }

    /** The template's table as a workbook: the heading row, then each line as text cells. */
    private static byte[] workbookOf(String[]... lines) throws java.io.IOException {
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             var out = new java.io.ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Nhập");
            String[] all = {"Mã chuyến", "Mã vận đơn", "Biển số", "Tên tài xế", "Điện thoại tài xế"};
            var heading = sheet.createRow(0);
            for (int c = 0; c < all.length; c++) {
                heading.createCell(c).setCellValue(all[c]);
            }
            for (int r = 0; r < lines.length; r++) {
                var row = sheet.createRow(r + 1);
                for (int c = 0; c < lines[r].length; c++) {
                    if (lines[r][c] != null) {
                        row.createCell(c).setCellValue(lines[r][c]);
                    }
                }
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("an .xlsx workbook of the template's table gives the same preview and result as its CSV, is kept as "
            + "the load's waybill file as it is (a workbook), and a file that is neither is refused whole")
    void waybillNumbersFromAWorkbook() throws Exception {
        JsonNode first = bookedWithoutNumber(ghn);
        JsonNode second = bookedWithoutNumber(ghn);
        String one = first.path("code").asText();
        String two = second.path("code").asText();
        String other = historyLoad("51C-HELD-X");
        String held = jdbc.queryForObject("SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                String.class, other);
        String number = "WB-XLS-" + first.path("loadId").asText();
        String[][] lines = {{one, number, "51C-222.22", "Tài", "0900"}, {two, held}, {"LD-NOPE", number + "-X"},
                {"", number + "-Y"}};
        String csv = one + "," + number + ",51C-222.22,Tài,0900\r\n" + two + "," + held + "\r\n"
                + "LD-NOPE," + number + "-X\r\n" + "," + number + "-Y\r\n";
        byte[] xlsx = workbookOf(lines);
        String xlsxType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

        // The same lines, outcomes and problems whichever the format - even when the browser declares another type or
        // the name says another.
        JsonNode fromCsv = data(importing(dispatcher, "WAREHOUSE_STAFF", "/preview", csv).andExpect(status().isOk()));
        JsonNode fromXlsx = data(importingFile(dispatcher, "WAREHOUSE_STAFF", "/preview", "van-don.xlsx", xlsxType,
                xlsx).andExpect(status().isOk()));
        JsonNode renamed = data(importingFile(dispatcher, "WAREHOUSE_STAFF", "/preview", "van-don.csv",
                "application/vnd.ms-excel", xlsx).andExpect(status().isOk()));
        assertThat(fromXlsx.path("lines")).isEqualTo(fromCsv.path("lines"));
        assertThat(renamed.path("lines")).isEqualTo(fromCsv.path("lines"));
        assertThat(fromXlsx.path("rowsTotal").asInt()).isEqualTo(4);
        assertThat(fromXlsx.path("rowsApplied").asInt()).isEqualTo(1);
        assertThat(fromXlsx.path("lines").findValuesAsText("outcome")).containsExactly("NEW", "ERROR", "ERROR",
                "ERROR");
        assertThat(fromXlsx.path("lines").get(1).path("problem").asText()).isEqualTo("DUPLICATE_IN_CARRIER");
        assertThat(fromXlsx.path("lines").get(3).path("problem").asText()).isEqualTo("MISSING_FIELDS");

        JsonNode imported = data(importingFile(dispatcher, "WAREHOUSE_STAFF", "", "van-don.xlsx", xlsxType, xlsx)
                .andExpect(status().isCreated()));
        assertThat(imported.path("rowsApplied").asInt()).isEqualTo(1);
        assertThat(imported.path("rowsRejected").asInt()).isEqualTo(3);
        JsonNode now = load(first.path("loadId").asText());
        assertThat(now.path("waybillNo").asText()).isEqualTo(number);
        assertThat(now.path("vehiclePlate").asText()).isEqualTo("51C-222.22");
        assertThat(now.path("driverName").asText()).isEqualTo("Tài");
        // The booking slip names the load's warehouse (kltn-docs 09 §3 Output: kho xuất): by name, not by id alone.
        assertThat(now.path("warehouseName").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT w.name FROM fulfillment.dispatch_load l JOIN warehouse.warehouse w ON w.id = l.warehouse_id "
                        + "WHERE l.id = ?::uuid", String.class, first.path("loadId").asText()));
        // The workbook itself is the load's waybill file, a workbook still.
        assertThat(data(dispatch(get(LOADS + "/" + first.path("loadId").asText() + "/waybill-files"))
                .andExpect(status().isOk()))).singleElement().satisfies(f -> {
                    assertThat(f.path("contentType").asText()).isEqualTo(xlsxType);
                    assertThat(f.path("fileName").asText()).isEqualTo("van-don.xlsx");
                });
        assertThat(jdbc.queryForObject("SELECT storage_key FROM fulfillment.waybill_import WHERE id = ?::uuid",
                String.class, imported.path("importId").asText())).endsWith(".xlsx");

        // Neither a workbook nor the template's text: refused whole, in either format's name.
        importingFile(dispatcher, "WAREHOUSE_STAFF", "/preview", "van-don.xlsx", xlsxType, onePagePdf())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("WAYBILL_IMPORT_INVALID_FILE"));
        importingFile(dispatcher, "WAREHOUSE_STAFF", "", "van-don.csv", "text/csv",
                new byte[] {'P', 'K', 3, 4, 0, 0, 0, 0}).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("WAYBILL_IMPORT_INVALID_FILE"));
        importingFile(dispatcher, "WAREHOUSE_STAFF", "/preview", "van-don.xlsx", xlsxType, workbookOf())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("WAYBILL_IMPORT_INVALID_FILE"));
        // Without the permission to import, neither format is read.
        sales(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/waybill-imports/preview" + withWarehouse(HCM, "")).file(new org.springframework.mock.web.MockMultipartFile(
                        "file", "van-don.xlsx", xlsxType, xlsx))).andExpect(status().isForbidden());
    }

    // ---- loading and signing a vehicle -------------------------------------------------------

    private void loadAndSign(String loadId, String plate) throws Exception {
        loadAndScan(loadId);
        // WF4-DRIVER: the driver's name is on the load before the signature. A test that is not about the driver has the
        // dispatcher type one when the booking left the load without.
        if (!load(loadId).hasNonNull("driverName")) {
            dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\"Tai\"}"))
                    .andExpect(status().isOk());
        }
        sign(loadId, plate).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
    }

    private void loadAndScan(String loadId) throws Exception {
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isOk());
        for (String label : labels(load(loadId))) {
            scanOnto(loadId, label).andExpect(status().isOk());
        }
    }

    private ResultActions sign(String loadId, String plate) throws Exception {
        return handOver(loadId);
    }

    // ---- following a delivery, correcting one (3-6; 09 §4.3, §4.5 step 9; 17 BR-27; E16, E17, E23) ----

    /** A customer with a portal account: {customer id, account id}. */
    private UUID[] portalCustomer() {
        UUID account = staff("CUSTOMER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        return new UUID[] {customer, account};
    }

    @Test
    @DisplayName("3-6: the customer hears of each vehicle in the portal's inbox, not by e-mail, and follows the order's "
            + "vehicles - carrier, waybill number, plate, its shipments - nobody else sees them; a proof of delivery is "
            + "kept with a shipment that left")
    void theCustomerFollowsTheVehicles() throws Exception {
        UUID[] mine = portalCustomer();
        UUID[] someoneElse = portalCustomer();
        OrderSummary order = ftlOrder(1, mine[0]);
        UUID shipment = packed(order, false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        book(loadId, ghn, "51C-555.55");
        String vehicles = BASE + "/orders/me/" + order.orderId() + "/vehicles";
        assertThat(data(as(mine[1], "CUSTOMER", get(vehicles)).andExpect(status().isOk()))).isEmpty();
        UUID manager = staff("WAREHOUSE_MANAGER", HCM);
        var pod = new org.springframework.mock.web.MockMultipartFile("file", "bien-ban.pdf", "application/pdf",
                onePagePdf());
        as(manager, "WAREHOUSE_MANAGER", org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/shipments/" + shipment + "/pod-files").file(pod))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("SHIPMENT_STATE_CONFLICT"));

        loadAndSign(loadId, "51C-555.55");
        Await.until("the customer told in the portal", ASYNC, () -> jdbc.queryForObject("SELECT count(*) FROM "
                + "notification.user_notification WHERE recipient_id = ? AND category = 'ORDER_SHIPPING' "
                + "AND source_id = ?", Long.class, mine[1], order.orderId().toString()) == 1);
        Map<String, Object> notice = jdbc.queryForMap("SELECT title, body, link FROM notification.user_notification "
                + "WHERE recipient_id = ? AND category = 'ORDER_SHIPPING'", mine[1]);
        assertThat((String) notice.get("title")).contains(order.orderNumber());
        assertThat((String) notice.get("body")).contains("Xe tải Nhanh").contains("WB-" + loadId).contains("51C-555.55");
        assertThat(notice.get("link")).isEqualTo("/orders/" + order.orderId());

        JsonNode seen = data(as(mine[1], "CUSTOMER", get(vehicles)).andExpect(status().isOk()));
        assertThat(seen).singleElement().satisfies(v -> {
            assertThat(v.path("carrierName").asText()).isEqualTo("Xe tải Nhanh");
            assertThat(v.path("waybillNo").asText()).isEqualTo("WB-" + loadId);
            assertThat(v.path("vehiclePlate").asText()).isEqualTo("51C-555.55");
            assertThat(v.has("driverName") || v.has("driverPhone")).isFalse();
            assertThat(v.path("shipments")).singleElement()
                    .satisfies(s -> assertThat(s.path("status").asText()).isEqualTo("HANDED_OVER"));
        });
        as(someoneElse[1], "CUSTOMER", get(vehicles)).andExpect(status().isNotFound());

        // The proof of delivery is a delivered shipment's: refused while it is on its way, kept once delivered - a PDF
        // or a photo, not a spreadsheet.
        as(manager, "WAREHOUSE_MANAGER", org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/shipments/" + shipment + "/pod-files").file(pod))
                .andExpect(status().isConflict());
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        as(manager, "WAREHOUSE_MANAGER", org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/shipments/" + shipment + "/pod-files").file(new org.springframework.mock.web
                        .MockMultipartFile("file", "bien-ban.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", onePagePdf())))
                .andExpect(status().is4xxClientError());
        JsonNode kept = data(as(manager, "WAREHOUSE_MANAGER", org.springframework.test.web.servlet.request
                .MockMvcRequestBuilders.multipart(BASE + "/shipments/" + shipment + "/pod-files").file(pod))
                .andExpect(status().isCreated()));
        assertThat(kept.path("shipmentId").asText()).isEqualTo(shipment.toString());
        assertThat(kept.path("uploadedByName").asText()).isEqualTo("test-" + manager);
        // The delivery kept its evidence as the first proof (decision 2026-12-04); the one added afterwards follows it.
        assertThat(data(dispatch(get(BASE + "/shipments/" + shipment + "/pod-files")).andExpect(status().isOk())))
                .hasSize(2).last().satisfies(f -> {
                    assertThat(f.path("fileName").asText()).isEqualTo("bien-ban.pdf");
                    assertThat(f.path("uploadedByName").asText()).isEqualTo("test-" + manager);
                });
    }

    @Test
    @DisplayName("09B G7 / G13: Sales read the order's POD and waybill files and download them, the customer and the "
            + "warehouse staff may not; the proof of delivery is the one the warehouse manager uploaded")
    void salesReadTheDocuments() throws Exception {
        UUID manager = staff("WAREHOUSE_MANAGER", HCM);
        UUID[] mine = portalCustomer();
        OrderSummary order = ftlOrder(1, mine[0]);
        UUID shipment = packed(order, false)[0];
        String shipmentCode = jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class,
                shipment);
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        String loadCode = load(loadId).path("code").asText();
        var waybillFile = new org.springframework.mock.web.MockMultipartFile("file", "van-don.pdf", "application/pdf",
                onePagePdf());
        // RTM-WAYBILLFILE: no waybill file before a carrier is booked for the vehicle.
        dispatch(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(LOADS + "/" + loadId + "/waybill-files").file(waybillFile)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_BOOKED"));
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"vehiclePlate\":\"51C-WP.01\",\"driverName\":\"Tai\",\"waybillNo\":\"WP-" + loadId
                + "\"}")).andExpect(status().isOk());
        dispatch(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(LOADS + "/" + loadId + "/waybill-files").file(waybillFile)).andExpect(status().isCreated());
        loadAndSign(loadId, "51C-WP.01");
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(shipmentStatus(shipment)).isEqualTo("DELIVERED");
        var proof = new org.springframework.mock.web.MockMultipartFile("file", "pod-signed.pdf", "application/pdf",
                onePagePdf());
        as(manager, "WAREHOUSE_MANAGER", org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(BASE + "/shipments/" + shipment + "/pod-files").file(proof)).andExpect(status().isCreated());

        // Sales read the order's documents and download them; the customer and the warehouse staff are refused.
        String documents = BASE + "/orders/" + order.orderId() + "/delivery-documents";
        JsonNode listed = data(sales(get(documents)).andExpect(status().isOk()));
        assertThat(listed).singleElement().satisfies(s -> {
            assertThat(s.path("shipmentCode").asText()).isEqualTo(shipmentCode);
            assertThat(s.path("podFiles")).hasSize(2).last()
                    .satisfies(f -> assertThat(f.path("fileName").asText()).isEqualTo("pod-signed.pdf"));
            assertThat(s.path("vehicles")).singleElement().satisfies(v -> {
                assertThat(v.path("loadCode").asText()).isEqualTo(loadCode);
                assertThat(v.path("waybillNo").asText()).isEqualTo("WP-" + loadId);
                assertThat(v.path("waybillFiles")).singleElement()
                        .satisfies(f -> assertThat(f.path("fileName").asText()).isEqualTo("van-don.pdf"));
            });
        });
        String podFile = listed.get(0).path("podFiles").get(0).path("fileId").asText();
        String waybillFileId = listed.get(0).path("vehicles").get(0).path("waybillFiles").get(0).path("fileId").asText();
        // The link itself needs the S3 provider (local storage answers 503 STORAGE_ERROR here): the order's own files
        // pass the permission and the ownership check - neither 403 nor 404.
        for (String link : List.of(documents + "/pod-files/" + podFile + "/download-url",
                documents + "/waybill-files/" + waybillFileId + "/download-url")) {
            int answered = sales(get(link)).andReturn().getResponse().getStatus();
            assertThat(answered).as(link).isNotIn(403, 404);
        }
        // A file of another order is not this order's.
        OrderSummary other = ftlOrder(1);
        sales(get(BASE + "/orders/" + other.orderId() + "/delivery-documents/pod-files/" + podFile + "/download-url"))
                .andExpect(status().isNotFound());
        assertThat(data(sales(get(BASE + "/orders/" + other.orderId() + "/delivery-documents"))
                .andExpect(status().isOk()))).isEmpty();
        as(mine[1], "CUSTOMER", get(documents)).andExpect(status().isForbidden());
        dispatch(get(documents)).andExpect(status().isForbidden());
    }

    // ---- the journey typed by hand (09 §4.5; decision 2026-12-02: no carrier integration) --------------------

    private ResultActions milestone(UUID user, String role, String loadId, String milestone, Instant reportedAt)
            throws Exception {
        return as(user, role, body(post(LOADS + "/" + loadId + "/tracking-milestones"), "{\"milestone\":\""
                + milestone + "\",\"reportedAt\":\"" + reportedAt + "\"}"));
    }

    private Instant leftAt(String loadId) {
        return jdbc.queryForObject("SELECT dispatched_at FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                java.sql.Timestamp.class, loadId).toInstant();
    }

    @Test
    @DisplayName("09 §4.5: the warehouse manager types PICKED_UP then IN_TRANSIT on a vehicle that left - each once, "
            + "never before it left nor in the future, never 'delivered' - and the load, the customer's vehicles and "
            + "the shipment's status answer as they should; only the warehouse manager of the load's warehouse may")
    void milestonesAreTypedByHand() throws Exception {
        UUID[] mine = portalCustomer();
        OrderSummary order = ftlOrder(1, mine[0]);
        UUID shipment = packed(order, false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        String vehicles = BASE + "/orders/me/" + order.orderId() + "/vehicles";

        // A booked load carries none of what the carrier integration put on it, and an empty journey.
        JsonNode booked = book(loadId, ghn, "51C-MS.01");
        assertThat(booked.path("trackingMilestones").isArray()).isTrue();
        assertThat(booked.path("trackingMilestones")).isEmpty();
        assertThat(booked.path("bookedPrice").asLong()).isEqualTo(1_500_000);
        assertThat(booked.hasNonNull("bookedPriceAt")).isTrue();
        for (String removed : List.of("carrierConnectionType", "carrierBooking", "driverReleasedAt", "bookedPriceVat",
                "bookedPriceSource", "freightBudget", "freightBudgetStatus", "overrunThresholdPercent",
                "overrunReviewId", "freightCheck")) {
            assertThat(booked.has(removed)).as("%s is gone from the load", removed).isFalse();
        }

        // Not before the vehicle left.
        milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "PICKED_UP", Instant.now())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TRACKING_MILESTONE_LOAD_NOT_DISPATCHED"));

        loadAndSign(loadId, "51C-MS.01");
        Instant left = leftAt(loadId);

        // Refused: a time before the vehicle left or well in the future, a milestone that is not one, "delivered".
        milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "PICKED_UP", left.minusSeconds(60))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reportedAt"));
        milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "PICKED_UP", Instant.now().plus(Duration.ofHours(1)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reportedAt"));
        milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "RETURNED", left.plusSeconds(60))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "DELIVERED", left.plusSeconds(60))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        as(coordinator, "WAREHOUSE_MANAGER", body(post(LOADS + "/" + loadId + "/tracking-milestones"),
                "{\"milestone\":\"PICKED_UP\"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.tracking_milestone WHERE load_id = ?::uuid",
                Long.class, loadId)).as("nothing recorded by a refusal").isZero();

        // Only the warehouse manager of the load's warehouse: not the dispatcher, Sales, the customer, or a manager
        // of another warehouse.
        UUID managerElsewhere = staff("WAREHOUSE_MANAGER", elsewhereWarehouse);
        milestone(dispatcher, "WAREHOUSE_STAFF", loadId, "PICKED_UP", left.plusSeconds(60))
                .andExpect(status().isForbidden());
        milestone(sales, "SALES_STAFF", loadId, "PICKED_UP", left.plusSeconds(60)).andExpect(status().isForbidden());
        milestone(mine[1], "CUSTOMER", loadId, "PICKED_UP", left.plusSeconds(60)).andExpect(status().isForbidden());
        milestone(managerElsewhere, "WAREHOUSE_MANAGER", loadId, "PICKED_UP", left.plusSeconds(60))
                .andExpect(status().isForbidden());
        assertThat(data(as(mine[1], "CUSTOMER", get(vehicles)).andExpect(status().isOk())).get(0)
                .path("milestones")).isEmpty();

        // PICKED_UP, then IN_TRANSIT: the full load answers with both, oldest first, and who typed them.
        JsonNode first = data(milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "PICKED_UP", left.plusSeconds(60))
                .andExpect(status().isOk()));
        assertThat(first.path("trackingMilestones")).singleElement().satisfies(m -> {
            assertThat(m.path("milestone").asText()).isEqualTo("PICKED_UP");
            assertThat(Instant.parse(m.path("reportedAt").asText())).isEqualTo(left.plusSeconds(60));
            assertThat(m.path("recordedBy").asText()).isEqualTo(coordinator.toString());
            assertThat(m.path("recordedByName").asText()).isEqualTo("test-" + coordinator);
            assertThat(m.hasNonNull("recordedAt")).isTrue();
        });
        JsonNode both = data(milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "IN_TRANSIT", left.plusSeconds(120))
                .andExpect(status().isOk()));
        assertThat(both.path("trackingMilestones")).extracting(m -> m.path("milestone").asText())
                .containsExactly("PICKED_UP", "IN_TRANSIT");
        assertThat(both.path("trackingMilestones").get(1).path("recordedByName").asText())
                .isEqualTo("test-" + coordinator);
        assertThat(load(loadId).path("trackingMilestones")).hasSize(2);

        // Each once: the same milestone again is refused, whatever its time, and nothing is added.
        milestone(coordinator, "WAREHOUSE_MANAGER", loadId, "PICKED_UP", left.plusSeconds(180))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TRACKING_MILESTONE_ALREADY_RECORDED"));
        assertThat(load(loadId).path("trackingMilestones")).hasSize(2);

        // A milestone moves no shipment or order: the shipment is still HANDED_OVER.
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");

        // The customer's vehicles show the milestones at the time the carrier gave.
        JsonNode seen = data(as(mine[1], "CUSTOMER", get(vehicles)).andExpect(status().isOk()));
        assertThat(seen).singleElement().satisfies(v -> {
            assertThat(v.path("milestones")).extracting(m -> m.path("milestone").asText())
                    .containsExactly("PICKED_UP", "IN_TRANSIT");
            assertThat(Instant.parse(v.path("milestones").get(0).path("at").asText())).isEqualTo(left.plusSeconds(60));
            assertThat(Instant.parse(v.path("milestones").get(1).path("at").asText()))
                    .isEqualTo(left.plusSeconds(120));
        });
    }

    @Test
    @DisplayName("a vehicle is booked with the price agreed outside the system, whatever the carrier: without "
            + "agreedPrice it is refused (400 on agreedPrice) and the load stays PLANNED")
    void aBookingNeedsTheAgreedPrice() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);

        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"carrierId\":\"" + ghn + "\",\"vehiclePlate\":"
                + "\"51C-AP.01\",\"driverName\":\"Tai\",\"waybillNo\":\"AP-" + loadId + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("agreedPrice"));
        assertThat(load(loadId).path("status").asText()).isEqualTo("PLANNED");
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":-1,\"carrierId\":\"" + ghn + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        JsonNode priced = data(dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":0,"
                + "\"carrierId\":\"" + ghn + "\"}")).andExpect(status().isOk()));
        assertThat(priced.path("status").asText()).isEqualTo("VEHICLE_BOOKED");
        assertThat(priced.path("bookedPrice").asLong()).isZero();
    }

    @Test
    @DisplayName("3-6: a shipment across two vehicles (LP-3): each vehicle is shown to the customer as it leaves and "
            + "told in the portal's inbox once - not only the last one")
    void theCustomerFollowsEachVehicle() throws Exception {
        UUID[] mine = portalCustomer();
        OrderSummary order = ftlOrder(2, mine[0]);
        UUID shipment = packed(order, true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        book(v1, ghn, "51C-201.01");
        book(v2, ghtk, "51C-202.02");
        String vehicles = BASE + "/orders/me/" + order.orderId() + "/vehicles";

        loadAndSign(v1, "51C-201.01");
        JsonNode one = data(as(mine[1], "CUSTOMER", get(vehicles)).andExpect(status().isOk()));
        assertThat(one).singleElement().satisfies(v -> {
            assertThat(v.path("vehiclePlate").asText()).isEqualTo("51C-201.01");
            assertThat(v.path("shipments")).singleElement()
                    .satisfies(s -> assertThat(s.path("status").asText()).isEqualTo("READY_TO_DISPATCH"));
        });

        loadAndSign(v2, "51C-202.02");
        JsonNode both = data(as(mine[1], "CUSTOMER", get(vehicles)).andExpect(status().isOk()));
        assertThat(both).extracting(v -> v.path("vehiclePlate").asText()).containsExactly("51C-201.01", "51C-202.02");
        assertThat(both.get(1).path("carrierName").asText()).isEqualTo("Xe tải Tiết Kiệm");
        Await.until("each vehicle told", ASYNC, () -> jdbc.queryForObject("SELECT count(*) FROM "
                + "notification.user_notification WHERE recipient_id = ? AND category = 'ORDER_SHIPPING'", Long.class,
                mine[1]) == 2);
    }

    @Test
    @DisplayName("09 §4.3 step 2: the warehouse manager enters the delivery time the carrier reported - not in the future, "
            + "not before the handover - and it is the shipment's, the order's and the draft "
            + "invoice's date; a correction back to delivered takes one too; none given = now")
    void theDeliveryTimeIsEnteredByHand() throws Exception {
        OrderSummary order = ftlOrder(1);
        UUID orderId = order.orderId();
        UUID shipment = packed(order, false)[0];
        String load = loadOf(confirmed(List.of(shipment), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        Instant handedOver = jdbc.queryForObject("SELECT handed_over_at FROM fulfillment.shipment WHERE id = ?",
                java.sql.Timestamp.class, shipment).toInstant();
        String outcome = BASE + "/shipments/" + shipment + "/delivery-outcome";

        oc(body(post(outcome), "{\"outcome\":\"DELIVERED\",\"deliveredAt\":\"" + Instant.now().plusSeconds(3600)
                + "\"}")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_DELIVERY_TIME_IN_FUTURE"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("deliveredAt"));
        oc(body(post(outcome), "{\"outcome\":\"DELIVERED\",\"deliveredAt\":\"" + handedOver.minusSeconds(3600)
                + "\"}")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_DELIVERY_TIME_BEFORE_HANDOVER"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("deliveredAt"));
        oc(body(post(outcome), "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"LOST\",\"deliveredAt\":\""
                + Instant.now().minusSeconds(60) + "\"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("deliveredAt"));
        assertThat(shipmentStatus(shipment)).as("nothing was recorded").isEqualTo("HANDED_OVER");

        // A moment between the handover and now: the whole span a delivery time may take.
        Thread.sleep(2_500);
        Instant deliveredAt = handedOver.plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        assertThat(deliveredAt).isAfter(handedOver).isBefore(Instant.now());
        oc(body(post(outcome), "{\"outcome\":\"DELIVERED\",\"deliveredAt\":\"" + deliveredAt + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.shipment.status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.shipment.outcomeAt").value(org.hamcrest.Matchers
                        .startsWith(deliveredAt.toString().replace("Z", ""))));
        assertThat(jdbc.queryForObject("SELECT outcome_at FROM fulfillment.shipment WHERE id = ?",
                java.sql.Timestamp.class, shipment).toInstant()).isEqualTo(deliveredAt);
        assertThat(jdbc.queryForObject("SELECT occurred_at FROM fulfillment.shipment_event WHERE shipment_id = ? "
                + "AND status = 'DELIVERED'", java.sql.Timestamp.class, shipment).toInstant()).isEqualTo(deliveredAt);
        assertThat(orders.findById(orderId).orElseThrow().lifecycle().deliveredAt()).isEqualTo(deliveredAt);
        Await.until("the draft invoice drawn up", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class, shipment) == 1);
        assertThat(jdbc.queryForObject("SELECT issue_date FROM invoicing.einvoice WHERE shipment_id = ?",
                java.sql.Date.class, shipment).toLocalDate()).as("the invoice is dated the delivery day")
                .isEqualTo(com.stockflow.common.domain.BusinessCalendar.date(deliveredAt));

        // The manager corrects it to a failure and, once the customer found the goods, back to a delivery of an earlier
        // time. A correction to a failure takes no delivery time.
        String correction = BASE + "/shipments/" + shipment + "/delivery-outcome-correction";
        oc(body(post(correction), "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"CUSTOMER_ABSENT\","
                + "\"reason\":\"nothing arrived\",\"deliveredAt\":\"" + deliveredAt + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("deliveredAt"));
        oc(body(post(correction), "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"CUSTOMER_ABSENT\","
                + "\"reason\":\"nothing arrived\"}")).andExpect(status().isOk());
        Instant foundAt = handedOver.plusSeconds(2).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        oc(body(post(correction), "{\"outcome\":\"DELIVERED\",\"reason\":\"found\",\"deliveredAt\":\""
                + Instant.now().plusSeconds(3600) + "\"}")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_DELIVERY_TIME_IN_FUTURE"));
        oc(body(post(correction), "{\"outcome\":\"DELIVERED\",\"reason\":\"found\",\"deliveredAt\":\""
                + handedOver.minusSeconds(60) + "\"}")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_DELIVERY_TIME_BEFORE_HANDOVER"));
        oc(body(post(correction), "{\"outcome\":\"DELIVERED\",\"reason\":\"found\",\"deliveredAt\":\""
                + foundAt + "\"}")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT outcome_at FROM fulfillment.shipment WHERE id = ?",
                java.sql.Timestamp.class, shipment).toInstant()).isEqualTo(foundAt);
        assertThat(orders.findById(orderId).orElseThrow().lifecycle().deliveredAt()).isEqualTo(foundAt);
        assertThat(jdbc.queryForObject("SELECT corrected_at FROM fulfillment.delivery_outcome_correction WHERE "
                + "shipment_id = ? AND to_status = 'DELIVERED'", java.sql.Timestamp.class, shipment).toInstant())
                .as("the correction itself is dated when it was made, not by the delivery time").isAfter(foundAt);
    }

    @Test
    @DisplayName("09 §4.3 step 2: a delivery recorded without a time is dated now, as before")
    void aDeliveryWithoutATimeIsDatedNow() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        String load = loadOf(confirmed(List.of(shipment), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        Instant before = Instant.now();

        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT outcome_at FROM fulfillment.shipment WHERE id = ?",
                java.sql.Timestamp.class, shipment).toInstant()).isBetween(before.minusSeconds(1),
                Instant.now().plusSeconds(1));
    }

    @Test
    @DisplayName("3-6: the warehouse manager corrects an outcome entered wrongly, with a reason, and the order "
            + "follows; a dispatcher may not correct")
    void correctingAnOutcome() throws Exception {
        UUID manager = staff("WAREHOUSE_MANAGER", HCM);
        OrderSummary order = ftlOrder(1);
        UUID shipment = packed(order, false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"vehiclePlate\":\"51C-WC.01\",\"driverName\":\"Tai\",\"waybillNo\":\"WC-" + loadId
                + "\"}")).andExpect(status().isOk());
        loadAndSign(loadId, "51C-WC.01");
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(shipmentStatus(shipment)).isEqualTo("DELIVERED");
        String correction = BASE + "/shipments/" + shipment + "/delivery-outcome-correction";

        dispatch(body(post(correction), "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"CUSTOMER_ABSENT\","
                + "\"reason\":\"x\"}")).andExpect(status().isForbidden());
        as(manager, "WAREHOUSE_MANAGER", body(post(correction), "{\"outcome\":\"DELIVERY_FAILED\","
                + "\"failureReason\":\"CUSTOMER_ABSENT\"}")).andExpect(status().isBadRequest());
        as(manager, "WAREHOUSE_MANAGER", body(post(correction), "{\"outcome\":\"DELIVERY_FAILED\","
                + "\"failureReason\":\"CUSTOMER_ABSENT\",\"reason\":\"the customer says nothing arrived\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.shipment.status").value("DELIVERY_FAILED"));
        // WF-05 redelivery (team decision 2026-12-02): a failure for a reason Sales decide holds the order at once.
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(jdbc.queryForObject("SELECT from_status || '>' || to_status || ':' || reason FROM "
                + "fulfillment.delivery_outcome_correction WHERE shipment_id = ?", String.class, shipment))
                .isEqualTo("DELIVERED>DELIVERY_FAILED:the customer says nothing arrived");
        // Audit r3 EINV-1: the shipment's answer carries the delivery the correction undid - what the screen fills the
        // time of a correction back to delivered with.
        java.time.Instant undone = jdbc.queryForObject("SELECT undone_delivered_at FROM "
                + "fulfillment.delivery_outcome_correction WHERE shipment_id = ?", java.sql.Timestamp.class, shipment)
                .toInstant();
        JsonNode corrected = data(as(manager, "WAREHOUSE_MANAGER", get(BASE + "/shipments/" + shipment))
                .andExpect(status().isOk()));
        assertThat(corrected.path("undoneDeliveredAt").isTextual()).as("undoneDeliveredAt in the JSON").isTrue();
        assertThat(java.time.Instant.parse(corrected.path("undoneDeliveredAt").asText())).isEqualTo(undone);

        assertThat(shipmentStatus(shipment)).isEqualTo("DELIVERY_FAILED");

        // Corrected back once the customer found it: delivered, and the order with it.
        as(manager, "WAREHOUSE_MANAGER", body(post(correction), "{\"outcome\":\"DELIVERED\","
                + "\"reason\":\"found at the reception\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipment.status").value("DELIVERED"));
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.DELIVERED);
        JsonNode back = data(as(manager, "WAREHOUSE_MANAGER", get(BASE + "/shipments/" + shipment))
                .andExpect(status().isOk()));
        assertThat(back.path("undoneDeliveredAt").isNull() || back.path("undoneDeliveredAt").isMissingNode())
                .as("delivered again, there is nothing to restore").isTrue();
    }

    // ---- the driver before the signature (WF4-DRIVER; 09 §4.2 steps 6 and 8) ---------------------

    @Test
    @DisplayName("WF4-DRIVER: a load with no driver name is not handed over (409 LOAD_DRIVER_MISSING) - who signed for "
            + "the carrier is not taken for the driver; the dispatcher types the driver (permission checked, name "
            + "required, audited, the waybill number untouched); it cannot change once the vehicle left")
    void noDriverNoHandover() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        // Booked with its number and plate but no driver, loaded and every parcel scanned.
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"vehiclePlate\":\"51C-DR.01\",\"waybillNo\":\"WB-" + loadId + "\"}")).andExpect(status().isOk());
        loadAndScan(loadId);
        sign(loadId, "51C-DR.01").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DRIVER_MISSING"));
        assertThat(load(loadId).path("status").asText()).isEqualTo("LOADING");
        assertThat(load(loadId).hasNonNull("driverName")).isFalse();

        // Sales does not work vehicles; a blank name is no name; the dispatcher's entry is on the load and audited.
        sales(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\"Tai\"}")).andExpect(status().isForbidden());
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\" \"}"))
                .andExpect(status().isBadRequest());
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverPhone\":\"0900\"}"))
                .andExpect(status().isBadRequest());
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\" Hoang Van Tai \","
                + "\"driverPhone\":\"0901234567\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.driverName").value("Hoang Van Tai"))
                .andExpect(jsonPath("$.data.driverPhone").value("0901234567"))
                .andExpect(jsonPath("$.data.waybillNo").value("WB-" + loadId));
        // The same again changes nothing; a name alone keeps the phone.
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\"Hoang Van Tai\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.driverPhone").value("0901234567"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = 'dispatch-load' "
                + "AND resource_id = ? AND outcome = 'SUCCESS' AND action = 'UPDATE' AND actor_id = ? "
                + "AND details LIKE '%Hoang Van Tai%'", Long.class, loadId, dispatcher)).isPositive();
        assertThat(data(dispatch(get(LOADS + "/" + loadId + "/waybill-history")).andExpect(status().isOk())))
                .as("the driver is not a waybill change").hasSize(1);

        sign(loadId, "51C-DR.01").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.data.driverName").value("Hoang Van Tai"))
                .andExpect(jsonPath("$.data.carrierRepresentative").doesNotExist());
        // The driver is on the manifest both sides signed.
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\"Someone else\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        assertThat(load(loadId).path("driverName").asText()).isEqualTo("Hoang Van Tai");
        // And not on a load with no carrier booked.
        UUID other = packed(ftlOrder(1), false)[0];
        String planned = loadOf(confirmed(List.of(other), truck5t), 1);
        dispatch(body(put(LOADS + "/" + planned + "/driver"), "{\"driverName\":\"Tai\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
    }

    // ---- an order cancelled while its vehicle loads -------------------------------------------

    @Test
    @DisplayName("an order cancelled while its parcel is on a loading vehicle: off the manifest, the parcel to unload "
            + "- the handover is 409 LOAD_UNLOAD_PENDING; another order's parcel is not to unload (PACKAGE_NOT_IN_LOAD); "
            + "unloaded, the vehicle leaves with the rest and the plan is DISPATCHED; the goods wait for put-back")
    void orderCancelledWhileLoading() throws Exception {
        OrderSummary doomedOrder = ftlOrder(1);
        UUID[] doomed = packed(doomedOrder, false);
        UUID kept = packed(ftlOrder(1), false)[0];
        JsonNode plan = confirmed(List.of(doomed[0], kept), truck5t);
        assertThat(plan.path("vehicles")).hasSize(1);
        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-444.44");
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isOk());
        String doomedLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE shipment_id = ?",
                String.class, doomed[0]);
        String keptLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE shipment_id = ?",
                String.class, kept);
        scanOnto(loadId, doomedLabel).andExpect(status().isOk());
        scanOnto(loadId, keptLabel).andExpect(status().isOk());

        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(doomedOrder.orderId(),
                doomedOrder.orderNumber(), DemoData.CUSTOMER_ID, "PACKED", "OTHER", "test", BigDecimal.ZERO,
                BigDecimal.ZERO, "VND", coordinator, Instant.now())));
        Await.until("the cancelled order's shipment is cancelled", ASYNC,
                () -> "CANCELLED".equals(shipmentStatus(doomed[0])));

        JsonNode loading = load(loadId);
        assertThat(loading.path("status").asText()).isEqualTo("LOADING");
        assertThat(loading.path("shipments")).singleElement().satisfies(s -> assertThat(s.path("shipmentId").asText())
                .isEqualTo(kept.toString()));
        assertThat(loading.path("pendingUnloads")).singleElement().satisfies(u -> {
            assertThat(u.path("labelCode").asText()).isEqualTo(doomedLabel);
            assertThat(u.path("shipmentId").asText()).isEqualTo(doomed[0].toString());
        });
        assertThat(planStatus(plan)).as("a vehicle is loading: the plan stays confirmed (BR-14)").isEqualTo("CONFIRMED");
        handOver(loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_UNLOAD_PENDING"));
        dispatch(body(post(LOADS + "/" + loadId + "/unloads"), "{\"packageCode\":\"" + keptLabel + "\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_IN_LOAD"));

        JsonNode unloaded = data(dispatch(body(post(LOADS + "/" + loadId + "/unloads"), "{\"packageCode\":\""
                + doomedLabel + "\"}")).andExpect(status().isOk()));
        assertThat(unloaded.path("pendingUnloads")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT unloaded_by FROM fulfillment.dispatch_load_unload WHERE load_id = "
                + "?::uuid", UUID.class, loadId)).isEqualTo(dispatcher);
        assertThat(data(handOver(loadId).andExpect(status().isOk())).path("status").asText()).isEqualTo("DISPATCHED");
        assertThat(shipmentStatus(kept)).isEqualTo("HANDED_OVER");
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
        assertThat(jdbc.queryForObject("SELECT needs_put_back FROM fulfillment.pick WHERE id = ?", Boolean.class,
                doomed[1])).as("the goods go back through the put-back queue").isTrue();
    }

    // ---- a shipment split when its plan starts loading (decision 2, review of #162) ----------

    @Test
    @DisplayName("a shipment with one carton placed and one left behind (partial shipments allowed): confirmation and a "
            + "reopening leave it whole; while its plan holds part of it, it is no candidate and no other plan takes it "
            + "(LP-5); the first vehicle starting to load splits the left-behind carton into a new shipment whose label "
            + "is outdated (409 LABEL_OUTDATED until reprinted); the piece check balances; the vehicle hands over the "
            + "rest - the order PARTIALLY_FULFILLED")
    void leftBehindSplitsOffAtLoadingStart() throws Exception {
        OrderSummary order = ftlOrder(2);
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", order.orderId()));
        UUID[] packedShipment = packed(order, false);
        UUID shipment = packedShipment[0];
        JsonNode plan = plan(List.of(shipment), truck5t);
        plan = step(plan, "/calculation", version(plan));
        List<String> parcels = plan.path("packages").findValuesAsText("packageId");
        assertThat(parcels).hasSize(2);
        String goes = parcels.get(0);
        String stays = parcels.get(1);
        plan = leaveOnTray(plan, goes, stays);
        plan = step(plan, "/confirmation", version(plan));
        String id = plan.path("loadPlanId").asText();
        assertThat(jdbc.queryForObject("SELECT shipment_id FROM fulfillment.package WHERE id = ?::uuid", UUID.class,
                stays)).as("confirmed: untouched").isEqualTo(shipment);

        // Reopened and confirmed again: still untouched (a plan that never loads changes no shipment).
        plan = step(plan, "/reopening", "{\"expectedVersion\":" + plan.path("version").asLong()
                + ",\"reason\":\"another truck\"}");
        plan = step(plan, "/confirmation", version(plan));
        assertThat(jdbc.queryForObject("SELECT package_count FROM fulfillment.shipment WHERE id = ?", Integer.class,
                shipment)).isEqualTo(2);
        // LP-5: the plan holds part of the shipment - no candidate, no other plan takes the rest.
        JsonNode candidates = data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM))
                .andExpect(status().isOk()));
        assertThat(candidates.findValuesAsText("shipmentId")).doesNotContain(shipment.toString());
        dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\"" + HCM
                + "\",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\"" + truck5t + "\"]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_PACKAGE_TAKEN"));

        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-555.55");
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isOk());
        UUID rest = jdbc.queryForObject("SELECT shipment_id FROM fulfillment.package WHERE id = ?::uuid", UUID.class,
                stays);
        assertThat(rest).isNotEqualTo(shipment);
        assertThat(jdbc.queryForMap("SELECT status, package_count, partial, order_id FROM "
                + "fulfillment.shipment WHERE id = ?", rest)).containsEntry("status", "READY_TO_DISPATCH")
                .containsEntry("package_count", 1).containsEntry("partial", true)
                .containsEntry("order_id", order.orderId());
        assertThat(jdbc.queryForObject("SELECT package_count FROM fulfillment.shipment WHERE id = ?", Integer.class,
                shipment)).isEqualTo(1);
        // A shipping label names neither the shipment nor n/N (08 §4.3, 4C-6): a split changes no carton's label.
        assertThat(jdbc.queryForObject("SELECT label_version FROM fulfillment.package WHERE id = ?::uuid", Integer.class,
                stays)).isEqualTo(1);
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).contains(rest.toString()).doesNotContain(shipment.toString());
        JsonNode check = data(dispatch(get(PLANS + "/" + id + "/reconciliation")).andExpect(status().isOk()));
        assertThat(check.path("pieceCheck").path("balanced").asBoolean()).isTrue();
        assertThat(check.path("shipments")).allSatisfy(s -> assertThat(s.path("notInPlan").asInt()).isZero());

        // The carton that moved to the new shipment is not on this vehicle's manifest: its scan is refused as such.
        String restLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE id = ?::uuid",
                String.class, stays);
        scanOnto(loadId, restLabel).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_IN_LOAD"));

        // The carton that stays is loadable at once: its label did not change with the split.
        assertThat(labels(load(loadId))).hasSize(1);
        scanOnto(loadId, labels(load(loadId)).getFirst()).andExpect(status().isOk());
        scanOnto(loadId, labels(load(loadId)).getFirst()).andExpect(status().isOk());
        handOver(loadId).andExpect(status().isOk());
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
        assertThat(shipmentStatus(rest)).isEqualTo("READY_TO_DISPATCH");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
    }

    /** One carton on the floor of vehicle 1, the other on the tray, acknowledged (BR-13). */
    private JsonNode leaveOnTray(JsonNode plan, String goes, String stays) throws Exception {
        plan = data(dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/placements"),
                "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"vehicles\":[{\"seq\":1,\"boxes\":[{\"ref\":\""
                        + goes + "\",\"xMm\":0,\"yMm\":0,\"zMm\":0,\"wMm\":950,\"hMm\":900,\"dMm\":2150,"
                        + "\"orientation\":\"LWH\"}]}],\"tray\":[\"" + stays + "\"]}")).andExpect(status().isOk()));
        return step(plan, "/unplaced-acknowledgement", "{\"expectedVersion\":" + plan.path("version").asLong()
                + ",\"note\":\"next truck\"}");
    }

    // ---- review of #162: no-partial orders, the gate at every vehicle, concurrency, auto-cancel ------------------

    /** An order of 2 cartons packed in two shipments (Sales allowed partial shipments), a carton each. */
    private UUID[] packedInTwo(OrderSummary order, boolean kits) throws Exception {
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", order.orderId()));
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
        // Two shipments of one carton each: the check station runs once and hands the cartons out (see Parts).
        UUID[] shipments = new UUID[2];
        for (int i = 0; i < 2; i++) {
            shipments[i] = parts.ship(task, 1);
        }
        return shipments;
    }

    private void allowPartial(OrderSummary order, boolean allowed) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET allow_partial_shipment = ? "
                + "WHERE id = ?", allowed, order.orderId()));
    }

    /** The load of the vehicle carrying {@code shipment}'s parcels (one vehicle each here). */
    private String loadCarrying(JsonNode plan, UUID shipment) throws Exception {
        for (int seq = 1; seq <= plan.path("vehicles").size(); seq++) {
            String loadId = loadOf(plan, seq);
            for (JsonNode s : load(loadId).path("shipments")) {
                if (s.path("shipmentId").asText().equals(shipment.toString())) {
                    return loadId;
                }
            }
        }
        throw new AssertionError("no vehicle carries " + shipment);
    }

    private void loadAll(String loadId, UUID carrier) throws Exception {
        book(loadId, carrier, "51C-" + loadId.substring(0, 6));
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isOk());
        for (String label : labels(load(loadId))) {
            scanOnto(loadId, label).andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("review of #162, blocking 1-3: an order that may NOT ship in parts with S1 on truck 1 and S2 on truck 2 "
            + "(Sales turned the flag off after confirmation): truck 1 signs - nothing handed over, goods_left_at set, "
            + "the order no longer cancelled (ORDER_NOT_CANCELLABLE); truck 2 signs - S1 (on truck 1's load) and S2 "
            + "recorded together, the order SHIPPED")
    void noPartialOrderAcrossTrucks() throws Exception {
        OrderSummary order = ftlOrder(2);
        UUID[] shipments = packedInTwo(order, true);
        JsonNode plan = confirmed(List.of(shipments[0], shipments[1]), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String truck1 = loadCarrying(plan, shipments[0]);
        String truck2 = loadCarrying(plan, shipments[1]);
        assertThat(truck1).isNotEqualTo(truck2);
        allowPartial(order, false);

        loadAll(truck1, ghn);
        assertThat(data(handOver(truck1).andExpect(status().isOk())).path("status").asText()).isEqualTo("DISPATCHED");
        assertThat(shipmentStatus(shipments[0])).isEqualTo("READY_TO_DISPATCH");
        assertThat(jdbc.queryForObject("SELECT goods_left_at IS NOT NULL FROM ordering.customer_order WHERE id = ?",
                Boolean.class, order.orderId())).isTrue();
        sales(body(post(ORDERS + "/" + order.orderId() + "/admin-cancellation"),
                "{\"reasonCode\":\"CUSTOMER_REQUEST\",\"note\":\"customer changed its mind\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("ORDER_ALREADY_LOADING"));

        loadAll(truck2, ghtk);
        handOver(truck2).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT status, load_id, carrier_id FROM fulfillment.shipment WHERE id = ?",
                shipments[0])).containsEntry("status", "HANDED_OVER").containsEntry("load_id", UUID.fromString(truck1))
                .containsEntry("carrier_id", ghn);
        assertThat(jdbc.queryForMap("SELECT status, load_id FROM fulfillment.shipment WHERE id = ?", shipments[1]))
                .containsEntry("status", "HANDED_OVER").containsEntry("load_id", UUID.fromString(truck2));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_shipment WHERE order_id = ?", Long.class,
                order.orderId())).isEqualTo(2L);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
    }

    @Test
    @DisplayName("review of #162, blocking 2: an order that may not ship in parts with units outside the plan is "
            + "refused when its first vehicle starts loading (409 ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED) - nothing on "
            + "board, the plan can still be reopened")
    void partialRefusedAtLoadingStart() throws Exception {
        OrderSummary order = ftlOrder(2);
        UUID[] shipments = packedInTwo(order, false);
        JsonNode plan = confirmed(List.of(shipments[0]), truck5t);
        allowPartial(order, false);
        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-777.77");
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"));
        assertThat(load(loadId).path("status").asText()).isEqualTo("VEHICLE_BOOKED");
        JsonNode now = data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
        assertThat(step(now, "/reopening", "{\"expectedVersion\":" + now.path("version").asLong()
                + ",\"reason\":\"take the whole order\"}").path("status").asText()).isEqualTo("PLANNED");
    }

    @Test
    @DisplayName("review of #162, 4B-8 (09 BR-18, 08 BR-11): an order owing its BEFORE_DELIVERY installment is named when "
            + "loading starts (handoverWarnings, loading goes ahead) and refuses the vehicle whole - even one that completes "
            + "no shipment (409 LOAD_HANDOVER_BLOCKED, the order, ORDER_BALANCE_NOT_PAID, what it owes, its batch); paid, "
            + "it leaves")
    void unpaidAtANonLastTruck() throws Exception {
        // 30% on signing (paid, so the order is confirmed), the rest before delivery (15 BR-07, BR-08).
        OrderSummary order = ftlOrder(2, DemoData.CUSTOMER_ID, List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("Before delivery", "BEFORE_DELIVERY", null, new BigDecimal("70"), null,
                        null)));
        UUID shipment = packed(order, true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String truck1 = loadOf(plan, 1);
        BigDecimal owed = jdbc.queryForObject("SELECT amount FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'BEFORE_DELIVERY'", BigDecimal.class, order.orderId());
        book(truck1, ghn, "51C-" + truck1.substring(0, 6));
        // R6: loading starts, and the warehouse is told now which order will hold the vehicle back.
        JsonNode started = data(dispatch(post(LOADS + "/" + truck1 + "/loading-start")).andExpect(status().isOk()));
        assertThat(started.path("status").asText()).isEqualTo("LOADING");
        assertThat(started.path("handoverWarnings")).singleElement().satisfies(w -> {
            assertThat(w.path("orderId").asText()).isEqualTo(order.orderId().toString());
            assertThat(w.path("reasonCode").asText()).isEqualTo("ORDER_BALANCE_NOT_PAID");
            assertThat(w.path("reasonCodes")).extracting(JsonNode::asText).containsExactly("ORDER_BALANCE_NOT_PAID");
            assertThat(w.path("amountDue").decimalValue()).isEqualByComparingTo(owed);
            assertThat(w.path("deliveryBatchSeq").asInt()).isEqualTo(1);
        });
        // WF4-A7-WARN: the load page shows the warnings that still hold, computed on every read (reloading keeps them).
        assertThat(load(truck1).path("handoverWarnings")).singleElement().satisfies(w -> {
            assertThat(w.path("orderId").asText()).isEqualTo(order.orderId().toString());
            assertThat(w.path("reasonCode").asText()).isEqualTo("ORDER_BALANCE_NOT_PAID");
            assertThat(w.path("amountDue").decimalValue()).isEqualByComparingTo(owed);
        });
        for (String label : labels(load(truck1))) {
            scanOnto(truck1, label).andExpect(status().isOk());
        }
        handOver(truck1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_HANDOVER_BLOCKED"))
                .andExpect(jsonPath("$.details.orders.length()").value(1))
                .andExpect(jsonPath("$.details.orders[0].orderId").value(order.orderId().toString()))
                .andExpect(jsonPath("$.details.orders[0].orderNumber").value(order.orderNumber()))
                .andExpect(jsonPath("$.details.orders[0].reasonCode").value("ORDER_BALANCE_NOT_PAID"))
                .andExpect(jsonPath("$.details.orders[0].reasonCodes.length()").value(1))
                .andExpect(jsonPath("$.details.orders[0].reasonCodes[0]").value("ORDER_BALANCE_NOT_PAID"))
                .andExpect(jsonPath("$.details.orders[0].amountDue").value(owed.stripTrailingZeros().toPlainString()))
                .andExpect(jsonPath("$.details.orders[0].currency").value("VND"))
                .andExpect(jsonPath("$.details.orders[0].deliveryBatchSeq").value(1));
        assertThat(load(truck1).path("status").asText()).isEqualTo("LOADING");
        assertThat(jdbc.queryForObject("SELECT goods_left_at FROM ordering.customer_order WHERE id = ?",
                java.sql.Timestamp.class, order.orderId())).isNull();
        Map<String, Object> balance = jdbc.queryForMap("SELECT id, amount FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'BEFORE_DELIVERY'", order.orderId());
        confirmedOrders().pay(DemoData.CUSTOMER_ID, (UUID) balance.get("id"), (BigDecimal) balance.get("amount"));
        assertThat(load(truck1).has("handoverWarnings")).as("paid: the warning no longer holds, so it is gone").isFalse();
        handOver(truck1).andExpect(status().isOk());
        assertThat(shipmentStatus(shipment)).isEqualTo("READY_TO_DISPATCH");
    }

    @Test
    @DisplayName("09 §4.2 step 7, BR-04, BR-18: an order owing its BEFORE_DELIVERY installment whose delivery window "
            + "also opens tomorrow is warned for the installment ONLY - when loading starts and on every read of the "
            + "loading vehicle; the window start is no reason at all (owner decision 02/12/2026 evening); the handover "
            + "is refused for the installment alone and goes through once it is paid")
    void windowStartIsNoReasonNextToAnUnpaidInstallment() throws Exception {
        OrderSummary order = ftlOrder(2, DemoData.CUSTOMER_ID, List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("Before delivery", "BEFORE_DELIVERY", null, new BigDecimal("70"), null,
                        null)));
        UUID shipment = packed(order, true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        String truck1 = loadOf(plan, 1);
        LocalDate tomorrow = LocalDate.now(ConfirmedOrders.VIETNAM).plusDays(1);
        // The schedule of a signed contract is fixed (14 BR-14): the window is moved as time passing would, triggers off.
        tx.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_batch SET window_start = ?, window_end = ? WHERE contract_id IN "
                    + "(SELECT id FROM ordering.sales_contract WHERE order_id = ?)", tomorrow, tomorrow.plusDays(6),
                    order.orderId());
        });
        book(truck1, ghn, "51C-" + truck1.substring(0, 6));
        List<String> only = List.of("ORDER_BALANCE_NOT_PAID");

        JsonNode started = data(dispatch(post(LOADS + "/" + truck1 + "/loading-start")).andExpect(status().isOk()));
        assertThat(started.path("handoverWarnings")).singleElement().satisfies(w -> {
            assertThat(w.path("orderId").asText()).isEqualTo(order.orderId().toString());
            assertThat(w.path("reasonCode").asText()).isEqualTo("ORDER_BALANCE_NOT_PAID");
            assertThat(w.path("reasonCodes")).extracting(JsonNode::asText).containsExactlyElementsOf(only);
            assertThat(w.has("windowStart")).as("the window start is not reported").isFalse();
        });
        assertThat(load(truck1).path("handoverWarnings")).singleElement().satisfies(w ->
                assertThat(w.path("reasonCodes")).extracting(JsonNode::asText).containsExactlyElementsOf(only));
        for (String label : labels(load(truck1))) {
            scanOnto(truck1, label).andExpect(status().isOk());
        }
        handOver(truck1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_HANDOVER_BLOCKED"))
                .andExpect(jsonPath("$.details.orders[0].reasonCodes.length()").value(1))
                .andExpect(jsonPath("$.details.orders[0].reasonCodes[0]").value(only.get(0)));

        Map<String, Object> balance = jdbc.queryForMap("SELECT id, amount FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'BEFORE_DELIVERY'", order.orderId());
        confirmedOrders().pay(DemoData.CUSTOMER_ID, (UUID) balance.get("id"), (BigDecimal) balance.get("amount"));
        assertThat(load(truck1).has("handoverWarnings")).as("paid: nothing left to warn about, window or not")
                .isFalse();
        handOver(truck1).andExpect(status().isOk());
    }

    @Test
    @DisplayName("4B-8 (17 §4.5, BR-28, BR-29; 09 BR-04, BR-18): an order of two delivery batches leaves batch by batch - "
            + "batch 1 released, picked on a task of its own, checked and handed over: PARTIALLY_FULFILLED; batch 2 "
            + "released only then, on a second task; before batch 2's window opens its vehicle is neither warned nor "
            + "refused and is handed over (owner decision 02/12/2026 evening): SHIPPED, each shipment recording its batch")
    void twoDeliveryBatches() throws Exception {
        CustomerSkuRows.Issued cup = cupOf(DemoData.CUSTOMER_ID);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        ConfirmedOrders.Confirmed confirmed = confirmedOrders().pay(confirmedOrders().signedInBatches(
                DemoData.CUSTOMER_ID, 2, ConfirmedOrders.Line.cartons(cup, 4, 6_000_000)));
        UUID orderId = confirmed.orderId();
        OrderSummary order = confirmedOrders().release(orderId, HCM, coordinator);
        assertThat(order.status()).isEqualTo(OrderStatus.READY_TO_FULFILL);
        List<UUID> batchIds = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);

        // Batch 1: its own task, two cartons checked, one vehicle, handed over.
        UUID[] first = packed(order, false);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                first[1])).isEqualTo(batchIds.get(0));
        assertThat(jdbc.queryForObject("SELECT package_count FROM fulfillment.shipment WHERE id = ?", Integer.class,
                first[0])).as("batch 1's two cartons").isEqualTo(2);
        String load1 = loadOf(confirmed(List.of(first[0]), truck5t), 1);
        loadAll(load1, ghn);
        handOver(load1).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).as("batch 2 still to come")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                first[0])).isEqualTo(batchIds.get(0));

        // Batch 2: released now that batch 1 left; the order keeps PARTIALLY_FULFILLED.
        OrderSummary second = WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator));
        assertThat(second.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        UUID[] next = packed(second, false);
        assertThat(orders.findById(orderId).orElseThrow().status()).as("batch 2 checked in full: a part left already, "
                + "so still PARTIALLY_FULFILLED (17 §4.5, WF4-PF-NEXT)").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(next[1]).as("a task of its own").isNotEqualTo(first[1]);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                next[1])).isEqualTo(batchIds.get(1));
        String load2 = loadOf(confirmed(List.of(next[0]), truck5t), 1);
        loadAll(load2, ghtk);
        assertThat(load(load2).has("handoverWarnings")).as("batch 2's window starts in 14 days: nothing to warn")
                .isFalse();
        handOver(load2).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                next[0])).isEqualTo(batchIds.get(1));
        DeliveryBatchService.Schedule schedule = WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(DeliveryBatchService.class).schedule(orderId));
        assertThat(schedule.batches()).extracting(DeliveryBatchService.BatchView::state)
                .containsExactly(DeliveryBatchService.BatchState.IN_DELIVERY, DeliveryBatchService.BatchState.IN_DELIVERY);
    }

    @Test
    @DisplayName("WF4-X02 (08 §4.2 step 4, §4.4 step 8; WF4-PF-STATUS 2026-11-12): a carton damaged at the check station "
            + "is removed; completing in full is refused (PACKING_INCOMPLETE); Sales allows partial delivery; completed in "
            + "part with a note - a shipment of the labelled carton READY_TO_DISPATCH, the session still IN_PROGRESS, the "
            + "order PARTIALLY_FULFILLED at once; that shipment planned, loaded and handed over - the order still "
            + "PARTIALLY_FULFILLED, the rest to come")
    void completedInPartAtTheCheckStation() throws Exception {
        OrderSummary order = ftlOrder(2);
        allowPartial(order, false);
        UUID task = picked(order);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PICKING);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        List<String> lpns = CartonStationSupport.pickedLpns(jdbc, task);
        assertThat(lpns).hasSize(2);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/cartons/" + lpns.get(1) + "/removal",
                "{\"note\":\"móp góc\"}").andExpect(status().isOk());
        // WF4-BE3-HOLD: the order is held at the removal and the station refuses its cartons until Sales decides.
        assertHeldForTheRemovedCarton(order);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/carton-labels", null)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACK_ORDER_ON_HOLD"))
                .andExpect(jsonPath("$.details.holdReason").value("INVENTORY"));
        salesResolvesTheInventoryHold(order);
        CartonStationSupport.labelAll(this::packer, jdbc, task);

        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/packing-completion", "{}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACKING_INCOMPLETE"));
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/packing-completion",
                "{\"partial\":true,\"note\":\"1 thùng móp, giao sau\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACK_PARTIAL_NOT_ALLOWED"));
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).as("refused: nothing changed")
                .isEqualTo(OrderStatus.PICKING);

        allowPartial(order, true);
        JsonNode done = CartonStationSupport.completeOnly(this::packer, json, task,
                "{\"partial\":true,\"note\":\"1 thùng móp, giao sau\"}");
        UUID shipment = UUID.fromString(done.path("shipmentId").asText());
        assertThat(jdbc.queryForMap("SELECT status, package_count, partial, partial_note FROM fulfillment.shipment "
                + "WHERE id = ?", shipment)).containsEntry("status", "READY_TO_DISPATCH")
                .containsEntry("package_count", 1).containsEntry("partial", true)
                .containsEntry("partial_note", "1 thùng móp, giao sau");
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("IN_PROGRESS");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).as("at once, nothing handed over yet")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        String load = loadOf(confirmed(List.of(shipment), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
        OrderSummary after = orders.findById(order.orderId()).orElseThrow();
        assertThat(after.status()).as("one carton of two still to come").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(after.lifecycle().shipments()).singleElement()
                .satisfies(s -> assertThat(s.shipmentId()).isEqualTo(shipment));
    }

    // ---- BE-3: a carton removed at the check station is a shortage, replaced as a short pick is reallocated -------

    /**
     * WF4-BE3-HOLD (owner, 2026-11-15): the removal of a carton at the check station puts the order on INVENTORY hold at
     * once, as a short pick report does; the check station refuses the order's cartons while it is held.
     */
    @Test
    @DisplayName("WF4-F2 (08 §4.2 step 4; owner decision 2026-11-28): Sales allowing partial shipment lifts the INVENTORY "
            + "hold a carton removed at the check station put on the order - by itself, with a history entry - and the "
            + "station then labels and completes in part; start and scan worked while it was held")
    void allowingPartialShipmentLiftsTheRemovedCartonHold() throws Exception {
        OrderSummary order = ftlOrder(2);
        allowPartial(order, false);
        UUID task = picked(order);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        List<String> lpns = CartonStationSupport.pickedLpns(jdbc, task);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/cartons/" + lpns.get(1) + "/removal",
                "{\"note\":\"móp góc\"}").andExpect(status().isOk());
        assertHeldForTheRemovedCarton(order);
        assertRemovalInHistory(order, lpns.get(1), false);
        // WF4-K2: a held order is still listed, with its reason, and its session says why labelling waits.
        packer(get(BASE + "/tasks/" + task + "/packing-session"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.holdReason").value("INVENTORY"));

        sales(put(ORDERS + "/" + order.orderId() + "/partial-shipment").contentType("application/json")
                .content("{\"allowed\":true,\"note\":\"Khách đồng ý giao trước phần đã kiểm\"}"))
                .andExpect(status().isOk());

        // After the commit, in the listener's own transaction.
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(orders.findById(order.orderId()).orElseThrow().status()).isNotEqualTo(OrderStatus.ON_HOLD));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_status_history WHERE order_id = ? "
                + "AND reason LIKE 'HOLD_RESOLVED_INVENTORY%'", Long.class, order.orderId())).isEqualTo(1L);
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        JsonNode done = CartonStationSupport.completeOnly(this::packer, json, task,
                "{\"partial\":true,\"note\":\"1 thùng móp, giao sau\"}");
        assertThat(done.path("shipmentId").asText()).isNotBlank();
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
    }

    /** WF4-F2C: the order's history (staff) lists the removed carton, and says whether the order goes on in part. */
    private void assertRemovalInHistory(OrderSummary order, String lpn, boolean continuesPartial) throws Exception {
        JsonNode entries = data(sales(get(ORDERS + "/" + order.orderId() + "/history")).andExpect(status().isOk()));
        assertThat(entries).filteredOn(e -> "CARTON_REMOVAL".equals(e.path("type").asText())).singleElement()
                .satisfies(e -> {
                    assertThat(e.path("cartonLpn").asText()).isEqualTo(lpn);
                    assertThat(e.path("cartonRemovalReason").asText()).isEqualTo("DAMAGED");
                    assertThat(e.path("continuesPartial").asBoolean()).isEqualTo(continuesPartial);
                    assertThat(e.path("actorId").asText()).isNotBlank();
                });
    }

    /** WF4-F2B: partial shipment was allowed before the removal, so the order is not held and the station goes on. */
    private void assertNotHeldForTheRemovedCarton(OrderSummary order) {
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).as("not held at the removal")
                .isNotEqualTo(OrderStatus.ON_HOLD);
    }

    private void assertHeldForTheRemovedCarton(OrderSummary order) throws Exception {
        OrderSummary held = orders.findById(order.orderId()).orElseThrow();
        assertThat(held.status()).as("held at the removal").isEqualTo(OrderStatus.ON_HOLD);
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.INVENTORY);
    }

    /** Sales decides with the customer to go on with what is checked: the INVENTORY hold is resolved (17 §4.9 step 36). */
    private void salesResolvesTheInventoryHold(OrderSummary order) throws Exception {
        assertHeldForTheRemovedCarton(order);
        sales(body(post(ORDERS + "/" + order.orderId() + "/hold/resolution"),
                "{\"note\":\"Khách đồng ý nhận phần đã kiểm trước\"}")).andExpect(status().isOk());
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).as("back where it was before the hold")
                .isNotEqualTo(OrderStatus.ON_HOLD);
    }

    /** The per-line view of the order's cover (GET stock-coverage): the cartons the line holds and lacks. */
    private void assertLineCover(OrderSummary order, int held, int lacking) throws Exception {
        JsonNode coverage = data(sales(get(ORDERS + "/" + order.orderId() + "/stock-coverage"))
                .andExpect(status().isOk()));
        assertThat(coverage.path("lines")).singleElement().satisfies(line -> {
            assertThat(line.path("heldCartons").asInt()).as("line: held cartons").isEqualTo(held);
            assertThat(line.path("shortCartons").asInt()).as("line: short cartons").isEqualTo(lacking);
        });
        assertThat(coverage.path("batches")).singleElement().satisfies(batch -> assertThat(batch.path("lines"))
                .singleElement().satisfies(line -> assertThat(line.path("shortCartons").asInt())
                        .as("batch: short cartons").isEqualTo(lacking)));
    }

    /** The pick line of a carton the task picked, by its LPN. */
    private UUID lineOf(UUID task, String lpn) {
        return jdbc.queryForObject("SELECT id FROM fulfillment.pick_line WHERE pick_id = ? AND lpn = ?", UUID.class,
                task, lpn);
    }

    /** The order's cartons its delivery batches count: holds of a batch on a carton, picked or not. */
    private int batchHolds(OrderSummary order) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM ordering.delivery_batch_hold h
                  JOIN inventory.stock_reservation r ON r.id = h.reservation_id
                 WHERE h.order_id = ? AND r.status IN ('HELD', 'CONSUMED')""", Integer.class, order.orderId());
    }

    /** One line of the task's pick list, as the list read answers it. */
    private JsonNode pickLine(UUID task, UUID line) throws Exception {
        for (JsonNode row : data(oc(get(BASE + "/tasks/" + task + "/pick-lines")).andExpect(status().isOk()))
                .path("items")) {
            if (row.path("lineId").asText().equals(line.toString())) {
                return row;
            }
        }
        throw new AssertionError("line " + line + " is not on the pick list of " + task);
    }

    private ResultActions reallocate(UUID task, UUID line) throws Exception {
        return oc(post(BASE + "/tasks/" + task + "/pick-lines/" + line + "/reallocation"));
    }

    /** The task's OPEN lines picked to dispatch and the picking completed: the task PICKED again. */
    private void pickOpenLines(UUID task) throws Exception {
        for (Map<String, Object> line : jdbc.queryForList("SELECT id, location_code, lpn FROM fulfillment.pick_line "
                + "WHERE pick_id = ? AND status = 'OPEN'", task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("lpn") + "\"}"))
                    .andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
    }

    /**
     * X02 steps 1-3 over HTTP: two cartons picked, one removed at the check station as damaged, the other labelled and
     * completed in part (Sales allows partial delivery), that shipment handed over, the damaged carton put back into the
     * quarantine area. Returns the task, the removed carton's line and LPN.
     */
    private Object[] removedAndPartShipped(OrderSummary order) throws Exception {
        allowPartial(order, true);
        UUID task = picked(order);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        String damaged = CartonStationSupport.pickedLpns(jdbc, task).get(1);
        UUID removed = lineOf(task, damaged);
        assertThat(batchHolds(order)).isEqualTo(2);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/cartons/" + damaged + "/removal",
                "{\"note\":\"móp góc\"}").andExpect(status().isOk());
        assertThat(batchHolds(order)).as("17 §5.5: the batch no longer counts the removed carton - it lacks it again")
                .isEqualTo(1);
        assertLineCover(order, 1, 1);
        assertNotHeldForTheRemovedCarton(order);
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        UUID part = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task,
                "{\"partial\":true,\"note\":\"1 thùng móp, giao sau\"}").path("shipmentId").asText());
        String load = loadOf(confirmed(List.of(part), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        assertThat(shipmentStatus(part)).isEqualTo("HANDED_OVER");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        // 08 §4.2 step 4: the damaged carton goes whole into the quarantine area, through the put-back queue.
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + removed + "/put-back"),
                "{\"locationCode\":\"HCM-QC01\",\"lpn\":\"" + damaged + "\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PUT_BACK"));
        return new Object[] {task, removed, damaged};
    }

    /** X02 step 4 after the replacement's lines exist: picked, checked in the same session, handed over: SHIPPED. */
    private void replacementShipped(OrderSummary order, UUID task, String damaged) throws Exception {
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, task))
                .as("07 §4.3 step 7: the PICKED task picks again").isEqualTo("PICKING");
        pickOpenLines(task);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        UUID rest = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task, "{}")
                .path("shipmentId").asText());
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .as("the same session, completed in full now").isEqualTo("COMPLETED");
        assertThat(jdbc.queryForList("SELECT p.lpn FROM fulfillment.package p WHERE p.shipment_id = ?", String.class,
                rest)).singleElement().isNotEqualTo(damaged);
        assertThat(orders.findById(order.orderId()).orElseThrow().status())
                .as("WF4-PF-NEXT: a part was handed over already, so the rest packed keeps it PARTIALLY_FULFILLED")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        String load = loadOf(confirmed(List.of(rest), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        OrderSummary after = orders.findById(order.orderId()).orElseThrow();
        assertThat(after.status()).as("every carton of the order handed over").isEqualTo(OrderStatus.SHIPPED);
        assertThat(after.lifecycle().shipments()).hasSize(2);
        assertThat(jdbc.queryForMap("SELECT location_code, status FROM inventory.stock_package WHERE lpn = ?", damaged))
                .as("the damaged carton stays in quarantine").containsEntry("location_code", "HCM-QC01")
                .containsEntry("status", "IN_STOCK");
    }

    @Test
    @DisplayName("BE-3 / WF4-X02 step 4 (08 §4.2 step 4, 07 §4.3-§4.4): a carton removed at the check station is a "
            + "shortage of its batch; the part ships first; the warehouse manager reallocates the removed line - a "
            + "replacement carton (never the damaged one) joins the task as a top-up, is picked, checked in the same "
            + "session, completed in full and handed over on a later load: the order SHIPPED")
    void removedCartonIsReplacedAndShipsOnALaterLoad() throws Exception {
        OrderSummary order = ftlOrder(2);
        CustomerSkuRows.stock(jdbc, tx, cupOf(DemoData.CUSTOMER_ID).sku(), 2);
        Object[] x = removedAndPartShipped(order);
        UUID task = (UUID) x[0];
        UUID removed = (UUID) x[1];
        String damaged = (String) x[2];

        // F5: the line list says what the check station did to the carton - the UI shows "replace" from it alone.
        JsonNode removedLine = pickLine(task, removed);
        assertThat(removedLine.path("status").asText()).as("PUT_BACK: the damaged carton went to quarantine already")
                .isEqualTo("PUT_BACK");
        assertThat(removedLine.path("removalReason").asText()).isEqualTo("DAMAGED");
        assertThat(removedLine.path("replacementPending").asBoolean()).isTrue();
        // A picker does not reallocate: the warehouse manager does (fulfillment-task-assignment:UPDATE).
        packer(post(BASE + "/tasks/" + task + "/pick-lines/" + removed + "/reallocation"))
                .andExpect(status().isForbidden());
        JsonNode lines = data(reallocate(task, removed).andExpect(status().isOk()));
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).path("status").asText()).isEqualTo("OPEN");
        assertThat(lines.get(0).path("lpn").asText()).isNotEqualTo(damaged);
        assertThat(batchHolds(order)).as("the replacement stands for the batch").isEqualTo(2);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        JsonNode replacedLine = pickLine(task, removed);
        assertThat(replacedLine.path("removalReason").asText()).isEqualTo("DAMAGED");
        assertThat(replacedLine.path("replacementPending").asBoolean()).as("replaced: nothing more to replace")
                .isFalse();
        assertThat(pickLine(task, UUID.fromString(lines.get(0).path("lineId").asText())).has("removalReason"))
                .as("the replacement line was not removed").isFalse();
        reallocate(task, removed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PICK_LINE_NOT_OPEN"));
        // The top-up of the task finds nothing more to add.
        assertThat(data(oc(post(BASE + "/tasks/" + task + "/top-up")).andExpect(status().isOk()))).isEmpty();

        replacementShipped(order, task, damaged);
    }

    @Test
    @DisplayName("BE-3 (07 §4.4 step 11; WF4-F2B 2026-11-28): partial shipment is allowed, so a removed carton that "
            + "no whole carton replaces (409 INSUFFICIENT_STOCK) does not hold the order - it stays PARTIALLY_FULFILLED, "
            + "the batch short of it; stock arrives, the reallocation succeeds and the replacement ships: SHIPPED")
    void removedCartonWithoutStockDoesNotHoldAPartialOrder() throws Exception {
        OrderSummary order = ftlOrder(2);
        Object[] x = removedAndPartShipped(order);
        UUID task = (UUID) x[0];
        UUID removed = (UUID) x[1];
        String damaged = (String) x[2];

        assertRemovalInHistory(order, damaged, true);
        reallocate(task, removed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INSUFFICIENT_STOCK"));
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(batchHolds(order)).as("nothing allocated; the batch still lacks the carton").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.pick_line WHERE pick_id = ?", Integer.class,
                task)).isEqualTo(2);
        // Refused again: still not held.
        reallocate(task, removed).andExpect(status().isConflict());
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        // The goods arrive (a production order's receipt, say): the reallocation now replaces it.
        CustomerSkuRows.stock(jdbc, tx, cupOf(DemoData.CUSTOMER_ID).sku(), 2);
        assertThat(data(reallocate(task, removed).andExpect(status().isOk()))).hasSize(1);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        replacementShipped(order, task, damaged);
    }

    @Test
    @DisplayName("BE-3 (08 §4.2 step 4): partial delivery not allowed - the removed carton is replaced before the check "
            + "completes: the station waits while the replacement is picked, then the same session completes in full, "
            + "the order PACKED")
    void removedCartonIsReplacedBeforeTheCheckCompletes() throws Exception {
        OrderSummary order = ftlOrder(2);
        CustomerSkuRows.stock(jdbc, tx, cupOf(DemoData.CUSTOMER_ID).sku(), 2);
        UUID task = picked(order);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        String damaged = CartonStationSupport.pickedLpns(jdbc, task).get(0);
        UUID removed = lineOf(task, damaged);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/cartons/" + damaged + "/removal",
                "{\"note\":\"ướt\"}").andExpect(status().isOk());
        assertHeldForTheRemovedCarton(order);
        assertLineCover(order, 1, 1);
        assertThat(data(reallocate(task, removed).andExpect(status().isOk()))).hasSize(1);
        assertThat(orders.findById(order.orderId()).orElseThrow().status())
                .as("a reallocation that finds stock lifts the hold").isNotEqualTo(OrderStatus.ON_HOLD);
        assertLineCover(order, 2, 0);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/carton-labels", null)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACKING_NOT_READY"));
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PICKING);

        pickOpenLines(task);
        for (String lpn : CartonStationSupport.pickedLpns(jdbc, task)) {
            if (!lpn.equals(damaged)) {
                CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/carton-checks",
                        "{\"lpn\":\"" + lpn + "\"}").andExpect(status().isOk());
            }
        }
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        UUID shipment = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task, "{}")
                .path("shipmentId").asText());
        assertThat(jdbc.queryForObject("SELECT package_count FROM fulfillment.shipment WHERE id = ?", Integer.class,
                shipment)).isEqualTo(2);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PACKED);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("COMPLETED");
    }

    // ---- RTM-RTDCANCEL (owner 2026-11-19; 09 §5.1 "Cancelled", 08 §5.1, 07 §4.3 step 7): a shipment cancelled ----------
    // ---- before dispatch: the order held for stock, its cartons replaced and checked again -----------------------------

    private ResultActions cancelShipment(UUID shipment, String content) throws Exception {
        return oc(body(post(BASE + "/shipments/" + shipment + "/cancellation"), content));
    }

    @Test
    @DisplayName("RTM-RTDCANCEL: an order packed whole into one shipment, its check COMPLETED; the warehouse manager "
            + "cancels the shipment with a reason, one carton marked damaged: the shipment CANCELLED, both cartons out "
            + "of it and REMOVED (DAMAGED / SHIPMENT_CANCELLED), the damaged one into quarantine and the good one back "
            + "onto a bin through the put-back queue, the order ON_HOLD (INVENTORY), the check IN_PROGRESS again; both "
            + "lines reallocated - the task PICKING with two top-up lines, the hold resolved back to PACKED; the "
            + "replacements picked, checked and completed into a new shipment READY_TO_DISPATCH: the order PACKED")
    void aShipmentCancelledBeforeDispatchIsReplaced() throws Exception {
        OrderSummary order = ftlOrder(2);
        CustomerSkuRows.stock(jdbc, tx, cupOf(DemoData.CUSTOMER_ID).sku(), 4);
        UUID[] made = packed(order, false);
        UUID shipment = made[0];
        UUID task = made[1];
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PACKED);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("COMPLETED");
        List<Map<String, Object>> cartons = jdbc.queryForList("SELECT id, lpn, pick_line_id, label_code FROM "
                + "fulfillment.package WHERE shipment_id = ? ORDER BY package_no", shipment);
        assertThat(cartons).hasSize(2);
        UUID damagedId = (UUID) cartons.get(0).get("id");
        String damagedLpn = (String) cartons.get(0).get("lpn");
        UUID damagedLine = (UUID) cartons.get(0).get("pick_line_id");
        UUID goodId = (UUID) cartons.get(1).get("id");
        String goodLpn = (String) cartons.get(1).get("lpn");
        UUID goodLine = (UUID) cartons.get(1).get("pick_line_id");

        JsonNode cancelled = data(cancelShipment(shipment, "{\"reason\":\"Thùng móp khi chờ xe, xếp lại chuyến\","
                + "\"damagedPackageIds\":[\"" + damagedId + "\"]}").andExpect(status().isOk()));
        assertThat(cancelled.path("shipment").path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cancelledAt").isNull()).isFalse();
        assertThat(cancelled.path("packages")).as("its cartons left it").isEmpty();
        JsonNode last = cancelled.path("timeline").get(cancelled.path("timeline").size() - 1);
        assertThat(last.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(last.path("note").asText()).isEqualTo("Thùng móp khi chờ xe, xếp lại chuyến");
        assertThat(last.path("recordedBy").asText()).isEqualTo(coordinator.toString());
        assertThat(jdbc.queryForMap("SELECT status, removal_reason, removed_by, shipment_id FROM fulfillment.package "
                + "WHERE id = ?", damagedId)).containsEntry("status", "REMOVED").containsEntry("removal_reason", "DAMAGED")
                .containsEntry("removed_by", coordinator).containsEntry("shipment_id", null);
        assertThat(jdbc.queryForMap("SELECT status, removal_reason, removed_by, shipment_id FROM fulfillment.package "
                + "WHERE id = ?", goodId)).containsEntry("status", "REMOVED")
                .containsEntry("removal_reason", "SHIPMENT_CANCELLED").containsEntry("shipment_id", null);
        // Its labels are void: a removed carton has no shipping label to print (08 §5.2 "Removed").
        packer(body(post(BASE + "/tasks/" + task + "/shipping-labels"), "{\"lpns\":[\"" + goodLpn + "\"]}")
                .accept(MediaType.APPLICATION_PDF, MediaType.APPLICATION_JSON)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACK_STATE_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .as("08 §5.1: Completed -> In Progress for the replacement cartons").isEqualTo("IN_PROGRESS");
        OrderSummary held = orders.findById(order.orderId()).orElseThrow();
        assertThat(held.status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.INVENTORY);
        assertThat(batchHolds(order)).as("17 §5.5: the batch no longer counts either carton - it lacks both again")
                .isZero();
        assertLineCover(order, 0, 2);

        // The put-back queue: the damaged carton for quarantine, the good one for a bin.
        JsonNode queue = data(oc(get(BASE + "/put-backs").param("warehouseId", HCM.toString()).param("size", "200"))
                .andExpect(status().isOk())).path("items");
        Map<String, Boolean> queued = new HashMap<>();
        queue.forEach(row -> queued.put(row.path("lpn").asText(), row.path("quarantine").asBoolean()));
        assertThat(queued).containsEntry(damagedLpn, true).containsEntry(goodLpn, false);
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + damagedLine + "/put-back"),
                "{\"locationCode\":\"HCM-QC01\",\"lpn\":\"" + damagedLpn + "\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PUT_BACK"));
        assertThat(jdbc.queryForMap("SELECT location_code, status FROM inventory.stock_package WHERE lpn = ?",
                damagedLpn)).as("in quarantine").containsEntry("location_code", "HCM-QC01")
                .containsEntry("status", "IN_STOCK");
        String bin = jdbc.queryForObject("SELECT location_code FROM fulfillment.pick_line WHERE id = ?", String.class,
                goodLine);
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + goodLine + "/put-back"),
                "{\"locationCode\":\"HCM-QC01\",\"lpn\":\"" + goodLpn + "\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PUT_BACK_LOCATION_INVALID"));
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + goodLine + "/put-back"),
                "{\"locationCode\":\"" + bin + "\",\"lpn\":\"" + goodLpn + "\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PUT_BACK"));
        assertThat(jdbc.queryForMap("SELECT location_code, status FROM inventory.stock_package WHERE lpn = ?",
                goodLpn)).as("back onto its bin").containsEntry("location_code", bin).containsEntry("status", "IN_STOCK");

        // 07 §4.4 step 10: the warehouse manager reallocates each line; the hold resolves with the last.
        assertThat(pickLine(task, goodLine).path("removalReason").asText()).isEqualTo("SHIPMENT_CANCELLED");
        assertThat(pickLine(task, goodLine).path("replacementPending").asBoolean()).isTrue();
        JsonNode first = data(reallocate(task, damagedLine).andExpect(status().isOk()));
        assertThat(first).hasSize(1);
        // 07 §4.4 step 10: never the carton the line lacks; any other whole carton of the warehouse, FIFO - the good one
        // already back on its bin included.
        assertThat(first.get(0).path("lpn").asText()).isNotEqualTo(damagedLpn);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).as("one carton still lacks a replacement")
                .isEqualTo(OrderStatus.ON_HOLD);
        JsonNode second = data(reallocate(task, goodLine).andExpect(status().isOk()));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).path("lpn").asText()).isNotIn(damagedLpn, goodLpn,
                first.get(0).path("lpn").asText());
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, task))
                .as("07 §5: Picked -> Picking with the top-up lines").isEqualTo("PICKING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.pick_line WHERE pick_id = ? AND status = "
                + "'OPEN'", Integer.class, task)).isEqualTo(2);
        assertThat(orders.findById(order.orderId()).orElseThrow().status())
                .as("09 §5.1 steps 4-5: the hold waits for the replacements' check").isEqualTo(OrderStatus.ON_HOLD);
        assertThat(batchHolds(order)).as("the replacements stand for the batch").isEqualTo(2);
        assertLineCover(order, 2, 0);

        // 08 §4.1-§4.4 for the replacements, the order still held: picked, checked in the reopened session, completed:
        // a new shipment, and the hold resolved back to PACKED with no hand on it.
        pickOpenLines(task);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
        UUID replacement = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task, "{}")
                .path("shipmentId").asText());
        assertThat(replacement).isNotEqualTo(shipment);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_hold WHERE order_id = ? AND reason = "
                + "'INVENTORY' AND resolved_at IS NULL", Integer.class, order.orderId())).isZero();
        assertThat(jdbc.queryForMap("SELECT status, package_count, code FROM fulfillment.shipment WHERE id = ?",
                replacement)).containsEntry("status", "READY_TO_DISPATCH").containsEntry("package_count", 2)
                .containsEntry("code", order.orderNumber() + "-S2");
        assertThat(jdbc.queryForList("SELECT lpn FROM fulfillment.package WHERE shipment_id = ?", String.class,
                replacement)).doesNotContain(damagedLpn).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("COMPLETED");
        OrderSummary after = orders.findById(order.orderId()).orElseThrow();
        assertThat(after.status()).isEqualTo(OrderStatus.PACKED);
        assertThat(after.lifecycle().holdReason()).isNull();
    }

    @Test
    @DisplayName("RTM-RTDCANCEL, video QA case 13 (F3): a shipment of four cartons, one marked damaged and three good, "
            + "cancelled before dispatch; the warehouse manager replaces every line ('Bù thùng', one call per line) - "
            + "the order stays ON_HOLD (INVENTORY); while it is held the station starts, scans, labels and completes "
            + "the four replacements with nobody resolving the hold: a new shipment of four cartons READY_TO_DISPATCH, "
            + "listed for the order, and the hold resolved back to PACKED")
    void fourCartonsCancelledOneDamagedAreReplacedWhileHeld() throws Exception {
        OrderSummary order = ftlOrder(4);
        CustomerSkuRows.stock(jdbc, tx, cupOf(DemoData.CUSTOMER_ID).sku(), 8);
        UUID[] made = packed(order, false);
        UUID shipment = made[0];
        UUID task = made[1];
        List<Map<String, Object>> cartons = jdbc.queryForList("SELECT id, lpn, pick_line_id FROM fulfillment.package "
                + "WHERE shipment_id = ? ORDER BY package_no", shipment);
        assertThat(cartons).hasSize(4);
        cancelShipment(shipment, "{\"reason\":\"Xe đến trễ, xếp lại lô\",\"damagedPackageIds\":[\""
                + cartons.get(0).get("id") + "\"]}").andExpect(status().isOk());
        assertHeldForTheRemovedCarton(order);
        List<String> old = cartons.stream().map(c -> (String) c.get("lpn")).toList();

        // Every removed line - the damaged one and the three good ones - offers and takes a replacement.
        for (Map<String, Object> carton : cartons) {
            UUID line = (UUID) carton.get("pick_line_id");
            assertThat(pickLine(task, line).path("replacementPending").asBoolean()).as("line " + line).isTrue();
            assertThat(data(reallocate(task, line).andExpect(status().isOk()))).hasSize(1);
            assertThat(pickLine(task, line).path("replacementPending").asBoolean()).isFalse();
        }
        assertThat(orders.findById(order.orderId()).orElseThrow().status())
                .as("09 §5.1: still held - the replacements are not checked yet").isEqualTo(OrderStatus.ON_HOLD);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, task))
                .isEqualTo("PICKING");

        pickOpenLines(task);
        JsonNode queue = data(packer(get(BASE + "/packing-queue").param("warehouseId", HCM.toString())
                .param("size", "200")).andExpect(status().isOk())).path("items");
        List<String> queued = new ArrayList<>();
        queue.forEach(row -> queued.add(row.path("taskId").asText()));
        assertThat(queued).as("the held order's reopened check is in the station's queue").contains(task.toString());
        // The queue names the task by number and its warehouse by name, so the station shows no UUID.
        queue.forEach(row -> {
            if (row.path("taskId").asText().equals(task.toString())) {
                assertThat(row.path("taskNumber").asText()).isEqualTo(jdbc.queryForObject(
                        "SELECT task_number FROM fulfillment.pick WHERE id = ?", String.class, task));
                assertThat(row.path("warehouseName").asText()).isEqualTo(jdbc.queryForObject(
                        "SELECT name FROM warehouse.warehouse WHERE id = ?", String.class, HCM));
            }
        });
        // The removed cartons wait in the put-back queue (their lines still PICKED); only the replacements are scanned.
        List<String> replacements = jdbc.queryForList("SELECT lpn FROM fulfillment.pick_line WHERE pick_id = ? AND "
                + "replaces_line_id IS NOT NULL AND status = 'PICKED'", String.class, task);
        assertThat(replacements).hasSize(4);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/packing-start", null)
                .andExpect(status().isOk());
        for (String lpn : replacements) {
            CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/carton-checks",
                    "{\"lpn\":\"" + lpn + "\"}").andExpect(status().isOk());
        }
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
        UUID replacement = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task, "{}")
                .path("shipmentId").asText());

        assertThat(jdbc.queryForMap("SELECT status, package_count FROM fulfillment.shipment WHERE id = ?",
                replacement)).containsEntry("status", "READY_TO_DISPATCH").containsEntry("package_count", 4);
        assertThat(jdbc.queryForList("SELECT lpn FROM fulfillment.package WHERE shipment_id = ?", String.class,
                replacement)).hasSize(4).doesNotContainAnyElementsOf(old);
        JsonNode listed = data(dispatch(get(BASE + "/shipments").param("orderId", order.orderId().toString()))
                .andExpect(status().isOk())).path("items");
        List<String> statuses = new ArrayList<>();
        listed.forEach(row -> statuses.add(row.path("status").asText()));
        assertThat(statuses).containsExactlyInAnyOrder("CANCELLED", "READY_TO_DISPATCH");
        OrderSummary after = orders.findById(order.orderId()).orElseThrow();
        assertThat(after.status()).as("the hold resolved at the completion").isEqualTo(OrderStatus.PACKED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_hold WHERE order_id = ? AND resolved_at IS "
                + "NULL", Integer.class, order.orderId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("RTM-RTDCANCEL refusals: warehouse staff without fulfillment-shipment-cancellations get 403; no reason "
            + "is 400, a damaged carton of another shipment 400; a shipment in a load plan 409 PACKAGE_IN_LOAD_PLAN; "
            + "one cancelled already (not READY_TO_DISPATCH) 409 SHIPMENT_STATE_CONFLICT - nothing changes")
    void aShipmentIsCancelledBeforeDispatchOnly() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        UUID planned = packed(ftlOrder(1), false)[0];
        dispatch(body(post(BASE + "/shipments/" + shipment + "/cancellation"), "{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        cancelShipment(shipment, "{\"damagedPackageIds\":[]}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        cancelShipment(shipment, "{\"reason\":\"   \"}").andExpect(status().isBadRequest());
        UUID elsewhere = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ? LIMIT 1",
                UUID.class, planned);
        cancelShipment(shipment, "{\"reason\":\"móp\",\"damagedPackageIds\":[\"" + elsewhere + "\"]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        assertThat(shipmentStatus(shipment)).isEqualTo("READY_TO_DISPATCH");

        plan(List.of(planned), truck5t);
        cancelShipment(planned, "{\"reason\":\"xếp lại\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_IN_LOAD_PLAN"));
        assertThat(shipmentStatus(planned)).isEqualTo("READY_TO_DISPATCH");

        cancelShipment(shipment, "{\"reason\":\"xếp lại\"}").andExpect(status().isOk());
        cancelShipment(shipment, "{\"reason\":\"xếp lại\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_STATE_CONFLICT"));
    }

    @Test
    @DisplayName("WF4-CLOSE-REST (17 §4.8 step 33, owner decision 2026-11-13): completed in part, the checked part waiting "
            + "at dispatch - Sales closes the rest: 200, only the carton neither handed over nor labelled is closed and "
            + "taken off the installments, the order stays PARTIALLY_FULFILLED, the check is COMPLETED; the waiting "
            + "shipment planned, loaded and handed over - SHIPPED")
    void restClosedWhileTheCheckedPartWaits() throws Exception {
        OrderSummary order = ftlOrder(2);
        allowPartial(order, true);
        UUID task = picked(order);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        List<String> lpns = CartonStationSupport.pickedLpns(jdbc, task);
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/cartons/" + lpns.get(1) + "/removal",
                "{\"note\":\"móp góc\"}").andExpect(status().isOk());
        assertNotHeldForTheRemovedCarton(order);
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        UUID shipment = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task,
                "{\"partial\":true,\"note\":\"1 thùng móp, giao sau\"}").path("shipmentId").asText());
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        int perCarton = jdbc.queryForObject("SELECT units_per_carton FROM ordering.order_line WHERE order_id = ?",
                Integer.class, order.orderId());

        JsonNode closed = data(sales(body(post(ORDERS + "/" + order.orderId() + "/remainder-closure"),
                "{\"reasonCode\":\"OUT_OF_STOCK\",\"note\":\"khách không chờ thùng thay\"}"))
                .andExpect(status().isOk()));
        assertThat(closed.path("status").asText()).as("the labelled part still to go").isEqualTo("PARTIALLY_FULFILLED");
        assertThat(jdbc.queryForObject("SELECT cancelled_quantity FROM ordering.order_line WHERE order_id = ?",
                Integer.class, order.orderId())).as("the removed carton only").isEqualTo(perCarton);
        OrderSummary after = orders.findById(order.orderId()).orElseThrow();
        BigDecimal settled = jdbc.queryForObject("SELECT closed_amount FROM payment.order_settlement WHERE order_id = ? "
                + "AND kind = 'REMAINDER_CLOSED'", BigDecimal.class, order.orderId());
        assertThat(settled).as("15 §4.6: the closed carton's worth, not the waiting one's")
                .isEqualByComparingTo(after.total().amount().subtract(after.lifecycle().effectiveTotal()))
                .isPositive().isLessThan(after.total().amount());
        Await.until("the check completed with nothing left to ship", ASYNC, () -> "COMPLETED".equals(
                jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task)));
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, task))
                .as("the task goes on").isEqualTo("PICKED");
        assertThat(shipmentStatus(shipment)).isEqualTo("READY_TO_DISPATCH");

        String load = loadOf(confirmed(List.of(shipment), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("WF4-PF-NEXT + WF4-CLOSE-REST with a delivery schedule: batch 1 handed over - PARTIALLY_FULFILLED; batch "
            + "2 released and picked, one carton labelled and one only checked - Sales closes the rest: the checked one "
            + "is REMOVED into the put-back queue, the labelled one kept, the order stays PARTIALLY_FULFILLED; batch 2 "
            + "completed in full - still PARTIALLY_FULFILLED (a part left already); handed over in its window - SHIPPED")
    void laterBatchStaysPartialAndItsRestIsClosed() throws Exception {
        CustomerSkuRows.Issued cup = cupOf(DemoData.CUSTOMER_ID);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        ConfirmedOrders.Confirmed confirmed = confirmedOrders().pay(confirmedOrders().signedInBatches(
                DemoData.CUSTOMER_ID, 2, ConfirmedOrders.Line.cartons(cup, 4, 6_000_000)));
        UUID orderId = confirmed.orderId();
        OrderSummary order = confirmedOrders().release(orderId, HCM, coordinator);
        List<UUID> batchIds = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        UUID[] first = packed(order, false);
        assertThat(orders.findById(orderId).orElseThrow().status()).as("batch 1 checked in full, nothing left yet")
                .isEqualTo(OrderStatus.PACKED);
        String load1 = loadOf(confirmed(List.of(first[0]), truck5t), 1);
        loadAll(load1, ghn);
        handOver(load1).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        OrderSummary second = WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator));
        UUID task = picked(second);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        List<String> lpns = CartonStationSupport.pickedLpns(jdbc, task);
        assertThat(lpns).hasSize(2);
        // Labels are issued at the start; the second scan (the label's code) makes the first carton LABELED.
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/carton-label-scans", "{\"lpn\":\"" + lpns.get(0)
                + "\",\"labelCode\":\"" + CartonStationSupport.labelBarcode(jdbc, task, lpns.get(0)) + "\"}")
                .andExpect(status().isOk());

        assertThat(data(sales(body(post(ORDERS + "/" + orderId + "/remainder-closure"),
                "{\"reasonCode\":\"OUT_OF_STOCK\"}")).andExpect(status().isOk())).path("status").asText())
                .isEqualTo("PARTIALLY_FULFILLED");
        // A label after the closure is refused: by the order (the closed part is no longer wanted), or because the
        // closure's listener removed the carton already.
        CartonStationSupport.post(this::packer, BASE + "/tasks/" + task + "/carton-label-scans", "{\"lpn\":\"" + lpns.get(1)
                + "\",\"labelCode\":\"" + CartonStationSupport.labelBarcode(jdbc, task, lpns.get(1)) + "\"}")
                .andExpect(status().isConflict());
        Await.until("the checked carton removed", ASYNC, () -> "REMOVED".equals(jdbc.queryForObject(
                "SELECT k.status FROM fulfillment.package k JOIN fulfillment.pack p ON p.id = k.pack_id "
                        + "WHERE k.lpn = ? AND p.pick_id = ?", String.class, lpns.get(1), task)));
        assertThat(jdbc.queryForMap("SELECT k.removal_reason, k.removed_by FROM fulfillment.package k JOIN "
                + "fulfillment.pack p ON p.id = k.pack_id WHERE k.lpn = ? AND p.pick_id = ?", lpns.get(1), task)).containsEntry("removal_reason", "REMAINDER_CLOSED")
                .containsEntry("removed_by", sales);
        assertThat(jdbc.queryForObject("SELECT k.status FROM fulfillment.package k JOIN fulfillment.pack p ON "
                + "p.id = k.pack_id WHERE k.lpn = ? AND p.pick_id = ?", String.class, lpns.get(0), task))
                .isEqualTo("LABELED");
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("IN_PROGRESS");
        JsonNode queue = data(oc(get(BASE + "/put-backs").param("warehouseId", HCM.toString()).param("size", "200"))
                .andExpect(status().isOk())).path("items");
        List<String> queued = new ArrayList<>();
        queue.forEach(row -> queued.add(row.path("lpn").asText()));
        assertThat(queued).as("back onto a bin").contains(lpns.get(1)).doesNotContain(lpns.get(0));

        // XUAT3-KT: "Đã kiểm thùng" needs the set printed, which the labelled carton left has not been yet.
        CartonStationSupport.printSet(this::packer, jdbc, task);
        UUID rest = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task, "{}")
                .path("shipmentId").asText());
        assertThat(orders.findById(orderId).orElseThrow().status()).as("a part left already (WF4-PF-NEXT)")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        String load2 = loadOf(confirmed(List.of(rest), truck5t), 1);
        loadAll(load2, ghtk);
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, DemoData.CUSTOMER_ID, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL, () -> context.getBean(DeliveryBatchService.class)
                .changeWindow(confirmedOrders().sales(), orderId, batchIds.get(1), new DeliveryBatchService.WindowChange(
                        today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST, "The customer takes it now",
                        null, consent)));
        handOver(load2).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(orders.history(orderId)).extracting(com.stockflow.order.api.OrderStatusChange::to)
                .endsWith(OrderStatus.PICKING, OrderStatus.PACKED, OrderStatus.PARTIALLY_FULFILLED, OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("4B-8 (17 BR-15): a plan of delivery batch 1 is confirmed without partial shipments being allowed - the "
            + "later batch's units are not left behind")
    void aBatchIsPlannedWithoutAllowingPartialShipments() throws Exception {
        CustomerSkuRows.Issued cup = cupOf(DemoData.CUSTOMER_ID);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        UUID orderId = confirmedOrders().pay(confirmedOrders().signedInBatches(DemoData.CUSTOMER_ID, 2,
                ConfirmedOrders.Line.cartons(cup, 4, 6_000_000))).orderId();
        OrderSummary order = confirmedOrders().release(orderId, HCM, coordinator);
        allowPartial(order, false);
        UUID shipment = packed(order, false)[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("R3 (15 §4.1, 17 §4.5): batch 1 delivered in full makes its AFTER_DELIVERY installment due, dated from "
            + "that delivery, while batch 2 has not left; the installment tied to no batch waits for the whole order")
    void afterDeliveryInstallmentOfABatch() throws Exception {
        // A customer of the test's own with credit approved by accounting: a contract paying after delivery fits it.
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID accountant = staff("ACCOUNTANT");
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        List<SalesContracts.Installment> plan = List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("40"), 0, null),
                new SalesContracts.Installment("After batch 1", "AFTER_DELIVERY", null, new BigDecimal("30"), 10, 1),
                new SalesContracts.Installment("After all", "AFTER_DELIVERY", null, new BigDecimal("30"), 20, null));
        UUID orderId = confirmedOrders().pay(confirmedOrders().sign(confirmedOrders().draft(customer,
                List.of(ConfirmedOrders.Line.cartons(cup, 4, 6_000_000))), plan, 2)).orderId();
        OrderSummary order = confirmedOrders().release(orderId, HCM, coordinator);
        UUID shipment = packed(order, false)[0];
        String load = loadOf(confirmed(List.of(shipment), truck5t), 1);
        loadAll(load, ghn);
        handOver(load).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        Await.until("batch 1's installment after delivery due", ASYNC, () -> "DUE".equals(jdbc.queryForObject(
                "SELECT status FROM payment.installment WHERE order_id = ? AND seq = 2", String.class, orderId)));
        java.sql.Date outcome = jdbc.queryForObject("SELECT CAST(outcome_at AT TIME ZONE 'Asia/Ho_Chi_Minh' AS date) "
                + "FROM fulfillment.shipment WHERE id = ?", java.sql.Date.class, shipment);
        assertThat(jdbc.queryForObject("SELECT due_date FROM payment.installment WHERE order_id = ? AND seq = 2",
                java.sql.Date.class, orderId).toLocalDate()).as("10 days from batch 1's delivery")
                .isEqualTo(outcome.toLocalDate().plusDays(10));
        assertThat(jdbc.queryForObject("SELECT status FROM payment.installment WHERE order_id = ? AND seq = 3",
                String.class, orderId)).as("tied to no batch: waits for the whole order").isEqualTo("NOT_DUE");
    }

    @Test
    @DisplayName("review of #162: the two trucks of one shipment signed at the same moment - both succeed, the shipment "
            + "is handed over once, the plan DISPATCHED once")
    void twoTrucksSignAtOnce() throws Exception {
        OrderSummary order = ftlOrder(2);
        UUID shipment = packed(order, true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        String truck1 = loadOf(plan, 1);
        String truck2 = loadOf(plan, 2);
        loadAll(truck1, ghn);
        loadAll(truck2, ghtk);
        List<String> bodies = new ArrayList<>();
        for (String loadId : List.of(truck1, truck2)) {
            printed(loadId);
            JsonNode printedLoad = load(loadId);
            bodies.add(HandoverFlow.body(printedLoad, printedLoad.path("version").asLong(), true, null));
        }
        List<String> tokens = List.of(token(dispatcher, "WAREHOUSE_STAFF"), token(dispatcher, "WAREHOUSE_STAFF"));
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        List<java.util.concurrent.Future<Integer>> results = new ArrayList<>();
        List<String> trucks = List.of(truck1, truck2);
        for (int i = 0; i < 2; i++) {
            int n = i;
            results.add(pool.submit(() -> {
                go.await();
                return mvc.perform(post(LOADS + "/" + trucks.get(n) + "/handover").header("Authorization",
                        tokens.get(n)).contentType("application/json").content(bodies.get(n)))
                        .andReturn().getResponse().getStatus();
            }));
        }
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (var f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();
        assertThat(statuses).containsOnly(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.shipment_event WHERE shipment_id = ? AND "
                + "status = 'HANDED_OVER'", Long.class, shipment)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_shipment WHERE id = ?", Long.class,
                shipment)).isEqualTo(1L);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("decision 7 (review of #162): truck A left; the order on booked truck B is cancelled - B is "
            + "auto-cancelled ('auto-cancelled: nothing to carry'), flagged carrierBookingToCancel, and the plan turns "
            + "DISPATCHED")
    void autoCancelDispatchesThePlan() throws Exception {
        OrderSummary leaving = ftlOrder(1);
        OrderSummary doomed = ftlOrder(1);
        UUID kept = packed(leaving, true)[0];
        UUID[] cancelled = packed(doomed, true);
        JsonNode plan = confirmed(List.of(kept, cancelled[0]), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String truckA = loadCarrying(plan, kept);
        String truckB = loadCarrying(plan, cancelled[0]);
        assertThat(truckA).isNotEqualTo(truckB);
        book(truckB, ghtk, "51C-888.88");
        loadAll(truckA, ghn);
        handOver(truckA).andExpect(status().isOk());
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");

        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(doomed.orderId(), doomed.orderNumber(),
                DemoData.CUSTOMER_ID, "PACKED", "OTHER", "test", BigDecimal.ZERO, BigDecimal.ZERO, "VND", coordinator,
                Instant.now())));
        Await.until("truck B called off", ASYNC, () -> "CANCELLED".equals(jdbc.queryForObject(
                "SELECT status FROM fulfillment.dispatch_load WHERE id = ?::uuid", String.class, truckB)));
        JsonNode b = load(truckB);
        assertThat(b.path("cancelReason").asText()).startsWith("auto-cancelled: nothing to carry");
        assertThat(b.path("carrierBookingToCancel").asBoolean()).isTrue();
        assertThat(load(truckA).path("carrierBookingToCancel").asBoolean()).isFalse();
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
        assertThat(shipmentStatus(kept)).isEqualTo("HANDED_OVER");
    }

    // ---- who may -----------------------------------------------------------------------------

    @Test
    @DisplayName("permissions and scope: Sales has no part in a vehicle's load: it neither reads, books, loads nor unloads it "
            + "(403); warehouse staff of another warehouse get OUT_OF_DATA_SCOPE")
    void whoMay() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        String loadId = loadOf(plan, 1);
        sales(get(LOADS + "/" + loadId)).andExpect(status().isForbidden());
        sales(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn + "\"}"))
                .andExpect(status().isForbidden());
        sales(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isForbidden());
        sales(body(post(LOADS + "/" + loadId + "/booking-cancellation"), "{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        sales(body(post(LOADS + "/" + loadId + "/unloads"), "{\"packageCode\":\"PKG-X\"}"))
                .andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(LOADS + "/" + loadId + "/booking"),
                "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn + "\"}")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", post(LOADS + "/" + loadId + "/loading-start"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{}")).andExpect(status().isBadRequest());
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"carrierId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CARRIER_NOT_FOUND"));
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.dispatch_load WHERE id = ?::uuid", String.class,
                loadId)).isEqualTo("PLANNED");
    }

    // ---- loads list: status filter, plan code search; label flags (the FE gaps of the dispatch screens) --------

    /**
     * A load of the parcel shipping that was removed (V20261108000400), straight into the table: it has no plan's vehicle,
     * which only a closed load may lack, so it is history - signed and gone.
     */
    private String historyLoad(String plate) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, carrier_id, vehicle_plate,
                    status, loading_started_at, dispatched_at, dispatched_by, carrier_representative, shipment_count,
                    package_count, waybill_no)
                VALUES (?, ?, gen_random_uuid(), ?, ?, ?, 'DISPATCHED', NOW(), NOW(), ?, 'Tai', 1, 1,
                        'WB-' || gen_random_uuid())""",
                id, "LD-TEST-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), HCM, ghn, plate,
                dispatcher));
        return id.toString();
    }

    private JsonNode loadsPage(String query) throws Exception {
        return data(dispatch(get(LOADS + "?warehouseId=" + HCM + query)).andExpect(status().isOk()));
    }

    private int count(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load WHERE warehouse_id = ? AND "
                + where, Integer.class, HCM);
    }

    @Test
    @DisplayName("GET loads?status: PLANNED / DISPATCHED (any case) filter in the query - totalElements, totalPages and "
            + "the pages of a size 1 walk are those of the filtered set; no status: every load; an unknown status is "
            + "400 UNSUPPORTED_PARAMETER on field status")
    void listFiltersByStatus() throws Exception {
        UUID shipment = packed(ftlOrder(2), true)[0];
        confirmed(List.of(shipment), truck1t25);                       // two vehicles, PLANNED
        historyLoad("51D-001.01");
        historyLoad("51D-002.02");
        int planned = count("status = 'PLANNED'");
        int dispatched = count("status = 'DISPATCHED'");
        int all = count("TRUE");
        assertThat(planned).isGreaterThanOrEqualTo(2);
        assertThat(dispatched).isGreaterThanOrEqualTo(2);

        JsonNode onlyPlanned = loadsPage("&status=PLANNED&size=1");
        assertThat(onlyPlanned.path("totalElements").asInt()).isEqualTo(planned);
        assertThat(onlyPlanned.path("totalPages").asInt()).isEqualTo(planned);
        assertThat(onlyPlanned.path("items")).hasSize(1);
        assertThat(onlyPlanned.path("hasNext").asBoolean()).isTrue();
        List<String> seen = new ArrayList<>();
        for (int page = 0; page < planned; page++) {
            JsonNode one = loadsPage("&status=PLANNED&size=1&page=" + page);
            assertThat(one.path("items")).hasSize(1);
            assertThat(one.path("items").get(0).path("status").asText()).isEqualTo("PLANNED");
            seen.add(one.path("items").get(0).path("loadId").asText());
        }
        assertThat(seen).doesNotHaveDuplicates().hasSize(planned);
        assertThat(loadsPage("&status=PLANNED&size=1&page=" + planned).path("items")).isEmpty();

        JsonNode onlyDispatched = loadsPage("&status=dispatched&size=2");
        assertThat(onlyDispatched.path("totalElements").asInt()).isEqualTo(dispatched);
        assertThat(onlyDispatched.path("items")).allSatisfy(l -> assertThat(l.path("status").asText())
                .isEqualTo("DISPATCHED"));

        assertThat(loadsPage("&size=1").path("totalElements").asInt()).isEqualTo(all);
        assertThat(loadsPage("&status=").path("totalElements").asInt()).isEqualTo(all);

        JsonNode bad = body(dispatch(get(LOADS + "?status=TRAIN")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNSUPPORTED_PARAMETER")));
        assertThat(bad.path("fieldErrors")).singleElement().satisfies(f -> assertThat(f.path("field").asText())
                .isEqualTo("status"));
    }

    @Test
    @DisplayName("GET loads?search also matches the load plan's code (case-insensitive, partial) through the vehicle: "
            + "both vehicles of the plan and no other load; load code and plate matches unchanged; one query, so the "
            + "count and the pages stay right with status")
    void listSearchesByPlanCode() throws Exception {
        UUID shipment = packed(ftlOrder(2), true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        String planCode = plan.path("code").asText();
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        String other = historyLoad("51E-777.77");

        JsonNode byPlan = loadsPage("&search=" + planCode);
        assertThat(byPlan.path("totalElements").asInt()).isEqualTo(2);
        assertThat(byPlan.path("items").findValuesAsText("loadId")).containsExactlyInAnyOrder(v1, v2);
        assertThat(byPlan.path("items")).allSatisfy(l -> assertThat(l.path("loadPlanCode").asText()).isEqualTo(planCode));
        assertThat(loadsPage("&search=" + planCode.toLowerCase()).path("totalElements").asInt()).isEqualTo(2);
        assertThat(loadsPage("&search=" + planCode.substring(planCode.length() - 4)).path("items")
                .findValuesAsText("loadId")).contains(v1, v2);
        JsonNode paged = loadsPage("&search=" + planCode + "&size=1&page=1");
        assertThat(paged.path("totalElements").asInt()).isEqualTo(2);
        assertThat(paged.path("totalPages").asInt()).isEqualTo(2);
        assertThat(paged.path("items")).hasSize(1);
        assertThat(loadsPage("&search=" + planCode + "&status=DISPATCHED").path("totalElements").asInt()).isZero();
        assertThat(loadsPage("&search=" + planCode + "&status=PLANNED").path("totalElements").asInt())
                .isEqualTo(2);

        // The existing matches: the load's own code and the plate (a load of the removed parcel shipping has no plan).
        assertThat(loadsPage("&search=" + load(v1).path("code").asText()).path("items").findValuesAsText("loadId"))
                .containsExactly(v1);
        book(v2, ghn, "51F-123.45");
        assertThat(loadsPage("&search=51F-123").path("items").findValuesAsText("loadId")).containsExactly(v2);
        JsonNode byPlate = loadsPage("&search=51E-777");
        assertThat(byPlate.path("items").findValuesAsText("loadId")).containsExactly(other);
        assertThat(byPlate.path("items").get(0).hasNonNull("loadPlanCode")).isFalse();
        assertThat(loadsPage("&search=LP-NO-SUCH-PLAN").path("totalElements").asInt()).isZero();
        // The % of a search term is literal, not a wildcard.
        assertThat(loadsPage("&search=%25").path("totalElements").asInt()).isZero();
    }

    /**
     * A second shipment of the order of {@code like}, READY_TO_DISPATCH and added to {@code loadId}'s manifest (the
     * database refuses a member that is not ready), with a code of its own. Returns its id and code.
     */
    private Object[] extraShipmentOnto(UUID like, String loadId, String codeSuffix) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO fulfillment.shipment (id, pack_id, order_id, status, version, created_at, code, request_id,
                        warehouse_id, package_count, partial, ready_at, whole_order_handover)
                    SELECT ?, NULL, order_id, 'READY_TO_DISPATCH', 0, NOW(), code || ?, NULL, warehouse_id, package_count,
                        FALSE, ready_at, whole_order_handover
                    FROM fulfillment.shipment WHERE id = ?""", id, codeSuffix, like);
            jdbc.update("""
                    INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by,
                        version, created_at)
                    VALUES (gen_random_uuid(), ?::uuid, ?, TRUE, NOW(), ?, 0, NOW())""", loadId, id, dispatcher);
        });
        return new Object[] {id, jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class,
                id)};
    }

    private void cancelShipmentRow(UUID shipment) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.shipment SET status = 'CANCELLED', cancelled_at = "
                + "NOW(), cancel_reason = 'test' WHERE id = ?", shipment));
    }

    private void takeOffTheLoad(UUID shipment, String loadId) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.dispatch_load_shipment SET active = FALSE, "
                + "removed_at = NOW(), removed_by = ? WHERE shipment_id = ? AND load_id = ?::uuid", dispatcher, shipment,
                loadId));
    }

    private static List<Map<String, String>> orderRefs(JsonNode orders) {
        List<Map<String, String>> out = new ArrayList<>();
        orders.forEach(o -> out.add(Map.of("orderId", o.path("orderId").asText(), "orderNumber",
                o.path("orderNumber").asText())));
        return out;
    }

    private static Map<String, String> ref(OrderSummary order) {
        return Map.of("orderId", order.orderId().toString(), "orderNumber", order.orderNumber());
    }

    private JsonNode loadRow(String loadId, String code) throws Exception {
        JsonNode rows = loadsPage("&search=" + code).path("items");
        for (JsonNode row : rows) {
            if (row.path("loadId").asText().equals(loadId)) {
                return row;
            }
        }
        throw new AssertionError("load " + loadId + " is not in the list for " + code);
    }

    @Test
    @DisplayName("GET loads / GET loads/{id} carry orders[{orderId, orderNumber}]: one load of three orders lists each "
            + "once by order number even when an order has two shipments on it; a shipment taken off the load and a "
            + "cancelled one leave their order out; a load with no shipment has none; the detail gives the same list")
    void listCarriesTheOrdersOnEachLoad() throws Exception {
        OrderSummary a = ftlOrder(2);
        OrderSummary b = ftlOrder(1);
        OrderSummary c = ftlOrder(1);
        UUID sa = packed(a, true)[0];
        UUID sb = packed(b, true)[0];
        UUID sc = packed(c, true)[0];
        JsonNode plan = confirmed(List.of(sa, sb), truck5t);
        assertThat(plan.path("vehicles")).hasSize(1);
        String v1 = loadOf(plan, 1);
        String code = load(v1).path("code").asText();
        String empty = historyLoad("51D-910.10");
        String emptyCode = jdbc.queryForObject("SELECT code FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                String.class, empty);
        List<Map<String, String>> byNumber = new ArrayList<>(List.of(ref(a), ref(b)));
        byNumber.sort(java.util.Comparator.comparing(m -> m.get("orderNumber")));

        assertThat(orderRefs(loadRow(v1, code).path("orders"))).as("two orders, one shipment each")
                .containsExactlyElementsOf(byNumber);

        // The order of A rides on a second shipment too: still one entry. A third order's shipment on the manifest, but
        // cancelled: its order is not on the load.
        extraShipmentOnto(sa, v1, "-X");
        Object[] doomed = extraShipmentOnto(sc, v1, "-X");
        cancelShipmentRow((UUID) doomed[0]);
        assertThat(orderRefs(loadRow(v1, code).path("orders"))).as("A once (two shipments), C not (cancelled)")
                .containsExactlyElementsOf(byNumber);
        assertThat(orderRefs(load(v1).path("orders"))).as("the detail lists the same orders")
                .containsExactlyElementsOf(byNumber);

        takeOffTheLoad(sb, v1);
        assertThat(orderRefs(loadRow(v1, code).path("orders"))).as("B's only shipment was taken off")
                .containsExactly(ref(a));
        assertThat(orderRefs(load(v1).path("orders"))).containsExactly(ref(a));
        assertThat(loadRow(empty, emptyCode).path("orders")).as("no shipment, no orders - an empty list").isEmpty();
        assertThat(loadRow(empty, emptyCode).has("orders")).isTrue();
    }

    @Test
    @DisplayName("GET loads?search also matches the number of an order on the load and the code of a shipment on it "
            + "(case-insensitive, partial, like the load code): the load of that order only, with status and paging "
            + "right; a shipment taken off the load, a cancelled one and an unknown number match nothing")
    void listSearchesByOrderNumberAndShipmentCode() throws Exception {
        OrderSummary a = ftlOrder(1);
        OrderSummary b = ftlOrder(1);
        OrderSummary c = ftlOrder(1);
        UUID sa = packed(a, true)[0];
        UUID sb = packed(b, true)[0];
        UUID sc = packed(c, true)[0];
        String la = loadOf(confirmed(List.of(sa), truck5t), 1);
        String lb = loadOf(confirmed(List.of(sb), truck5t), 1);
        String codeA = jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class, sa);
        String codeB = jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class, sb);

        assertThat(loadsPage("&search=" + a.orderNumber()).path("items").findValuesAsText("loadId"))
                .containsExactly(la);
        assertThat(loadsPage("&search=" + b.orderNumber().toLowerCase()).path("items").findValuesAsText("loadId"))
                .containsExactly(lb);
        assertThat(loadsPage("&search=" + b.orderNumber().substring(2, b.orderNumber().length() - 1))
                .path("items").findValuesAsText("loadId")).as("a middle part of the number").contains(lb);
        assertThat(loadsPage("&search=" + codeA).path("items").findValuesAsText("loadId")).containsExactly(la);
        assertThat(loadsPage("&search=" + codeB.toLowerCase()).path("items").findValuesAsText("loadId"))
                .containsExactly(lb);
        JsonNode paged = loadsPage("&search=" + a.orderNumber() + "&size=1&page=0&status=PLANNED");
        assertThat(paged.path("totalElements").asInt()).isEqualTo(1);
        assertThat(paged.path("items").get(0).path("orders")).hasSize(1);
        assertThat(loadsPage("&search=" + a.orderNumber() + "&status=DISPATCHED").path("totalElements").asInt())
                .isZero();
        assertThat(loadsPage("&search=NO-SUCH-ORDER-9").path("totalElements").asInt()).isZero();
        assertThat(loadsPage("&search=%25").path("totalElements").asInt()).as("% is literal").isZero();
        // The existing matches still hold next to the new ones.
        assertThat(loadsPage("&search=" + load(la).path("code").asText()).path("items").findValuesAsText("loadId"))
                .containsExactly(la);

        // A shipment on the manifest but cancelled, and one taken off, are not on the load.
        Object[] cancelled = extraShipmentOnto(sc, la, "-Y");
        cancelShipmentRow((UUID) cancelled[0]);
        assertThat(loadsPage("&search=" + c.orderNumber()).path("totalElements").asInt())
                .as("the cancelled shipment's order").isZero();
        assertThat(loadsPage("&search=" + cancelled[1]).path("totalElements").asInt()).as("its code").isZero();
        takeOffTheLoad(sb, lb);
        assertThat(loadsPage("&search=" + b.orderNumber()).path("totalElements").asInt()).isZero();
        assertThat(loadsPage("&search=" + codeB).path("totalElements").asInt()).isZero();
    }

    @Test
    @DisplayName("GET loads: the orders of a page come from one query, so the statements are the same for a page of one "
            + "load and a page of two loads that each carry orders (no N+1)")
    void ordersOfAPageAreOneQuery() throws Exception {
        UUID sa = packed(ftlOrder(1), true)[0];
        UUID sb = packed(ftlOrder(1), true)[0];
        String la = loadOf(confirmed(List.of(sa), truck5t), 1);
        String lb = loadOf(confirmed(List.of(sb), truck5t), 1);
        extraShipmentOnto(sa, la, "-Z");
        book(la, ghn, "51Q-100.01");
        book(lb, ghn, "51Q-100.02");
        // Both loads and no other match this plate prefix. The listeners the fixtures set off finish first: Hibernate's
        // statistics count every thread.
        Await.until("fixture listeners done", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM event_publication WHERE completion_date IS NULL", Long.class) == 0);
        assertThat(loadsPage("&search=51Q-100&size=2").path("items")).hasSize(2)
                .allSatisfy(row -> assertThat(row.path("orders")).isNotEmpty());
        org.hibernate.stat.Statistics statistics = entityManager.getEntityManagerFactory()
                .unwrap(org.hibernate.SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        try {
            statistics.clear();
            assertThat(loadsPage("&search=51Q-100&size=1").path("items")).hasSize(1);
            long one = statistics.getPrepareStatementCount();
            statistics.clear();
            assertThat(loadsPage("&search=51Q-100&size=2").path("items")).hasSize(2);
            long two = statistics.getPrepareStatementCount();
            assertThat(two).as("statements for 2 loads as for 1").isEqualTo(one);
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    @Test
    @DisplayName("V20261022001400 / V20261108000400: a load still open is a plan's vehicle (one of no plan is refused); "
            + "a plan's vehicle is booked before it loads; a vehicle with a parcel left to unload does not turn "
            + "DISPATCHED")
    void theDatabaseNets() throws Exception {
        UUID shipment = packed(ftlOrder(1), false)[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        String loadId = loadOf(plan, 1);
        Throwable noPlan = catchThrowable(() -> jdbc.update("""
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status)
                VALUES (gen_random_uuid(), ?, gen_random_uuid(), ?, 'PLANNED')""",
                "LD-TEST-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), HCM));
        assertThat(noPlan).hasMessageContaining("ck_dispatch_load_vehicle");
        Throwable unbooked = catchThrowable(() -> jdbc.update("UPDATE fulfillment.dispatch_load SET status = 'LOADING', "
                + "carrier_id = ?, loading_started_at = NOW() WHERE id = ?::uuid", ghn, loadId));
        assertThat(unbooked).hasMessageContaining("ck_dispatch_load_vehicle_booked");

        book(loadId, ghn, "51C-666.66");
        dispatch(post(LOADS + "/" + loadId + "/loading-start")).andExpect(status().isOk());
        UUID parcel = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ?", UUID.class,
                shipment);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO fulfillment.dispatch_load_unload (id, load_id, package_id, shipment_id, reason, requested_at)
                VALUES (gen_random_uuid(), ?::uuid, ?, ?, 'test', NOW())""", loadId, parcel, shipment));
        Throwable leaving = catchThrowable(() -> jdbc.update(
                "UPDATE fulfillment.dispatch_load SET status = 'DISPATCHED' WHERE id = ?::uuid", loadId));
        assertThat(leaving).hasMessageContaining("tg_dispatch_load_unload_pending");
    }

    // ---- WF-05 DS-05b, RTM-RETURNED: a shipment the carrier brought back -----------------------------------------

    /** The LPNs of the cartons a shipment carried. */
    private List<String> lpnsOf(UUID shipment) {
        return jdbc.queryForList("SELECT lpn FROM fulfillment.package WHERE shipment_id = ? ORDER BY package_no",
                String.class, shipment);
    }

    /** The order's one shipment of everything released, handed over to the carrier. */
    private UUID[] handedOver(OrderSummary order, UUID carrier) throws Exception {
        UUID[] made = packed(order, false);
        String loadId = loadOf(confirmed(List.of(made[0]), truck5t), 1);
        loadAll(loadId, carrier);
        handOver(loadId).andExpect(status().isOk());
        return made;
    }

    @Test
    @DisplayName("RTM-RETURNED with a delivery schedule: batch 1 is damaged on the way and comes back - its units "
            + "closed, nothing of it owed, so batch 2 is the next released; handed over and delivered, the order stays "
            + "PARTIALLY_FULFILLED (part of it came back) and the refund of batch 1 moves it to PARTIALLY_REFUNDED")
    void aReturnedBatchDoesNotHoldBackTheNext() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        UUID orderId = confirmedOrders().pay(confirmedOrders().signedInBatches(customer, 2,
                ConfirmedOrders.Line.cartons(cup, 4, 6_000_000))).orderId();
        OrderSummary order = confirmedOrders().release(orderId, HCM, coordinator);
        List<UUID> batchIds = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        UUID[] first = handedOver(order, ghn);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        failedAndCameBack(first[0], "DAMAGED");
        assertThat(orders.findById(orderId).orElseThrow().status()).as("batch 2 still to come")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(openHolds(orderId)).isEmpty();
        UUID caseId = receivedBack(first[0], null);
        assertThat(caseRow(caseId)).containsEntry("status", "CANCELLED")
                .containsEntry("delivery_batch_id", batchIds.get(0));

        OrderSummary second = WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator));
        assertThat(second.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(jdbc.queryForList("SELECT delivery_batch_id FROM ordering.delivery_batch_release WHERE order_id = ? "
                + "ORDER BY seq", UUID.class, orderId)).containsExactlyElementsOf(batchIds);
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL, () -> context.getBean(
                DeliveryBatchService.class).changeWindow(confirmedOrders().sales(), orderId, batchIds.get(1),
                new DeliveryBatchService.WindowChange(today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST,
                        "The customer takes it now", null, consent)));
        UUID[] next = handedOver(second, ghtk);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                next[1])).isEqualTo(batchIds.get(1));
        oc(body(post(BASE + "/shipments/" + next[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).as("part of it came back: never DELIVERED")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        recordRefund(orderId, new BigDecimal("24000000"));
        Await.until("the order follows its refund", ASYNC,
                () -> orders.findById(orderId).orElseThrow().status() == OrderStatus.PARTIALLY_REFUNDED);
        assertThat(statusHistory(orderId)).noneMatch(change -> change.endsWith(">RETURNED"));
    }

    /** 09 §4.3 steps 2-3: the carrier could not deliver, then brought the shipment back. */
    private void failedAndCameBack(UUID shipment, String reason) throws Exception {
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERY_FAILED\","
                + "\"failureReason\":\"" + reason + "\""
                + (reason.equals("OTHER") ? ",\"note\":\"The carrier phoned: taken back to the warehouse\"" : "")
                + "}")).andExpect(status().isOk());
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"RETURNED\"}"))
                .andExpect(status().isOk());
    }

    /**
     * 03 §4.2 steps 9-12: the return receipt of a returned shipment - every carton scanned by LPN, the first with
     * {@code condition} noted - confirmed. Returns the delivery failure case once the receipt is on it (after commit): opened
     * at the carrier's report for a reason Sales decide (17 §4.15 step 62), by the receipt otherwise.
     */
    private UUID receivedBack(UUID shipment, String condition) {
        returnReceipt(shipment, condition);
        Await.until("the return receipt on the delivery failure case", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM ordering.delivery_failure_case WHERE shipment_id = ? AND receipt_id IS NOT NULL",
                Long.class, shipment) == 1);
        return jdbc.queryForObject("SELECT id FROM ordering.delivery_failure_case WHERE shipment_id = ?", UUID.class,
                shipment);
    }

    /** The return receipt of {@link #receivedBack}, confirmed, without waiting for the case it opens. */
    private com.stockflow.procurement.internal.service.ReturnReceiptService.ReturnReceiptView returnReceipt(
            UUID shipment, String condition) {
        var receipts = context.getBean(com.stockflow.procurement.internal.service.ReturnReceiptService.class);
        var clerk = new com.stockflow.common.security.CurrentUser(picker, "clerk",
                java.util.Set.of(com.stockflow.common.security.Role.WAREHOUSE_STAFF), java.util.Set.of(),
                DataScope.WAREHOUSE, java.util.Set.of("HCM"), java.util.Set.of(HCM));
        return WithCurrentUser.call(clerk, DataScope.WAREHOUSE, () -> {
            var draft = receipts.create(new com.stockflow.procurement.internal.service.ReturnReceiptService.Create(
                    shipment, null, "HCM-QC01", "back from the carrier"), picker);
            String note = condition;
            for (String lpn : lpnsOf(shipment)) {
                receipts.scan(draft.id(), lpn, note, picker);
                note = null;
            }
            return receipts.confirm(draft.id(), picker);
        });
    }

    /**
     * The cartons that came back end on a bin, along the one route left for them since nothing of a carrier's return is
     * put away from the dispatch area (team decision 2026-12-03): into quarantine - a carton still at the dispatch area
     * quarantined by the warehouse manager, one that came back LOST / DAMAGED is there already - then released from
     * quarantine and put away (20 §4.8, 05 BR-14). The case then holds them from the bins, as before.
     */
    private void releasedFromQuarantine(UUID shipment) {
        var quarantine = context.getBean(com.stockflow.inventory.internal.service.CartonQuarantineService.class);
        var putaway = context.getBean(com.stockflow.inventory.internal.service.PutawayService.class);
        WithCurrentUser.run(confirmedOrders().sales(), DataScope.ALL, () -> {
            for (String lpn : lpnsOf(shipment)) {
                String status = jdbc.queryForObject("SELECT stock_status FROM inventory.stock_package WHERE lpn = ?",
                        String.class, lpn);
                if (!"QUARANTINE".equals(status)) {
                    quarantine.quarantine(lpn, "HCM-QC01", "Damaged on the way back", coordinator);
                }
                UUID task = quarantine.release(lpn, coordinator);
                String bin = putaway.get(task).suggestions().stream().map(s -> s.locationCode()).findFirst()
                        .orElse("HCM-A01-1-A");
                putaway.confirm(task, bin, lpn, coordinator);
            }
        });
    }

    private long heldForCase(UUID caseId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.cartons * r.units_per_carton), 0) FROM ordering.delivery_failure_case_hold h "
                + "JOIN inventory.stock_reservation r ON r.id = h.reservation_id WHERE h.case_id = ? "
                + "AND r.status = 'HELD'", Long.class, caseId);
    }

    private Map<String, Object> caseRow(UUID caseId) {
        return jdbc.queryForMap("SELECT status, failure_reason, failed_trip_fee, fee_installment_id, carrier_claim, "
                + "released_at, redelivery_shipment_id, delivery_batch_id, closed_at FROM ordering.delivery_failure_case "
                + "WHERE id = ?", caseId);
    }

    private String failures(UUID orderId) {
        return ORDERS + "/" + orderId + "/delivery-failures";
    }

    /**
     * The case's goods as if they came back to {@code warehouse}. What a case is about never changes, so its trigger is
     * off for this one update, in the same transaction.
     */
    private void caseAt(UUID caseId, UUID warehouse) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("ALTER TABLE ordering.delivery_failure_case DISABLE TRIGGER tg_delivery_failure_case");
            jdbc.update("UPDATE ordering.delivery_failure_case SET warehouse_id = ? WHERE id = ?", warehouse, caseId);
            jdbc.execute("ALTER TABLE ordering.delivery_failure_case ENABLE TRIGGER tg_delivery_failure_case");
        });
    }

    /** The units held for the order (its holds, those of its delivery failure cases included). */
    private long heldForOrder(UUID orderId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(cartons * units_per_carton), 0) FROM inventory.stock_reservation "
                + "WHERE order_id = ? AND status = 'HELD'", Long.class, orderId);
    }

    /** The order's holds still open, by reason. */
    private List<String> openHolds(UUID orderId) {
        return jdbc.queryForList("SELECT reason FROM ordering.order_hold WHERE order_id = ? AND resolved_at IS NULL",
                String.class, orderId);
    }

    /** The order's status changes as {@code FROM>TO}, in the order they happened. */
    private List<String> statusHistory(UUID orderId) {
        return jdbc.queryForList("SELECT COALESCE(from_status, '') || '>' || to_status FROM ordering.order_status_history "
                + "WHERE order_id = ? ORDER BY occurred_at, created_at", String.class, orderId);
    }

    @Test
    @DisplayName("RTM-RETURNED (09 §4.3 step 4, 17 §5.1; WF-05 Q-7): the carrier brings the order's one shipment back - "
            + "the order RETURNED with no hold, nothing closed or settled on the carrier's word; the return receipt "
            + "takes the cartons into quarantine, closes the units and settles them with no fee (SHIPMENT_RETURNED), "
            + "and opens a case CANCELLED at once, a record of what came back: nothing to deliver again "
            + "(409 on the redelivery) and nothing to cancel (409); the nightly settlement leaves the order while the "
            + "refund is not made, and the refund recorded moves it to REFUNDED")
    void aReturnedShipmentReturnsTheOrderUntilItIsRefunded() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        Sku sku = new Sku(cupOf(customer).sku());
        var inventory = context.getBean(com.stockflow.inventory.api.InventoryService.class);
        UUID[] first = handedOver(order, ghn);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(lpnsOf(first[0])).hasSize(2);

        // Redelivery spec r2: DAMAGED is the carrier's - the path this test pins settles at the receipt.
        failedAndCameBack(first[0], "DAMAGED");
        // G3: a DAMAGED shipment's units never leave it unsettled (check_order_shipment_units_closed).
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.order_shipment SET units_closed_at = NOW() WHERE id = ?", first[0])))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        OrderSummary back = orders.findById(orderId).orElseThrow();
        assertThat(back.status()).as("nothing of it was delivered").isEqualTo(OrderStatus.RETURNED);
        assertThat(back.lifecycle().holdReason()).as("no longer held for Sales to deliver again").isNull();
        assertThat(openHolds(orderId)).isEmpty();
        assertThat(statusHistory(orderId)).endsWith("DELIVERY_FAILED>RETURNED");
        // WF-05 Q-7 (L-I8): the carrier's word closes nothing and settles nothing.
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("nothing closed before the receipt").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ?", Long.class,
                orderId)).as("nothing settled before the receipt").isZero();
        assertThat(data(sales(get(failures(orderId))).andExpect(status().isOk()))).as("no goods back yet: no case")
                .isEmpty();
        // F-5: reported back, its receipt not confirmed - Sales may close it as lost (goods lost on the way back),
        // with the carrier's confirmation only.
        JsonNode awaiting = data(sales(get(ORDERS + "/" + orderId)).andExpect(status().isOk()));
        assertThat(awaiting.path("shipments").get(0).path("lostClosable").asBoolean()).as("awaiting its receipt")
                .isTrue();
        assertThat(awaiting.path("version").asLong()).as("Q-12: the version the lost-closure takes back")
                .isEqualTo(jdbc.queryForObject("SELECT version FROM ordering.customer_order WHERE id = ?", Long.class,
                        orderId));
        sales(body(post(ORDERS + "/" + orderId + "/shipments/" + first[0] + "/lost-closure"),
                "{\"note\":\"Hãng báo thất lạc trên đường hoàn\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("ORDER_SHIPMENT_LOSS_EVIDENCE_REQUIRED"));

        // The return receipt: the cartons into quarantine, the units closed and settled, the case on record and
        // closed at once.
        UUID caseId = receivedBack(first[0], "dented corner");
        JsonNode closedOrder = data(sales(get(ORDERS + "/" + orderId)).andExpect(status().isOk()));
        assertThat(closedOrder.path("shipments").get(0).path("lostClosable").asBoolean())
                .as("its units were closed at the receipt").isFalse();
        // F-1 (audit r2 lifecycle M-1): nothing delivered, but the order is ending - the block shows what it waits for.
        assertThat(closedOrder.path("settlementReadiness").path("branch").asText()).isEqualTo("REFUND_CLOSE");
        assertThat(closedOrder.path("settlementReadiness").path("blockers").toString())
                .as("its refund still to make").contains("REFUND_OUTSTANDING");
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("the shipment's units closed at its receipt").isEqualTo(4);
        // F7: by hand - 2 cartons x 2 pieces x 6,000,000, no VAT, all paid on signing: everything closed, no fee, all
        // of it refundable; nothing was owed, so nothing is reduced.
        assertThat(order.total().amount()).isEqualByComparingTo("24000000");
        assertThat(settlement(orderId)).containsEntry("kind", "SHIPMENT_RETURNED");
        amounts(settlement(orderId), 24_000_000, 24_000_000, 0, 24_000_000, 0, 0, 24_000_000, 0);
        assertThat(settlement(orderId).get("fee_installment_id")).isNull();
        assertThat(installments(orderId)).containsExactly("1 ON_SIGNING PAID 24000000/24000000/0");
        JsonNode record = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(record.path("caseId").asText()).isEqualTo(caseId.toString());
        assertThat(record.path("status").asText()).as("nothing of the shipment is owed").isEqualTo("CANCELLED");
        // F-4 (BE-42): closed by the system, said in a field - not the English note the back office showed as it was.
        assertThat(record.path("closure").asText()).isEqualTo("RECORDED_ON_RETURN");
        assertThat(record.path("decisionNote").isMissingNode()).as("no note for a system closure").isTrue();
        assertThat(record.path("failureReason").asText()).isEqualTo("DAMAGED");
        assertThat(record.path("orderStatus").asText()).isEqualTo("RETURNED");
        assertThat(record.path("awaitingDecision").asBoolean()).isFalse();
        assertThat(record.path("decidedCause").isMissingNode() || record.path("decidedCause").isNull())
                .as("the system's closure records no cause").isTrue();
        assertThat(record.path("cartons")).hasSize(2);
        assertThat(record.path("cartons").findValuesAsText("condition")).contains("dented corner");
        assertThat(record.path("lines").get(0).path("units").asInt()).isEqualTo(4);
        assertThat(caseRow(caseId).get("closed_at")).isNotNull();
        assertThat(heldForCase(caseId)).isZero();
        assertThat(inventory.availableToPromise(sku, "HCM")).as("in quarantine: promised to no one").isZero();

        // F5: a warehouse manager reads only the cases of goods that came back to their own warehouses - none of a
        // warehouse nothing came back to, and another warehouse's order is not found - while HCM's sees this one.
        UUID elsewhere = tx.execute(s -> otherWarehouse());
        UUID managerElsewhere = staff("WAREHOUSE_MANAGER", elsewhere);
        assertThat(data(as(managerElsewhere, "WAREHOUSE_MANAGER", get(ORDERS + "/delivery-failures"))
                .andExpect(status().isOk()))).isEmpty();
        as(managerElsewhere, "WAREHOUSE_MANAGER", get(failures(orderId))).andExpect(status().isNotFound());
        assertThat(data(oc(get(ORDERS + "/delivery-failures").param("status", "CANCELLED").param("limit", "200"))
                .andExpect(status().isOk())).findValuesAsText("caseId")).contains(caseId.toString());
        assertThat(data(oc(get(failures(orderId))).andExpect(status().isOk())).findValuesAsText("caseId"))
                .containsExactly(caseId.toString());
        // WF-05 review N5: the order's cases are read by the list's rule - the warehouse the goods came back to, not
        // the one the order ships from. With the case's goods back elsewhere, HCM's manager reads the order and none
        // of its cases, and the other warehouse's manager reads the case of an order not of theirs.
        caseAt(caseId, elsewhere);
        try {
            assertThat(data(oc(get(failures(orderId))).andExpect(status().isOk()))).isEmpty();
            assertThat(data(as(managerElsewhere, "WAREHOUSE_MANAGER", get(failures(orderId)))
                    .andExpect(status().isOk())).findValuesAsText("caseId")).containsExactly(caseId.toString());
            assertThat(data(as(managerElsewhere, "WAREHOUSE_MANAGER", get(ORDERS + "/delivery-failures"))
                    .andExpect(status().isOk())).findValuesAsText("caseId")).as("the same case in the list")
                    .containsExactly(caseId.toString());
        } finally {
            caseAt(caseId, HCM);
        }

        // Nothing is left to decide: the carrier's return was settled, so the goods are not delivered again on this
        // order (redelivery spec PR 2 delivers again only a case that waits for Sales).
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"), "{\"mode\":\"OWN_TRIP\",\"cause\":"
                + "\"DAMAGED\",\"redeliveryFee\":0,\"note\":\"giao lại\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelKeeping(4_000_000)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        // FB-DF-1128 (D50): the fee kept for goods already made names who bears it, Sales' choice with no default -
        // asked before anything about the case is read, so a fee without a bearer (or a bearer without a fee) is a 400
        // on both forms of the cancellation, whatever state the case is in.
        String feeWithoutBearer = cancelKeeping(4_000_000).replace(",\"feeBearer\":\"CUSTOMER\"", "");
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), feeWithoutBearer))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        sales(body(post(failures(orderId) + "/cancellation"), feeWithoutBearer))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                "{\"note\":\"Khách không nhận lại hàng\",\"feeBearer\":\"COMPANY\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        sales(body(post(failures(orderId) + "/cancellation"), "{\"note\":\"Khách không nhận lại hàng\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ?", Long.class,
                orderId)).as("settled once, when its receipt was confirmed").isEqualTo(1L);

        // The nightly settlement: a candidate, left as it is while the refund is not made.
        var settlements = context.getBean(com.stockflow.order.internal.service.OrderSettlementService.class);
        assertThat(settlements.failedDeliveryCandidates(0, 1000)).contains(orderId);
        assertThat(settlements.settleFailedDelivery(orderId)).isFalse();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);

        assertThat(refundRefused(orderId, new BigDecimal("24000001"))).isEqualTo(REFUND_EXCEEDS_REFUNDABLE);
        // The accountant records the refund (15 §4.5 step 16): everything paid went back, the order follows it.
        recordRefund(orderId, new BigDecimal("24000000"));
        Await.until("the order follows its refund", ASYNC,
                () -> orders.findById(orderId).orElseThrow().status() == OrderStatus.REFUNDED);
        assertThat(statusHistory(orderId)).endsWith("RETURNED>REFUNDED");
        assertThat(settlements.failedDeliveryCandidates(0, 1000)).doesNotContain(orderId);
        assertThat(jdbc.queryForObject("SELECT refunded_at IS NOT NULL FROM ordering.customer_order WHERE id = ?",
                Boolean.class, orderId)).as("what the closing run counts its delay from").isTrue();
    }

    // ---- F7: the money of a cancellation, every amount worked out by hand ---------------------------------------

    private static final com.stockflow.common.error.ErrorCode REFUND_EXCEEDS_REFUNDABLE =
            com.stockflow.common.error.ErrorCode.REFUND_EXCEEDS_REFUNDABLE;

    /** The order's one settlement row. */
    private Map<String, Object> settlement(UUID orderId) {
        return jdbc.queryForMap("SELECT id, kind, collected_amount, closed_amount, reduced_amount, surplus_amount, "
                + "fee_amount, fee_covered_amount, refundable_amount, fee_owed_amount, fee_installment_id "
                + "FROM payment.order_settlement WHERE order_id = ?", orderId);
    }

    /**
     * Every amount of a settlement against constants, in whole dong. Constants on purpose: compared with a sum read
     * back from the same tables, the settlement would agree with any arithmetic.
     */
    private static void amounts(Map<String, Object> settlement, long collected, long closed, long reduced,
                                long surplus, long fee, long covered, long refundable, long owed) {
        Map<String, Long> wanted = new java.util.LinkedHashMap<>();
        wanted.put("collected_amount", collected);
        wanted.put("closed_amount", closed);
        wanted.put("reduced_amount", reduced);
        wanted.put("surplus_amount", surplus);
        wanted.put("fee_amount", fee);
        wanted.put("fee_covered_amount", covered);
        wanted.put("refundable_amount", refundable);
        wanted.put("fee_owed_amount", owed);
        wanted.forEach((column, amount) -> assertThat((BigDecimal) settlement.get(column)).as(column)
                .isEqualByComparingTo(BigDecimal.valueOf(amount)));
    }

    /** Each installment of the order as {@code seq milestone status amount/paid/reduced}, in whole dong, by seq. */
    private List<String> installments(UUID orderId) {
        return jdbc.queryForList("SELECT seq || ' ' || milestone || ' ' || status || ' ' || amount::bigint || '/' "
                + "|| paid_amount::bigint || '/' || reduced_amount::bigint FROM payment.installment "
                + "WHERE order_id = ? ORDER BY seq", String.class, orderId);
    }

    // ---- audit r3 LM-2: the rest of an order's fees decided again after a delivery is undone ------------------------

    /** The e-invoices of the order that were not voided, oldest first. */
    private List<Map<String, Object>> einvoices(UUID orderId) {
        return jdbc.queryForList("""
                SELECT id, type, status, shipment_id, original_einvoice_id, correction_basis, grand_total
                  FROM invoicing.einvoice WHERE order_id = ? AND status <> 'VOIDED_DRAFT' ORDER BY created_at, id""",
                orderId);
    }

    /** Sends the draft e-invoice {@code id} as the accountant does, and waits for the sandbox's answer: ISSUED. */
    private void issueEInvoice(UUID id, UUID accountant) {
        var issuance = context.getBean(com.stockflow.invoicing.internal.service.EInvoiceIssuance.class);
        var queries = context.getBean(com.stockflow.invoicing.internal.service.EInvoiceQueryService.class);
        var issued = WithCurrentUser.call(com.stockflow.support.TestUsers.admin(), DataScope.ALL,
                () -> com.stockflow.invoicing.internal.service.FirstSend.issue(issuance, queries, id,
                        queries.get(id).version(), accountant));
        assertThat(issued.status()).as("e-invoice " + id + " issued")
                .isEqualTo(com.stockflow.invoicing.internal.domain.EInvoiceStatus.ISSUED);
    }

    /** The one draft e-invoice of the order matching {@code where} (SQL over {@code invoicing.einvoice}), once drawn up. */
    private UUID awaitDraft(UUID orderId, String what, String where, Object... args) {
        Object[] all = new Object[args.length + 1];
        all[0] = orderId;
        System.arraycopy(args, 0, all, 1, args.length);
        String sql = "SELECT id FROM invoicing.einvoice WHERE order_id = ? AND status = 'DRAFT' AND " + where;
        Await.until(what, ASYNC, () -> jdbc.queryForList(sql, UUID.class, all).size() == 1);
        return jdbc.queryForObject(sql, UUID.class, all);
    }

    @Test
    @DisplayName("audit r3 LM-2 end to end (TT-5, GH-2/HĐ-3, GH-1): a plate fee and a shipping fee, two batches; batch 1 "
            + "delivered and invoiced, the rest closed and its fee rest invoiced; the delivery corrected to a failure "
            + "and the shipment brought back - the plate fee goes on a second rest invoice, the shipping fee waived is "
            + "taken off the issued rest invoice, the fee rest is invoiced again, and the order closes with its "
            + "contract liquidated")
    void theFeeRestIsDecidedAgainOnceTheDeliveryIsUndone() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID accountant = staff("ACCOUNTANT");
        UUID manager = staff("WAREHOUSE_MANAGER", HCM);
        String taxCode = "03" + (10_000_000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(89_999_999));
        confirmedOrders().legalProfile(customer);
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET tax_code = ? WHERE id = ?", taxCode, customer);
            jdbc.update("UPDATE customer.customer_legal_profile SET invoice_email = ? WHERE customer_id = ?",
                    "ke.toan@" + customer + ".example.com", customer);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                         approved_at)
                    VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant);
        });
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        // Cups at the standard rate: an invoice line at 0% is refused (TAX_EXEMPT_NOT_SUPPORTED).
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.products SET tax_class = 'STANDARD' WHERE id = ?",
                cup.productId()));
        UUID draft = confirmedOrders().draft(customer, List.of(ConfirmedOrders.Line.cartons(cup, 4, 6_000_000)
                .withTax(BigDecimal.TEN)));
        // TT-5: a plate fee for the customer's design and a shipping fee, both with 10% VAT.
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, currency)
                    VALUES (?, ?, 'PLATE_FEE', ?, 500000, 10, 50000, 'VND'),
                           (?, ?, 'SHIPPING_FEE', NULL, 1000000, 10, 100000, 'VND')""",
                    Identifiers.newId(), draft, cup.sku(), Identifiers.newId(), draft);
            jdbc.update("""
                    UPDATE ordering.customer_order SET total_amount = total_amount + 1650000,
                           tax_amount = tax_amount + 150000 WHERE id = ?""", draft);
        });
        UUID orderId = confirmedOrders().sign(draft, List.of(new SalesContracts.Installment("After delivery",
                "AFTER_DELIVERY", null, new BigDecimal("100"), 10, null)), 2).orderId();
        confirmedOrders().awaitStatus(orderId, OrderStatus.CONFIRMED);
        OrderSummary order = confirmedOrders().release(orderId, HCM, coordinator);

        // Batch 1 delivered; its invoice carries the goods, the plate fee and its share of the shipping fee.
        UUID shipment = handedOver(order, ghn)[0];
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        UUID first = awaitDraft(orderId, "batch 1's invoice", "shipment_id = ?", shipment);
        issueEInvoice(first, accountant);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice_line WHERE einvoice_id = ? "
                + "AND fee_kind = 'PLATE_FEE'", Long.class, first)).as("the plate fee goes with the first delivery")
                .isEqualTo(1L);

        // Sales close batch 2: its share of the shipping fee goes on the rest invoice R.
        orders.closeRemainder(orderId, com.stockflow.order.api.CancellationReasonCode.CUSTOMER_REQUEST,
                "Khach khong lay dot 2", sales);
        UUID rest = awaitDraft(orderId, "the rest invoice", "type = 'ORIGINAL' AND shipment_id IS NULL");
        issueEInvoice(rest, accountant);
        BigDecimal restTotal = jdbc.queryForObject("SELECT grand_total FROM invoicing.einvoice WHERE id = ?",
                BigDecimal.class, rest);
        assertThat(restTotal).as("batch 2's share of the shipping fee").isPositive();
        var deliveryInvoices = context.getBean(com.stockflow.order.api.DeliveryInvoices.class);
        assertThat(deliveryInvoices.shippingFeeUnissued(orderId)).isFalse();

        // The customer disputes batch 1: corrected to a failure, its invoice reduced in full by the system.
        String correction = BASE + "/shipments/" + shipment + "/delivery-outcome-correction";
        as(manager, "WAREHOUSE_MANAGER", body(post(correction), "{\"outcome\":\"DELIVERY_FAILED\","
                + "\"failureReason\":\"DAMAGED\",\"reason\":\"the customer says nothing arrived\"}"))
                .andExpect(status().isOk());
        UUID firstReduced = awaitDraft(orderId, "the reduction of batch 1's invoice",
                "type = 'ADJUSTMENT' AND correction_basis = 'DELIVERY_FAILED' AND original_einvoice_id = ?", first);
        issueEInvoice(firstReduced, accountant);

        // The carrier brings it back; received, the order ends with nothing delivered: the whole shipping fee is waived
        // (Q-19), the plate fee is still owed - and only the reversed invoice carried it.
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"RETURNED\"}"))
                .andExpect(status().isOk());
        assertThat(caseRow(receivedBack(shipment, null))).containsEntry("status", "CANCELLED");

        UUID plate = awaitDraft(orderId, "a second rest invoice for the plate fee",
                "type = 'ORIGINAL' AND shipment_id IS NULL");
        assertThat(jdbc.queryForList("SELECT fee_kind || ':' || sku || ':' || amount::bigint FROM "
                + "invoicing.einvoice_line WHERE einvoice_id = ?", String.class, plate))
                .containsExactly("PLATE_FEE:" + cup.sku() + ":500000");
        UUID restReduced = awaitDraft(orderId, "the reduction of the rest invoice",
                "type = 'ADJUSTMENT' AND correction_basis = 'DELIVERY_FAILED' AND original_einvoice_id = ?", rest);
        assertThat(jdbc.queryForObject("SELECT grand_total FROM invoicing.einvoice WHERE id = ?", BigDecimal.class,
                restReduced)).as("the shipping fee R billed, no longer collected").isEqualByComparingTo(restTotal.negate());
        assertThat(deliveryInvoices.shippingFeeUnissued(orderId)).as("the fee rest is not invoiced yet").isTrue();

        issueEInvoice(plate, accountant);
        issueEInvoice(restReduced, accountant);
        assertThat(deliveryInvoices.shippingFeeUnissued(orderId)).as("the fee rest invoiced again").isFalse();
        var drafts = context.getBean(com.stockflow.invoicing.internal.service.EInvoiceDrafts.class);
        int before = einvoices(orderId).size();
        WithCurrentUser.run(com.stockflow.support.TestUsers.admin(), DataScope.ALL,
                () -> drafts.drawUpShippingFeeRest(orderId, java.time.Instant.now()));
        assertThat(einvoices(orderId)).as("asked again, nothing new is drawn up").hasSize(before);

        // The customer pays what is still owed - the plate fee - and the order closes once its delay has passed; nothing
        // was delivered, so its contract is LIQUIDATED.
        for (Map<String, Object> owed : jdbc.queryForList("""
                SELECT id, amount - paid_amount - reduced_amount AS left FROM payment.installment
                 WHERE order_id = ? AND status NOT IN ('PAID', 'CANCELLED')
                   AND amount - paid_amount - reduced_amount > 0""", orderId)) {
            confirmedOrders().pay(customer, (UUID) owed.get("id"), (BigDecimal) owed.get("left"));
        }
        var settlements = context.getBean(com.stockflow.order.internal.service.OrderSettlementService.class);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
        assertThat(settlements.close(orderId)).as("inside the closing delay").isFalse();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    UPDATE ordering.order_shipment SET units_closed_at = units_closed_at - interval '40 days',
                           path_fixed_at = path_fixed_at - interval '40 days'
                     WHERE order_id = ?""", orderId);
            jdbc.update("""
                    UPDATE ordering.customer_order SET remainder_closed_at = remainder_closed_at - interval '40 days'
                     WHERE id = ?""", orderId);
        });
        assertThat(settlements.close(orderId)).as("nothing left: no fee rest uninvoiced, nothing owed").isTrue();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.CLOSED);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.sales_contract WHERE order_id = ? "
                + "AND status <> 'CANCELLED'", String.class, orderId)).isEqualTo("LIQUIDATED");
    }

    private void recordRefund(UUID orderId, BigDecimal amount) {
        UUID accountant = staff("ACCOUNTANT");
        context.getBean(com.stockflow.payment.internal.service.RefundService.class).record(
                new com.stockflow.payment.internal.service.RefundService.RecordRefundCommand(orderId, amount,
                        LocalDate.now(ConfirmedOrders.VIETNAM), "FT" + UUID.randomUUID().toString().replace("-", "")
                        .substring(0, 16).toUpperCase(java.util.Locale.ROOT), null, accountant));
    }

    /** The error a refund of {@code amount} is refused with, or null when it is recorded. */
    private com.stockflow.common.error.ErrorCode refundRefused(UUID orderId, BigDecimal amount) {
        Throwable refused = catchThrowable(() -> recordRefund(orderId, amount));
        return refused instanceof com.stockflow.common.error.BusinessException e ? e.errorCode() : null;
    }

    private static String cancelKeeping(long fee) {
        return "{\"note\":\"Khách không nhận lại hàng\",\"agreedFee\":{\"amount\":" + fee + ",\"reason\":"
                + "\"Hàng đã in theo thiết kế\",\"detail\":\"Theo điều khoản hợp đồng, thống nhất với khách\"},"
                + "\"feeBearer\":\"CUSTOMER\"}";
    }

    @Test
    @DisplayName("F7 money, paid in part, RTM-RETURNED: 30% on signing (7,200,000, paid) and 70% after delivery "
            + "(16,800,000, not due); the shipment comes back - closed 24,000,000, the installment after delivery "
            + "reduced whole and CANCELLED, no fee, the 7,200,000 paid refundable; no fee is kept on it afterwards (its "
            + "case is closed, 409); a refund above it is refused, and the refund of all of it makes the order REFUNDED")
    void aReturnedShipmentOfAnOrderPaidInPartIsSettled() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID accountant = staff("ACCOUNTANT");
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        OrderSummary order = ftlOrder(2, customer, List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("After delivery", "AFTER_DELIVERY", null, new BigDecimal("70"), 10,
                        null)));
        UUID orderId = order.orderId();
        assertThat(installments(orderId)).containsExactly("1 ON_SIGNING PAID 7200000/7200000/0",
                "2 AFTER_DELIVERY NOT_DUE 16800000/0/0");
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "DAMAGED");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
        assertThat(installments(orderId)).as("nothing moves on the carrier's word (Q-7)")
                .containsExactly("1 ON_SIGNING PAID 7200000/7200000/0", "2 AFTER_DELIVERY NOT_DUE 16800000/0/0");

        UUID caseId = receivedBack(shipment, null);
        Map<String, Object> settled = settlement(orderId);
        amounts(settled, 7_200_000, 24_000_000, 16_800_000, 7_200_000, 0, 0, 7_200_000, 0);
        assertThat(settled.get("fee_installment_id")).isNull();
        assertThat(installments(orderId)).containsExactly("1 ON_SIGNING PAID 7200000/7200000/0",
                "2 AFTER_DELIVERY CANCELLED 16800000/0/16800000");
        assertThat(jdbc.queryForObject("SELECT amount::bigint FROM payment.installment_reduction "
                + "WHERE settlement_id = ?", Long.class, settled.get("id"))).isEqualTo(16_800_000L);
        assertThat(caseRow(caseId)).containsEntry("status", "CANCELLED");
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelKeeping(10_000_000)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        amounts(settlement(orderId), 7_200_000, 24_000_000, 16_800_000, 7_200_000, 0, 0, 7_200_000, 0);

        assertThat(refundRefused(orderId, new BigDecimal("7200001"))).isEqualTo(REFUND_EXCEEDS_REFUNDABLE);
        recordRefund(orderId, new BigDecimal("7200000"));
        Await.until("the order follows its refund", ASYNC,
                () -> orders.findById(orderId).orElseThrow().status() == OrderStatus.REFUNDED);
    }

    @Test
    @DisplayName("RTM-RETURNED-PARTIAL: two batches of 2 cartons (48,000,000, paid on signing); batch 1 delivered, "
            + "batch 2 fails and comes back - its 4 pieces closed, 24,000,000 refundable (not 48,000,000), the order "
            + "PARTIALLY_FULFILLED with no hold, never DELIVERED; the return receipt's case is CANCELLED at once; the "
            + "refund recorded moves the order straight to PARTIALLY_REFUNDED, never through RETURNED")
    void aReturnedBatchAfterADeliveredOneIsRefundedInPart() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        UUID orderId = confirmedOrders().pay(confirmedOrders().signedInBatches(customer, 2,
                ConfirmedOrders.Line.cartons(cup, 4, 6_000_000))).orderId();
        assertThat(installments(orderId)).containsExactly("1 ON_SIGNING PAID 48000000/48000000/0");
        List<UUID> batchIds = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        UUID[] first = handedOver(confirmedOrders().release(orderId, HCM, coordinator), ghn);
        oc(body(post(BASE + "/shipments/" + first[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());

        OrderSummary second = WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator));
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL, () -> context.getBean(
                DeliveryBatchService.class).changeWindow(confirmedOrders().sales(), orderId, batchIds.get(1),
                new DeliveryBatchService.WindowChange(today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST,
                        "The customer takes it now", null, consent)));
        UUID[] next = handedOver(second, ghtk);
        failedAndCameBack(next[0], "DAMAGED");

        OrderSummary back = orders.findById(orderId).orElseThrow();
        assertThat(back.status()).as("batch 1 arrived, batch 2 came back").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(back.lifecycle().holdReason()).isNull();
        assertThat(openHolds(orderId)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ?", Long.class,
                orderId)).as("nothing settled on the carrier's word (Q-7)").isZero();
        UUID caseId = receivedBack(next[0], null);
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("batch 2's four pieces only").isEqualTo(4);
        amounts(settlement(orderId), 48_000_000, 24_000_000, 0, 24_000_000, 0, 0, 24_000_000, 0);
        assertThat(settlement(orderId)).containsEntry("kind", "SHIPMENT_RETURNED");
        assertThat(installments(orderId)).containsExactly("1 ON_SIGNING PAID 48000000/48000000/0");
        assertThat(caseRow(caseId)).containsEntry("status", "CANCELLED")
                .containsEntry("delivery_batch_id", batchIds.get(1));

        var settlements = context.getBean(com.stockflow.order.internal.service.OrderSettlementService.class);
        assertThat(settlements.failedDeliveryCandidates(0, 1000)).contains(orderId);
        assertThat(settlements.settleFailedDelivery(orderId)).as("the refund is not made yet").isFalse();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        assertThat(refundRefused(orderId, new BigDecimal("24000001"))).isEqualTo(REFUND_EXCEEDS_REFUNDABLE);
        recordRefund(orderId, new BigDecimal("24000000"));
        Await.until("the order follows its refund", ASYNC,
                () -> orders.findById(orderId).orElseThrow().status() == OrderStatus.PARTIALLY_REFUNDED);
        List<String> history = statusHistory(orderId);
        assertThat(history).endsWith("PARTIALLY_FULFILLED>PARTIALLY_REFUNDED");
        assertThat(history).as("never through RETURNED, never DELIVERED as a whole")
                .noneMatch(change -> change.endsWith(">RETURNED") || change.endsWith(">DELIVERED"));
        assertThat(settlements.failedDeliveryCandidates(0, 1000)).doesNotContain(orderId);
    }

    @Test
    @DisplayName("RTM-RETURNED, one order on two shipments: the first comes back - its 2 pieces closed and settled, the "
            + "order SHIPPED while the second is out; the second comes back too - closed and settled on its own, the "
            + "order RETURNED; each return receipt opens a case CANCELLED at once that holds nothing, there is nothing "
            + "to cancel without a case (409), and the refund of both closures makes the order REFUNDED")
    void twoShipmentsComeBackAndEachIsClosedOnItsOwn() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID[] both = packedInTwo(order, false);
        JsonNode plan = confirmed(List.of(both[0], both[1]), truck5t);
        for (int seq = 1; seq <= plan.path("vehicles").size(); seq++) {
            String loadId = loadOf(plan, seq);
            loadAll(loadId, ghn);
            handOver(loadId).andExpect(status().isOk());
        }
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);

        failedAndCameBack(both[0], "DAMAGED");
        assertThat(orders.findById(orderId).orElseThrow().status()).as("the second shipment is still out")
                .isEqualTo(OrderStatus.SHIPPED);
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("nothing closed before its receipt (Q-7)").isZero();
        failedAndCameBack(both[1], "DAMAGED");
        assertThat(orders.findById(orderId).orElseThrow().status()).as("nothing of it was delivered")
                .isEqualTo(OrderStatus.RETURNED);
        assertThat(openHolds(orderId)).isEmpty();

        UUID first = receivedBack(both[0], null);
        UUID second = receivedBack(both[1], null);
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("both shipments' units").isEqualTo(4);
        assertThat(jdbc.queryForList("SELECT closed_amount::bigint || '/' || refundable_amount::bigint FROM "
                + "payment.order_settlement WHERE order_id = ? AND kind = 'SHIPMENT_RETURNED' ORDER BY created_at",
                String.class, orderId)).as("one closure per shipment, at its receipt")
                .containsExactly("12000000/12000000", "12000000/12000000");
        assertThat(caseRow(first)).containsEntry("status", "CANCELLED");
        assertThat(caseRow(second)).containsEntry("status", "CANCELLED");
        releasedFromQuarantine(both[1]);
        assertThat(heldForCase(second)).as("held for no one").isZero();
        sales(body(post(failures(orderId) + "/cancellation"), "{\"note\":\"Khách không chờ\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));

        recordRefund(orderId, new BigDecimal("24000000"));
        Await.until("the order follows its refund", ASYNC,
                () -> orders.findById(orderId).orElseThrow().status() == OrderStatus.REFUNDED);
    }

    @Test
    @DisplayName("F8, RTM-RETURNED: nothing paid (everything after delivery, on credit) and the shipment comes back - "
            + "nothing collected, the installment reduced whole and CANCELLED, nothing refundable and no fee; nothing "
            + "was refunded, so the order stays RETURNED (BE-45, audit r2 contract M-6) and closes from there")
    void anUnpaidReturnedShipmentIsSettledWithoutARefund() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID accountant = staff("ACCOUNTANT");
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        OrderSummary order = ftlOrder(2, customer, List.of(new SalesContracts.Installment("After delivery",
                "AFTER_DELIVERY", null, new BigDecimal("100"), 10, null)));
        UUID orderId = order.orderId();
        assertThat(installments(orderId)).containsExactly("1 AFTER_DELIVERY NOT_DUE 24000000/0/0");
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "DAMAGED");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
        assertThat(installments(orderId)).as("nothing moves on the carrier's word (Q-7)")
                .containsExactly("1 AFTER_DELIVERY NOT_DUE 24000000/0/0");

        assertThat(caseRow(receivedBack(shipment, null))).containsEntry("status", "CANCELLED");
        amounts(settlement(orderId), 0, 24_000_000, 24_000_000, 0, 0, 0, 0, 0);
        assertThat(installments(orderId)).containsExactly("1 AFTER_DELIVERY CANCELLED 24000000/0/24000000");
        assertThat(refundRefused(orderId, BigDecimal.ONE)).as("nothing is refundable")
                .isEqualTo(REFUND_EXCEEDS_REFUNDABLE);

        // Nothing was refunded: never "Hoàn một phần" at 0 (Q-4 / BE-45) - it stays RETURNED, and the nightly
        // settlement closes it from there (Order.closeWithoutRefund) once the closing delay has passed.
        var settlements = context.getBean(com.stockflow.order.internal.service.OrderSettlementService.class);
        assertThat(orders.findById(orderId).orElseThrow().status()).as("nothing paid, so nothing went back")
                .isEqualTo(OrderStatus.RETURNED);
        assertThat(settlements.settleFailedDelivery(orderId)).as("the nightly run moves nothing").isFalse();
        assertThat(settlements.close(orderId)).as("inside the closing delay").isFalse();
    }

    @Test
    @DisplayName("RTM-RETURNED: goods that came back are owed to nobody - their case is CANCELLED and wants nothing "
            + "held; released from quarantine they are free stock, and another order of the same SKU choosing its "
            + "warehouse holds them (sending the goods again is a new order)")
    void goodsThatCameBackAreFreeStockOnceReleased() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued cup = cupOf(customer);
        Sku sku = new Sku(cup.sku());
        var inventory = context.getBean(com.stockflow.inventory.api.InventoryService.class);
        OrderSummary order = ftlOrder(2, customer);
        UUID[] first = handedOver(order, ghn);
        failedAndCameBack(first[0], "DAMAGED");
        UUID caseId = receivedBack(first[0], null);
        var cases = context.getBean(com.stockflow.order.internal.domain.DeliveryFailureCases.class);
        assertThat(cases.ordersWantingGoodsHeld(List.of(cup.sku()))).doesNotContain(order.orderId());
        assertThat(cases.ordersWantingGoodsHeld()).doesNotContain(order.orderId());
        assertThat(inventory.availableToPromise(sku, "HCM")).as("in quarantine").isZero();

        releasedFromQuarantine(first[0]);
        assertThat(heldForCase(caseId)).isZero();
        assertThat(heldForOrder(order.orderId())).as("its units are closed: held for no one").isZero();
        assertThat(inventory.availableToPromise(sku, "HCM")).isEqualTo(4);

        UUID other = confirmedOrders().pay(confirmedOrders().signed(customer, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, 2, 6_000_000))).orderId();
        assertThat(confirmedOrders().ship(other, HCM).fullyHeld()).as("the goods that came back serve the new order")
                .isTrue();
        assertThat(heldForOrder(other)).isEqualTo(4);
    }

    @Test
    @DisplayName("RTM-RETURNED while held: a partly shipped order is held for the customer; the warehouse manager "
            + "records the shipment as failed (OTHER) and back - nothing closed or settled on the return alone; the "
            + "order stays ON_HOLD, now for the failed delivery (WF-05 redelivery 2026-12-02), the customer's hold "
            + "suspended beside it, not resolved, and the case OPEN for Sales")
    void aShipmentBackWhileTheOrderIsHeldLeavesTheHoldAsItIs() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID[] both = packedInTwo(order, false);
        String loadId = loadOf(confirmed(List.of(both[0]), truck5t), 1);
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"vehiclePlate\":\"51C-WF.12\",\"waybillNo\":\"WF-" + loadId + "\"}")).andExpect(status().isOk());
        loadAndSign(loadId, "51C-WF.12");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        sales(body(post(ORDERS + "/" + orderId + "/hold"), "{\"reasonCode\":\"CUSTOMER\","
                + "\"note\":\"Khách hẹn lại lịch nhận\"}")).andExpect(status().isOk());

        failedAndCameBack(both[0], "OTHER");
        assertThat(shipmentStatus(both[0])).isEqualTo("RETURNED");
        OrderSummary held = orders.findById(orderId).orElseThrow();
        assertThat(held.status()).isEqualTo(OrderStatus.ON_HOLD);
        // WF-05 redelivery (team decision 2026-12-02): every failure Sales decide holds the order at once; a hold it
        // stood on for another reason is suspended under it (17 §4.9, BR-17), its row left open.
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
        assertThat(openHolds(orderId)).containsExactlyInAnyOrder("CUSTOMER", "DELIVERY_FAILED");
        assertThat(jdbc.queryForObject("SELECT suspended_at IS NOT NULL FROM ordering.order_hold WHERE order_id = ? "
                + "AND reason = 'CUSTOMER'", Boolean.class, orderId)).as("the customer's hold suspended").isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.delivery_failure_case WHERE shipment_id = ?",
                String.class, both[0])).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("nothing closed on the return alone (Q-7)").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ?", Long.class,
                orderId)).isZero();
    }

    // ---- WF-05 redelivery spec PR 1: a return for a reason Sales decide waits for them ---------------------------

    /** The error code a release of {@code orderId} is refused with, as the warehouse manager asks it. */
    private String releaseRefused(UUID orderId) {
        Throwable refused = catchThrowable(() -> WithCurrentUser.call(
                confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator)));
        assertThat(refused).isInstanceOf(com.stockflow.common.error.BusinessException.class);
        return ((com.stockflow.common.error.BusinessException) refused).errorCode().name();
    }

    /** A hand-written statement the database refuses (a CHECK or a trigger), rolled back. */
    private void refusedBySql(String sql, Object... args) {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(sql, args)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    private String cancelBecause(String cause, Long fee) {
        return "{\"note\":\"Đã gọi khách, khách chọn huỷ phần chưa giao\",\"basis\":\"AGREED\",\"cause\":\"" + cause + "\""
                + (fee == null ? "" : ",\"agreedFee\":{\"amount\":" + fee + ",\"reason\":\"Hàng đã in theo thiết kế\","
                + "\"detail\":\"Theo điều khoản giao thất bại của hợp đồng\"},\"feeBearer\":\"CUSTOMER\"") + "}";
    }

    @Test
    @DisplayName("redelivery spec R1, R2c (r2): the customer was absent - the receipt closes nothing and settles nothing, "
            + "the order waits ON_HOLD for Sales with its case OPEN and its answer period; the reason is locked; "
            + "terminating without a cause is refused; with the cause found and a fee the rest is closed "
            + "(REMAINDER_CLOSED), the fee kept from what was paid, the rest refundable; decided once")
    void aCustomerCausedReturnWaitsForSales() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID accountant = staff("ACCOUNTANT");
        UUID manager = staff("WAREHOUSE_MANAGER", HCM);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        OrderSummary order = ftlOrder(2, customer, List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("After delivery", "AFTER_DELIVERY", null, new BigDecimal("70"), 10,
                        null)));
        UUID orderId = order.orderId();
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "CUSTOMER_ABSENT");

        UUID caseId = receivedBack(shipment, null);
        assertThat(caseRow(caseId)).containsEntry("status", "OPEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ?", Long.class,
                orderId)).as("nothing settled at the receipt").isZero();
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("nothing closed: owed again").isZero();
        assertThat(jdbc.queryForMap("SELECT units_closed_at IS NOT NULL AS gone, closed_goods_value FROM "
                + "ordering.order_shipment WHERE id = ?", shipment)).containsEntry("gone", true)
                .containsEntry("closed_goods_value", null);
        assertThat(installments(orderId)).as("nothing after delivery falls due while Sales decide").containsExactly(
                "1 ON_SIGNING PAID 7200000/7200000/0", "2 AFTER_DELIVERY NOT_DUE 16800000/0/0");
        OrderSummary held = orders.findById(orderId).orElseThrow();
        assertThat(held.status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
        assertThat(openHolds(orderId)).containsExactly("DELIVERY_FAILED");
        // WF-05 redelivery (team decision 2026-12-02): held at the failure itself, never RETURNED, and the receipt
        // writes no transition of its own.
        assertThat(statusHistory(orderId)).as("never RETURNED while the goods were on their way back (step 62)")
                .endsWith("DELIVERY_FAILED>ON_HOLD");

        JsonNode waiting = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(waiting.path("status").asText()).isEqualTo("OPEN");
        assertThat(waiting.path("awaitingDecision").asBoolean()).isTrue();
        assertThat(waiting.path("customerAttributable").asBoolean()).isTrue();
        assertThat(waiting.path("replyDays").asInt()).isEqualTo(7);
        assertThat(waiting.path("contractHasFailedDeliveryClause").asBoolean()).as("drawn up after R4").isTrue();
        assertThat(waiting.path("overdue").asBoolean()).isFalse();
        assertThat(waiting.path("decisionDueAt").asText()).isNotBlank();
        assertThat(data(oc(get(ORDERS + "/delivery-failures/count").param("status", "OPEN"))
                .andExpect(status().isOk())).path("count").asLong()).isPositive();
        assertThat(data(oc(get(ORDERS + "/delivery-failures").param("status", "OPEN").param("overdue", "true")
                .param("limit", "200")).andExpect(status().isOk())).findValuesAsText("caseId"))
                .as("opened today: not overdue").doesNotContain(caseId.toString());
        JsonNode orderView = data(sales(get(ORDERS + "/" + orderId)).andExpect(status().isOk()));
        assertThat(orderView.path("holdReasonPublic").asText()).isEqualTo("AWAITING_DELIVERY_DECISION");
        assertThat(orderView.path("shipments").get(0).path("lostClosable").asBoolean()).isFalse();

        // G2: the reason chose the path at the receipt; it stays - in the API and in the database.
        as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/shipments/" + shipment + "/failure-reason-correction"),
                "{\"failureReason\":\"DAMAGED\",\"reason\":\"hãng làm móp\"}"))
                .andExpect(status().isConflict());
        refusedBySql("UPDATE ordering.order_shipment SET failure_reason = 'DAMAGED' WHERE id = ?", shipment);
        // r2: no cause on an OPEN case (ck_delivery_failure_case_decided_cause).
        refusedBySql("UPDATE ordering.delivery_failure_case SET decided_cause = 'REFUSED' WHERE id = ?", caseId);
        // The generic hold resolution is not the way out.
        sales(body(post(ORDERS + "/" + orderId + "/hold/resolution"), "{\"note\":\"gỡ\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_DELIVERY_FAILURE_USE_DECISION"));

        // r2: the cause Sales found is required.
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                "{\"note\":\"Khách huỷ phần chưa giao\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("cause"));
        assertThat(caseRow(caseId)).containsEntry("status", "OPEN");

        JsonNode decided = data(sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                cancelBecause("CUSTOMER_ABSENT", 2_000_000L))).andExpect(status().isOk()));
        assertThat(decided.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(decided.path("closure").asText()).isEqualTo("CANCELLED_BY_SALES");
        assertThat(decided.path("decidedCause").asText()).isEqualTo("CUSTOMER_ABSENT");
        assertThat(decided.path("decidedCauseCustomerAttributable").asBoolean()).isTrue();
        assertThat(decided.path("awaitingDecision").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("SELECT decided_cause FROM ordering.delivery_failure_case WHERE id = ?",
                String.class, caseId)).isEqualTo("CUSTOMER_ABSENT");
        Map<String, Object> settled = settlement(orderId);
        assertThat(settled).containsEntry("kind", "REMAINDER_CLOSED");
        assertThat(((BigDecimal) settled.get("fee_amount")).longValue()).isEqualTo(2_000_000L);
        assertThat(((BigDecimal) settled.get("refundable_amount")).longValue()).as("7,200,000 paid less the fee")
                .isEqualTo(5_200_000L);
        assertThat(jdbc.queryForObject("SELECT shipping_fee_waived_amount::bigint FROM payment.order_settlement "
                + "WHERE order_id = ?", Long.class, orderId)).isZero();
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("the owed units closed with the rest").isEqualTo(4);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
        assertThat(openHolds(orderId)).isEmpty();

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelBecause("REFUSED", null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        refusedBySql("UPDATE ordering.delivery_failure_case SET decided_cause = 'REFUSED' WHERE id = ?", caseId);
        sales(get(ORDERS + "/" + orderId + "/contract/liquidation")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.reason").value("STILL_PERFORMED"));
        recordRefund(orderId, new BigDecimal("5200000"));
        Await.until("the order follows its refund", ASYNC,
                () -> orders.findById(orderId).orElseThrow().status() == OrderStatus.PARTIALLY_REFUNDED);
        // The terminated contract is liquidated on paper once its money is settled: the fee kept, the rest refunded.
        byte[] liquidation = sales(get(ORDERS + "/" + orderId + "/contract/liquidation")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(liquidation, 0, 5, java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    }

    @Test
    @DisplayName("redelivery spec R1 with three batches: batch 1 delivered and invoiced, batch 2 comes back refused and "
            + "waits; the termination closes batch 2's units and batch 3, never handed over - batch 1 stays delivered "
            + "and its invoice untouched")
    void aMultiBatchTerminationKeepsDeliveredBatches() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        String taxCode = "03" + (10_000_000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(89_999_999));
        confirmedOrders().legalProfile(customer);
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET tax_code = ? WHERE id = ?", taxCode, customer);
            jdbc.update("UPDATE customer.customer_legal_profile SET invoice_email = ? WHERE customer_id = ?",
                    "ke.toan@" + customer + ".example.com", customer);
        });
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 6);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.products SET tax_class = 'STANDARD' WHERE id = ?",
                cup.productId()));
        UUID orderId = confirmedOrders().pay(confirmedOrders().signedInBatches(customer, 3,
                ConfirmedOrders.Line.cartons(cup, 6, 6_000_000).withTax(BigDecimal.TEN))).orderId();
        List<UUID> batchIds = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        UUID first = handedOver(confirmedOrders().release(orderId, HCM, coordinator), ghn)[0];
        oc(body(post(BASE + "/shipments/" + first + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        UUID invoice = awaitDraft(orderId, "batch 1's invoice", "shipment_id = ?", first);

        OrderSummary second = WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator));
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders().sales(), DataScope.ALL, () -> context.getBean(
                DeliveryBatchService.class).changeWindow(confirmedOrders().sales(), orderId, batchIds.get(1),
                new DeliveryBatchService.WindowChange(today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST,
                        "The customer takes it now", null, consent)));
        UUID[] next = handedOver(second, ghtk);
        failedAndCameBack(next[0], "REFUSED");
        UUID caseId = receivedBack(next[0], null);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(releaseRefused(orderId)).as("batch 3 waits for the decision").isNotNull();

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelBecause("REFUSED", null)))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("batch 2 back and batch 3 never shipped: 8 of 12").isEqualTo(8);
        assertThat(shipmentStatus(first)).isEqualTo("DELIVERED");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE original_einvoice_id = ?",
                Long.class, invoice)).as("batch 1's invoice is neither reduced nor replaced").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class,
                next[0])).as("the shipment that came back was never invoiced").isZero();
        assertThat(settlement(orderId)).containsEntry("kind", "REMAINDER_CLOSED");
    }

    @Test
    @DisplayName("review lifecycle M2 / money M3 end to end: an order held for the customer is held for the failed "
            + "delivery at the receipt of a refused shipment - the CUSTOMER row suspended, open, never resolved by the "
            + "warehouse receiver; a hold Sales raise meanwhile is recorded the same way; the termination resolves "
            + "them all by the Sales user, and cancels the other shipment, labelled at dispatch: nothing more is sent")
    void anOtherHoldIsSuspendedUnderTheFailedDelivery() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID[] both = packedInTwo(order, false);
        String loadId = loadOf(confirmed(List.of(both[0]), truck5t), 1);
        loadAll(loadId, ghn);
        handOver(loadId).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        sales(body(post(ORDERS + "/" + orderId + "/hold"), "{\"reasonCode\":\"CUSTOMER\","
                + "\"note\":\"Khách hẹn lại lịch nhận\"}")).andExpect(status().isOk());
        failedAndCameBack(both[0], "REFUSED");

        UUID caseId = receivedBack(both[0], null);
        OrderSummary held = orders.findById(orderId).orElseThrow();
        assertThat(held.status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
        assertThat(openHolds(orderId)).containsExactlyInAnyOrder("DELIVERY_FAILED", "CUSTOMER");
        sales(body(post(ORDERS + "/" + orderId + "/hold"), "{\"reasonCode\":\"OTHER\","
                + "\"note\":\"Chờ kế toán đối chiếu\"}")).andExpect(status().isOk());
        assertThat(orders.findById(orderId).orElseThrow().lifecycle().holdReason()).as("the failed delivery's stands")
                .isEqualTo(HoldReason.DELIVERY_FAILED);
        assertThat(openHolds(orderId)).containsExactlyInAnyOrder("DELIVERY_FAILED", "CUSTOMER", "OTHER");

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelBecause("REFUSED", null)))
                .andExpect(status().isOk());
        assertThat(openHolds(orderId)).isEmpty();
        UUID decider = sales;
        assertThat(jdbc.queryForList("SELECT reason || ':' || (resolved_by = ?) FROM ordering.order_hold "
                + "WHERE order_id = ? ORDER BY reason", String.class, decider, orderId)).as("all by the Sales user")
                .containsExactly("CUSTOMER:true", "DELIVERY_FAILED:true", "OTHER:true");
        assertThat(orders.findById(orderId).orElseThrow().status()).as("nothing delivered, nothing more to send")
                .isEqualTo(OrderStatus.RETURNED);
        Await.until("the labelled shipment cancelled at dispatch", ASYNC,
                () -> "CANCELLED".equals(shipmentStatus(both[1])));
    }

    @Test
    @DisplayName("redelivery spec R1: goods of a waiting return, released from quarantine, are held for its case first "
            + "- another order of the SKU gets none - and freed by the termination")
    void goodsOfAWaitingCaseAreHeldForIt() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued cup = cupOf(customer);
        Sku sku = new Sku(cup.sku());
        var inventory = context.getBean(com.stockflow.inventory.api.InventoryService.class);
        OrderSummary order = ftlOrder(2, customer);
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "CUSTOMER_ABSENT");
        UUID caseId = receivedBack(shipment, null);

        releasedFromQuarantine(shipment);
        Await.until("the goods held for the case", ASYNC, () -> heldForCase(caseId) == 4);
        assertThat(inventory.availableToPromise(sku, "HCM")).as("promised to the waiting case").isZero();
        UUID other = confirmedOrders().pay(confirmedOrders().signed(customer, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, 2, 6_000_000))).orderId();
        assertThat(confirmedOrders().ship(other, HCM).fullyHeld()).as("nothing left for another order").isFalse();

        sales(body(post(failures(order.orderId()) + "/" + caseId + "/cancellation"), cancelBecause("REFUSED", null)))
                .andExpect(status().isOk());
        assertThat(heldForCase(caseId)).as("freed with the rest").isZero();
        assertThat(heldForOrder(order.orderId())).isZero();
    }

    @Test
    @DisplayName("Q-18 on a waiting return: a carton that comes back opened is recorded NOT_STOCKED and the case still "
            + "opens OPEN for the shipment's units")
    void anOpenedCartonStillOpensTheCase() throws Exception {
        UUID approver = staff("WAREHOUSE_MANAGER", HCM);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "WRONG_ADDRESS");
        var receipts = context.getBean(com.stockflow.procurement.internal.service.ReturnReceiptService.class);
        var clerk = new com.stockflow.common.security.CurrentUser(picker, "clerk",
                java.util.Set.of(com.stockflow.common.security.Role.WAREHOUSE_STAFF), java.util.Set.of(),
                DataScope.WAREHOUSE, java.util.Set.of("HCM"), java.util.Set.of(HCM));
        List<String> lpns = lpnsOf(shipment);
        WithCurrentUser.call(clerk, DataScope.WAREHOUSE, () -> {
            var draft = receipts.create(new com.stockflow.procurement.internal.service.ReturnReceiptService.Create(
                    shipment, null, "HCM-QC01", "back from the carrier"), picker);
            receipts.scan(draft.id(), lpns.get(0), "hộp bị mở", 1, picker);
            receipts.scan(draft.id(), lpns.get(1), null, picker);
            // Counted in part: someone other than the counter confirms it, with the manager's approval.
            return receipts.confirm(draft.id(), approver, true);
        });
        Await.until("the receipt on the case opened at the report", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM ordering.delivery_failure_case WHERE shipment_id = ? AND receipt_id IS NOT NULL",
                Long.class, shipment) == 1);

        JsonNode failure = data(sales(get(failures(order.orderId()))).andExpect(status().isOk())).get(0);
        assertThat(failure.path("status").asText()).isEqualTo("OPEN");
        assertThat(failure.path("awaitingDecision").asBoolean()).isTrue();
        assertThat(failure.path("lines").get(0).path("units").asInt()).as("the shipment's units, not the count")
                .isEqualTo(4);
        assertThat(failure.path("cartons").findValuesAsText("condition")).anyMatch(c -> c.startsWith("NOT_STOCKED"));
        assertThat(failure.path("cartons").findValuesAsText("quantity")).contains("1");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
    }

    @Test
    @DisplayName("redelivery spec r2: a shipment recorded as failed for OTHER and back - its receipt waits for "
            + "Sales; Sales phone the customer and terminate with cause REFUSED, recorded beside the OTHER")
    void aLoadCarriersReturnWaitsForSales() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID shipment = packed(order, false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn
                + "\",\"vehiclePlate\":\"51C-WR.12\",\"waybillNo\":\"WR-" + loadId + "\"}")).andExpect(status().isOk());
        loadAndSign(loadId, "51C-WR.12");
        failedAndCameBack(shipment, "OTHER");
        assertThat(shipmentStatus(shipment)).isEqualTo("RETURNED");

        UUID caseId = receivedBack(shipment, null);
        assertThat(caseRow(caseId)).containsEntry("status", "OPEN").containsEntry("failure_reason", "OTHER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ?", Long.class,
                orderId)).isZero();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelBecause("REFUSED", null)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT failure_reason, decided_cause FROM ordering.delivery_failure_case "
                + "WHERE id = ?", caseId)).containsEntry("failure_reason", "OTHER")
                .containsEntry("decided_cause", "REFUSED");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
        // WF-05 2026-12-03: delivered to nobody now - what waited at the dispatch area went into quarantine.
        for (String lpn : lpnsOf(shipment)) {
            assertThat(jdbc.queryForMap("SELECT location_code, stock_status FROM inventory.stock_package WHERE lpn = ?",
                    lpn)).containsEntry("location_code", "HCM-QC01").containsEntry("stock_status", "QUARANTINE");
        }
    }

    @Test
    @DisplayName("redelivery spec G1, r2: batch 1 reported back by the carrier as refused - batch 2 is not released "
            + "before the receipt (DELIVERY_FAILURE_DECISION_PENDING), nor while held after it; Sales find it was "
            + "the carrier's (OTHER) and terminate: batch 2 closes with the rest, the cause recorded beside the "
            + "carrier's REFUSED")
    void aReleaseWaitsForTheReceiptOfACustomerCausedReturn() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        UUID orderId = confirmedOrders().pay(confirmedOrders().signedInBatches(customer, 2,
                ConfirmedOrders.Line.cartons(cup, 4, 6_000_000))).orderId();
        UUID[] first = handedOver(confirmedOrders().release(orderId, HCM, coordinator), ghn);
        failedAndCameBack(first[0], "REFUSED");
        assertThat(orders.findById(orderId).orElseThrow().status())
                .as("held for Sales from the failure (WF-05 redelivery 2026-12-02)").isEqualTo(OrderStatus.ON_HOLD);

        assertThat(releaseRefused(orderId)).as("the receipt is still to come")
                .isEqualTo("DELIVERY_FAILURE_DECISION_PENDING");

        UUID caseId = receivedBack(first[0], null);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(releaseRefused(orderId)).as("held for Sales").isNotEqualTo("DELIVERY_FAILURE_DECISION_PENDING");

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), cancelBecause("OTHER", null)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT failure_reason, decided_cause FROM ordering.delivery_failure_case "
                + "WHERE id = ?", caseId)).containsEntry("failure_reason", "REFUSED")
                .containsEntry("decided_cause", "OTHER");
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("batch 1's units and batch 2's, never shipped").isEqualTo(8);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
        assertThat(settlement(orderId)).containsEntry("kind", "REMAINDER_CLOSED");
    }

    @Test
    @DisplayName("17 §4.15 step 62, review C1 / item 9: a refused shipment reported back opens its case at once - "
            + "OPEN, no receipt, Sales told - and Sales may terminate before the goods are back, on its basis (required: "
            + "400 without; AGREED - NOTICE waits for the goods and the answer period); the late receipt only books the "
            + "goods in: no hold, no second settlement, no second case")
    void aTerminationBeforeTheReceipt() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "REFUSED");

        UUID caseId = jdbc.queryForObject("SELECT id FROM ordering.delivery_failure_case WHERE shipment_id = ?",
                UUID.class, shipment);
        assertThat(jdbc.queryForMap("SELECT status, receipt_id, goods_back_at FROM ordering.delivery_failure_case "
                + "WHERE id = ?", caseId)).containsEntry("status", "OPEN").containsEntry("receipt_id", null)
                .containsEntry("goods_back_at", null);
        // WF-05 redelivery (team decision 2026-12-02): ON_HOLD from the failure, before the receipt.
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);
        JsonNode onItsWay = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(onItsWay.path("awaitingReceipt").asBoolean()).isTrue();
        assertThat(onItsWay.path("awaitingDecision").asBoolean()).isTrue();

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                "{\"note\":\"Khách huỷ\",\"cause\":\"REFUSED\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("basis"));
        // Review A1 (owner decision 8): by notice only once the goods are back and the answer period passed.
        assertThat(onItsWay.path("noticeAllowed").asBoolean()).isFalse();
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                "{\"note\":\"Khách không trả lời\",\"cause\":\"REFUSED\",\"basis\":\"NOTICE\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("basis"));
        JsonNode decided = data(sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                "{\"note\":\"Khách đồng ý huỷ phần chưa giao\",\"cause\":\"REFUSED\","
                        + "\"basis\":\"AGREED\"}")).andExpect(status().isOk()));
        assertThat(decided.path("terminationBasis").asText()).isEqualTo("AGREED");
        assertThat(jdbc.queryForObject("SELECT termination_basis FROM ordering.delivery_failure_case WHERE id = ?",
                String.class, caseId)).isEqualTo("AGREED");
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("the return on its way closed with the rest").isEqualTo(4);
        assertThat(settlementKinds(orderId)).containsExactly("REMAINDER_CLOSED");
        refusedBySql("UPDATE ordering.delivery_failure_case SET termination_basis = 'AGREED' WHERE id = ?", caseId);

        assertThat(receivedBack(shipment, null)).isEqualTo(caseId);
        assertThat(jdbc.queryForMap("SELECT status, goods_back_at IS NOT NULL AS back FROM "
                + "ordering.delivery_failure_case WHERE id = ?", caseId)).containsEntry("status", "CANCELLED")
                .containsEntry("back", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delivery_failure_case WHERE order_id = ?",
                Long.class, orderId)).isEqualTo(1L);
        assertThat(settlementKinds(orderId)).as("no second settlement, no second fee")
                .containsExactly("REMAINDER_CLOSED");
        assertThat(openHolds(orderId)).isEmpty();
        assertThat(orders.findById(orderId).orElseThrow().status()).isNotEqualTo(OrderStatus.ON_HOLD);
    }

    private List<String> settlementKinds(UUID orderId) {
        return jdbc.queryForList("SELECT kind FROM payment.order_settlement WHERE order_id = ? ORDER BY settled_at",
                String.class, orderId);
    }

    /** An order of 2 cartons with a shipping fee of 1,000,000 + 10% VAT, paid on signing, handed over whole. */
    private UUID[] shippedWithAFee(UUID customer) throws Exception {
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 2);
        UUID draft = confirmedOrders().draft(customer, List.of(ConfirmedOrders.Line.cartons(cup, 2, 6_000_000)));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, currency)
                    VALUES (?, ?, 'SHIPPING_FEE', NULL, 1000000, 10, 100000, 'VND')""", Identifiers.newId(), draft);
            jdbc.update("""
                    UPDATE ordering.customer_order SET total_amount = total_amount + 1100000,
                           tax_amount = tax_amount + 100000 WHERE id = ?""", draft);
        });
        ConfirmedOrders.Signed signed = confirmedOrders().sign(draft, ConfirmedOrders.paidOnSigning());
        OrderSummary order = confirmedOrders().release(confirmedOrders().pay(signed).orderId(), HCM, coordinator);
        UUID shipment = handedOver(order, ghn)[0];
        failedAndCameBack(shipment, "CUSTOMER_ABSENT");
        return new UUID[] {order.orderId(), receivedBack(shipment, null)};
    }

    @Test
    @DisplayName("open decision A1 (DeliveryFailureService.waivesShippingFeeOnTermination): a termination for a cause "
            + "of the customer's keeps the shipping fee owed; for a cause Sales found not to be the customer's the "
            + "returned shipment waives its Q-19 share - all of the fee, nothing of the order delivered")
    void theShippingFeeOnTerminationFollowsTheCause() throws Exception {
        // Two customers, two SKUs: goods put away while a case of the same SKU waits are held for that case first.
        UUID[] customers = shippedWithAFee(tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID[] carriers = shippedWithAFee(tx.execute(s -> ReferenceRows.customer(entityManager)));

        sales(body(post(failures(customers[0]) + "/" + customers[1] + "/cancellation"), cancelBecause("REFUSED", null)))
                .andExpect(status().isOk());
        sales(body(post(failures(carriers[0]) + "/" + carriers[1] + "/cancellation"), cancelBecause("OTHER", null)))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForMap("SELECT shipping_fee_waived_amount::bigint AS waived, refundable_amount::bigint "
                + "AS refundable FROM payment.order_settlement WHERE order_id = ?", customers[0]))
                .containsEntry("waived", 0L).containsEntry("refundable", 24_000_000L);
        assertThat(jdbc.queryForMap("SELECT shipping_fee_waived_amount::bigint AS waived, refundable_amount::bigint "
                + "AS refundable FROM payment.order_settlement WHERE order_id = ?", carriers[0]))
                .containsEntry("waived", 1_100_000L).containsEntry("refundable", 25_100_000L);
        assertThat(jdbc.queryForObject("SELECT shipping_fee_waived::bigint FROM ordering.order_remainder_closure "
                + "WHERE order_id = ?", Long.class, carriers[0])).as("what invoicing reads").isEqualTo(1_100_000L);
    }

    // ---- BE3-A: the delivery note -------------------------------------------------------------

    @Test
    @DisplayName("09 §4.2: a shipment's delivery note prints at dispatch before a vehicle is booked (lines to fill in) "
            + "and after the handover with the vehicle, the waybill, every LPN; another warehouse 403; a cancelled "
            + "shipment 409; none 404")
    void theDeliveryNote() throws Exception {
        OrderSummary order = ftlOrder(1);
        UUID shipment = packed(order, false)[0];
        String note = BASE + "/shipments/" + shipment + "/delivery-note";
        String code = jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class, shipment);
        List<String> lpns = jdbc.queryForList("""
                SELECT l.lpn FROM fulfillment.package p JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                 WHERE p.shipment_id = ? ORDER BY l.lpn""", String.class, shipment);
        String contract = jdbc.queryForObject("SELECT contract_number FROM ordering.sales_contract WHERE order_id = ? "
                + "AND status <> 'CANCELLED'", String.class, order.orderId());
        assertThat(lpns).isNotEmpty();
        // Each SKU carried is printed with its name (the customer's SKU's), looked up through product :: api.
        Map<String, Object> skuNamed = jdbc.queryForMap("""
                SELECT DISTINCT l.sku, c.name FROM fulfillment.package p
                  JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                  JOIN product.customer_skus c ON c.sku = l.sku
                 WHERE p.shipment_id = ?""", shipment);

        // At dispatch, no vehicle yet: the same form, the vehicle and the handover dotted lines.
        String before = pdfText(dispatch(get(note)).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andReturn().getResponse().getContentAsByteArray());
        assertThat(before).contains("BIÊN BẢN GIAO NHẬN HÀNG HÓA", "Số: " + code,
                "Căn cứ Đơn đặt hàng số " + order.orderNumber(),
                "Căn cứ Hợp đồng mua bán hàng hóa số " + contract, "(Giao hàng đợt 1)",
                "Xe: biển số ......", "Thời điểm bàn giao: ......", lpns.getFirst(),
                (String) skuNamed.get("name"), "Tổng cộng");
        // A SKU longer than its column is broken over two lines of the cell, so it is looked for without the break.
        assertThat(before.replace(" ", "")).contains((String) skuNamed.get("sku"));

        // Booked, loaded and signed: the vehicle, its waybill and the moment of the handover are on it.
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        book(loadId, ghn, "51C-246.80");
        loadAndSign(loadId, "51C-246.80");
        String loadCode = load(loadId).path("code").asText();
        String after = pdfText(dispatch(get(note)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        assertThat(after).contains("Chuyến " + loadCode + " - Xe tải Nhanh: biển số 51C-246.80; tài xế Tai",
                "mã vận đơn WB-" + loadId, lpns.getLast()).doesNotContain("Thời điểm bàn giao: ......");

        // Limited to the caller's warehouses, as every shipment read is.
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(note)).andExpect(status().isForbidden());
        dispatch(get(BASE + "/shipments/" + UUID.randomUUID() + "/delivery-note")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_NOT_FOUND"));

        // A cancelled shipment hands nothing over: no delivery note.
        UUID cancelled = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, package_count, ready_at,
                                                  cancelled_at, cancel_reason, created_at, created_by)
                VALUES (?, ?, 'CANCELLED', ?, ?, 1, NOW(), NOW(), 'order cancelled', NOW(), 'test')""",
                cancelled, order.orderId(), code + "-X", HCM));
        dispatch(get(BASE + "/shipments/" + cancelled + "/delivery-note")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_STATE_CONFLICT"));
    }

    @Test
    @DisplayName("WF04 G2 (17 §4.7 steps 23-24, BR-16; 08 BR-04, §6 'Địa chỉ giao không hợp lệ'): Sales hold the order "
            + "ADDRESS, change its delivery address to another of the customer's and release it; the change is in the "
            + "order's history; labelling a carton does not lock it any more (no first_labeled_at)")
    void salesChangeTheDeliveryAddressUntilTheFirstLabel() throws Exception {
        OrderSummary order = ftlOrder(1);
        UUID firstAddress = jdbc.queryForObject("SELECT id FROM customer.address WHERE customer_id = ? AND type = "
                + "'SHIPPING' ORDER BY is_default DESC, created_at LIMIT 1", UUID.class, order.customerId());
        UUID corrected = customers.addAddress(order.customerId(), sales, true, new SaveAddressCommand("SHIPPING",
                "Kho Đa Kao", "0907654321", "9 Hai Bà Trưng", null, "26737", "Phường Đa Kao", "79", "TP. Hồ Chí Minh",
                "VN", null, false, null)).addressId();
        String path = ORDERS + "/" + order.orderId() + "/shipping-address";
        // HOP-DONG-API-2 AC: the contract is signed - the change carries a note, the customer's consent (one of their
        // chat messages about the order) and the surcharge agreed before VAT, 0 here: nothing to charge.
        UUID consent = ChatRows.message(jdbc, tx, order.customerId(), order.orderId(), "CUSTOMER");
        java.util.function.Function<UUID, String> signed = address -> "{\"shippingAddressId\":\"" + address
                + "\",\"note\":\"Khach doi kho nhan\",\"evidenceMessageId\":\"" + consent + "\",\"surcharge\":0}";
        String toCorrected = signed.apply(corrected);

        // Sales' to change: not the warehouse's; an address not the customer's is not found.
        packer(body(put(path), toCorrected)).andExpect(status().isForbidden());
        sales(body(put(path), signed.apply(UUID.randomUUID())))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("ADDRESS_NOT_FOUND"));
        // After signing the consent and the surcharge are required.
        sales(body(put(path), "{\"shippingAddressId\":\"" + corrected + "\"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED"));

        // 08 §6: caught before the first label - held ADDRESS, corrected, released.
        sales(body(post(ORDERS + "/" + order.orderId() + "/hold"), "{\"reasonCode\":\"ADDRESS\","
                + "\"note\":\"Sai phường\"}")).andExpect(status().isOk());
        sales(body(put(path), toCorrected)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ON_HOLD"))
                .andExpect(jsonPath("$.data.shippingAddress.line1").value("9 Hai Bà Trưng"))
                .andExpect(jsonPath("$.data.shippingAddress.recipientName").value("Kho Đa Kao"));
        sales(body(post(ORDERS + "/" + order.orderId() + "/hold/resolution"),
                "{\"note\":\"Khách xác nhận địa chỉ mới\"}")).andExpect(status().isOk());
        // The same address again changes nothing and records nothing.
        sales(body(put(path), toCorrected)).andExpect(status().isOk());

        JsonNode history = data(sales(get(ORDERS + "/" + order.orderId() + "/history")).andExpect(status().isOk()));
        List<JsonNode> changes = new ArrayList<>();
        history.forEach(entry -> {
            if ("ADDRESS_CHANGE".equals(entry.path("type").asText())) {
                changes.add(entry);
            }
        });
        assertThat(changes).singleElement().satisfies(change -> {
            assertThat(change.path("newAddress").path("line1").asText()).isEqualTo("9 Hai Bà Trưng");
            assertThat(change.path("previousAddress").path("line1").asText()).isNotEqualTo("9 Hai Bà Trưng");
            assertThat(change.path("actorId").asText()).isEqualTo(sales.toString());
        });

        // A carton labelled: the label carries the corrected address and the order stays unlocked.
        UUID task = picked(order);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        // LC-KHOP-0212: a label no longer locks the order (first_labeled_at is not written; no tg_order_label_lock).
        assertThat(jdbc.queryForObject("SELECT first_labeled_at FROM ordering.customer_order WHERE id = ?",
                java.sql.Timestamp.class, order.orderId())).isNull();
    }

    private ResultActions reprintLpnLabel(UUID user, String role, String lpn) throws Exception {
        return as(user, role, body(post("/api/v1/inventory/stock-packages/labels"), "{\"format\":\"THERMAL_ROLL\","
                + "\"lpns\":[\"" + lpn + "\"]}").accept(MediaType.APPLICATION_PDF, MediaType.APPLICATION_JSON));
    }

    @Test
    @DisplayName("WF04 G1 (03 §4.1 step 4, 08 §6 'Nhãn LPN rách'): a carton picked for the order (CONSUMED at dispatch) "
            + "has its LPN label printed again by its LPN - before its check and while labelled in a shipment waiting "
            + "for its load - and no longer once that shipment is handed over")
    void aPickedCartonsLpnLabelIsPrintedAgainUntilHandover() throws Exception {
        OrderSummary order = ftlOrder(1);
        UUID task = picked(order);
        String lpn = CartonStationSupport.pickedLpns(jdbc, task).getFirst();
        assertThat(jdbc.queryForObject("SELECT status FROM inventory.stock_package WHERE lpn = ?", String.class, lpn))
                .isEqualTo("CONSUMED");

        // At the dispatch area, not checked yet: the warehouse staff reprint it, then scan it at the station.
        reprintLpnLabel(picker, "WAREHOUSE_STAFF", lpn).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF));
        // Checked, labelled and completed: its shipment waits at dispatch for its load - still the order's, still here.
        UUID shipment = CartonStationSupport.ship(this::packer, jdbc, json, task, null);
        assertThat(shipmentStatus(shipment)).isEqualTo("READY_TO_DISPATCH");
        reprintLpnLabel(coordinator, "WAREHOUSE_MANAGER", lpn).andExpect(status().isOk());
        // Another warehouse's clerk is refused before anything is said about the carton.
        reprintLpnLabel(dispatcherElsewhere, "WAREHOUSE_STAFF", lpn).andExpect(status().isForbidden());

        // Handed over: the carton left with the carrier, there is no LPN label to print any more.
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        book(loadId, ghn, "51C-135.79");
        loadAndSign(loadId, "51C-135.79");
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
        reprintLpnLabel(picker, "WAREHOUSE_STAFF", lpn).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STOCK_PACKAGE_TRANSITION"));
    }


    // ---- the vehicle's documents, the handover without scanning, "Gỡ lô khỏi xe" (decisions of 04/12/2026) -------

    /** The handover as the screen sends it for the load's latest print: every document ticked, or none. */
    private ResultActions confirm(String loadId, boolean ticked) throws Exception {
        JsonNode now = load(loadId);
        return dispatch(body(post(LOADS + "/" + loadId + "/handover"),
                HandoverFlow.body(now, now.path("version").asLong(), ticked, null)));
    }

    private static int pages(byte[] pdf) throws Exception {
        try (var document = Loader.loadPDF(pdf)) {
            return document.getNumberOfPages();
        }
    }

    private int rows(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    /** One order of one carton, packed: its shipment. */
    private UUID shipmentOfNewOrder() throws Exception {
        return packed(ftlOrder(1), false)[0];
    }

    @Test
    @DisplayName("a booked vehicle leaves by its documents (09 §4.2 step 8, decisions XUAT-PACK-THUTU / XUAT4-TICK / "
            + "XUAT4-XEP): nothing planned or cancelled prints; the pack is one PDF - a voucher per order by order "
            + "number, the manifest, a delivery note per shipment, the loading sheet - recorded with its hash; every "
            + "document ticked, the vehicle is DISPATCHED with loading_started_at set, package_count the parcels the plan "
            + "placed and no scan row; shipments HANDED_OVER, orders SHIPPED, plan DISPATCHED; again: as it is; after it "
            + "a copy still prints and is recorded")
    void aBookedVehicleLeavesByItsDocuments() throws Exception {
        OrderSummary orderA = ftlOrder(1);
        OrderSummary orderB = ftlOrder(1);
        UUID shipA = packed(orderA, false)[0];
        UUID shipB = packed(orderB, false)[0];
        JsonNode plan = confirmed(List.of(shipA, shipB), truck5t);
        assertThat(plan.path("vehicles")).hasSize(1);
        String loadId = loadOf(plan, 1);

        // PLANNED: no pack, nothing to miss; the pack is not printed for it (BR-37).
        JsonNode planned = load(loadId);
        assertThat(planned.hasNonNull("documentPack")).isFalse();
        assertThat(planned.path("missingForPack")).isEmpty();
        HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));

        book(loadId, ghn, "51C-111.11");
        JsonNode booked = load(loadId);
        String loadCode = booked.path("code").asText();
        assertThat(booked.path("status").asText()).isEqualTo("VEHICLE_BOOKED");
        assertThat(booked.hasNonNull("documentPack")).isFalse();
        assertThat(booked.path("missingForPack")).as("driver, plate and waybill number are on the load").isEmpty();

        // Only the warehouse prints it: not Sales, not another warehouse's staff.
        sales(post(LOADS + "/" + loadId + "/document-pack")).andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", post(LOADS + "/" + loadId + "/document-pack"))
                .andExpect(status().isForbidden());

        var response = HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isOk()).andReturn()
                .getResponse();
        assertThat(response.getContentType()).isEqualTo("application/pdf");
        assertThat(response.getHeader("Content-Disposition")).contains("attachment")
                .contains("bo-chung-tu-ban-giao-" + loadCode + ".pdf");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        byte[] pack = response.getContentAsByteArray();
        List<String> numbers = java.util.stream.Stream.of(orderA.orderNumber(), orderB.orderNumber()).sorted().toList();
        String text = pdfText(pack);
        assertThat(text).containsSubsequence("PHIẾU XUẤT KHO", "Số: " + loadCode + "/" + numbers.get(0),
                "PHIẾU XUẤT KHO", "Số: " + loadCode + "/" + numbers.get(1), "BIÊN BẢN BÀN GIAO HÀNG CHO HÃNG VẬN CHUYỂN",
                "BIÊN BẢN GIAO NHẬN HÀNG HÓA", "BIÊN BẢN GIAO NHẬN HÀNG HÓA", "PHIẾU XẾP HÀNG");
        assertThat(pages(pack)).as("2 vouchers, the manifest, 2 delivery notes, the loading sheet").isGreaterThanOrEqualTo(6);

        // The print is recorded: who, when, the load's status, a hash; its documents in page order.
        Map<String, Object> print = jdbc.queryForMap("SELECT id, printed_by, load_status, content_hash FROM "
                + "fulfillment.dispatch_load_document_print WHERE load_id = ?::uuid", loadId);
        assertThat(print).containsEntry("printed_by", dispatcher).containsEntry("load_status", "VEHICLE_BOOKED");
        assertThat((String) print.get("content_hash")).matches("[0-9a-f]{64}");
        assertThat(jdbc.queryForList("SELECT kind FROM fulfillment.dispatch_load_document_print_item WHERE print_id = ? "
                + "ORDER BY seq", String.class, print.get("id"))).containsExactly("ISSUE_VOUCHER", "ISSUE_VOUCHER",
                "MANIFEST", "DELIVERY_NOTE", "DELIVERY_NOTE", "LOADING_SHEET");
        JsonNode afterPrint = load(loadId);
        JsonNode documentPack = afterPrint.path("documentPack");
        assertThat(documentPack.path("printId").asText()).isEqualTo(print.get("id").toString());
        assertThat(documentPack.path("current").asBoolean()).isTrue();
        assertThat(documentPack.path("printedByName").asText()).isEqualTo("test-" + dispatcher);
        assertThat(documentPack.path("documents")).hasSize(6);
        assertThat(documentPack.path("documents").get(2).path("key").asText()).isEqualTo("MANIFEST");
        assertThat(documentPack.path("documents").get(2).path("refCode").asText()).isEqualTo(loadCode);
        assertThat(documentPack.path("documents").get(5).path("key").asText()).isEqualTo("LOADING_SHEET");
        assertThat(documentPack.path("documents").get(0).path("refCode").asText())
                .isEqualTo(loadCode + "/" + numbers.get(0));

        // The handover: not ticked, refused naming what is missing; a stale version; then every document ticked.
        confirm(loadId, false).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DOCUMENTS_NOT_CONFIRMED"))
                .andExpect(jsonPath("$.details.missing.length()").value(6));
        dispatch(body(post(LOADS + "/" + loadId + "/handover"), HandoverFlow.body(afterPrint,
                afterPrint.path("version").asLong() - 1, true, null))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        assertThat(shipmentStatus(shipA)).isEqualTo("READY_TO_DISPATCH");
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_document_confirmation WHERE print_id = ?",
                print.get("id"))).isZero();

        JsonNode dispatched = data(dispatch(body(post(LOADS + "/" + loadId + "/handover"), HandoverFlow.body(afterPrint,
                afterPrint.path("version").asLong(), true, "all papers ticked")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED")));
        assertThat(dispatched.path("handoverNote").asText()).isEqualTo("all papers ticked");
        Map<String, Object> row = jdbc.queryForMap("SELECT status, loading_started_by, dispatched_by, "
                + "carrier_representative, signature_ref, package_count, shipment_count, loading_started_at IS NOT NULL "
                + "AS loading_started FROM fulfillment.dispatch_load WHERE id = ?::uuid", loadId);
        assertThat(row).containsEntry("status", "DISPATCHED").containsEntry("loading_started_by", dispatcher)
                .containsEntry("dispatched_by", dispatcher).containsEntry("package_count", 2)
                .containsEntry("shipment_count", 2).containsEntry("loading_started", true)
                .containsEntry("carrier_representative", null).containsEntry("signature_ref", null);
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_package WHERE load_id = ?::uuid", loadId))
                .as("nobody scanned anything").isZero();
        assertThat(jdbc.queryForList("SELECT doc_key FROM fulfillment.dispatch_load_document_confirmation WHERE print_id = "
                + "?", String.class, print.get("id"))).hasSize(6).contains("MANIFEST", "LOADING_SHEET");
        assertThat(jdbc.queryForList("SELECT DISTINCT confirmed_by FROM fulfillment.dispatch_load_document_confirmation",
                UUID.class)).contains(dispatcher);
        assertThat(shipmentStatus(shipA)).isEqualTo("HANDED_OVER");
        assertThat(shipmentStatus(shipB)).isEqualTo("HANDED_OVER");
        assertThat(orders.findById(orderA.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(orders.findById(orderB.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
        JsonNode manifest = data(dispatch(get(LOADS + "/" + loadId + "/manifest")).andExpect(status().isOk()));
        assertThat(manifest.path("packageCount").asInt()).isEqualTo(2);
        assertThat(manifest.path("shipments").get(0).path("packages").get(0).path("loaded").asBoolean()).isFalse();
        assertThat(manifest.path("shipments").get(0).path("packages").get(0).path("sku").asText()).isNotBlank();

        // Again: answered as it is, nothing twice.
        confirm(loadId, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_document_confirmation WHERE print_id = ?",
                print.get("id"))).isEqualTo(6);
        // After the handover a copy still prints, and is recorded as a print of a vehicle that left.
        printed(loadId);
        assertThat(jdbc.queryForList("SELECT load_status FROM fulfillment.dispatch_load_document_print WHERE load_id = "
                + "?::uuid ORDER BY printed_at, id", String.class, loadId)).containsExactly("VEHICLE_BOOKED", "DISPATCHED");
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("the pack's documents one by one (09 BR-38, BR-39): the phiếu xuất kho of an order in the 02 - VT form, "
            + "the manifest as PDF and as a workbook grouped by order; 404 for an order not on the vehicle or a load "
            + "that does not exist; another warehouse 403")
    void theDocumentsOfAVehicle() throws Exception {
        OrderSummary orderA = ftlOrder(1);
        OrderSummary orderB = ftlOrder(1);
        UUID shipA = packed(orderA, false)[0];
        UUID shipB = packed(orderB, false)[0];
        String loadId = loadOf(confirmed(List.of(shipA, shipB), truck5t), 1);
        book(loadId, ghn, "51C-222.22");
        String loadCode = load(loadId).path("code").asText();
        String contract = jdbc.queryForObject("SELECT contract_number FROM ordering.sales_contract WHERE order_id = ? "
                + "AND status <> 'CANCELLED'", String.class, orderA.orderId());
        Map<String, Object> carton = jdbc.queryForMap("SELECT l.sku, c.name, l.picked_qty FROM fulfillment.package p "
                + "JOIN fulfillment.pick_line l ON l.id = p.pick_line_id JOIN product.customer_skus c ON c.sku = l.sku "
                + "WHERE p.shipment_id = ?", shipA);

        String voucherPath = LOADS + "/" + loadId + "/orders/" + orderA.orderId() + "/issue-voucher";
        var voucher = dispatch(get(voucherPath)).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF)).andReturn().getResponse();
        assertThat(voucher.getHeader("Content-Disposition")).contains("attachment").contains(".pdf");
        String text = pdfText(voucher.getContentAsByteArray());
        assertThat(text).containsSubsequence("Mẫu số: 02 - VT", "PHIẾU XUẤT KHO", "Số: " + loadCode + "/"
                        + orderA.orderNumber(), "Họ và tên người nhận hàng: Tai", "Xe tải Nhanh - 51C-222.22",
                "Lý do xuất kho: Xuất bán theo đơn hàng " + orderA.orderNumber() + ", hợp đồng số " + contract
                        + ", đợt giao 1", "Xuất tại kho (ngăn lô):", (String) carton.get("name"), "Cái",
                "Cộng", "Số chứng từ gốc kèm theo:", "Người lập phiếu", "test-" + dispatcher, "Người nhận hàng", "Tai",
                "Thủ kho", "Kế toán trưởng", "Giám đốc");
        assertThat(text.replace(" ", "")).contains((String) carton.get("sku"));
        assertThat(text).as("only this order's goods").doesNotContain(orderB.orderNumber());
        dispatch(get(LOADS + "/" + loadId + "/orders/" + UUID.randomUUID() + "/issue-voucher"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
        dispatch(get(LOADS + "/" + UUID.randomUUID() + "/orders/" + orderA.orderId() + "/issue-voucher"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(voucherPath)).andExpect(status().isForbidden());

        // The manifest as a PDF: both orders in number order, the carton by the code its label carries.
        String manifestText = pdfText(dispatch(get(LOADS + "/" + loadId + "/manifest.pdf")).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF)).andReturn().getResponse()
                .getContentAsByteArray());
        List<String> numbers = java.util.stream.Stream.of(orderA.orderNumber(), orderB.orderNumber()).sorted().toList();
        String label = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE shipment_id = ?",
                String.class, shipA);
        assertThat(manifestText).containsSubsequence("BIÊN BẢN BÀN GIAO HÀNG CHO HÃNG VẬN CHUYỂN", "Chuyến: " + loadCode,
                "Biển số xe", "51C-222.22", "Đơn hàng " + numbers.get(0), "Đơn hàng " + numbers.get(1),
                "ĐẠI DIỆN KHO", "ĐẠI DIỆN HÃNG VẬN CHUYỂN", "TÀI XẾ");
        assertThat(manifestText).contains(label + "-V1", "Cộng: 1 kiện").doesNotContain("Đã lên xe");

        // ... and as a workbook: the two sheets, one row per order and per carton.
        var xlsx = dispatch(get(LOADS + "/" + loadId + "/manifest.xlsx")).andExpect(status().isOk()).andReturn()
                .getResponse();
        assertThat(xlsx.getContentType()).contains("spreadsheetml");
        assertThat(xlsx.getHeader("Content-Disposition")).contains("bien-ban-ban-giao-" + loadCode + ".xlsx");
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(xlsx.getContentAsByteArray()))) {
            var byOrder = book.getSheet("Theo đơn");
            var byCarton = book.getSheet("Chi tiết kiện");
            assertThat(byOrder.getLastRowNum()).as("title, blank, header, two orders").isEqualTo(6);
            assertThat(byCarton.getLastRowNum()).isEqualTo(6);
            var cell = new org.apache.poi.ss.usermodel.DataFormatter();
            assertThat(cell.formatCellValue(byOrder.getRow(5).getCell(0))).isEqualTo(numbers.get(0));
            assertThat(cell.formatCellValue(byOrder.getRow(6).getCell(0))).isEqualTo(numbers.get(1));
        }
        dispatch(get(LOADS + "/" + UUID.randomUUID() + "/manifest.pdf")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));
        dispatch(get(LOADS + "/" + UUID.randomUUID() + "/manifest.xlsx")).andExpect(status().isNotFound());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(LOADS + "/" + loadId + "/manifest.xlsx"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("the pack asks what the paper needs (09 BR-37): driver, plate and waybill number each refused with its own "
            + "code and listed in missingForPack as they are typed; a carton waiting for its label to be printed again "
            + "blocks it (LABEL_REPRINT_NEEDED naming the label) and is listed as REPRINT")
    void thePackNeedsTheVehiclesFacts() throws Exception {
        UUID shipment = shipmentOfNewOrder();
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        dispatch(body(post(LOADS + "/" + loadId + "/booking"), "{\"agreedPrice\":1500000,\"carrierId\":\"" + ghn + "\"}"))
                .andExpect(status().isOk());
        assertThat(load(loadId).path("missingForPack")).extracting(JsonNode::asText)
                .containsExactly("DRIVER", "PLATE", "WAYBILL");

        HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_WAYBILL_MISSING"));
        dispatch(body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"WB-PACK-1\"}")).andExpect(status().isOk());
        assertThat(load(loadId).path("missingForPack")).extracting(JsonNode::asText).containsExactly("DRIVER", "PLATE");
        HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DRIVER_MISSING"));
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\"Tai\"}")).andExpect(status().isOk());
        assertThat(load(loadId).path("missingForPack")).extracting(JsonNode::asText).containsExactly("PLATE");
        HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLATE_MISSING"));
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_document_print WHERE load_id = ?::uuid", loadId))
                .as("a refused print records nothing").isZero();
        dispatch(body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"WB-PACK-1\",\"vehiclePlate\":\"51C-333.33\"}"))
                .andExpect(status().isOk());
        assertThat(load(loadId).path("missingForPack")).isEmpty();

        // A carton labelled the old way is printed again first (LC-REPRINT-XE).
        UUID parcel = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ?", UUID.class,
                shipment);
        String label = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE id = ?", String.class, parcel);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.package SET legacy_label = TRUE WHERE id = ?", parcel));
        assertThat(load(loadId).path("missingForPack")).extracting(JsonNode::asText).containsExactly("REPRINT");
        HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LABEL_REPRINT_NEEDED"))
                .andExpect(jsonPath("$.details.labelCodes[0]").value(label + "-V1"));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.package SET legacy_label = FALSE WHERE id = ?", parcel));
        printed(loadId);
    }

    @Test
    @DisplayName("the handover confirms the latest print while it is current (09 BR-18, BR-37, XUAT4-INLAI): none printed "
            + "409 LOAD_DOCUMENTS_NOT_PRINTED; another print than the latest, or a changed driver / plate / waybill "
            + "number, 409 LOAD_DOCUMENTS_OUTDATED (documentPack.current false, details.printedAt) until printed again; "
            + "a carton to reprint 409 LABEL_REPRINT_NEEDED with the print still current; nothing changes on any refusal")
    void theHandoverConfirmsACurrentPrint() throws Exception {
        UUID shipment = shipmentOfNewOrder();
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        book(loadId, ghn, "51C-444.44");

        // Nothing printed.
        JsonNode booked = load(loadId);
        dispatch(body(post(LOADS + "/" + loadId + "/handover"), "{\"version\":" + booked.path("version").asLong()
                + ",\"printId\":\"" + UUID.randomUUID() + "\",\"confirmedDocuments\":[]}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DOCUMENTS_NOT_PRINTED"));

        // A print that is not the latest.
        printed(loadId);
        String first = load(loadId).path("documentPack").path("printId").asText();
        JsonNode firstPack = load(loadId);
        printed(loadId);
        assertThat(load(loadId).path("documentPack").path("printId").asText()).isNotEqualTo(first);
        dispatch(body(post(LOADS + "/" + loadId + "/handover"), HandoverFlow.body(firstPack,
                firstPack.path("version").asLong(), true, null))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DOCUMENTS_OUTDATED"))
                .andExpect(jsonPath("$.details.printedAt").isNotEmpty());

        // The driver, the waybill number and the plate each make the print outdated; printing again makes it current.
        dispatch(body(put(LOADS + "/" + loadId + "/driver"), "{\"driverName\":\"Hung\"}")).andExpect(status().isOk());
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isFalse();
        confirm(loadId, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DOCUMENTS_OUTDATED"));
        printed(loadId);
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isTrue();
        dispatch(body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"WB-OTHER-1\"}")).andExpect(status().isOk());
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isFalse();
        printed(loadId);
        dispatch(body(put(LOADS + "/" + loadId + "/waybill"), "{\"waybillNo\":\"WB-OTHER-1\",\"vehiclePlate\":\"51C-555.55\"}"))
                .andExpect(status().isOk());
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isFalse();
        printed(loadId);
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isTrue();

        // A label printed again later does not change the paper, but the carton blocks the handover until it is printed.
        UUID parcel = jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE shipment_id = ?", UUID.class,
                shipment);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.package SET legacy_label = TRUE WHERE id = ?", parcel));
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isTrue();
        confirm(loadId, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LABEL_REPRINT_NEEDED"));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.package SET legacy_label = FALSE WHERE id = ?", parcel));

        assertThat(shipmentStatus(shipment)).as("every refusal changed nothing").isEqualTo("READY_TO_DISPATCH");
        assertThat(jdbc.queryForObject("SELECT loading_started_at IS NULL FROM fulfillment.dispatch_load WHERE id = "
                + "?::uuid", Boolean.class, loadId)).isTrue();
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_document_confirmation c JOIN "
                + "fulfillment.dispatch_load_document_print p ON p.id = c.print_id WHERE p.load_id = ?::uuid", loadId))
                .isZero();
        confirm(loadId, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
    }

    @Test
    @DisplayName("an address changed after the print makes the pack outdated (BR-37, XUAT4-INLAI): Sales change the "
            + "delivery address of an order on a booked vehicle; the vehicle's pack must be printed again")
    void anAddressChangeOutdatesThePack() throws Exception {
        OrderSummary order = ftlOrder(1);
        UUID shipment = packed(order, false)[0];
        String loadId = loadOf(confirmed(List.of(shipment), truck5t), 1);
        book(loadId, ghn, "51C-666.66");
        printed(loadId);
        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isTrue();

        UUID corrected = customers.addAddress(order.customerId(), sales, true, new SaveAddressCommand("SHIPPING",
                "Kho Đa Kao", "0907654321", "9 Hai Bà Trưng", null, "26737", "Phường Đa Kao", "79", "TP. Hồ Chí Minh",
                "VN", null, false, null)).addressId();
        UUID consent = ChatRows.message(jdbc, tx, order.customerId(), order.orderId(), "CUSTOMER");
        sales(body(put(ORDERS + "/" + order.orderId() + "/shipping-address"), "{\"shippingAddressId\":\"" + corrected
                + "\",\"note\":\"Khach doi kho nhan\",\"evidenceMessageId\":\"" + consent + "\",\"surcharge\":0}"))
                .andExpect(status().isOk());

        assertThat(load(loadId).path("documentPack").path("current").asBoolean()).isFalse();
        confirm(loadId, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DOCUMENTS_OUTDATED"));
    }

    @Test
    @DisplayName("a vehicle is handed over from BOOKED with the check 'start loading' made: left-behind parcels split into a "
            + "new shipment at the first handover (09 §4.2 step 3 edge), after the pack was printed - and the pack's "
            + "delivery note lists only the carton the plan placed; the order is PARTIALLY_FULFILLED")
    void leftBehindSplitsAtTheHandover() throws Exception {
        OrderSummary order = ftlOrder(2);
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", order.orderId()));
        UUID shipment = packed(order, false)[0];
        JsonNode plan = plan(List.of(shipment), truck5t);
        plan = step(plan, "/calculation", version(plan));
        List<String> parcels = plan.path("packages").findValuesAsText("packageId");
        plan = leaveOnTray(plan, parcels.get(0), parcels.get(1));
        plan = step(plan, "/confirmation", version(plan));
        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-777.00");
        String stays = jdbc.queryForObject("SELECT lpn FROM fulfillment.package WHERE id = ?::uuid", String.class,
                parcels.get(1));
        String goes = jdbc.queryForObject("SELECT lpn FROM fulfillment.package WHERE id = ?::uuid", String.class,
                parcels.get(0));

        // Printed before the split: the shipment still holds both cartons, the pack lists the one on the vehicle.
        String pack = pdfText(printed(loadId));
        assertThat(pack).contains(goes).doesNotContain(stays);
        assertThat(jdbc.queryForObject("SELECT shipment_id FROM fulfillment.package WHERE id = ?::uuid", UUID.class,
                parcels.get(1))).isEqualTo(shipment);

        confirm(loadId, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        UUID rest = jdbc.queryForObject("SELECT shipment_id FROM fulfillment.package WHERE id = ?::uuid", UUID.class,
                parcels.get(1));
        assertThat(rest).as("split off at the handover").isNotEqualTo(shipment);
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
        assertThat(shipmentStatus(rest)).isEqualTo("READY_TO_DISPATCH");
        assertThat(jdbc.queryForObject("SELECT package_count FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                Integer.class, loadId)).isEqualTo(1);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
    }

    @Test
    @DisplayName("an order that may not ship in parts, with units outside the plan, is refused when its vehicle is "
            + "confirmed (409 ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED) - all or nothing: nothing split, nothing recorded, "
            + "the vehicle not started, the plan still reopened")
    void partialRefusedAtTheHandover() throws Exception {
        OrderSummary order = ftlOrder(2);
        UUID[] shipments = packedInTwo(order, false);
        JsonNode plan = confirmed(List.of(shipments[0]), truck5t);
        allowPartial(order, false);
        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-888.88");
        printed(loadId);

        confirm(loadId, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"));
        assertThat(load(loadId).path("status").asText()).isEqualTo("VEHICLE_BOOKED");
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_document_confirmation c JOIN "
                + "fulfillment.dispatch_load_document_print p ON p.id = c.print_id WHERE p.load_id = ?::uuid", loadId)).isZero();
        assertThat(shipmentStatus(shipments[0])).isEqualTo("READY_TO_DISPATCH");
        JsonNode now = data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
        assertThat(step(now, "/reopening", "{\"expectedVersion\":" + now.path("version").asLong()
                + ",\"reason\":\"take the whole order\"}").path("status").asText()).isEqualTo("PLANNED");
    }

    @Test
    @DisplayName("LP-3 without scanning: one shipment on two booked vehicles waits at the first handover and leaves with the "
            + "second; goods_left_at is set at the first (the order is then no longer cancelled), the plan is DISPATCHED "
            + "with the last vehicle, and a plain reopening of the plan is refused from the first handover on")
    void aShipmentOnTwoBookedVehicles() throws Exception {
        OrderSummary order = ftlOrder(2);
        UUID shipment = packed(order, true)[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        book(v1, ghn, "51C-100.01");
        book(v2, ghtk, "51C-100.02");
        String planId = plan.path("loadPlanId").asText();

        // Booked, printed, not handed over: the plan can still be reopened and the order cancelled.
        printed(v1);
        assertThat(jdbc.queryForObject("SELECT goods_left_at IS NULL AND loading_started_at IS NULL FROM "
                + "ordering.customer_order WHERE id = ?", Boolean.class, order.orderId())).isTrue();

        confirm(v1, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        assertThat(shipmentStatus(shipment)).as("its other vehicle has not left").isEqualTo("READY_TO_DISPATCH");
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.PACKED);
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT goods_left_at IS NOT NULL AND loading_started_at IS NOT NULL FROM "
                + "ordering.customer_order WHERE id = ?", Boolean.class, order.orderId())).isTrue();
        sales(body(post(ORDERS + "/" + order.orderId() + "/admin-cancellation"),
                "{\"reasonCode\":\"CUSTOMER_REQUEST\",\"note\":\"customer changed its mind\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("ORDER_ALREADY_LOADING"));
        JsonNode now = data(dispatch(get(PLANS + "/" + planId)).andExpect(status().isOk()));
        dispatch(body(post(PLANS + "/" + planId + "/reopening"), "{\"expectedVersion\":" + now.path("version").asLong()
                + ",\"reason\":\"x\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_LOADING_STARTED"));

        printed(v2);
        confirm(v2, true).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT status, load_id, carrier_id FROM fulfillment.shipment WHERE id = ?", shipment))
                .containsEntry("status", "HANDED_OVER").containsEntry("load_id", UUID.fromString(v2))
                .containsEntry("carrier_id", ghtk);
        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
    }

    @Test
    @DisplayName("an order cancelled on a confirmed plan whose vehicles have not left (LC-HUY, LC-SAUXEP-0212, XUAT4-HUY-XEP): "
            + "the whole plan reopens and its booked vehicle is cancelled with the booking flagged to be cancelled with the "
            + "carrier; nothing is loaded so nothing waits to be unloaded; the other order's shipment waits at dispatch and "
            + "the cancelled vehicle prints no pack")
    void anOrderCancelledBeforeAnyVehicleLeft() throws Exception {
        OrderSummary doomedOrder = ftlOrder(1);
        UUID doomed = packed(doomedOrder, false)[0];
        UUID kept = shipmentOfNewOrder();
        JsonNode plan = confirmed(List.of(doomed, kept), truck5t);
        String loadId = loadOf(plan, 1);
        book(loadId, ghn, "51C-999.02");
        printed(loadId);

        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(doomedOrder.orderId(),
                doomedOrder.orderNumber(), DemoData.CUSTOMER_ID, "PACKED", "OTHER", "test", BigDecimal.ZERO,
                BigDecimal.ZERO, "VND", coordinator, Instant.now())));
        Await.until("the cancelled order's shipment is cancelled", ASYNC, () -> "CANCELLED".equals(shipmentStatus(doomed)));

        JsonNode after = load(loadId);
        assertThat(after.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(after.path("carrierBookingToCancel").asBoolean()).isTrue();
        assertThat(after.path("pendingUnloads")).isEmpty();
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_unload WHERE load_id = ?::uuid", loadId)).isZero();
        assertThat(planStatus(plan)).isEqualTo("PLANNED");
        assertThat(shipmentStatus(kept)).isEqualTo("READY_TO_DISPATCH");
        HandoverFlow.print(this::dispatch, LOADS, loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        assertThat(rows("SELECT count(*) FROM fulfillment.load_plan_package WHERE shipment_id = ? AND active", kept))
                .as("the reopened plan still holds the other order's parcel, to be planned again").isEqualTo(1);
    }

    // ---- "Gỡ lô khỏi xe" (09 BR-40, decision XUAT5-GOLO) -----------------------------------------------------

    @Test
    @DisplayName("Gỡ lô khỏi xe: shipments leave a BOOKED vehicle and its plan without cancelling the vehicle - it stays "
            + "VEHICLE_BOOKED with its booking and a new layout, the cartons wait at the dispatch area for another plan "
            + "(REMOVED_FROM_VEHICLE), the printed pack is outdated and printed again; refused: a stale version, a shipment "
            + "not on the vehicle, every shipment of it, a vehicle not booked, an order that may not ship in parts "
            + "(nothing changed) until every lot of it goes")
    void takingShipmentsOffABookedVehicle() throws Exception {
        UUID shipA = shipmentOfNewOrder();
        UUID shipB = shipmentOfNewOrder();
        OrderSummary partial = ftlOrder(2);
        UUID[] parts = packedInTwo(partial, false);
        JsonNode plan = confirmed(List.of(shipA, shipB, parts[0], parts[1]), truck5t);
        assertThat(plan.path("vehicles")).hasSize(1);
        allowPartial(partial, false);
        String loadId = loadOf(plan, 1);
        String removals = LOADS + "/" + loadId + "/shipment-removals";

        // Not booked: nothing to take off yet.
        dispatch(body(post(removals), "{\"expectedVersion\":0,\"shipmentIds\":[\"" + shipB + "\"]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        book(loadId, ghn, "51C-120.01");
        printed(loadId);
        JsonNode booked = load(loadId);
        long version = booked.path("version").asLong();
        assertThat(booked.path("shipments")).hasSize(4);
        assertThat(booked.path("documentPack").path("current").asBoolean()).isTrue();

        // Refusals, each changing nothing.
        dispatch(body(post(removals), "{\"expectedVersion\":" + (version - 1) + ",\"shipmentIds\":[\"" + shipB + "\"]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        dispatch(body(post(removals), "{\"expectedVersion\":" + version + ",\"shipmentIds\":[\"" + UUID.randomUUID()
                + "\"]}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("shipmentIds"));
        dispatch(body(post(removals), "{\"expectedVersion\":" + version + ",\"shipmentIds\":[]}"))
                .andExpect(status().isBadRequest());
        dispatch(body(post(removals), "{\"expectedVersion\":" + version + ",\"shipmentIds\":[\"" + shipA + "\",\"" + shipB
                + "\",\"" + parts[0] + "\",\"" + parts[1] + "\"]}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        // The order that may not ship in parts has two lots in the plan: one alone cannot go.
        dispatch(body(post(removals), "{\"expectedVersion\":" + version + ",\"shipmentIds\":[\"" + parts[0] + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED"));
        sales(body(post(removals), "{\"expectedVersion\":" + version + ",\"shipmentIds\":[\"" + shipB + "\"]}"))
                .andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(removals), "{\"expectedVersion\":" + version
                + ",\"shipmentIds\":[\"" + shipB + "\"]}")).andExpect(status().isForbidden());
        JsonNode unchanged = load(loadId);
        assertThat(unchanged.path("version").asLong()).isEqualTo(version);
        assertThat(unchanged.path("shipments")).hasSize(4);
        assertThat(unchanged.path("documentPack").path("current").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_package WHERE active AND shipment_id "
                + "IN (?, ?, ?, ?)", Integer.class, shipA, shipB, parts[0], parts[1])).isEqualTo(4);

        // Both lots of the order go together, with a note; the vehicle keeps the other two.
        JsonNode after = data(dispatch(body(post(removals), "{\"expectedVersion\":" + version + ",\"shipmentIds\":[\""
                + parts[0] + "\",\"" + parts[1] + "\"],\"note\":\"the customer asked for the whole order later\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("VEHICLE_BOOKED")));
        assertThat(after.path("loadId").asText()).isEqualTo(loadId);
        assertThat(after.path("carrierId").asText()).isEqualTo(ghn.toString());
        assertThat(after.path("vehiclePlate").asText()).isEqualTo("51C-120.01");
        assertThat(after.path("shipments")).extracting(s -> s.path("shipmentId").asText())
                .containsExactlyInAnyOrder(shipA.toString(), shipB.toString());
        assertThat(after.path("pendingUnloads")).isEmpty();
        assertThat(after.path("documentPack").path("current").asBoolean()).as("its parcels changed").isFalse();
        assertThat(rows("SELECT count(*) FROM fulfillment.dispatch_load_unload WHERE load_id = ?::uuid", loadId)).isZero();
        for (UUID shipment : List.of(parts[0], parts[1])) {
            assertThat(shipmentStatus(shipment)).isEqualTo("READY_TO_DISPATCH");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load_shipment WHERE shipment_id = ? "
                    + "AND active", Integer.class, shipment)).isZero();
            assertThat(jdbc.queryForList("SELECT release_reason FROM fulfillment.load_plan_package WHERE shipment_id = ?",
                    String.class, shipment)).containsOnly("REMOVED_FROM_VEHICLE");
        }
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).contains(parts[0].toString(), parts[1].toString());
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load WHERE load_plan_vehicle_id = "
                + "(SELECT load_plan_vehicle_id FROM fulfillment.dispatch_load WHERE id = ?::uuid)", Integer.class, loadId))
                .as("no replacement load").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = 'dispatch-load' AND "
                + "resource_id = ? AND outcome = 'SUCCESS'", Integer.class, loadId)).isPositive();

        // The paper no longer says what the vehicle carries: print again, then the vehicle leaves with what is left.
        confirm(loadId, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_DOCUMENTS_OUTDATED"));
        String repack = pdfText(printed(loadId));
        assertThat(repack).doesNotContain(partial.orderNumber());
        confirm(loadId, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        assertThat(shipmentStatus(shipA)).isEqualTo("HANDED_OVER");
        assertThat(shipmentStatus(parts[0])).isEqualTo("READY_TO_DISPATCH");
        assertThat(planStatus(plan)).as("a vehicle left: the plan lock holds").isEqualTo("DISPATCHED");
    }

    // ---- "Thử quét" at a vehicle: what a code is, writing nothing ---------------------------------------------

    @Test
    @DisplayName("Thử quét at a vehicle (09 §4.2 step 5): an LPN, a label with its version - current or old - the label of a "
            + "carton on another vehicle, a code nobody knows, a carton of a warehouse the caller is not assigned to "
            + "(UNKNOWN), a removed carton; a blank or over-long code is 400; no row of any table changes, no audit line")
    void scanPreviewAtAVehicle() throws Exception {
        UUID shipA = shipmentOfNewOrder();
        UUID shipB = shipmentOfNewOrder();
        String v1 = loadOf(confirmed(List.of(shipA), truck5t), 1);
        String v2 = loadOf(confirmed(List.of(shipB), truck5t), 1);
        book(v1, ghn, "51C-130.01");
        Map<String, Object> a = jdbc.queryForMap("SELECT label_code, lpn, package_no, status FROM fulfillment.package "
                + "WHERE shipment_id = ?", shipA);
        Map<String, Object> b = jdbc.queryForMap("SELECT id, label_code, pack_id FROM fulfillment.package WHERE shipment_id = ?",
                shipB);
        String codeA = (String) a.get("label_code");
        String preview = LOADS + "/" + v1 + "/scan-preview?code=";
        String loadCode1 = load(v1).path("code").asText();
        String loadCode2 = load(v2).path("code").asText();
        Map<String, Object> sku = jdbc.queryForMap("SELECT l.sku, l.picked_qty FROM fulfillment.package p JOIN "
                + "fulfillment.pick_line l ON l.id = p.pick_line_id WHERE p.shipment_id = ?", shipA);
        String shipmentCode = jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class, shipA);
        String orderNumber = jdbc.queryForObject("SELECT k.order_number FROM fulfillment.package p JOIN fulfillment.pack c "
                + "ON c.id = p.pack_id JOIN fulfillment.pick k ON k.id = c.pick_id WHERE p.shipment_id = ?", String.class,
                shipA);

        List<String> tables = List.of("fulfillment.dispatch_load", "fulfillment.dispatch_load_shipment",
                "fulfillment.dispatch_load_package", "fulfillment.package", "fulfillment.shipment", "platform.audit_log",
                "fulfillment.dispatch_load_document_print");
        Map<String, Integer> before = new HashMap<>();
        tables.forEach(t -> before.put(t, rows("SELECT count(*) FROM " + t)));
        long version = load(v1).path("version").asLong();

        // The label of a carton on this vehicle, with its version: the newest.
        dispatch(get(preview + codeA + "-V1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("LABEL")).andExpect(jsonPath("$.data.labelCode").value(codeA))
                .andExpect(jsonPath("$.data.lpn").value((String) a.get("lpn")))
                .andExpect(jsonPath("$.data.scannedVersion").value(1)).andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.current").value(true))
                .andExpect(jsonPath("$.data.orderNumber").value(orderNumber))
                .andExpect(jsonPath("$.data.packageNo").value(a.get("package_no")))
                .andExpect(jsonPath("$.data.sku").value((String) sku.get("sku")))
                .andExpect(jsonPath("$.data.quantity").value(sku.get("picked_qty")))
                .andExpect(jsonPath("$.data.cartonStatus").value("LABELED"))
                .andExpect(jsonPath("$.data.shipmentCode").value(shipmentCode))
                .andExpect(jsonPath("$.data.loadCode").value(loadCode1)).andExpect(jsonPath("$.data.inThisContext").value(true));
        // Without a version it means the newest; the LPN says which carton, with no version to compare.
        dispatch(get(preview + codeA.toLowerCase())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("LABEL")).andExpect(jsonPath("$.data.current").value(true))
                .andExpect(jsonPath("$.data.scannedVersion").doesNotExist());
        dispatch(get(preview + a.get("lpn"))).andExpect(status().isOk()).andExpect(jsonPath("$.data.kind").value("LPN"))
                .andExpect(jsonPath("$.data.labelCode").value(codeA)).andExpect(jsonPath("$.data.current").doesNotExist())
                .andExpect(jsonPath("$.data.inThisContext").value(true));

        // The label of a carton on another vehicle.
        dispatch(get(preview + b.get("label_code") + "-V1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("LABEL")).andExpect(jsonPath("$.data.loadCode").value(loadCode2))
                .andExpect(jsonPath("$.data.inThisContext").value(false));

        // A label printed again: the old version is not the newest (nothing else changes for the preview).
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.package SET label_version = 2 WHERE shipment_id = ?",
                shipA));
        dispatch(get(preview + codeA + "-V1")).andExpect(status().isOk()).andExpect(jsonPath("$.data.current").value(false))
                .andExpect(jsonPath("$.data.scannedVersion").value(1)).andExpect(jsonPath("$.data.currentVersion").value(2));
        dispatch(get(preview + codeA + "-V2")).andExpect(status().isOk()).andExpect(jsonPath("$.data.current").value(true));
        dispatch(get(preview + codeA + "-V3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("UNKNOWN")).andExpect(jsonPath("$.data.labelCode").doesNotExist());

        // Unknown codes; the shape of the request.
        dispatch(get(preview + "NOT-A-CARTON-9")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("UNKNOWN")).andExpect(jsonPath("$.data.code").value("NOT-A-CARTON-9"))
                .andExpect(jsonPath("$.data.inThisContext").value(false)).andExpect(jsonPath("$.data.orderNumber")
                        .doesNotExist());
        dispatch(get(LOADS + "/" + v1 + "/scan-preview").param("code", "  ")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        dispatch(get(preview + "X".repeat(65))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        dispatch(get(LOADS + "/" + UUID.randomUUID() + "/scan-preview?code=x")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(preview + codeA)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));

        // A carton of another warehouse is unknown to a caller not assigned to it, not named (BR-SEC-002).
        UUID pick = jdbc.queryForObject("SELECT pick_id FROM fulfillment.pack WHERE id = ?", UUID.class, b.get("pack_id"));
        UUID home = jdbc.queryForObject("SELECT warehouse_id FROM fulfillment.pick WHERE id = ?", UUID.class, pick);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.pick SET warehouse_id = ? WHERE id = ?",
                elsewhereWarehouse, pick));
        try {
            dispatch(get(preview + b.get("label_code") + "-V1")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.kind").value("UNKNOWN")).andExpect(jsonPath("$.data.loadCode")
                            .doesNotExist());
        } finally {
            tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.pick SET warehouse_id = ? WHERE id = ?", home, pick));
        }

        // It wrote nothing: not a row, not a version, not an audit line.
        tables.forEach(t -> assertThat(rows("SELECT count(*) FROM " + t)).as(t).isEqualTo(before.get(t)));
        assertThat(load(v1).path("version").asLong()).isEqualTo(version);
        sales(get(preview + codeA)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Thử quét of a carton removed at the check station: the label is still known, its status says REMOVED and "
            + "it is on no vehicle")
    void scanPreviewOfARemovedCarton() throws Exception {
        UUID shipA = shipmentOfNewOrder();
        String v1 = loadOf(confirmed(List.of(shipA), truck5t), 1);
        book(v1, ghn, "51C-130.02");
        OrderSummary other = ftlOrder(1);
        UUID task = picked(other);
        packer(post(BASE + "/tasks/" + task + "/packing-start")).andExpect(status().isOk());
        Map<String, Object> carton = jdbc.queryForMap("SELECT p.lpn, p.label_code FROM fulfillment.package p JOIN "
                + "fulfillment.pack k ON k.id = p.pack_id WHERE k.pick_id = ?", task);
        packer(body(post(BASE + "/tasks/" + task + "/cartons/" + carton.get("lpn") + "/removal"),
                "{\"note\":\"crushed\"}")).andExpect(status().isOk());

        dispatch(get(LOADS + "/" + v1 + "/scan-preview?code=" + carton.get("label_code") + "-V1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("LABEL")).andExpect(jsonPath("$.data.cartonStatus").value("REMOVED"))
                .andExpect(jsonPath("$.data.inThisContext").value(false)).andExpect(jsonPath("$.data.loadCode").doesNotExist());
    }

    private static String pdfText(byte[] pdf) throws Exception {
        try (var document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }

    // ---- WF04 demo flow: each step puts the record it touched on top of the next page's list -----------------------

    /** The id of the first row of a list ({@code idField} of {@code data.items[0]}). */
    private String first(ResultActions list, String idField) throws Exception {
        return data(list.andExpect(status().isOk())).path("items").path(0).path(idField).asText();
    }

    private String topTask() throws Exception {
        return first(oc(get(BASE + "/tasks").param("warehouseId", HCM.toString()).param("size", "5")), "taskId");
    }

    private String topCheck(String status) throws Exception {
        return first(packer(get(BASE + "/packing-queue").param("warehouseId", HCM.toString()).param("size", "5")
                .param("status", status)), "taskId");
    }

    private String topShipment() throws Exception {
        return first(dispatch(get(BASE + "/shipments").param("warehouseId", HCM.toString()).param("size", "5")),
                "shipmentId");
    }

    private String topPlan() throws Exception {
        return first(dispatch(get(PLANS).param("warehouseId", HCM.toString()).param("size", "5")), "loadPlanId");
    }

    private String topLoad() throws Exception {
        return first(dispatch(get(LOADS).param("warehouseId", HCM.toString()).param("size", "5")), "loadId");
    }

    private void scanLine(UUID task, Map<String, Object> line) throws Exception {
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan") + "\"}"))
                .andExpect(status().isOk());
    }

    private UUID openTask(OrderSummary order) throws Exception {
        return UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + order.orderId()
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId")
                .asText());
    }

    private List<Map<String, Object>> linesOf(UUID task) {
        return jdbc.queryForList("SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ? "
                + "ORDER BY sequence_no, id", task);
    }

    @Test
    @DisplayName("WF04 demo flow (SORT-COL-0303): every step - a pick scan, a check step, a load plan, a scan on a vehicle, "
            + "the handover - leaves the record it touched first in the list the next page opens, whichever other record "
            + "was worked on before it; the check queue asked for ALL keeps a finished check")
    void everyStepPutsItsRecordOnTop() throws Exception {
        OrderSummary orderA = ftlOrder(2);
        OrderSummary orderB = ftlOrder(2);

        // 1. Picking: a new task is first; so is the one whose carton was scanned last.
        UUID taskA = openTask(orderA);
        UUID taskB = openTask(orderB);
        assertThat(topTask()).as("B's task was opened last").isEqualTo(taskB.toString());
        packer(post(BASE + "/tasks/" + taskA + "/picking-start")).andExpect(status().isOk());
        packer(post(BASE + "/tasks/" + taskB + "/picking-start")).andExpect(status().isOk());
        assertThat(topTask()).isEqualTo(taskB.toString());
        List<Map<String, Object>> linesA = linesOf(taskA);
        List<Map<String, Object>> linesB = linesOf(taskB);
        scanLine(taskA, linesA.get(0));
        assertThat(topTask()).as("a scan of A's carton").isEqualTo(taskA.toString());
        scanLine(taskB, linesB.get(0));
        assertThat(topTask()).as("a scan of B's carton").isEqualTo(taskB.toString());
        scanLine(taskA, linesA.get(1));
        assertThat(topTask()).as("A's last carton").isEqualTo(taskA.toString());
        scanLine(taskB, linesB.get(1));
        packer(post(BASE + "/tasks/" + taskA + "/picking-completion")).andExpect(status().isOk());
        packer(post(BASE + "/tasks/" + taskB + "/picking-completion")).andExpect(status().isOk());

        // 2. The check station: every step of a check brings its order's row up, the queue asked for every check.
        assertThat(topCheck("ALL")).as("B's picking was completed last").isEqualTo(taskB.toString());
        packer(post(BASE + "/tasks/" + taskA + "/packing-start")).andExpect(status().isOk());
        assertThat(topCheck("ALL")).as("A's check started").isEqualTo(taskA.toString());
        packer(post(BASE + "/tasks/" + taskB + "/packing-start")).andExpect(status().isOk());
        assertThat(topCheck("ALL")).isEqualTo(taskB.toString());
        packer(body(post(BASE + "/tasks/" + taskA + "/carton-checks"),
                "{\"lpn\":\"" + CartonStationSupport.pickedLpns(jdbc, taskA).getFirst() + "\"}"))
                .andExpect(status().isOk());
        assertThat(topCheck("ALL")).as("a carton of A checked").isEqualTo(taskA.toString());
        assertThat(topCheck("QUEUED")).isEqualTo(taskA.toString());
        CartonStationSupport.startAndScanAll(this::packer, jdbc, taskB);
        CartonStationSupport.labelAll(this::packer, jdbc, taskB);
        assertThat(topCheck("ALL")).as("B's cartons checked and labelled").isEqualTo(taskB.toString());
        CartonStationSupport.startAndScanAll(this::packer, jdbc, taskA);
        CartonStationSupport.labelAll(this::packer, jdbc, taskA);
        assertThat(topCheck("IN_PROGRESS")).isEqualTo(taskA.toString());
        UUID shipmentB = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, taskB, null)
                .path("shipmentId").asText());
        assertThat(topCheck("ALL")).as("B's check completed").isEqualTo(taskB.toString());
        assertThat(topShipment()).as("B's shipment is new").isEqualTo(shipmentB.toString());
        UUID shipmentA = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, taskA, null)
                .path("shipmentId").asText());
        assertThat(topCheck("ALL")).as("A's check completed: a finished check is still on the list").isEqualTo(taskA.toString());
        assertThat(topCheck("COMPLETED")).isEqualTo(taskA.toString());
        assertThat(topCheck("QUEUED")).as("nobody has a check to do, so none of the two is waiting")
                .isNotIn(taskA.toString(), taskB.toString());
        assertThat(topShipment()).isEqualTo(shipmentA.toString());

        // 3. Load plans: a new plan, a calculation, a confirmation each bring their plan up.
        JsonNode planA = plan(List.of(shipmentA), truck5t);
        JsonNode planB = plan(List.of(shipmentB), truck5t);
        assertThat(topPlan()).isEqualTo(planB.path("loadPlanId").asText());
        planA = step(planA, "/calculation", version(planA));
        assertThat(topPlan()).as("A's plan calculated").isEqualTo(planA.path("loadPlanId").asText());
        planB = step(planB, "/calculation", version(planB));
        planA = step(planA, "/confirmation", version(planA));
        assertThat(topPlan()).as("A's plan confirmed").isEqualTo(planA.path("loadPlanId").asText());
        planB = step(planB, "/confirmation", version(planB));
        assertThat(topPlan()).isEqualTo(planB.path("loadPlanId").asText());

        // 4. Vehicles: a booking, the start of loading and each scan of a parcel bring their load up.
        String loadA = loadOf(planA, 1);
        String loadB = loadOf(planB, 1);
        book(loadA, ghn, "51C-" + loadA.substring(0, 6));
        book(loadB, ghn, "51C-" + loadB.substring(0, 6));
        assertThat(topLoad()).as("B's vehicle booked last").isEqualTo(loadB);
        dispatch(post(LOADS + "/" + loadA + "/loading-start")).andExpect(status().isOk());
        assertThat(topLoad()).as("A starts loading").isEqualTo(loadA);
        dispatch(post(LOADS + "/" + loadB + "/loading-start")).andExpect(status().isOk());
        List<String> labelsA = labels(load(loadA));
        List<String> labelsB = labels(load(loadB));
        assertThat(topLoad()).isEqualTo(loadB);
        scanOnto(loadA, labelsA.get(0)).andExpect(status().isOk());
        assertThat(topLoad()).as("a parcel scanned onto A's vehicle").isEqualTo(loadA);
        scanOnto(loadB, labelsB.get(0)).andExpect(status().isOk());
        assertThat(topLoad()).as("a parcel scanned onto B's vehicle").isEqualTo(loadB);
        scanOnto(loadA, labelsA.get(1)).andExpect(status().isOk());
        assertThat(topLoad()).as("A's last parcel").isEqualTo(loadA);

        // 5. The handover: the vehicle and its shipment, handed over, are on top.
        handOver(loadB).andExpect(status().isOk());
        assertThat(topShipment()).as("B's shipment handed over").isEqualTo(shipmentB.toString());
        assertThat(topLoad()).isEqualTo(loadB);
        handOver(loadA).andExpect(status().isOk());
        assertThat(topShipment()).as("A's shipment handed over").isEqualTo(shipmentA.toString());
        assertThat(topLoad()).isEqualTo(loadA);
    }

    @Test
    @DisplayName("WF04: GET /orders/releasable-batches - none asks for the batches to release now, status=ALL adds the "
            + "released ones (state RELEASED, releasedAt); either way the order changed last first, a release brings "
            + "its batch to the top; an unknown status is a 400")
    void releasableBatchesAllListsTheReleasedOnes() throws Exception {
        OrderSummary released = ftlOrder(2);
        // A second order, shipped from HCM and held in full, not released yet: its batch may be released now.
        CustomerSkuRows.Issued issued = cupOf(DemoData.CUSTOMER_ID);
        CustomerSkuRows.stock(jdbc, tx, issued.sku(), 4);
        ConfirmedOrders.Confirmed waiting = confirmedOrders().pay(confirmedOrders().signed(DemoData.CUSTOMER_ID,
                ConfirmedOrders.paidOnSigning(), ConfirmedOrders.Line.cartons(issued, 2, 6_000_000)));
        confirmedOrders().ship(waiting.orderId(), HCM);
        String route = "/api/v1/orders/releasable-batches?limit=100";

        JsonNode now = data(oc(get(route)).andExpect(status().isOk()));
        assertThat(now.path("items").findValuesAsText("orderId")).as("the batch to release now").contains(
                waiting.orderId().toString()).doesNotContain(released.orderId().toString());
        assertThat(now.path("items").path(0).path("orderId").asText()).isEqualTo(waiting.orderId().toString());
        assertThat(now.path("items").path(0).path("state").asText()).isEqualTo("RELEASABLE");

        JsonNode all = data(oc(get(route + "&status=ALL")).andExpect(status().isOk()));
        List<String> orderIds = all.path("items").findValuesAsText("orderId");
        assertThat(orderIds).contains(waiting.orderId().toString(), released.orderId().toString());
        assertThat(orderIds.indexOf(waiting.orderId().toString())).as("the order changed last first")
                .isLessThan(orderIds.indexOf(released.orderId().toString()));
        JsonNode releasedRow = null;
        for (JsonNode item : all.path("items")) {
            if (item.path("orderId").asText().equals(released.orderId().toString())) {
                releasedRow = item;
            }
        }
        assertThat(releasedRow).isNotNull();
        assertThat(releasedRow.path("state").asText()).isEqualTo("RELEASED");
        assertThat(releasedRow.path("releasedAt").isNull()).isFalse();
        assertThat(releasedRow.path("batchSeq").asInt()).isEqualTo(1);
        assertThat(releasedRow.path("cartons").asInt()).isEqualTo(2);
        assertThat(releasedRow.path("windowStart").isNull()).isFalse();
        assertThat(all.path("items").path(0).path("state").asText()).isEqualTo("RELEASABLE");

        // The release itself: the batch leaves the default list and tops "Tất cả" as released.
        confirmedOrders().release(waiting.orderId(), HCM, coordinator);
        assertThat(data(oc(get(route)).andExpect(status().isOk())).path("items").findValuesAsText("orderId"))
                .doesNotContain(waiting.orderId().toString());
        JsonNode top = data(oc(get(route + "&status=ALL")).andExpect(status().isOk())).path("items").path(0);
        assertThat(top.path("orderId").asText()).isEqualTo(waiting.orderId().toString());
        assertThat(top.path("state").asText()).isEqualTo("RELEASED");

        oc(get(route + "&status=NOPE")).andExpect(status().isBadRequest());
    }
}
