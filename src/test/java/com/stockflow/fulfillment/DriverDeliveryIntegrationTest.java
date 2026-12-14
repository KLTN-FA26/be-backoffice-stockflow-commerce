package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.order.api.OrderSummary;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The driver records each shipment's delivery on the app through the real filter chain, permission aspect and database
 * (kltn-docs 09 §4.3 steps 1-5, 9; BR-28, BR-46, BR-50, BR-52, BR-53, BR-55; delivery round P5, contract P5): delivered
 * in full (the order delivered, its draft invoice drawn up); delivered with exceptions (every carton on the vehicle,
 * an incident required for the missing and the crushed one; the order's shipment keeps the cartons received, the order
 * stays SHIPPED, its draft invoice drawn up by the cartons received - P6); refused whole (every carton refused with its photo); entered on the driver's
 * behalf on the web, the milestones it follows entered with it. Files are any upload id (OutcomeEvidenceUploads).
 *
 * <p>Its own context, hence its own database.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=driver-deliveries",
        "stockflow.upload-inspection.enabled=false"})
class DriverDeliveryIntegrationTest {

    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    private static final String LOADS = BASE + "/loads";
    private static final String TRIPS = "/api/v1/driver/trips";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.stockflow.common.storage.StagedUploads staged;
    @Autowired com.stockflow.common.storage.FileTransfers transfers;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID manager;
    private UUID picker;
    private UUID dispatcher;
    private UUID truck5t;
    private ConfirmedOrders confirmedOrders;
    private CustomerSkuRows.Issued cup;

    @BeforeEach
    void setUp() {
        com.stockflow.support.OutcomeEvidenceUploads.acceptAsPdf(staged, transfers);
        manager = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        confirmedOrders = new ConfirmedOrders(context);
    }

    // ---- fixtures (as FtlDispatchIntegrationTest's) ----------------------------------------------------------------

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

    private ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return mvc.perform(request.header("Authorization", "Bearer " + value));
    }

    private ResultActions dispatch(MockHttpServletRequestBuilder request) throws Exception {
        return as(dispatcher, "WAREHOUSE_STAFF", request);
    }

    private ResultActions packer(MockHttpServletRequestBuilder request) throws Exception {
        return as(picker, "WAREHOUSE_STAFF", request);
    }

    private ResultActions driver(UUID driver, MockHttpServletRequestBuilder request) throws Exception {
        return as(driver, "DRIVER", request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content)
                .with(com.stockflow.support.OutcomeEvidenceUploads.attached());
    }

    private static String version(long version) {
        return "{\"version\":" + version + "}";
    }

    /** A paid order of one carton of the demo customer, released at HCM, picked and checked: its one shipment. */
    private UUID shipment() throws Exception {
        return shipment(1);
    }

    /** As {@link #shipment()}, of {@code cartons} cartons. */
    private UUID shipment(int cartons) throws Exception {
        if (cup == null) {
            cup = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
            CartonStationSupport.giveCartonsASize(tx, jdbc, cup.sku());
        }
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cartons * cup.unitsPerCarton());
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, cartons, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, manager);
        UUID task = UUID.fromString(data(as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/tasks"),
                "{\"orderId\":\"" + order.orderId() + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated())).path("taskId").asText());
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        return CartonStationSupport.ship(this::packer, jdbc, json, task, null);
    }

    /** A confirmed plan of the shipment on one 5-tonne truck: its trip, PLANNED. */
    private String trip(UUID shipment) throws Exception {
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\""
                + HCM + "\",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\"" + truck5t
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isCreated()));
        for (String step : List.of("/calculation", "/confirmation")) {
            plan = data(dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + step),
                    "{\"expectedVersion\":" + plan.path("version").asLong() + "}")).andExpect(status().isOk()));
        }
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        return plan.path("vehicles").get(0).path("load").path("loadId").asText();
    }

    private ResultActions assign(String loadId, TripCrews.Crew crew) throws Exception {
        return dispatch(body(post(LOADS + "/" + loadId + "/assignment"),
                TripCrews.body(crew, TripCrews.version(jdbc, loadId))));
    }

    private long versionOf(UUID driver, String loadId) throws Exception {
        return data(driver(driver, get(TRIPS + "/" + loadId)).andExpect(status().isOk())).path("version").asLong();
    }

    // ---- the trip out, as the driver finds it ----------------------------------------------------------------------

    private record Out(UUID shipment, String loadId, UUID driver) { }

    /** A shipment of {@code cartons} cartons on its trip, handed over, DEPARTED and ARRIVED by its driver. */
    private Out arrived(int cartons) throws Exception {
        Out out = departed(cartons);
        driver(out.driver(), body(post(TRIPS + "/" + out.loadId() + "/shipments/" + out.shipment() + "/arrived"),
                version(versionOf(out.driver(), out.loadId())))).andExpect(status().isOk());
        return out;
    }

    /** As {@link #arrived}, handed over and DEPARTED only. */
    private Out departed(int cartons) throws Exception {
        Out out = handedOver(cartons);
        driver(out.driver(), body(post(TRIPS + "/" + out.loadId() + "/departed"),
                version(versionOf(out.driver(), out.loadId())))).andExpect(status().isOk());
        return out;
    }

    private Out handedOver(int cartons) throws Exception {
        UUID shipment = shipment(cartons);
        String loadId = trip(shipment);
        TripCrews.Crew crew = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        assign(loadId, crew).andExpect(status().isOk());
        HandoverFlow.confirm(this::dispatch, LOADS, loadId).andExpect(status().isOk());
        return new Out(shipment, loadId, crew.driverUserId());
    }

    private ResultActions record(Out out, String json) throws Exception {
        return driver(out.driver(), body(post(TRIPS + "/" + out.loadId() + "/shipments/" + out.shipment()
                + "/delivery"), json.replace("$version", Long.toString(versionOf(out.driver(), out.loadId())))));
    }

    private List<String> cartons(Out out) throws Exception {
        JsonNode list = data(driver(out.driver(), get(TRIPS + "/" + out.loadId() + "/shipments/" + out.shipment()
                + "/cartons")).andExpect(status().isOk()));
        List<String> ids = new java.util.ArrayList<>();
        list.forEach(c -> {
            assertThat(c.path("labelCode").asText()).isNotBlank();
            assertThat(c.path("sku").asText()).isEqualTo(cup.sku());
            ids.add(c.path("packageId").asText());
        });
        return ids;
    }

    private static String file() {
        return "\"" + UUID.randomUUID() + "\"";
    }

    // ---- the three results -----------------------------------------------------------------------------------------

    @Test
    @DisplayName("DELIVERED: not before ARRIVED; once, with its proof; the order delivered, its draft invoice drawn up, "
            + "'Về kho' open")
    void deliveredInFull() throws Exception {
        Out out = departed(1);
        String delivered = "{\"result\":\"DELIVERED\",\"version\":$version,\"podUploadIds\":[" + file()
                + "],\"reservation\":\"1 thùng móp vỏ, đã nhận\"}";
        record(out, delivered).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_NOT_ARRIVED"));
        driver(out.driver(), body(post(TRIPS + "/" + out.loadId() + "/shipments/" + out.shipment() + "/arrived"),
                version(versionOf(out.driver(), out.loadId())))).andExpect(status().isOk());
        record(out, "{\"result\":\"DELIVERED\",\"version\":$version,\"podUploadIds\":[]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("DELIVERY_FILES_INVALID"));

        JsonNode trip = data(record(out, delivered).andExpect(status().isOk()));
        JsonNode stop = trip.path("stops").get(0);
        assertThat(stop.path("status").asText()).isEqualTo("DELIVERED");
        assertThat(stop.path("result").asText()).isEqualTo("DELIVERED");
        assertThat(stop.hasNonNull("deliveredOn")).isTrue();
        assertThat(stop.path("canRecord").asBoolean()).isFalse();
        assertThat(trip.path("canReturn").asBoolean()).isTrue();
        record(out, delivered).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_ALREADY_SETTLED"));

        UUID orderId = jdbc.queryForObject("SELECT order_id FROM fulfillment.shipment WHERE id = ?", UUID.class,
                out.shipment());
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class,
                orderId)).isEqualTo("DELIVERED");
        com.stockflow.support.Await.until("the draft invoice of the delivery", java.time.Duration.ofSeconds(15),
                () -> jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class,
                        out.shipment()) == 1);
        JsonNode seen = data(as(manager, "WAREHOUSE_MANAGER", get(BASE + "/shipments/" + out.shipment()))
                .andExpect(status().isOk()));
        assertThat(seen.path("deliveryRecord").path("result").asText()).isEqualTo("DELIVERED");
        assertThat(seen.path("deliveryRecord").path("enteredOnBehalf").asBoolean()).isFalse();
        assertThat(seen.path("deliveryRecord").path("reservation").asText()).isEqualTo("1 thùng móp vỏ, đã nhận");
        assertThat(seen.path("deliveryRecord").path("podFiles")).hasSize(1);
        driver(out.driver(), body(post(TRIPS + "/" + out.loadId() + "/returned"),
                version(versionOf(out.driver(), out.loadId())))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));
    }

    @Test
    @DisplayName("DELIVERED_WITH_EXCEPTIONS: every carton once, an incident for the missing and the crushed one; the "
            + "order's shipment keeps the cartons received, the order stays SHIPPED, its draft invoice by the cartons "
            + "received (P6)")
    void deliveredWithExceptions() throws Exception {
        Out out = arrived(3);
        List<String> ids = cartons(out);
        assertThat(ids).hasSize(3);
        String cartons = "\"cartons\":[{\"packageId\":\"" + ids.get(0) + "\",\"outcome\":\"RECEIVED\"},"
                + "{\"packageId\":\"" + ids.get(1) + "\",\"outcome\":\"REFUSED\",\"refusalReason\":\"CRUSHED\","
                + "\"photoUploadIds\":[" + file() + "]},{\"packageId\":\"" + ids.get(2) + "\",\"outcome\":\"MISSING\"}]";
        String noIncident = "{\"result\":\"DELIVERED_WITH_EXCEPTIONS\",\"version\":$version,\"podUploadIds\":["
                + file() + "]," + cartons + "}";
        record(out, noIncident).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_INCIDENT_REQUIRED"))
                .andExpect(jsonPath("$.details.packageIds.length()").value(2));
        String short1 = "{\"result\":\"DELIVERED_WITH_EXCEPTIONS\",\"version\":$version,\"podUploadIds\":[" + file()
                + "],\"cartons\":[{\"packageId\":\"" + ids.get(0) + "\",\"outcome\":\"RECEIVED\"}]}";
        record(out, short1).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_CARTONS_INCOMPLETE"));

        JsonNode trip = data(record(out, "{\"result\":\"DELIVERED_WITH_EXCEPTIONS\",\"version\":$version,"
                + "\"podUploadIds\":[" + file() + "],\"reservation\":\"1 thùng dập, thiếu 1 thùng\"," + cartons
                + ",\"incidents\":[{\"type\":\"DAMAGED\",\"cause\":\"phanh gấp\",\"packageIds\":[\"" + ids.get(1)
                + "\"],\"photoUploadIds\":[" + file() + "]},{\"type\":\"LOST\",\"cause\":\"không còn trên xe\","
                + "\"packageIds\":[\"" + ids.get(2) + "\"]}]}").andExpect(status().isOk()));
        JsonNode stop = trip.path("stops").get(0);
        assertThat(stop.path("status").asText()).isEqualTo("DELIVERED_WITH_EXCEPTIONS");
        assertThat(stop.path("receivedCartons").asInt()).isEqualTo(1);
        assertThat(stop.path("refusedCartons").asInt()).isEqualTo(1);
        assertThat(stop.path("missingCartons").asInt()).isEqualTo(1);

        UUID orderId = jdbc.queryForObject("SELECT order_id FROM fulfillment.shipment WHERE id = ?", UUID.class,
                out.shipment());
        assertThat(jdbc.queryForMap("SELECT status, received_package_count FROM ordering.order_shipment WHERE id = ?",
                out.shipment())).containsEntry("status", "DELIVERED_WITH_EXCEPTIONS")
                .containsEntry("received_package_count", 1);
        assertThat(jdbc.queryForObject("SELECT received_cartons FROM ordering.order_shipment_line WHERE shipment_id = ?",
                Integer.class, out.shipment())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class,
                orderId)).as("17 §5.1: a delivery with exceptions does not move the order").isEqualTo("SHIPPED");
        JsonNode load = data(dispatch(get(LOADS + "/" + out.loadId())).andExpect(status().isOk()));
        assertThat(load.path("incidents")).hasSize(2);
        assertThat(load.path("incidents").get(0).path("packages")).hasSize(1);
        JsonNode seen = data(as(manager, "WAREHOUSE_MANAGER", get(BASE + "/shipments/" + out.shipment()))
                .andExpect(status().isOk()));
        assertThat(seen.path("deliveryRecord").path("cartons")).hasSize(3);
        assertThat(seen.path("deliveryRecord").path("missingCartons").asInt()).isEqualTo(1);
        // P6 (21 §4.1, BR-19): the draft is drawn up by the cartons received - the one carton, never the refused or
        // the missing one - dated the delivery day.
        com.stockflow.support.Await.until("the draft invoice of the cartons received", java.time.Duration.ofSeconds(15),
                () -> jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class,
                        out.shipment()) == 1);
        assertThat(jdbc.queryForObject("SELECT sum(l.quantity) FROM invoicing.einvoice_line l JOIN invoicing.einvoice e "
                + "ON e.id = l.einvoice_id WHERE e.shipment_id = ? AND l.kind = 'GOODS'", Long.class, out.shipment()))
                .as("P6 invoices by the cartons received").isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT e.issue_date = s.delivered_on FROM invoicing.einvoice e "
                + "JOIN fulfillment.shipment s ON s.id = e.shipment_id WHERE e.shipment_id = ?", Boolean.class,
                out.shipment())).as("dated the delivery day").isTrue();
    }

    @Test
    @DisplayName("FAILED / REFUSED: every carton refused with its criterion and photo, 1-5 photos of the failure; "
            + "LOST is a reason of before")
    void refusedWhole() throws Exception {
        Out out = arrived(2);
        List<String> ids = cartons(out);
        record(out, "{\"result\":\"FAILED\",\"version\":$version,\"failureReason\":\"REFUSED\","
                + "\"evidenceUploadIds\":[" + file() + "]}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_CARTONS_INCOMPLETE"));
        JsonNode trip = data(record(out, "{\"result\":\"FAILED\",\"version\":$version,\"failureReason\":"
                + "\"REFUSED\",\"evidenceUploadIds\":[" + file() + "],\"cartons\":[{\"packageId\":\"" + ids.get(0)
                + "\",\"outcome\":\"REFUSED\",\"refusalReason\":\"WRONG_ITEM\",\"photoUploadIds\":[" + file()
                + "]},{\"packageId\":\"" + ids.get(1) + "\",\"outcome\":\"REFUSED\",\"refusalReason\":\"WRONG_ITEM\","
                + "\"photoUploadIds\":[" + file() + "]}]}").andExpect(status().isOk()));
        assertThat(trip.path("stops").get(0).path("status").asText()).isEqualTo("DELIVERY_FAILED");
        assertThat(trip.path("stops").get(0).path("refusedCartons").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM ordering.order_shipment WHERE id = ?", String.class,
                out.shipment())).isEqualTo("REFUSED");
    }

    @Test
    @DisplayName("GT-16: the warehouse manager enters it on behalf with why and the shipment's version - DEPARTED and "
            + "ARRIVED entered with it; the driver's trip shows it recorded")
    void enteredOnBehalf() throws Exception {
        Out out = handedOver(1);
        long version = jdbc.queryForObject("SELECT version FROM fulfillment.shipment WHERE id = ?", Long.class,
                out.shipment());
        String delivery = "{\"result\":\"FAILED\",\"version\":" + version + ",\"failureReason\":\"VEHICLE_ISSUE\","
                + "\"evidenceUploadIds\":[" + file() + "]%s}";
        as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/shipments/" + out.shipment() + "/delivery-outcome"),
                delivery.formatted(""))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        JsonNode seen = data(as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/shipments/" + out.shipment()
                + "/delivery-outcome"), delivery.formatted(",\"onBehalfNote\":\"Tài xế mất sóng, gọi điện báo\"")))
                .andExpect(status().isOk()));
        assertThat(seen.path("shipment").path("status").asText()).isEqualTo("DELIVERY_FAILED");
        assertThat(seen.path("deliveryRecord").path("enteredOnBehalf").asBoolean()).isTrue();
        assertThat(seen.path("deliveryRecord").path("failureReason").asText()).isEqualTo("VEHICLE_ISSUE");
        JsonNode trip = data(driver(out.driver(), get(TRIPS + "/" + out.loadId())).andExpect(status().isOk()));
        assertThat(trip.path("milestones")).extracting(m -> m.path("milestone").asText() + "|"
                + m.path("enteredOnBehalf").asBoolean()).containsExactly("DEPARTED|true", "ARRIVED|true");
        assertThat(trip.path("canReturn").asBoolean()).isTrue();
    }
}
