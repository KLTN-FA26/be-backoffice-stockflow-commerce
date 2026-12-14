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
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TripCrews;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Controlled cancel after loading started (SCRUM-474 UNLOAD-DESIGN, owner decision 29/10/2026; kltn-docs 09 BR-14) through
 * the real filter chain, permission aspect, solver and database - one test per point of the decision: cancel only; one
 * vehicle back to PLANNED with the same layout while the others carry on; the whole plan refused once a vehicle left;
 * parcels locked until scanned off; scan-off and the warehouse manager's override; the permission; left-behind splits
 * untouched; the order-cancelled-while-loading path in both orders.
 *
 * <p>Since XR-2 nothing is booked and nothing starts loading: a vehicle being loaded is a trip of before, LOADING with
 * its booking, written by {@link TripCrews#loadingOfBefore}; a vehicle not loading is ASSIGNED one of the company's
 * own vehicles and drivers.</p>
 *
 * <p>Shares its context, hence its database, with {@link FtlDispatchIntegrationTest}.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.test.context=ftl-dispatch",
        "stockflow.upload-inspection.enabled=false"})
class ControlledUnloadIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(15);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String ORDERS = "/api/v1/orders";
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    private static final String LOADS = BASE + "/loads";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID coordinator;
    private UUID picker;
    private UUID dispatcher;
    private UUID dispatcherElsewhere;
    private UUID manager;
    private UUID managerElsewhere;
    private UUID truck5t;
    private UUID truck1t25;
    private UUID truck2t5;

    @BeforeEach
    void setUp() {
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        UUID elsewhere = tx.execute(s -> otherWarehouse());
        dispatcherElsewhere = staff("WAREHOUSE_STAFF", elsewhere);
        manager = staff("WAREHOUSE_MANAGER", HCM);
        managerElsewhere = staff("WAREHOUSE_MANAGER", elsewhere);
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        truck1t25 = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-1T25'",
                UUID.class);
        truck2t5 = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-2T5'", UUID.class);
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

    /** The warehouse manager: the only role that calls off after loading started (fulfillment-controlled-cancellations). */
    private ResultActions wm(MockHttpServletRequestBuilder request) throws Exception {
        return as(manager, "WAREHOUSE_MANAGER", request);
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

    /**
     * The trip given a fresh vehicle and driver of its warehouse (09 §4.2 step 6, BR-42, XR-2): ASSIGNED - a vehicle
     * that is not being loaded, so it is cancelled the plain way and never under control.
     */
    private JsonNode assign(String loadId) throws Exception {
        TripCrews.Crew crew = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        return data(dispatch(body(post(LOADS + "/" + loadId + "/assignment"),
                TripCrews.body(crew, TripCrews.version(jdbc, loadId)))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ASSIGNED")));
    }

    /**
     * The trip made one of before (SCRUM-474's subject): booked outside the system and being loaded - LOADING, with
     * its plate, driver and waybill number. Nothing reaches LOADING any more (XR-2), so the history is written on
     * purpose ({@link TripCrews#loadingOfBefore}); unlike the old "start loading" it splits no left-behind parcel off.
     */
    private void loadingOfBefore(String loadId, String plate) {
        tx.executeWithoutResult(s -> TripCrews.loadingOfBefore(jdbc, loadId, plate, "Tai", "WB-" + loadId));
    }

    private ResultActions scanOnto(String loadId, String label) throws Exception {
        return dispatch(body(post(LOADS + "/" + loadId + "/scans"), "{\"scanId\":\"" + UUID.randomUUID()
                + "\",\"packageCode\":\"" + label + "\"}"));
    }

    /** Prints the load's document pack and confirms the handover, every document ticked (09 §4.2 step 8). */
    private ResultActions handOver(String loadId) throws Exception {
        return HandoverFlow.confirm(this::dispatch, LOADS, loadId);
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

    // ---- helpers of this class ---------------------------------------------------------------

    private static final String XE_HONG = "{\"reasonCode\":\"XE_HONG\",\"note\":\"the rear axle broke\"}";

    private ResultActions cancelVehicle(String loadId, String content) throws Exception {
        return wm(body(post(LOADS + "/" + loadId + "/controlled-cancellation"), content));
    }

    private ResultActions cancelPlan(JsonNode plan, String reasonCode, String note) throws Exception {
        JsonNode now = data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
        return wm(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + "/controlled-cancellation"),
                "{\"expectedVersion\":" + now.path("version").asLong() + ",\"reasonCode\":\"" + reasonCode
                        + "\",\"note\":\"" + note + "\"}"));
    }

    private JsonNode planOf(JsonNode plan) throws Exception {
        return data(dispatch(get(PLANS + "/" + plan.path("loadPlanId").asText())).andExpect(status().isOk()));
    }

    private ResultActions scanOff(String loadId, String label) throws Exception {
        return dispatch(body(post(LOADS + "/" + loadId + "/unloads"), "{\"packageCode\":\"" + label + "\"}"));
    }

    private ResultActions override(String loadId, String packageId, String note) throws Exception {
        return wm(body(post(LOADS + "/" + loadId + "/unload-overrides"), "{\"packageId\":\"" + packageId + "\""
                + (note == null ? "" : ",\"note\":\"" + note + "\"") + "}"));
    }

    private static List<String> pendingLabels(JsonNode loadOrPlan) {
        List<String> out = new ArrayList<>();
        loadOrPlan.path("pendingUnloads").forEach(u -> out.add(u.path("labelCode").asText()));
        return out;
    }

    private String packageIdOf(String label) {
        return jdbc.queryForObject("SELECT id FROM fulfillment.package WHERE label_code = ?", String.class, label);
    }

    private void cancelOrder(OrderSummary order, UUID shipment) {
        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(order.orderId(), order.orderNumber(),
                DemoData.CUSTOMER_ID, "PACKED", "OTHER", "test", BigDecimal.ZERO, BigDecimal.ZERO, "VND", coordinator,
                Instant.now())));
        Await.until("the cancelled order's shipment is cancelled", ASYNC, () -> "CANCELLED".equals(shipmentStatus(shipment)));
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

    /** A trip of before, LOADING, with every parcel its plan placed on it scanned on board. */
    private void loadAll(String loadId) throws Exception {
        loadingOfBefore(loadId, "51C-" + loadId.substring(0, 6));
        for (String label : labels(load(loadId))) {
            scanOnto(loadId, label).andExpect(status().isOk());
        }
    }

    // ---- points 1, 2, 4, 5, 7: one vehicle back to PLANNED with the same layout ---------------

    @Test
    @DisplayName("points 2, 4, 5, 7: one truck of two being loaded is called off (XE_HONG + note) - its load is CANCELLED "
            + "at once with the code, actor and time, a PLANNED load with the same plan vehicle, layout and manifest "
            + "takes its place, the other truck carries on; the scanned parcels are locked (not scanned onto the "
            + "replacement, PACKAGE_UNLOAD_PENDING) until one is scanned off by the dispatcher and one confirmed off "
            + "by the manager without a scan (overridden, who, when, note); then the replacement is loaded and both "
            + "sign - the plan is DISPATCHED. Never a reopening")
    void oneVehicleBackToPlannedWithTheSameLayout() throws Exception {
        CartonStationSupport.giveHeavyCartons(tx, jdbc, cupOf(DemoData.CUSTOMER_ID).sku(), new BigDecimal("1200"));   // a 2.5 t truck takes two of them (4300 mm = two cartons end to end, 2400 kg): four cartons, two trucks
        OrderSummary order = ftlOrder(4);
        UUID shipment = packed(order)[0];
        JsonNode plan = confirmed(List.of(shipment), truck2t5);
        assertThat(plan.path("vehicles")).hasSize(2);
        String planId = plan.path("loadPlanId").asText();
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        JsonNode layoutBefore = data(dispatch(get(PLANS + "/" + planId + "/vehicles/1/layout")).andExpect(status().isOk()));
        List<String> parcels = labels(load(v1));
        assertThat(parcels).hasSize(2);
        assign(v2);
        loadAll(v1);
        assertThat(load(v1).path("loadedPackageCount").asInt()).isEqualTo(2);

        // The dispatcher may not: this is the warehouse manager's permission.
        dispatch(body(post(LOADS + "/" + v1 + "/controlled-cancellation"), XE_HONG)).andExpect(status().isForbidden());
        assertThat(load(v1).path("status").asText()).isEqualTo("LOADING");

        JsonNode result = data(cancelVehicle(v1, XE_HONG).andExpect(status().isOk()));
        JsonNode cancelled = result.path("cancelled");
        JsonNode replacement = result.path("replacement");
        assertThat(cancelled.path("loadId").asText()).isEqualTo(v1);
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cancelReasonCode").asText()).isEqualTo("XE_HONG");
        assertThat(cancelled.path("cancelReason").asText()).isEqualTo("the rear axle broke");
        assertThat(cancelled.hasNonNull("cancelledAt")).isTrue();
        assertThat(cancelled.path("carrierBookingToCancel").asBoolean()).isTrue();
        assertThat(pendingLabels(cancelled)).containsExactlyInAnyOrderElementsOf(parcels);
        cancelled.path("pendingUnloads").forEach(u -> {
            assertThat(u.path("reasonCode").asText()).isEqualTo("XE_HONG");
            assertThat(u.path("reason").asText()).isEqualTo("the rear axle broke");
        });
        assertThat(jdbc.queryForObject("SELECT cancelled_by FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                UUID.class, v1)).isEqualTo(manager);

        // Back to PLANNED: same plan vehicle, same layout, same manifest, nothing loaded, another truck to be found.
        assertThat(replacement.path("loadId").asText()).isNotEqualTo(v1);
        assertThat(cancelled.path("replacementLoadId").asText()).isEqualTo(replacement.path("loadId").asText());
        assertThat(load(v1).path("replacementLoadCode").asText()).isEqualTo(replacement.path("code").asText());
        assertThat(replacement.path("status").asText()).isEqualTo("PLANNED");
        assertThat(replacement.path("loadPlanId").asText()).isEqualTo(planId);
        assertThat(replacement.path("vehicleSeq").asInt()).isEqualTo(1);
        assertThat(labels(replacement)).containsExactlyInAnyOrderElementsOf(parcels);
        assertThat(replacement.path("shipments")).singleElement().satisfies(s -> assertThat(s.path("shipmentId")
                .asText()).isEqualTo(shipment.toString()));
        assertThat(replacement.path("loadedPackageCount").asInt()).isZero();
        assertThat(data(dispatch(get(PLANS + "/" + planId + "/vehicles/1/layout")).andExpect(status().isOk())))
                .isEqualTo(layoutBefore);
        JsonNode afterPlan = planOf(plan);
        assertThat(afterPlan.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(afterPlan.path("vehicles")).anySatisfy(v -> {
            assertThat(v.path("seq").asInt()).isEqualTo(1);
            assertThat(v.path("load").path("loadId").asText()).isEqualTo(replacement.path("loadId").asText());
            assertThat(v.path("load").path("status").asText()).isEqualTo("PLANNED");
        });
        assertThat(pendingLabels(afterPlan)).containsExactlyInAnyOrderElementsOf(parcels);
        assertThat(load(v2).path("status").asText()).as("the other vehicle carries on").isEqualTo("ASSIGNED");
        // Called off again: answered as it is, nothing more is made.
        JsonNode again = data(cancelVehicle(v1, XE_HONG).andExpect(status().isOk()));
        assertThat(again.path("replacement").path("loadId").asText()).isEqualTo(replacement.path("loadId").asText());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load WHERE load_plan_vehicle_id = "
                + "(SELECT load_plan_vehicle_id FROM fulfillment.dispatch_load WHERE id = ?::uuid)", Integer.class, v1))
                .isEqualTo(2);

        // The lock, a second time: the database refuses to put a still-to-unload parcel back on a vehicle.
        Throwable net = catchThrowable(() -> jdbc.update("UPDATE fulfillment.dispatch_load_package SET active = TRUE, "
                + "removed_at = NULL, removed_by = NULL WHERE load_id = ?::uuid AND package_id = ?::uuid", v1,
                packageIdOf(parcels.getFirst())));
        assertThat(net).hasMessageContaining("tg_package_awaiting_unload");

        // Locked: the replacement is being loaded (a trip of before, as the broken truck), but the parcels are still on
        // the broken truck.
        String vehicle = replacement.path("loadId").asText();
        loadingOfBefore(vehicle, "51C-333.33");
        JsonNode refused = body(scanOnto(vehicle, parcels.getFirst()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_UNLOAD_PENDING")));
        assertThat(refused.path("message").asText()).contains(cancelled.path("code").asText());

        // Scan-off (the dispatcher); the second parcel's label is damaged: the manager confirms it off without a scan.
        JsonNode half = data(scanOff(v1, parcels.getFirst()).andExpect(status().isOk()));
        assertThat(pendingLabels(half)).containsExactly(parcels.get(1));
        assertThat(jdbc.queryForObject("SELECT unloaded_by FROM fulfillment.dispatch_load_unload WHERE load_id = "
                + "?::uuid AND package_id = ?::uuid", UUID.class, v1, packageIdOf(parcels.getFirst())))
                .isEqualTo(dispatcher);
        scanOnto(vehicle, parcels.get(1)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_UNLOAD_PENDING"));
        as(dispatcher, "WAREHOUSE_STAFF", body(post(LOADS + "/" + v1 + "/unload-overrides"), "{\"packageId\":\""
                + packageIdOf(parcels.get(1)) + "\"}")).andExpect(status().isForbidden());
        JsonNode done = data(override(v1, packageIdOf(parcels.get(1)), "label torn in the rain")
                .andExpect(status().isOk()));
        assertThat(done.path("pendingUnloads")).isEmpty();
        Map<String, Object> row = jdbc.queryForMap("SELECT overridden, override_note, unloaded_by, unloaded_at, "
                + "reason_code FROM fulfillment.dispatch_load_unload WHERE load_id = ?::uuid AND package_id = "
                + "?::uuid", v1, packageIdOf(parcels.get(1)));
        assertThat(row).containsEntry("overridden", true).containsEntry("override_note", "label torn in the rain")
                .containsEntry("unloaded_by", manager).containsEntry("reason_code", "XE_HONG");
        assertThat(row.get("unloaded_at")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT overridden FROM fulfillment.dispatch_load_unload WHERE load_id = "
                + "?::uuid AND package_id = ?::uuid", Boolean.class, v1, packageIdOf(parcels.getFirst()))).isFalse();
        override(v1, packageIdOf(parcels.get(1)), null).andExpect(status().isOk());    // again: nothing changes
        // A parcel that is not to be unloaded from this load.
        override(v2, packageIdOf(parcels.getFirst()), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_IN_LOAD"));
        assertThat(pendingLabels(planOf(plan))).isEmpty();

        // Free again: the replacement is loaded and signed, so is the other truck - the plan is DISPATCHED.
        for (String label : parcels) {
            scanOnto(vehicle, label).andExpect(status().isOk());
        }
        assertThat(data(handOver(vehicle).andExpect(status().isOk())).path("status").asText()).isEqualTo("DISPATCHED");
        // The other truck, assigned, leaves by its documents - nothing scanned (XR-2).
        handOver(v2).andExpect(status().isOk());
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
    }

    // ---- point 3 -----------------------------------------------------------------------------

    @Test
    @DisplayName("point 3: once a vehicle has left (DISPATCHED) the whole plan cannot be cancelled "
            + "(LOAD_PLAN_VEHICLE_DISPATCHED) - the other vehicle is cancelled on its own and the plan stays CONFIRMED; "
            + "a left vehicle, a vehicle not loading (PLANNED or ASSIGNED) and a load of no plan (the removed parcel "
            + "shipping) are not "
            + "cancelled under control (INVALID_LOAD_TRANSITION); the plain cancel is still refused (BR-14)")
    void wholePlanRefusedOnceAVehicleLeft() throws Exception {
        UUID shipment = packed(ftlOrder(2))[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        loadAll(v1);
        handOver(v1).andExpect(status().isOk());
        loadAll(v2);

        cancelPlan(plan, "SAI_XE", "the wrong truck came").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_VEHICLE_DISPATCHED"));
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        assertThat(load(v2).path("status").asText()).isEqualTo("LOADING");
        JsonNode now = planOf(plan);
        dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + "/cancellation"), "{\"expectedVersion\":"
                + now.path("version").asLong() + ",\"reason\":\"x\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_LOADING_STARTED"));

        cancelVehicle(v1, XE_HONG).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        JsonNode result = data(cancelVehicle(v2, "{\"reasonCode\":\"SAI_XE\",\"note\":\"the wrong truck came\"}")
                .andExpect(status().isOk()));
        assertThat(result.path("cancelled").path("cancelReasonCode").asText()).isEqualTo("SAI_XE");
        assertThat(result.path("replacement").path("status").asText()).isEqualTo("PLANNED");
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        assertThat(load(v1).path("status").asText()).as("the vehicle that left is untouched").isEqualTo("DISPATCHED");
        // Not loading: planned or assigned, it is unassigned or cancelled the plain way, not under control (XR-2).
        String replacementId = result.path("replacement").path("loadId").asText();
        cancelVehicle(replacementId, XE_HONG).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        assign(replacementId);
        cancelVehicle(replacementId, XE_HONG).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        cancelVehicle(historyLoad("51C-999.99"), XE_HONG).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
    }

    /**
     * A load of the parcel shipping that was removed (V20261108000400), straight into the table: it has no plan's vehicle,
     * which only a closed load may lack, so it is history - signed and gone. Its waybill number is a booking of before,
     * written on purpose ({@code fulfillment.replay_history}, V20270329000100).
     */
    private String historyLoad(String plate) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL fulfillment.replay_history = 'on'");
            jdbc.update("""
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate,
                    status, loading_started_at, dispatched_at, dispatched_by, carrier_representative, shipment_count,
                    package_count, waybill_no)
                VALUES (?, ?, gen_random_uuid(), ?, ?, 'DISPATCHED', NOW(), NOW(), ?, 'Tai', 1, 1,
                        'WB-' || gen_random_uuid())""",
                id, "LD-UL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), HCM, plate,
                dispatcher);
        });
        return id.toString();
    }

    // ---- review of #228, B1 ---------------------------------------------------------------------

    private static String takingOff(UUID... shipments) {
        return "{\"reasonCode\":\"KHAC\",\"note\":\"the order owes its installment before delivery\","
                + "\"removedShipmentIds\":" + ids(List.of(shipments)) + "}";
    }

    private List<String> releaseReasons(JsonNode plan, UUID shipment) {
        return jdbc.queryForList("SELECT coalesce(release_reason, 'ACTIVE') FROM fulfillment.load_plan_package WHERE "
                + "load_plan_id = ?::uuid AND shipment_id = ?", String.class, plan.path("loadPlanId").asText(), shipment);
    }

    @Test
    @DisplayName("09 §4.2 step 9, BR-14 (09B G5, 09A-159): a truck being loaded carries an order that may not leave yet "
            + "- the manager calls it off under control and takes that order's shipment off: its parcels leave the plan "
            + "(REMOVED_FROM_VEHICLE), still locked until scanned off, then free for another plan; the new load carries "
            + "the other order alone on a layout recalculated for this vehicle. A shipment not on the vehicle is 400")
    void aShipmentTakenOffTheVehicleLeavesThePlan() throws Exception {
        UUID kept = packed(ftlOrder(2))[0];
        UUID unpaid = packed(ftlOrder(1))[0];
        JsonNode plan = confirmed(List.of(kept, unpaid), truck5t);
        assertThat(plan.path("vehicles")).hasSize(1);
        String planId = plan.path("loadPlanId").asText();
        String v1 = loadOf(plan, 1);
        loadAll(v1);
        List<String> everything = labels(load(v1));
        assertThat(everything).hasSize(3);

        cancelVehicle(v1, takingOff(UUID.randomUUID())).andExpect(status().isBadRequest());
        assertThat(load(v1).path("status").asText()).isEqualTo("LOADING");

        JsonNode result = data(cancelVehicle(v1, takingOff(unpaid)).andExpect(status().isOk()));
        JsonNode cancelled = result.path("cancelled");
        JsonNode replacement = result.path("replacement");
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(pendingLabels(cancelled)).as("every parcel on the truck is scanned off, the unpaid ones too")
                .containsExactlyInAnyOrderElementsOf(everything);
        assertThat(replacement.path("status").asText()).isEqualTo("PLANNED");
        assertThat(replacement.path("vehicleSeq").asInt()).isEqualTo(1);
        assertThat(replacement.path("shipments")).singleElement()
                .satisfies(s -> assertThat(s.path("shipmentId").asText()).isEqualTo(kept.toString()));
        assertThat(labels(replacement)).hasSize(2);

        assertThat(releaseReasons(plan, unpaid)).containsOnly("REMOVED_FROM_VEHICLE");
        assertThat(releaseReasons(plan, kept)).containsOnly("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_placement p JOIN "
                + "fulfillment.load_plan_vehicle v ON v.id = p.load_plan_vehicle_id WHERE v.load_plan_id = ?::uuid "
                + "AND v.seq = 1", Integer.class, planId)).isEqualTo(2);
        assertThat(planOf(plan).path("status").asText()).isEqualTo("CONFIRMED");

        // Locked until scanned off - then waiting for another plan.
        List<String> offTheTruck = everything.stream().filter(l -> !labels(replacement).contains(l)).toList();
        assertThat(offTheTruck).hasSize(1);
        dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\"" + HCM
                + "\",\"shipmentIds\":" + ids(List.of(unpaid)) + ",\"vehicleTypeIds\":[\"" + truck5t
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isConflict());
        for (String label : everything) {
            scanOff(v1, label).andExpect(status().isOk());
        }
        assertThat(plan(List.of(unpaid), truck5t).path("loadPlanId").asText()).isNotBlank();
        assertThat(shipmentStatus(unpaid)).isEqualTo("READY_TO_DISPATCH");
    }

    @Test
    @DisplayName("09 §4.2 step 9, BR-14 (09B G5): every shipment of a vehicle taken off - the vehicle leaves the plan, no "
            + "new load is made, and the plan, its other vehicle gone, is DISPATCHED")
    void everyShipmentTakenOffLeavesNoReplacement() throws Exception {
        UUID shipmentA = packed(ftlOrder(1))[0];
        UUID shipmentB = packed(ftlOrder(1))[0];
        JsonNode plan = confirmed(List.of(shipmentA, shipmentB), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String vA = loadCarrying(plan, shipmentA);
        String vB = loadCarrying(plan, shipmentB);
        loadAll(vA);
        loadAll(vB);
        handOver(vB).andExpect(status().isOk());

        JsonNode result = data(cancelVehicle(vA, takingOff(shipmentA)).andExpect(status().isOk()));
        assertThat(result.hasNonNull("replacement")).isFalse();
        assertThat(releaseReasons(plan, shipmentA)).containsOnly("REMOVED_FROM_VEHICLE");
        assertThat(jdbc.queryForObject("SELECT active FROM fulfillment.load_plan_vehicle WHERE id = (SELECT "
                + "load_plan_vehicle_id FROM fulfillment.dispatch_load WHERE id = ?::uuid)", Boolean.class, vA)).isFalse();
        assertThat(planStatus(plan)).isEqualTo("DISPATCHED");
    }

    @Test
    @DisplayName("B1: a vehicle whose only order was cancelled while it loads (its parcels still to scan off) is called off "
            + "under control after the other vehicle left: no empty replacement is opened, the plan no longer waits for "
            + "it and is DISPATCHED; the cancelled order's parcels are still scanned off. Calling off a load that was "
            + "cancelled another way is 409 INVALID_LOAD_TRANSITION, not a silent 200")
    void emptiedVehicleLeavesNoReplacementAndDoesNotHoldThePlan() throws Exception {
        OrderSummary orderA = ftlOrder(1);
        UUID shipmentA = packed(orderA)[0];
        UUID shipmentB = packed(ftlOrder(1))[0];
        JsonNode plan = confirmed(List.of(shipmentA, shipmentB), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String vA = loadCarrying(plan, shipmentA);
        String vB = loadCarrying(plan, shipmentB);
        assertThat(vA).isNotEqualTo(vB);
        loadAll(vA);
        loadAll(vB);
        List<String> parcelsOfA = labels(load(vA));
        handOver(vB).andExpect(status().isOk());
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");

        cancelOrder(orderA, shipmentA);
        JsonNode emptied = load(vA);
        assertThat(emptied.path("shipments")).isEmpty();
        assertThat(pendingLabels(emptied)).containsExactlyInAnyOrderElementsOf(parcelsOfA);
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");

        JsonNode result = data(cancelVehicle(vA, XE_HONG).andExpect(status().isOk()));
        assertThat(result.path("cancelled").path("status").asText()).isEqualTo("CANCELLED");
        assertThat(result.path("cancelled").path("cancelReasonCode").asText()).isEqualTo("XE_HONG");
        assertThat(result.hasNonNull("replacement")).as("nothing to carry: no empty replacement").isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load WHERE load_plan_vehicle_id = "
                + "(SELECT load_plan_vehicle_id FROM fulfillment.dispatch_load WHERE id = ?::uuid) AND status <> "
                + "'CANCELLED'", Integer.class, vA)).isZero();
        assertThat(planStatus(plan)).as("BR-15: the plan does not wait for the emptied vehicle").isEqualTo("DISPATCHED");
        assertThat(pendingLabels(load(vA))).containsExactlyInAnyOrderElementsOf(parcelsOfA);
        assertThat(load(vA).hasNonNull("replacementLoadId")).isFalse();
        // Again: answered as it is, still no replacement
        assertThat(data(cancelVehicle(vA, XE_HONG).andExpect(status().isOk())).hasNonNull("replacement")).isFalse();
        for (String label : parcelsOfA) {
            scanOff(vA, label).andExpect(status().isOk());
        }
        assertThat(pendingLabels(load(vA))).isEmpty();
    }

    @Test
    @DisplayName("review of #228: a load cancelled another way (the plan was reopened: plain cancel of its PLANNED load) is "
            + "not 'called off again' - 409 INVALID_LOAD_TRANSITION, not a 200 that would read as a replacement")
    void loadCancelledAnotherWayIsRefused() throws Exception {
        UUID shipment = packed(ftlOrder(1))[0];
        JsonNode plan = confirmed(List.of(shipment), truck5t);
        String loadId = loadOf(plan, 1);
        JsonNode now = planOf(plan);
        step(now, "/reopening", "{\"expectedVersion\":" + now.path("version").asLong() + ",\"reason\":\"x\"}");
        assertThat(load(loadId).path("status").asText()).isEqualTo("CANCELLED");
        cancelVehicle(loadId, XE_HONG).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
    }

    // ---- point 4: the whole plan -----------------------------------------------------------------

    @Test
    @DisplayName("point 4: the whole plan is cancelled at once (KHAC + note) while a truck is loading - the plan, the "
            + "loading truck (parcels locked) and the assigned truck (plain) are CANCELLED together; the plan lists the "
            + "parcels still to scan off; the shipment is no candidate and no new plan takes it (PACKAGE_UNLOAD_PENDING) "
            + "until every parcel is off, then it can be planned again; calling it off again changes nothing")
    void wholePlanCancelledAtOnce() throws Exception {
        CartonStationSupport.giveHeavyCartons(tx, jdbc, cupOf(DemoData.CUSTOMER_ID).sku(), new BigDecimal("1200"));   // a 2.5 t truck takes two of them (4300 mm = two cartons end to end, 2400 kg): four cartons, two trucks
        UUID shipment = packed(ftlOrder(4))[0];
        JsonNode plan = confirmed(List.of(shipment), truck2t5);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        List<String> onTruck = labels(load(v1));
        loadAll(v1);
        assign(v2);

        JsonNode cancelled = data(cancelPlan(plan, "KHAC", "the customer moved the pickup").andExpect(status().isOk()));
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cancelReasonCode").asText()).isEqualTo("KHAC");
        assertThat(cancelled.path("cancelReason").asText()).isEqualTo("the customer moved the pickup");
        assertThat(cancelled.hasNonNull("cancelledAt")).isTrue();
        assertThat(jdbc.queryForObject("SELECT cancelled_by FROM fulfillment.load_plan WHERE id = ?::uuid", UUID.class,
                plan.path("loadPlanId").asText())).isEqualTo(manager);
        JsonNode loading = load(v1);
        assertThat(loading.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(loading.path("cancelReasonCode").asText()).isEqualTo("KHAC");
        assertThat(loading.hasNonNull("replacementLoadId")).as("a whole-plan cancel has no replacement").isFalse();
        assertThat(pendingLabels(loading)).containsExactlyInAnyOrderElementsOf(onTruck);
        JsonNode assigned = load(v2);
        assertThat(assigned.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(assigned.hasNonNull("cancelReasonCode")).as("a truck not loading is cancelled the plain way").isFalse();
        assertThat(assigned.path("carrierBookingToCancel").asBoolean())
                .as("the company's own vehicle: no booking outside the system to cancel (XR-2)").isFalse();
        assertThat(assigned.path("pendingUnloads")).isEmpty();
        assertThat(pendingLabels(cancelled)).containsExactlyInAnyOrderElementsOf(onTruck);
        cancelled.path("pendingUnloads").forEach(u -> assertThat(u.path("loadId").asText()).isEqualTo(v1));
        assertThat(cancelled.path("pendingUnloads").get(0).path("vehicleSeq").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_package WHERE load_plan_id = "
                + "?::uuid AND active", Integer.class, plan.path("loadPlanId").asText())).isZero();
        // Again: answered as it is.
        long version = cancelled.path("version").asLong();
        assertThat(data(cancelPlan(plan, "KHAC", "again").andExpect(status().isOk())).path("version").asLong())
                .isEqualTo(version);

        // Locked: no candidate, no new plan.
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).doesNotContain(shipment.toString());
        JsonNode taken = body(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"warehouseId\":\"" + HCM + "\",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\""
                + truck2t5 + "\"]}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_UNLOAD_PENDING")));
        assertThat(taken.path("message").asText()).contains(onTruck.getFirst());
        scanOff(v1, onTruck.getFirst()).andExpect(status().isOk());
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).as("one parcel is still on the truck").doesNotContain(shipment.toString());

        // Every parcel off: free, and planned again.
        scanOff(v1, onTruck.get(1)).andExpect(status().isOk());
        assertThat(pendingLabels(planOf(plan))).isEmpty();
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).contains(shipment.toString());
        JsonNode again = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"warehouseId\":\"" + HCM + "\",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\""
                + truck2t5 + "\"]}")).andExpect(status().isCreated()));
        assertThat(again.path("status").asText()).isEqualTo("DRAFT");
    }

    // ---- points 6, 7: the permission and the body ----------------------------------------------

    @Test
    @DisplayName("points 6, 7: the controlled cancel and the override need fulfillment-controlled-cancellations:UPDATE - "
            + "the dispatcher and the coordinator get 403, a manager of another warehouse OUT_OF_DATA_SCOPE; the reason "
            + "code is one of the four (400 otherwise) and the note is required; a plan that is not CONFIRMED is "
            + "cancelled the plain way (INVALID_LOAD_PLAN_TRANSITION), a CONFIRMED one with nothing loading goes at once")
    void permissionAndBody() throws Exception {
        UUID shipment = packed(ftlOrder(1))[0];
        JsonNode draft = plan(List.of(shipment), truck5t);
        cancelPlan(draft, "KHAC", "x").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_PLAN_TRANSITION"));
        JsonNode plan = step(draft, "/calculation", version(draft));
        plan = step(plan, "/confirmation", version(plan));
        String planId = plan.path("loadPlanId").asText();
        String loadId = loadOf(plan, 1);
        String version = "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"reasonCode\":\"XE_HONG\","
                + "\"note\":\"x\"}";
        String override = "{\"packageId\":\"" + UUID.randomUUID() + "\"}";
        UUID salesperson = staff("SALES_STAFF");
        for (String[] role : new String[][] {{"WAREHOUSE_STAFF", "d"}, {"SALES_STAFF", "s"}}) {
            UUID user = role[1].equals("d") ? dispatcher : salesperson;
            as(user, role[0], body(post(PLANS + "/" + planId + "/controlled-cancellation"), version))
                    .andExpect(status().isForbidden());
            as(user, role[0], body(post(LOADS + "/" + loadId + "/controlled-cancellation"), XE_HONG))
                    .andExpect(status().isForbidden());
            as(user, role[0], body(post(LOADS + "/" + loadId + "/unload-overrides"), override))
                    .andExpect(status().isForbidden());
        }
        as(managerElsewhere, "WAREHOUSE_MANAGER", body(post(PLANS + "/" + planId + "/controlled-cancellation"), version))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(managerElsewhere, "WAREHOUSE_MANAGER", body(post(LOADS + "/" + loadId + "/controlled-cancellation"), XE_HONG))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");

        // The body: the four codes, a note.
        for (String bad : List.of("{\"reasonCode\":\"BROKEN\",\"note\":\"x\"}", "{\"note\":\"x\"}",
                "{\"reasonCode\":\"KHAC\"}", "{\"reasonCode\":\"KHAC\",\"note\":\"  \"}")) {
            cancelVehicle(loadId, bad).andExpect(status().isBadRequest());
        }
        wm(body(post(PLANS + "/" + planId + "/controlled-cancellation"), "{\"expectedVersion\":1,\"reasonCode\":\"NOPE\","
                + "\"note\":\"x\"}")).andExpect(status().isBadRequest());
        // The vehicle is not loading: the plain ways (unassignment, plan) apply.
        cancelVehicle(loadId, XE_HONG).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        // A stale version is refused like every plan write.
        wm(body(post(PLANS + "/" + planId + "/controlled-cancellation"), "{\"expectedVersion\":999,\"reasonCode\":"
                + "\"KIEN_KHONG_VUA\",\"note\":\"x\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        // CONFIRMED with nothing loading: it goes at once; the PLANNED vehicle is cancelled the plain way.
        JsonNode gone = data(cancelPlan(plan, "KIEN_KHONG_VUA", "the carton does not fit").andExpect(status().isOk()));
        assertThat(gone.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(gone.path("cancelReasonCode").asText()).isEqualTo("KIEN_KHONG_VUA");
        assertThat(gone.path("pendingUnloads")).isEmpty();
        assertThat(load(loadId).path("status").asText()).isEqualTo("CANCELLED");
        // Nothing is to unload: the shipment is a candidate again at once.
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).contains(shipment.toString());
        // The plain (BR-14) cancel of a cancelled plan is untouched.
        assertThat(planStatus(gone)).isEqualTo("CANCELLED");
    }

    // ---- point 8 ---------------------------------------------------------------------------------

    @Test
    @DisplayName("point 8 (XR-2): parcels left behind are split off once, at the handover of the vehicle that leaves - a "
            + "vehicle of before called off under control splits nothing, and its replacement, assigned and handed "
            + "over, splits them into a new shipment once, its labels untouched; that shipment still waits for "
            + "dispatch, as a candidate")
    void leftBehindSplitsAreUntouched() throws Exception {
        OrderSummary order = ftlOrder(2);
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", order.orderId()));
        UUID shipment = packed(order)[0];
        JsonNode plan = plan(List.of(shipment), truck5t);
        plan = step(plan, "/calculation", version(plan));
        List<String> parcels = plan.path("packages").findValuesAsText("packageId");
        String goes = parcels.get(0);
        String stays = parcels.get(1);
        plan = data(dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/placements"),
                "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"vehicles\":[{\"seq\":1,\"boxes\":[{\"ref\":\""
                        + goes + "\",\"xMm\":0,\"yMm\":0,\"zMm\":0,\"wMm\":950,\"hMm\":900,\"dMm\":2150,"
                        + "\"orientation\":\"LWH\"}]}],\"tray\":[\"" + stays + "\"]}")).andExpect(status().isOk()));
        plan = step(plan, "/unplaced-acknowledgement", "{\"expectedVersion\":" + plan.path("version").asLong()
                + ",\"note\":\"next truck\"}");
        plan = step(plan, "/confirmation", version(plan));
        String loadId = loadOf(plan, 1);
        loadingOfBefore(loadId, "51C-555.55");
        Integer labelVersion = jdbc.queryForObject("SELECT label_version FROM fulfillment.package WHERE id = ?::uuid",
                Integer.class, stays);

        JsonNode result = data(cancelVehicle(loadId, XE_HONG).andExpect(status().isOk()));
        assertThat(result.path("replacement").path("status").asText()).isEqualTo("PLANNED");
        assertThat(jdbc.queryForObject("SELECT shipment_id FROM fulfillment.package WHERE id = ?::uuid", UUID.class,
                stays)).as("the controlled cancel splits nothing").isEqualTo(shipment);

        // The replacement is assigned and leaves: its handover splits the parcel left behind off, once.
        String again = result.path("replacement").path("loadId").asText();
        assign(again);
        handOver(again).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        UUID rest = jdbc.queryForObject("SELECT shipment_id FROM fulfillment.package WHERE id = ?::uuid", UUID.class,
                stays);
        assertThat(rest).isNotEqualTo(shipment);
        assertThat(jdbc.queryForMap("SELECT status, package_count FROM fulfillment.shipment WHERE id = ?", rest))
                .containsEntry("status", "READY_TO_DISPATCH").containsEntry("package_count", 1);
        assertThat(jdbc.queryForMap("SELECT status, package_count FROM fulfillment.shipment WHERE id = ?", shipment))
                .containsEntry("status", "HANDED_OVER").containsEntry("package_count", 1);
        assertThat(jdbc.queryForObject("SELECT label_version FROM fulfillment.package WHERE id = ?::uuid",
                Integer.class, stays)).as("the split reprints no label").isEqualTo(labelVersion);
        // Handed over again: answered as it is, the split is not repeated.
        handOver(again).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.shipment WHERE order_id = ?", Integer.class,
                order.orderId())).as("no third shipment: the split is not repeated").isEqualTo(2);
        assertThat(data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM)).andExpect(status().isOk()))
                .findValuesAsText("shipmentId")).contains(rest.toString());
    }

    // ---- point 9 ---------------------------------------------------------------------------------

    @Test
    @DisplayName("point 9: an order cancelled while its truck loads still goes the old way (its parcel to unload, the "
            + "vehicle leaves with a gap); calling the truck off then keeps both kinds of pending unload - the order's "
            + "without a reason code, the rest with XE_HONG - and the replacement carries only the shipment that "
            + "is still wanted; an order cancelled AFTER the controlled cancel breaks nothing: its parcel is still "
            + "scanned off")
    void orderCancelledWhileLoadingBothWays() throws Exception {
        OrderSummary doomedOrder = ftlOrder(1);
        UUID doomed = packed(doomedOrder)[0];
        OrderSummary laterOrder = ftlOrder(1);
        UUID later = packed(laterOrder)[0];
        UUID kept = packed(ftlOrder(1))[0];
        JsonNode plan = confirmed(List.of(doomed, later, kept), truck5t);
        assertThat(plan.path("vehicles")).hasSize(1);
        String v1 = loadOf(plan, 1);
        loadAll(v1);
        String doomedLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE shipment_id = ?",
                String.class, doomed);
        String laterLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE shipment_id = ?",
                String.class, later);
        String keptLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE shipment_id = ?",
                String.class, kept);

        cancelOrder(doomedOrder, doomed);
        assertThat(load(v1).path("pendingUnloads")).singleElement().satisfies(u -> {
            assertThat(u.path("labelCode").asText()).isEqualTo(doomedLabel);
            assertThat(u.hasNonNull("reasonCode")).isFalse();
        });
        handOver(v1).andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_UNLOAD_PENDING"));

        JsonNode result = data(cancelVehicle(v1, XE_HONG).andExpect(status().isOk()));
        JsonNode cancelled = result.path("cancelled");
        assertThat(pendingLabels(cancelled)).containsExactlyInAnyOrder(doomedLabel, laterLabel, keptLabel);
        Map<String, String> codes = new HashMap<>();
        cancelled.path("pendingUnloads").forEach(u -> codes.put(u.path("labelCode").asText(),
                u.path("reasonCode").asText("-")));
        assertThat(codes).containsEntry(doomedLabel, "-").containsEntry(laterLabel, "XE_HONG")
                .containsEntry(keptLabel, "XE_HONG");
        JsonNode replacement = result.path("replacement");
        assertThat(replacement.path("shipments").findValuesAsText("shipmentId")).containsExactlyInAnyOrder(
                later.toString(), kept.toString());

        // The order is cancelled after the truck was called off: its parcel is still on the truck and is scanned off.
        cancelOrder(laterOrder, later);
        assertThat(pendingLabels(load(v1))).contains(laterLabel);
        for (String label : List.of(doomedLabel, laterLabel, keptLabel)) {
            scanOff(v1, label).andExpect(status().isOk());
        }
        assertThat(pendingLabels(load(v1))).isEmpty();
        assertThat(load(v1).path("status").asText()).isEqualTo("CANCELLED");
    }

    // ---- decisions of 02/11/2026 ----------------------------------------------------------------

    private ResultActions dropVehicle(String loadId, String content) throws Exception {
        return wm(body(post(LOADS + "/" + loadId + "/plan-removal"), content));
    }

    @Test
    @DisplayName("UNLOAD-REOPEN: once a vehicle was called off under control the plan counts as loading started for good - "
            + "with no vehicle loading or gone it is neither reopened nor cancelled the plain way (409 "
            + "LOAD_PLAN_CONTROLLED_CANCELLED), the plan detail says controlledCancelled, nothing changes; only the "
            + "controlled cancel of the whole plan is left; a plan never called off under control still reopens")
    void controlledCancellationCountsAsLoadingStarted() throws Exception {
        UUID shipment = packed(ftlOrder(2))[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        assertThat(planOf(plan).path("controlledCancelled").asBoolean()).isFalse();
        String v1 = loadOf(plan, 1);
        loadAll(v1);
        data(cancelVehicle(v1, XE_HONG).andExpect(status().isOk()));
        // The loading truck was called off: nothing loads now, nothing left - a replacement is only PLANNED.
        JsonNode now = planOf(plan);
        assertThat(now.path("controlledCancelled").asBoolean()).isTrue();
        assertThat(now.path("vehicles")).allSatisfy(v -> assertThat(v.path("load").path("status").asText())
                .isIn("PLANNED"));

        dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + "/reopening"), "{\"expectedVersion\":"
                + now.path("version").asLong() + ",\"reason\":\"changed my mind\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_CONTROLLED_CANCELLED"));
        dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + "/cancellation"), "{\"expectedVersion\":"
                + now.path("version").asLong() + ",\"reason\":\"changed my mind\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_CONTROLLED_CANCELLED"));
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        assertThat(planOf(plan).path("version").asLong()).isEqualTo(now.path("version").asLong());

        // Only the controlled cancel of the whole plan is left.
        cancelPlan(plan, "KHAC", "no truck is coming").andExpect(status().isOk());
        assertThat(planStatus(plan)).isEqualTo("CANCELLED");
        assertThat(planOf(plan).path("controlledCancelled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("UNLOAD-DROP: the other vehicle left and no truck comes for the PLANNED one - 'Bo xe khoi ke hoach' "
            + "(KHAC + note): its load is CANCELLED with code, note and actor, the vehicle leaves the plan, the "
            + "shipment on it is a candidate again (the state before planning), the plan is DISPATCHED; again is answered "
            + "as it is; the dispatcher may not (the controlled-cancellation permission); a note is required")
    void aPlannedVehicleIsDroppedOnceTheOthersLeft() throws Exception {
        UUID shipmentA = packed(ftlOrder(1))[0];
        UUID shipmentB = packed(ftlOrder(1))[0];
        JsonNode plan = confirmed(List.of(shipmentA, shipmentB), truck1t25);
        assertThat(plan.path("vehicles")).hasSize(2);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        UUID dropped = UUID.fromString(load(v2).path("shipments").get(0).path("shipmentId").asText());
        UUID leaving = UUID.fromString(load(v1).path("shipments").get(0).path("shipmentId").asText());
        assertThat(dropped).isNotEqualTo(leaving);
        String note = "{\"reasonCode\":\"KHAC\",\"note\":\"no truck is free today\"}";

        // Another vehicle has not left yet.
        dropVehicle(v2, note).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_OTHER_VEHICLES_NOT_LEFT"));
        loadAll(v1);
        handOver(v1).andExpect(status().isOk());
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");

        dispatch(body(post(LOADS + "/" + v2 + "/plan-removal"), note)).andExpect(status().isForbidden());
        dropVehicle(v2, "{\"reasonCode\":\"KHAC\",\"note\":\"  \"}").andExpect(status().isBadRequest());
        dropVehicle(v2, "{\"note\":\"no truck\"}").andExpect(status().isBadRequest());
        assertThat(load(v2).path("status").asText()).isEqualTo("PLANNED");

        JsonNode droppedLoad = data(dropVehicle(v2, note).andExpect(status().isOk()));
        assertThat(droppedLoad.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(droppedLoad.path("cancelReasonCode").asText()).isEqualTo("KHAC");
        assertThat(droppedLoad.path("cancelReason").asText()).isEqualTo("no truck is free today");
        assertThat(jdbc.queryForObject("SELECT cancelled_by FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                UUID.class, v2)).isEqualTo(manager);
        assertThat(droppedLoad.path("pendingUnloads")).isEmpty();
        assertThat(planStatus(plan)).as("every vehicle that carries something left (BR-15)").isEqualTo("DISPATCHED");
        JsonNode after = planOf(plan);
        assertThat(after.path("vehicles")).extracting(v -> v.path("seq").asInt()).containsExactly(1);
        // The parcels are free again: not held by any plan, nothing locked, the shipment still waits for dispatch.
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM fulfillment.load_plan_package lpp
                  JOIN fulfillment.package p ON p.id = lpp.package_id
                 WHERE p.shipment_id = ? AND lpp.active""", Integer.class, dropped)).isZero();
        assertThat(jdbc.queryForList("""
                SELECT lpp.release_reason FROM fulfillment.load_plan_package lpp
                  JOIN fulfillment.package p ON p.id = lpp.package_id
                 WHERE p.shipment_id = ?""", String.class, dropped)).containsOnly("VEHICLE_DROPPED");
        assertThat(shipmentStatus(dropped)).isEqualTo("READY_TO_DISPATCH");
        assertThat(shipmentStatus(leaving)).isEqualTo("HANDED_OVER");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM fulfillment.dispatch_load_unload u JOIN fulfillment.package p ON p.id = u.package_id
                 WHERE p.shipment_id = ?""", Integer.class, dropped)).isZero();
        JsonNode candidates = data(dispatch(get(BASE + "/load-plan-candidates?warehouseId=" + HCM))
                .andExpect(status().isOk()));
        assertThat(candidates.toString()).contains(dropped.toString()).doesNotContain(leaving.toString());
        JsonNode again = plan(List.of(dropped), truck1t25);
        assertThat(again.path("status").asText()).isEqualTo("DRAFT");

        // Again: answered as it is.
        JsonNode replay = data(dropVehicle(v2, note).andExpect(status().isOk()));
        assertThat(replay.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(replay.path("cancelReasonCode").asText()).isEqualTo("KHAC");
    }

    @Test
    @DisplayName("UNLOAD-DROP refusals: a vehicle carrying a shipment of an order that may not ship in parts, whose other "
            + "shipment (split per vehicle, BR-56) left on the other vehicle, is not dropped (LOAD_PLAN_VEHICLE_SHARES_ORDER, "
            + "nothing changes); an assigned vehicle (unassign it first), a "
            + "vehicle being loaded (cancel it under control) and a load of no plan (the removed parcel shipping) are "
            + "INVALID_LOAD_TRANSITION")
    void aDropIsRefusedWhenItWouldSplitAShipmentOrTheVehicleIsNotPlanned() throws Exception {
        UUID shipment = packed(ftlOrder(2))[0];
        JsonNode plan = confirmed(List.of(shipment), truck1t25);
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);
        String note = "{\"reasonCode\":\"KHAC\",\"note\":\"no truck is free today\"}";
        loadAll(v1);
        handOver(v1).andExpect(status().isOk());

        // The order's cartons are on both vehicles - its shipment split per vehicle at the confirmation (BR-56) - and
        // vehicle 1's left; the order may not ship in parts, so vehicle 2 is not dropped.
        assertThat(load(v2).path("shipments").get(0).path("shipmentId").asText()).isNotEqualTo(shipment.toString());
        dropVehicle(v2, note).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_VEHICLE_SHARES_ORDER"));
        assertThat(load(v2).path("status").asText()).isEqualTo("PLANNED");
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
        assertThat(planOf(plan).path("vehicles")).hasSize(2);

        assign(v2);
        dropVehicle(v2, note).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        // Unassigned (back to PLANNED), then a trip of before being loaded: cancelled under control, not dropped.
        dispatch(body(post(LOADS + "/" + v2 + "/unassignment"), "{\"reason\":\"the driver is ill\",\"version\":"
                + TripCrews.version(jdbc, v2) + "}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PLANNED"));
        loadingOfBefore(v2, "51C-333.33");
        dropVehicle(v2, note).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        dropVehicle(v1, note).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        dropVehicle(historyLoad("51C-999.99"), note).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));
        assertThat(planStatus(plan)).isEqualTo("CONFIRMED");
    }
}
