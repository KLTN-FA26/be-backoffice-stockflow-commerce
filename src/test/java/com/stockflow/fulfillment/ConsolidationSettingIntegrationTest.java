package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.internal.service.ConsolidationSettings;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The consolidation switch over HTTP with security on (VC-13; HOP-DONG-API §3.2 S4-S6): off by default; read by whoever
 * plans loads and by the Sales Manager; switched by the System Admin alone, each switch logged; a stale version is 409.
 * The row is shared by the whole database, so every test switches it back off.
 */
@SecuredIntegrationTest
class ConsolidationSettingIntegrationTest {

    private static final String PATH = "/api/v1/fulfillment/consolidation-setting";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ConsolidationSettings settings;

    private SecuredMvc http;
    private StaffFixtures staff;
    private UUID admin;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        admin = staff.staff("SYSTEM_ADMIN");
    }

    @AfterEach
    void offAgain() {
        // In a transaction: the pool does not auto-commit (CLAUDE.md §5), so a bare update would be rolled back.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.consolidation_setting SET consolidation_allowed ="
                + " FALSE, updated_by = NULL WHERE id = 1"));
    }

    @Test
    @DisplayName("VC-13: off by default; the warehouse manager and the Sales Manager read it, Sales do not")
    void offByDefaultAndWhoReadsIt() throws Exception {
        assertThat(settings.allowed()).isFalse();
        UUID warehouseManager = staff.staff("WAREHOUSE_MANAGER", staff.hcm());
        as(Role.WAREHOUSE_MANAGER, warehouseManager, get(PATH), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.consolidationAllowed").value(false))
                .andExpect(jsonPath("$.data.version").value(version()));
        as(Role.SALES_MANAGER, staff.staff("SALES_MANAGER"), get(PATH), null).andExpect(status().isOk());
        as(Role.SALES_STAFF, staff.staff("SALES_STAFF"), get(PATH), null).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("VC-13: only the System Admin switches it; the Sales Manager and the warehouse manager are 403")
    void adminOnly() throws Exception {
        long version = version();
        as(Role.SALES_MANAGER, staff.staff("SALES_MANAGER"), put(PATH), body(version, true, null))
                .andExpect(status().isForbidden());
        as(Role.WAREHOUSE_MANAGER, staff.staff("WAREHOUSE_MANAGER", staff.hcm()), put(PATH), body(version, true, null))
                .andExpect(status().isForbidden());
        assertThat(settings.allowed()).isFalse();
        assertThat(version()).isEqualTo(version);
    }

    @Test
    @DisplayName("VC-13: the admin switches it on, logged with the note; the same value again writes nothing; stale 409")
    void adminSwitchesAndItIsLogged() throws Exception {
        long version = version();
        long logged = logRows();

        JsonNode on = data(as(Role.SYSTEM_ADMIN, admin, put(PATH), body(version, true, "The committee asked"))
                .andExpect(status().isOk()));
        assertThat(on.at("/consolidationAllowed").asBoolean()).isTrue();
        assertThat(on.at("/version").asLong()).isEqualTo(version + 1);
        assertThat(on.at("/updatedByName").asText()).isNotBlank();
        assertThat(settings.allowed()).isTrue();
        assertThat(logRows()).isEqualTo(logged + 1);

        JsonNode newest = data(as(Role.SYSTEM_ADMIN, admin, get(PATH + "/changes").param("size", "1"), null)
                .andExpect(status().isOk())).at("/items/0");
        assertThat(newest.at("/changedById").asText()).isEqualTo(admin.toString());
        assertThat(newest.at("/allowedBefore").asBoolean()).isFalse();
        assertThat(newest.at("/allowedAfter").asBoolean()).isTrue();
        assertThat(newest.at("/note").asText()).isEqualTo("The committee asked");

        as(Role.SYSTEM_ADMIN, admin, put(PATH), body(version + 1, true, null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(version + 1));
        assertThat(logRows()).isEqualTo(logged + 1);

        as(Role.SYSTEM_ADMIN, admin, put(PATH), body(version, false, null)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        as(Role.SYSTEM_ADMIN, admin, put(PATH), body(null, false, null)).andExpect(status().isBadRequest());
        assertThat(settings.allowed()).isTrue();
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM fulfillment.consolidation_setting WHERE id = 1", Long.class);
    }

    private long logRows() {
        return jdbc.queryForObject("SELECT count(*) FROM fulfillment.consolidation_setting_change", Long.class);
    }

    private static Map<String, Object> body(Long version, boolean allowed, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("consolidationAllowed", allowed);
        body.put("note", note);
        return body;
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request, Object body)
            throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        return http.asRole(role, user, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString()).at("/data");
    }
}
