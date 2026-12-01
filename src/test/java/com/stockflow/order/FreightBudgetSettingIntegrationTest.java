package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Role;
import com.stockflow.order.api.FreightBudgetSettings;
import com.stockflow.order.internal.service.FreightBudgetSettingService;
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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The vehicle budget parameters over HTTP with security on (VC-14; HOP-DONG-API §3.2 S1-S3): Sales read them and are
 * refused a change (403); the Sales Manager changes them, each change logged once with who and why; a save that changes
 * nothing logs nothing; a stale version, or the second of two saves at once, is 409 OPTIMISTIC_LOCK; out-of-bounds
 * values are 400. The row is shared by the whole database, so every test puts the defaults back.
 */
@SecuredIntegrationTest
class FreightBudgetSettingIntegrationTest {

    private static final String PATH = "/api/v1/freight-settings/budget";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired FreightBudgetSettingService service;
    @Autowired FreightBudgetSettings published;

    private SecuredMvc http;
    private StaffFixtures staff;
    private UUID manager;
    private UUID sales;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
    }

    @AfterEach
    void defaultsBack() {
        // In a transaction: the pool does not auto-commit (CLAUDE.md §5), so a bare update would be rolled back.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.freight_budget_setting SET contingency_percent = 10,"
                + " overrun_threshold_percent = 10, updated_by = NULL WHERE id = 1"));
    }

    @Test
    @DisplayName("VC-14: Sales read the parameters but may not change them; the customer reads nothing")
    void salesReadOnly() throws Exception {
        long version = version();
        as(Role.SALES_STAFF, sales, get(PATH), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contingencyPercent").value(10.0))
                .andExpect(jsonPath("$.data.overrunThresholdPercent").value(10.0))
                .andExpect(jsonPath("$.data.version").value(version));
        as(Role.SALES_STAFF, sales, get(PATH + "/changes"), null).andExpect(status().isOk());
        as(Role.SALES_STAFF, sales, put(PATH), body(version, "12", "10", null)).andExpect(status().isForbidden());
        as(Role.WAREHOUSE_STAFF, staff.staff("WAREHOUSE_STAFF"), get(PATH), null).andExpect(status().isForbidden());
        assertThat(version()).isEqualTo(version);
    }

    @Test
    @DisplayName("VC-14: the Sales Manager changes them; one log row with before, after, who and the note")
    void managerChangesAndItIsLogged() throws Exception {
        long version = version();
        long logged = logRows();

        JsonNode saved = data(as(Role.SALES_MANAGER, manager, put(PATH),
                body(version, "12.5", "15", "Ahamove raised its prices")).andExpect(status().isOk()));
        assertThat(saved.at("/contingencyPercent").decimalValue()).isEqualByComparingTo("12.5");
        assertThat(saved.at("/overrunThresholdPercent").decimalValue()).isEqualByComparingTo("15");
        assertThat(saved.at("/version").asLong()).isEqualTo(version + 1);
        assertThat(saved.at("/updatedAt").isNull()).isFalse();
        assertThat(saved.at("/updatedByName").asText()).isNotBlank();
        assertThat(published.current().contingencyPercent()).isEqualByComparingTo("12.5");
        assertThat(published.current().version()).isEqualTo(version + 1);

        assertThat(logRows()).isEqualTo(logged + 1);
        JsonNode log = data(as(Role.SALES_STAFF, sales, get(PATH + "/changes").param("size", "1"), null)
                .andExpect(status().isOk()));
        JsonNode newest = log.at("/items/0");
        assertThat(newest.at("/changedById").asText()).isEqualTo(manager.toString());
        assertThat(newest.at("/changedByName").asText()).isNotBlank();
        assertThat(newest.at("/contingencyBefore").decimalValue()).isEqualByComparingTo("10");
        assertThat(newest.at("/contingencyAfter").decimalValue()).isEqualByComparingTo("12.5");
        assertThat(newest.at("/thresholdBefore").decimalValue()).isEqualByComparingTo("10");
        assertThat(newest.at("/thresholdAfter").decimalValue()).isEqualByComparingTo("15");
        assertThat(newest.at("/note").asText()).isEqualTo("Ahamove raised its prices");

        // The same values again: 200, nothing written, the version unmoved.
        as(Role.SALES_MANAGER, manager, put(PATH), body(version + 1, "12.50", "15.0", "again"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(version + 1));
        assertThat(logRows()).isEqualTo(logged + 1);
        assertThat(version()).isEqualTo(version + 1);
    }

    @Test
    @DisplayName("S2: a version read before someone else's save is 409 OPTIMISTIC_LOCK and changes nothing")
    void staleVersion() throws Exception {
        long version = version();
        as(Role.SALES_MANAGER, manager, put(PATH), body(version, "11", "10", null)).andExpect(status().isOk());
        as(Role.SALES_MANAGER, manager, put(PATH), body(version, "13", "10", null))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        assertThat(published.current().contingencyPercent()).isEqualByComparingTo("11");
    }

    @Test
    @DisplayName("O-21: outside 0..100, three decimals, a missing version or a note too long are 400 VALIDATION_FAILED")
    void bounds() throws Exception {
        long version = version();
        long logged = logRows();
        for (Map<String, Object> bad : List.of(body(version, "100.01", "10", null), body(version, "-1", "10", null),
                body(version, "10", "101", null), body(version, "10.125", "10", null),
                body(null, "12", "10", null), body(version, "12", "10", "x".repeat(501)))) {
            as(Role.SALES_MANAGER, manager, put(PATH), bad).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        }
        as(Role.SALES_MANAGER, manager, put(PATH), body(version, "0", "100", null)).andExpect(status().isOk());
        assertThat(logRows()).isEqualTo(logged + 1);
    }

    @Test
    @DisplayName("S2 lock order: of two saves naming the same version at once, one wins and the other is OPTIMISTIC_LOCK")
    void twoSavesAtOnce() throws Exception {
        long version = version();
        long logged = logRows();
        UUID other = staff.staff("SALES_MANAGER");
        CountDownLatch firstHoldsTheRow = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        CompletableFuture<Object> first = CompletableFuture.supplyAsync(() -> outcome(() -> tx.execute(s -> {
            FreightBudgetSettingService.View view = service.update(version, new BigDecimal("11"), BigDecimal.TEN,
                    "first", manager);
            firstHoldsTheRow.countDown();
            await(release);
            return view;
        })));
        assertThat(firstHoldsTheRow.await(30, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Object> second = CompletableFuture.supplyAsync(() -> outcome(() ->
                service.update(version, new BigDecimal("13"), BigDecimal.TEN, "second", other)));
        release.countDown();

        List<Object> outcomes = new ArrayList<>(List.of(first.get(60, TimeUnit.SECONDS),
                second.get(60, TimeUnit.SECONDS)));
        assertThat(outcomes).filteredOn(FreightBudgetSettingService.View.class::isInstance).hasSize(1);
        assertThat(outcomes).filteredOn(ErrorCode.OPTIMISTIC_LOCK::equals).hasSize(1);
        assertThat(logRows()).isEqualTo(logged + 1);
        assertThat(published.current().contingencyPercent()).isEqualByComparingTo("11");
        assertThat(published.current().version()).isEqualTo(version + 1);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private static Object outcome(java.util.function.Supplier<Object> call) {
        try {
            return call.get();
        } catch (BusinessException e) {
            return e.errorCode();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM ordering.freight_budget_setting WHERE id = 1", Long.class);
    }

    private long logRows() {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.freight_budget_setting_change", Long.class);
    }

    private static Map<String, Object> body(Long version, String contingency, String threshold, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("contingencyPercent", new BigDecimal(contingency));
        body.put("overrunThresholdPercent", new BigDecimal(threshold));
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
