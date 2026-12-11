package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.Await;
import com.stockflow.support.DriverProfiles;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The driver profiles by warehouse through the real filter chain, permission aspect and database (kltn-docs 09 BR-48;
 * owner decisions 11/12/2026, impl-giao-p1-q3..q5): the warehouse manager gives a DRIVER account of their warehouse a
 * profile, picked from the candidates, one per account; a manager of another warehouse does not see it; stopping needs a
 * reason; a transfer goes only to the account's warehouses, at once, and tells the destination; a warehouse taken off
 * the account shows as a mismatch.
 */
@SecuredIntegrationTest
class DriverIntegrationTest {

    private static final String BASE = "/api/v1/fulfillment/drivers";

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

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        hcm = staff.hcm();
        other = staff.otherWarehouse();
        managerHcm = staff.staff("WAREHOUSE_MANAGER", hcm);
        managerOther = staff.staff("WAREHOUSE_MANAGER", other.id());
    }

    private ResultActions send(UUID user, MockHttpServletRequestBuilder request, String body) throws Exception {
        return http.asRole(Role.WAREHOUSE_MANAGER, user, request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private JsonNode create(UUID user, UUID warehouse, UUID manager) throws Exception {
        return data(send(manager, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"c","phone":"0912 345 678","note":"test"}"""
                .formatted(user, warehouse)).andExpect(status().isCreated()));
    }

    private String username(UUID user) {
        return jdbc.queryForObject("SELECT username FROM identity.app_user WHERE id = ?", String.class, user);
    }

    @Test
    @DisplayName("a candidate of the manager's warehouse gets one profile, found by username and phone, logged")
    void creates() throws Exception {
        UUID driver = staff.staff("DRIVER", hcm);
        UUID clerk = staff.staff("WAREHOUSE_STAFF", hcm);

        JsonNode candidates = data(http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/candidates")
                .param("warehouseId", hcm.toString())).andExpect(status().isOk()));
        List<String> ids = new ArrayList<>();
        candidates.forEach(c -> ids.add(c.get("userId").asText()));
        assertThat(ids).contains(driver.toString()).doesNotContain(clerk.toString());

        JsonNode created = create(driver, hcm, managerHcm);
        assertThat(created.get("licenseClass").asText()).isEqualTo("C");
        assertThat(created.get("phone").asText()).isEqualTo("0912345678");
        assertThat(created.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.get("warehouseCode").asText()).isEqualTo("HCM");
        assertThat(created.get("username").asText()).isEqualTo(username(driver));
        assertThat(created.get("userActive").asBoolean()).isTrue();
        assertThat(created.get("warehouseMismatch").asBoolean()).isFalse();
        assertThat(created.get("assignedWarehouseIds").get(0).asText()).isEqualTo(hcm.toString());
        String id = created.get("driverId").asText();

        send(managerHcm, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"C","phone":"0912345678"}""".formatted(driver, hcm))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_PROFILE_EXISTS"));
        JsonNode after = data(http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/candidates")
                .param("warehouseId", hcm.toString())));
        after.forEach(c -> assertThat(c.get("userId").asText()).isNotEqualTo(driver.toString()));

        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE).param("search", username(driver)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].driverId").value(id));
        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE).param("search", "0912345678")
                        .param("warehouseId", hcm.toString()).param("licenseClass", "C"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isNotEmpty());
        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/" + id + "/changes"))
                .andExpect(jsonPath("$.data[0].kind").value("CREATED"));
    }

    @Test
    @DisplayName("not an active DRIVER, or not assigned to the warehouse: refused with its own code")
    void refusesTheWrongAccount() throws Exception {
        UUID clerk = staff.staff("WAREHOUSE_STAFF", hcm);
        send(managerHcm, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"C","phone":"0912345678"}""".formatted(clerk, hcm))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_USER_NOT_DRIVER"));

        UUID elsewhere = staff.staff("DRIVER", other.id());
        send(managerHcm, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"C","phone":"0912345678"}""".formatted(elsewhere, hcm))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_WAREHOUSE_NOT_ASSIGNED"));

        UUID locked = staff.staff("DRIVER", hcm);
        staff.setStatus(locked, "LOCKED");
        send(managerHcm, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"C","phone":"0912345678"}""".formatted(locked, hcm))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_USER_NOT_DRIVER"));

        UUID driver = staff.staff("DRIVER", hcm);
        send(managerHcm, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"A1","phone":"12-34"}""".formatted(driver, hcm))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("a manager of another warehouse neither sees, changes nor creates there; warehouse staff only read")
    void ownWarehouseOnly() throws Exception {
        UUID driver = staff.staff("DRIVER", hcm);
        String id = create(driver, hcm, managerHcm).get("driverId").asText();

        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE + "/" + id)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_NOT_FOUND"));
        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE).param("warehouseId", hcm.toString()))
                .andExpect(jsonPath("$.data.items").isEmpty());
        send(managerOther, post(BASE + "/" + id + "/status"),
                "{\"status\":\"INACTIVE\",\"reason\":\"x\",\"version\":0}").andExpect(status().isNotFound());
        UUID second = staff.staff("DRIVER", hcm);
        send(managerOther, post(BASE), """
                {"userId":"%s","warehouseId":"%s","licenseClass":"C","phone":"0912345678"}""".formatted(second, hcm))
                .andExpect(status().isForbidden());

        UUID clerk = staff.staff("WAREHOUSE_STAFF", hcm);
        http.asRole(Role.WAREHOUSE_STAFF, clerk, get(BASE + "/" + id)).andExpect(status().isOk());
        http.asRole(Role.WAREHOUSE_STAFF, clerk, get(BASE + "/candidates").param("warehouseId", hcm.toString()))
                .andExpect(status().isForbidden());
        // The driver's own account holds nothing yet.
        http.asRole(Role.DRIVER, driver, get(BASE + "/" + id)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("changed in place, stopped with a reason, put back; the log keeps each step")
    void changesAndStops() throws Exception {
        UUID driver = staff.staff("DRIVER", hcm);
        JsonNode created = create(driver, hcm, managerHcm);
        String id = created.get("driverId").asText();

        JsonNode changed = data(send(managerHcm, put(BASE + "/" + id), """
                {"licenseClass":"CE","phone":"+84912345678","version":%d}""".formatted(created.get("version").asLong()))
                .andExpect(status().isOk()));
        assertThat(changed.get("licenseClass").asText()).isEqualTo("CE");
        assertThat(changed.get("note").isNull()).isTrue();
        send(managerHcm, put(BASE + "/" + id), """
                {"licenseClass":"C","phone":"0912345678","version":%d}""".formatted(created.get("version").asLong()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        send(managerHcm, post(BASE + "/" + id + "/status"),
                "{\"status\":\"INACTIVE\",\"version\":%d}".formatted(changed.get("version").asLong()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].code").value("DRIVER_STATUS_REASON_REQUIRED"));
        JsonNode stopped = data(send(managerHcm, post(BASE + "/" + id + "/status"),
                "{\"status\":\"INACTIVE\",\"reason\":\"Nghỉ phép dài\",\"version\":%d}".formatted(
                        changed.get("version").asLong())).andExpect(status().isOk()));
        assertThat(stopped.get("status").asText()).isEqualTo("INACTIVE");
        data(send(managerHcm, post(BASE + "/" + id + "/status"),
                "{\"status\":\"ACTIVE\",\"version\":%d}".formatted(stopped.get("version").asLong()))
                .andExpect(status().isOk()));

        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/" + id + "/changes"))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].kind").value("STATUS"))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data[1].reason").value("Nghỉ phép dài"))
                .andExpect(jsonPath("$.data[2].kind").value("UPDATED"));
    }

    @Test
    @DisplayName("a transfer goes only to the account's warehouses, at once, logged with the reason; the destination "
            + "is told")
    void transfers() throws Exception {
        UUID driver = staff.staff("DRIVER", hcm, other.id());
        JsonNode created = create(driver, hcm, managerHcm);
        String id = created.get("driverId").asText();
        long version = created.get("version").asLong();

        send(managerHcm, post(BASE + "/" + id + "/transfer"), """
                {"toWarehouseId":"%s","reason":"Điều","version":%d}""".formatted(hcm, version))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_TRANSFER_SAME_WAREHOUSE"));
        StaffFixtures.Warehouse third = staff.otherWarehouse();
        send(managerHcm, post(BASE + "/" + id + "/transfer"), """
                {"toWarehouseId":"%s","reason":"Điều","version":%d}""".formatted(third.id(), version))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DRIVER_WAREHOUSE_NOT_ASSIGNED"));

        JsonNode moved = data(send(managerHcm, post(BASE + "/" + id + "/transfer"), """
                {"toWarehouseId":"%s","reason":"Điều tài xế sang kho mới","version":%d}""".formatted(other.id(),
                version)).andExpect(status().isOk()));
        assertThat(moved.get("warehouseId").asText()).isEqualTo(other.id().toString());

        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE + "/" + id)).andExpect(status().isOk());
        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/" + id)).andExpect(status().isNotFound());
        http.asRole(Role.WAREHOUSE_MANAGER, managerOther, get(BASE + "/" + id + "/changes"))
                .andExpect(jsonPath("$.data[0].kind").value("TRANSFERRED"))
                .andExpect(jsonPath("$.data[0].fromWarehouseId").value(hcm.toString()))
                .andExpect(jsonPath("$.data[0].reason").value("Điều tài xế sang kho mới"));
        Await.until("the destination's manager is told", Duration.ofSeconds(20),
                () -> staff.messages(managerOther) >= 1);
        assertThat(staff.messages(managerHcm)).isZero();
    }

    @Test
    @DisplayName("a warehouse the System Admin took off the account shows as a mismatch")
    void mismatch() throws Exception {
        UUID driver = staff.staff("DRIVER", hcm);
        String id = tx.execute(s -> DriverProfiles.give(jdbc, driver, hcm)).toString();
        tx.executeWithoutResult(s -> jdbc.update("DELETE FROM identity.user_warehouse WHERE user_id = ?", driver));

        http.asRole(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.warehouseMismatch").value(true))
                .andExpect(jsonPath("$.data.assignedWarehouseIds").isEmpty());
    }
}
