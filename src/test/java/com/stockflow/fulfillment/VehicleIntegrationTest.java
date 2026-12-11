package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.Await;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The company's own vehicles by warehouse through the real filter chain, permission aspect and database (kltn-docs 09
 * BR-48, BR-12; open-questions XR-1; the owner's transfer decisions of 10/12/2026): a warehouse manager declares a
 * vehicle at their warehouse, the plate is unique on its letters and digits, the fleet says which warehouse has which,
 * a manager of another warehouse does not see it, and a transfer moves it at once and tells the destination.
 */
@SecuredIntegrationTest
class VehicleIntegrationTest {

    private static final String BASE = "/api/v1/fulfillment/vehicles";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;

    private SecuredMvc http;
    private StaffFixtures staff;
    private UUID hcm;
    private StaffFixtures.Warehouse other;
    private UUID managerHcm;
    private UUID managerOther;
    private UUID truckType;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        hcm = staff.hcm();
        other = staff.otherWarehouse();
        managerHcm = staff.staff("WAREHOUSE_MANAGER", hcm);
        managerOther = staff.staff("WAREHOUSE_MANAGER", other.id());
        truckType = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
    }

    /** A plate no other test uses, written with its dash and dot. */
    private static String plate() {
        int n = ThreadLocalRandom.current().nextInt(10_000, 99_999);
        return "99Z-" + (n / 100) + "." + String.format("%02d", n % 100);
    }

    private ResultActions send(UUID user, MockHttpServletRequestBuilder request, String body) throws Exception {
        return http.asRole(Role.WAREHOUSE_MANAGER, user, request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private JsonNode declare(String plate, UUID warehouse, UUID manager) throws Exception {
        return data(send(manager, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s","note":"test"}"""
                .formatted(plate, truckType, warehouse)).andExpect(status().isCreated()));
    }

    @Test
    @DisplayName("declared at the manager's warehouse, unique on letters and digits, counted in the fleet, logged")
    void declares() throws Exception {
        String plate = plate();
        JsonNode created = declare(plate.toLowerCase(), hcm, managerHcm);
        assertThat(created.get("plate").asText()).isEqualTo(plate);
        assertThat(created.get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(created.get("warehouseCode").asText()).isEqualTo("HCM");
        String id = created.get("vehicleId").asText();

        send(managerHcm, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s"}"""
                .formatted(plate.replace("-", " ").replace(".", ""), truckType, hcm))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("VEHICLE_PLATE_TAKEN"));

        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE).param("search", plate.replace("-", "").replace(".", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].vehicleId").value(id));
        JsonNode fleet = data(http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/fleet")
                .param("warehouseId", hcm.toString())).andExpect(status().isOk()));
        boolean counted = false;
        for (JsonNode row : fleet) {
            if (row.get("vehicleTypeCode").asText().equals("TRUCK-5T")) {
                counted = row.get("available").asInt() >= 1;
            }
        }
        assertThat(counted).as("the fleet counts the new truck").isTrue();
        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/" + id + "/changes"))
                .andExpect(jsonPath("$.data[0].kind").value("CREATED"));

        // A container is a type of the catalogue, not a vehicle of the company.
        UUID container = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = '20DC'", UUID.class);
        send(managerHcm, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s"}""".formatted(plate(), container, hcm))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].code").value("VEHICLE_TYPE_NOT_FOR_FLEET"));
    }

    @Test
    @DisplayName("a manager of another warehouse neither sees, changes nor declares there")
    void ownWarehouseOnly() throws Exception {
        String id = declare(plate(), hcm, managerHcm).get("vehicleId").asText();

        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE + "/" + id)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("VEHICLE_NOT_FOUND"));
        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE).param("warehouseId", hcm.toString()))
                .andExpect(jsonPath("$.data.items").isEmpty());
        send(managerOther, post(BASE + "/" + id + "/status"), "{\"status\":\"INACTIVE\",\"version\":0}")
                .andExpect(status().isNotFound());
        send(managerOther, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s"}""".formatted(plate(), truckType, hcm))
                .andExpect(status().isForbidden());
        // Warehouse staff read but do not keep.
        UUID clerk = staff.staff("WAREHOUSE_STAFF", hcm);
        http.asRole(Role.WAREHOUSE_STAFF, clerk, get(BASE + "/" + id)).andExpect(status().isOk());
        http.asRole(Role.WAREHOUSE_STAFF, clerk, post(BASE + "/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"INACTIVE\",\"version\":0}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a transfer moves it at once with its status, is logged with the reason, and tells the destination")
    void transfers() throws Exception {
        JsonNode created = declare(plate(), hcm, managerHcm);
        String id = created.get("vehicleId").asText();
        JsonNode maintained = data(send(managerHcm, post(BASE + "/" + id + "/status"),
                "{\"status\":\"MAINTENANCE\",\"version\":%d}".formatted(created.get("version").asLong()))
                .andExpect(status().isOk()));

        send(managerHcm, post(BASE + "/" + id + "/transfer"), """
                {"toWarehouseId":"%s","reason":" ","version":%d}""".formatted(other.id(), maintained.get("version")
                .asLong())).andExpect(status().isBadRequest());
        send(managerHcm, put(BASE + "/" + id), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s","version":%d}""".formatted(
                maintained.get("plate").asText(), truckType, other.id(), maintained.get("version").asLong()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].code").value("VEHICLE_WAREHOUSE_BY_TRANSFER"));

        JsonNode moved = data(send(managerHcm, post(BASE + "/" + id + "/transfer"), """
                {"toWarehouseId":"%s","reason":"Điều xe sang kho mới","version":%d}""".formatted(other.id(),
                maintained.get("version").asLong())).andExpect(status().isOk()));
        assertThat(moved.get("warehouseId").asText()).isEqualTo(other.id().toString());
        assertThat(moved.get("status").asText()).isEqualTo("MAINTENANCE");

        // Now the destination's, and no longer the source's.
        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE + "/" + id)).andExpect(status().isOk());
        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/" + id)).andExpect(status().isNotFound());
        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE + "/" + id + "/changes"))
                .andExpect(jsonPath("$.data[0].kind").value("TRANSFERRED"))
                .andExpect(jsonPath("$.data[0].fromWarehouseId").value(hcm.toString()))
                .andExpect(jsonPath("$.data[0].reason").value("Điều xe sang kho mới"));
        Await.until("the destination's manager is told", Duration.ofSeconds(20),
                () -> staff.messages(managerOther) >= 1);
        assertThat(staff.messages(managerHcm)).isZero();
    }

    @Test
    @DisplayName("a load plan may use only the AVAILABLE vehicles of its warehouse (BR-12)")
    void planCountsTheWarehouseFleet() throws Exception {
        // A type of its own, so the demo fleet does not count: one vehicle at HCM, one in maintenance, one elsewhere.
        UUID type = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO fulfillment.vehicle_type (id, code, name, kind, "
                + "inner_length_mm, inner_width_mm, inner_height_mm, gusset_mm, max_payload_kg, is_preset, status, "
                + "created_at) VALUES (?, ?, 'Fleet test truck', 'TRUCK', 4300, 1800, 1800, 0, 2500, FALSE, 'ACTIVE', "
                + "NOW())", type, "FLT" + type.toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT)));
        String plate = plate();
        data(send(managerHcm, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s"}""".formatted(plate, type, hcm))
                .andExpect(status().isCreated()));
        send(managerHcm, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s","status":"MAINTENANCE"}"""
                .formatted(plate(), type, hcm)).andExpect(status().isCreated());
        send(managerOther, post(BASE), """
                {"plate":"%s","vehicleTypeId":"%s","warehouseId":"%s"}""".formatted(plate(), type, other.id()))
                .andExpect(status().isCreated());

        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get("/api/v1/fulfillment/vehicle-types/" + type))
                .andExpect(jsonPath("$.data.availableCount").value(2));
        JsonNode fleet = data(http.asRole(Role.SYSTEM_ADMIN, managerHcm, get(BASE + "/fleet")));
        int atHcm = -1;
        int inMaintenance = -1;
        for (JsonNode row : fleet) {
            if (row.get("vehicleTypeId").asText().equals(type.toString())
                    && row.get("warehouseId").asText().equals(hcm.toString())) {
                atHcm = row.get("available").asInt();
                inMaintenance = row.get("maintenance").asInt();
            }
        }
        assertThat(atHcm).isEqualTo(1);
        assertThat(inMaintenance).isEqualTo(1);
    }
}
