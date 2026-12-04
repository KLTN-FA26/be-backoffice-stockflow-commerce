package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The world of a load-plan test: orders of the demo customer released at HCM, picked by LPN and checked into
 * shipments, and a load plan confirmed on one 1.25 t truck. (It once also held the trip budget and the Ahamove fake of
 * the shipping-budget tests; both went with the carrier integration, decision 2026-12-02.)
 */
abstract class FreightBookingSupport {

    static final UUID HCM = DemoData.WAREHOUSE_HCM;
    static final String BASE = "/api/v1/fulfillment";
    static final String PLANS = BASE + "/load-plans";
    static final String LOADS = BASE + "/loads";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    UUID coordinator;
    UUID picker;
    UUID dispatcher;
    UUID otherDispatcher;
    UUID truck;
    private ConfirmedOrders confirmedOrders;
    private CustomerSkuRows.Issued cup;

    @BeforeEach
    void world() {
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        otherDispatcher = staff("WAREHOUSE_STAFF", HCM);
        truck = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-1T25'", UUID.class);
        consolidation(false);
    }

    // ---- people and calls ----------------------------------------------------------------------------------------

    UUID staff(String role, UUID... warehouses) {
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

    String token(UUID user, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", token(user, role)));
    }

    ResultActions dispatch(MockHttpServletRequestBuilder request) throws Exception {
        return as(dispatcher, "WAREHOUSE_STAFF", request);
    }

    ResultActions oc(MockHttpServletRequestBuilder request) throws Exception {
        return as(coordinator, "WAREHOUSE_MANAGER", request);
    }

    JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content);
    }

    static String ids(List<UUID> ids) {
        return "[" + String.join(",", ids.stream().map(id -> "\"" + id + "\"").toList()) + "]";
    }

    static String version(JsonNode node) {
        return "{\"expectedVersion\":" + node.path("version").asLong() + "}";
    }

    // ---- settings --------------------------------------------------------------------------------------------------

    void consolidation(boolean allowed) {
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE fulfillment.consolidation_setting SET consolidation_allowed = ? WHERE id = 1", allowed));
    }

    // ---- orders, shipments, plans, loads -------------------------------------------------------------------------

    /** A released order of the demo customer: {@code cartons} cartons of the cup, one line. */
    OrderSummary order(int cartons) {
        if (confirmedOrders == null) {
            confirmedOrders = new ConfirmedOrders(context);
        }
        if (cup == null) {
            cup = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
            CartonStationSupport.giveCartonsASize(tx, jdbc, cup.sku());
        }
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * cartons);
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, cartons, 6_000_000));
        return confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, coordinator);
    }

    /** The order's address, as Sales agreed it: in Hồ Chí Minh (province 79). */
    void deliverTo(UUID orderId, String line1) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                UPDATE ordering.customer_order SET shipping_recipient_name = 'Lan', shipping_phone = '0912345678',
                    shipping_line1 = ?, shipping_line2 = NULL, shipping_ward_code = '26740', shipping_ward_name = 'Bến Nghé',
                    shipping_province_code = '79', shipping_province_name = 'Hồ Chí Minh', shipping_country_code = 'VN'
                 WHERE id = ?""", line1, orderId);
        });
    }

    /** The order picked by LPN and checked at the station: one shipment of all its cartons. */
    UUID packed(OrderSummary order) throws Exception {
        deliverTo(order.orderId(), "2 Hai Bà Trưng");
        UUID task = UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + order.orderId()
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId")
                .asText());
        CartonStationSupport.Worker packer = r -> as(picker, "WAREHOUSE_STAFF", r);
        packer.call(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            packer.call(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer.call(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        return CartonStationSupport.ship(r -> as(picker, "WAREHOUSE_STAFF", r), jdbc, json, task, null);
    }

    JsonNode createPlan(List<UUID> shipments) throws Exception {
        return data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\"" + HCM
                + "\",\"shipmentIds\":" + ids(shipments) + ",\"vehicleTypeIds\":[\"" + truck
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isCreated()));
    }

    JsonNode step(JsonNode plan, String path, String content) throws Exception {
        return data(dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + path), content))
                .andExpect(status().isOk()));
    }

    /** One shipment's plan confirmed on one 1.25 t truck: its load id. */
    String plannedLoad(UUID shipment) throws Exception {
        JsonNode plan = createPlan(List.of(shipment));
        plan = step(plan, "/calculation", version(plan));
        plan = step(plan, "/confirmation", version(plan));
        return plan.path("vehicles").get(0).path("load").path("loadId").asText();
    }

    JsonNode load(String loadId) throws Exception {
        return data(dispatch(get(LOADS + "/" + loadId)).andExpect(status().isOk()));
    }

    List<String> labels(String loadId) throws Exception {
        List<String> labels = new ArrayList<>();
        load(loadId).path("shipments").forEach(s -> s.path("packages").forEach(p -> labels.add(
                p.path("labelCode").asText())));
        return labels;
    }

    /** Used by subclasses that need the plan's inputs replaced. */
    ResultActions inputs(JsonNode plan, List<UUID> shipments) throws Exception {
        return dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/inputs"),
                "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"shipmentIds\":" + ids(shipments)
                        + ",\"vehicleTypeIds\":[\"" + truck + "\"],\"selectionMode\":\"SINGLE_TYPE\"}"));
    }
}
