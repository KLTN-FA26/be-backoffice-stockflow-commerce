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
 * "Chuyến của tôi" through the real filter chain, permission aspect and database (kltn-docs 09 §2, §4.5, BR-49, BR-51,
 * BR-55; delivery round P4, contract P4): a trip assigned to driver A, handed over, tapped "Rời kho", "Đã tới nơi" and
 * "Về kho" by A - never seen nor tapped by driver B, nor by a warehouse role - "Về kho" refused while its shipment is
 * HANDED_OVER, and once COMPLETED the vehicle and the driver take a new trip. The shipment's outcome is recorded by the
 * driver on the app (delivery round P5): once, never by another driver, never with a reason of before.
 *
 * <p>Its own context, hence its own database.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=driver-trips",
        "stockflow.upload-inspection.enabled=false"})
class DriverTripIntegrationTest {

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
        if (cup == null) {
            cup = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
            CartonStationSupport.giveCartonsASize(tx, jdbc, cup.sku());
        }
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2);
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, 1, 6_000_000));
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

    // ---- the journey -----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("driver A's trip: seen and tapped by A only (B and the warehouse roles: 404 / 403); not before the "
            + "handover; DEPARTED, ARRIVED, 'Về kho' refused while the shipment is HANDED_OVER, then COMPLETED once it "
            + "has its outcome; the vehicle and the driver then take a new trip")
    void aDriversTripFromAssignmentBackToTheWarehouse() throws Exception {
        UUID shipment = shipment();
        String loadId = trip(shipment);
        TripCrews.Crew crewA = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        TripCrews.Crew crewB = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        UUID a = crewA.driverUserId();
        UUID b = crewB.driverUserId();
        assign(loadId, crewA).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ASSIGNED"));

        // A sees it, assigned; B sees nothing and may not tap it; a warehouse role has no driver-trips.
        assertThat(data(driver(a, get(TRIPS)).andExpect(status().isOk()))).singleElement().satisfies(row -> {
            assertThat(row.path("loadId").asText()).isEqualTo(loadId);
            assertThat(row.path("status").asText()).isEqualTo("ASSIGNED");
            assertThat(row.path("vehiclePlate").asText()).isEqualTo(crewA.plate());
            assertThat(row.path("stopCount").asInt()).isEqualTo(1);
            assertThat(row.path("packageCount").asInt()).isPositive();
            assertThat(row.hasNonNull("assignedAt")).isTrue();
        });
        assertThat(data(driver(b, get(TRIPS + "?scope=current")).andExpect(status().isOk()))).isEmpty();
        driver(b, get(TRIPS + "/" + loadId)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));
        driver(b, body(post(TRIPS + "/" + loadId + "/departed"), version(TripCrews.version(jdbc, loadId))))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));
        as(manager, "WAREHOUSE_MANAGER", get(TRIPS)).andExpect(status().isForbidden());
        driver(a, get(TRIPS + "?scope=all")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        // The detail: what the delivery needs, nothing of prices.
        JsonNode assigned = data(driver(a, get(TRIPS + "/" + loadId)).andExpect(status().isOk()));
        assertThat(assigned.path("canDepart").asBoolean()).as("not handed over yet").isFalse();
        assertThat(assigned.path("stops")).singleElement().satisfies(stop -> {
            assertThat(stop.path("shipmentId").asText()).isEqualTo(shipment.toString());
            assertThat(stop.path("orderNumber").asText()).isNotBlank();
            assertThat(stop.path("customerName").asText()).isNotBlank();
            assertThat(stop.path("cartonCount").asInt()).isPositive();
            assertThat(stop.path("lines")).isNotEmpty();
            assertThat(stop.path("canArrive").asBoolean()).isFalse();
        });
        assertThat(assigned.toString()).as("no price on the driver's trip (09 §2)").doesNotContainIgnoringCase("price")
                .doesNotContainIgnoringCase("amount");
        driver(a, body(post(TRIPS + "/" + loadId + "/departed"), version(assigned.path("version").asLong())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TRACKING_MILESTONE_LOAD_NOT_DISPATCHED"));

        HandoverFlow.confirm(this::dispatch, LOADS, loadId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISPATCHED"));

        // In order: ARRIVED and "Về kho" need DEPARTED first.
        long v = versionOf(a, loadId);
        driver(a, body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/arrived"), version(v)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("TRIP_NOT_DEPARTED"));
        driver(a, body(post(TRIPS + "/" + loadId + "/returned"), version(v)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("TRIP_NOT_DEPARTED"));

        JsonNode departed = data(driver(a, body(post(TRIPS + "/" + loadId + "/departed"), version(v)))
                .andExpect(status().isOk()));
        assertThat(departed.hasNonNull("departedAt")).isTrue();
        assertThat(departed.path("canDepart").asBoolean()).isFalse();
        assertThat(departed.path("version").asLong()).as("the trip's version moved").isGreaterThan(v);
        assertThat(departed.path("milestones")).singleElement().satisfies(m -> {
            assertThat(m.path("milestone").asText()).isEqualTo("DEPARTED");
            assertThat(m.path("enteredOnBehalf").asBoolean()).isFalse();
        });
        driver(a, body(post(TRIPS + "/" + loadId + "/departed"), version(v))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TRACKING_MILESTONE_ALREADY_RECORDED"));
        long now = departed.path("version").asLong();
        driver(a, body(post(TRIPS + "/" + loadId + "/shipments/" + UUID.randomUUID() + "/arrived"), version(now)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("SHIPMENT_NOT_ON_TRIP"));

        JsonNode arrived = data(driver(a, body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/arrived"),
                version(now))).andExpect(status().isOk()));
        assertThat(arrived.path("stops").get(0).hasNonNull("arrivedAt")).isTrue();
        assertThat(arrived.path("stops").get(0).path("canArrive").asBoolean()).isFalse();

        // "Về kho" waits for the shipment's outcome (BR-55), naming it.
        assertThat(arrived.path("canReturn").asBoolean()).isFalse();
        assertThat(arrived.path("pendingShipmentCodes")).hasSize(1);
        driver(a, body(post(TRIPS + "/" + loadId + "/returned"), version(arrived.path("version").asLong())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("TRIP_SHIPMENTS_PENDING"))
                .andExpect(jsonPath("$.details.shipmentCodes[0]")
                        .value(arrived.path("pendingShipmentCodes").get(0).asText()));

        // P5: the driver records the outcome on the app - once - then "Về kho".
        assertThat(arrived.path("stops").get(0).path("canRecord").asBoolean()).isTrue();
        String failed = "{\"result\":\"FAILED\",\"version\":%d,\"failureReason\":\"CUSTOMER_ABSENT\","
                + "\"evidenceUploadIds\":[\"%s\"]}";
        driver(b, body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/delivery"),
                failed.formatted(versionOf(a, loadId), UUID.randomUUID()))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));
        driver(a, body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/delivery"),
                failed.formatted(versionOf(a, loadId), UUID.randomUUID()).replace("CUSTOMER_ABSENT", "LOST")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("DELIVERY_REASON_RETIRED"));
        JsonNode recorded = data(driver(a, body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/delivery"),
                failed.formatted(versionOf(a, loadId), UUID.randomUUID()))).andExpect(status().isOk()));
        assertThat(recorded.path("stops").get(0).path("status").asText()).isEqualTo("DELIVERY_FAILED");
        assertThat(recorded.path("stops").get(0).path("result").asText()).isEqualTo("FAILED");
        assertThat(recorded.path("stops").get(0).path("canRecord").asBoolean()).isFalse();
        assertThat(recorded.path("canReturn").asBoolean()).as("every shipment has its record").isTrue();
        driver(a, body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/delivery"),
                failed.formatted(recorded.path("version").asLong(), UUID.randomUUID())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("SHIPMENT_ALREADY_SETTLED"));
        assertThat(jdbc.queryForObject("SELECT result || '|' || entered_on_behalf FROM fulfillment.delivery_record "
                + "WHERE shipment_id = ?", String.class, shipment)).isEqualTo("FAILED|false");
        JsonNode back = data(driver(a, body(post(TRIPS + "/" + loadId + "/returned"),
                version(versionOf(a, loadId)))).andExpect(status().isOk()));
        assertThat(back.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(back.hasNonNull("completedAt")).isTrue();
        assertThat(back.hasNonNull("returnedAt")).isTrue();
        assertThat(back.path("milestones")).extracting(m -> m.path("milestone").asText())
                .containsExactly("DEPARTED", "ARRIVED", "RETURNED");
        assertThat(jdbc.queryForObject("SELECT completed_by FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                UUID.class, loadId)).isEqualTo(a);

        // Done: no longer current, listed as done; the warehouse sees it COMPLETED, by the driver, not on behalf.
        assertThat(data(driver(a, get(TRIPS)).andExpect(status().isOk()))).isEmpty();
        assertThat(data(driver(a, get(TRIPS + "?scope=done")).andExpect(status().isOk()))).singleElement()
                .satisfies(row -> assertThat(row.path("status").asText()).isEqualTo("COMPLETED"));
        JsonNode seen = data(dispatch(get(LOADS + "/" + loadId)).andExpect(status().isOk()));
        assertThat(seen.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(seen.path("completedOnBehalf").asBoolean()).isFalse();
        assertThat(seen.path("trackingMilestones")).hasSize(3);

        // BR-49: back, the vehicle and the driver take a new trip.
        String next = trip(shipment());
        assign(next, crewA).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ASSIGNED"));
    }
}
