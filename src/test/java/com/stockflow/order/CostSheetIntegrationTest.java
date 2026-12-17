package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The cost sheets over HTTP with security on (ADR-0021; B2.1; THIET-KE k.1): the Accountant enters a sheet, the next
 * one supersedes it, every reader sees each break's band worked out from the policy in force, Sales Staff read none of
 * it, and the list costs the same number of statements whatever the page size.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000", ThreadStatements.PROPERTY})
class CostSheetIntegrationTest {

    private static final String SHEETS = "/api/v1/cost-sheets";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired com.stockflow.order.internal.service.CostSheetService costSheets;

    private SecuredMvc http;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID customer;
    private String sku;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        accountant = staff.staff("ACCOUNTANT");
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        today = LocalDate.now(BusinessCalendar.ZONE);
    }

    @Test
    @DisplayName("The Accountant enters a sheet: in force at once, its bands follow the policy; the next one replaces it")
    void enterAndSupersede() throws Exception {
        JsonNode first = data(as(Role.ACCOUNTANT, accountant, post(SHEETS),
                entry(sku, null, null, List.of(brk(1, 1000), brk(50, 900)), "first cost")).andExpect(status().isOk()));
        assertThat(first.at("/status").asText()).isEqualTo("ACTIVE");
        assertThat(first.at("/state").asText()).isEqualTo("VALID");
        assertThat(first.at("/origin").asText()).isEqualTo("ENTERED");
        assertThat(first.at("/validFrom").asText()).isEqualTo(today.toString());
        assertThat(LocalDate.parse(first.at("/validUntil").asText())).as("the policy's default validity")
                .isEqualTo(today.plusDays(jdbc.queryForObject(
                        "SELECT cost_validity_days FROM ordering.pricing_policy", Integer.class)));
        assertThat(first.at("/customerId").asText()).isEqualTo(customer.toString());
        assertThat(first.at("/enteredByName").asText()).isNotBlank();
        assertThat(first.at("/breaks")).hasSize(2);
        for (JsonNode b : first.at("/breaks")) {
            JsonNode band = b.at("/band");
            BigDecimal cost = b.at("/unitCost").decimalValue();
            BigDecimal min = band.at("/minMarkupPercent").decimalValue();
            assertThat(band.at("/floorUnitPrice").decimalValue()).isEqualByComparingTo(
                    cost.multiply(BigDecimal.valueOf(100).add(min)).divide(BigDecimal.valueOf(100), 0,
                            RoundingMode.CEILING));
            assertThat(band.at("/suggestedUnitPrice").decimalValue())
                    .isGreaterThanOrEqualTo(band.at("/floorUnitPrice").decimalValue());
            assertThat(band.at("/layer").asText()).isIn("DEFAULT", "PRODUCT_TYPE");
        }
        UUID firstId = UUID.fromString(first.at("/id").asText());
        assertThat(events.stream(CostSheetPublished.class).filter(e -> e.costSheetId().equals(firstId)))
                .singleElement().satisfies(e -> {
                    assertThat(e.sku()).isEqualTo(sku);
                    assertThat(e.origin()).isEqualTo("ENTERED");
                    assertThat(e.previousOverride()).isFalse();
                    assertThat(e.enteredBy()).isEqualTo(accountant);
                });

        JsonNode second = data(as(Role.ACCOUNTANT, accountant, post(SHEETS),
                entry(sku, today, today.plusDays(10), List.of(brk(1, 1100)), null)).andExpect(status().isOk()));
        JsonNode replaced = data(as(Role.SALES_MANAGER, manager, get(SHEETS + "/" + firstId), null)
                .andExpect(status().isOk()));
        assertThat(replaced.at("/status").asText()).isEqualTo("SUPERSEDED");
        assertThat(replaced.at("/state").asText()).isEqualTo("SUPERSEDED");
        List<String> actions = new ArrayList<>();
        replaced.at("/history").forEach(h -> actions.add(h.at("/kind").asText() + ":" + h.at("/action").asText()));
        assertThat(actions).containsExactlyInAnyOrder("COST:SUPERSEDED", "COST:ENTERED");

        JsonNode all = data(as(Role.PRODUCTION_COORDINATOR, staffOf("PRODUCTION_COORDINATOR"),
                get("/api/v1/customer-skus/" + sku + "/cost-sheets"), null).andExpect(status().isOk()));
        assertThat(all).hasSize(2);
        assertThat(all.get(0).at("/id").asText()).as("newest first").isEqualTo(second.at("/id").asText());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ? AND status = "
                + "'ACTIVE'", Long.class, sku)).isEqualTo(1);
    }

    @Test
    @DisplayName("Sales Staff read no cost and enter none; the Sales Manager reads but does not enter")
    void whoMay() throws Exception {
        UUID sheet = CostSheetRows.cover(jdbc, tx, entityManager, sku);
        for (MockHttpServletRequestBuilder read : List.of(get(SHEETS), get(SHEETS + "/" + sheet),
                get("/api/v1/customer-skus/" + sku + "/cost-sheets"))) {
            as(Role.SALES_STAFF, sales, read, null).andExpect(status().isForbidden());
        }
        as(Role.SALES_STAFF, sales, post(SHEETS), entry(sku, null, null, List.of(brk(1, 1)), null))
                .andExpect(status().isForbidden());
        as(Role.SALES_MANAGER, manager, post(SHEETS), entry(sku, null, null, List.of(brk(1, 1)), null))
                .andExpect(status().isForbidden());
        as(Role.SALES_MANAGER, manager, get(SHEETS + "/" + sheet), null).andExpect(status().isOk());
    }

    @Test
    @DisplayName("Refusals: an unknown SKU, bad breaks, a start after today, a SKU not ACTIVE, an unknown source")
    void refusals() throws Exception {
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry("NO-SUCH-SKU", null, null, List.of(brk(1, 1)), null))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_NOT_FOUND"));
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry(sku, null, null, List.of(brk(5, 10), brk(5, 9)), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_BREAKS_INVALID"));
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry(sku, null, null, List.of(brk(1, 0)), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_BREAKS_INVALID"));
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry(sku, today.plusDays(1), null, List.of(brk(1, 10)), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_VALIDITY_INVALID"));
        Map<String, Object> sourced = entry(sku, null, null, List.of(brk(1, 10)), null);
        sourced.put("sourceSheetId", UUID.randomUUID());
        as(Role.ACCOUNTANT, accountant, post(SHEETS), sourced).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_NOT_FOUND"));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = ?",
                sku));
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry(sku, null, null, List.of(brk(1, 10)), null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("COST_SHEET_SKU_INACTIVE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ?", Long.class, sku))
                .isZero();
        as(Role.ACCOUNTANT, accountant, get(SHEETS + "/" + UUID.randomUUID()), null)
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("COST_SHEET_NOT_FOUND"));
    }

    @Test
    @DisplayName("The list's filters: customer, state, ending soon, own band, print product type, layer")
    void filters() throws Exception {
        CostSheetRows.sheet(jdbc, tx, sku, accountant, today.minusDays(30), today.minusDays(1),
                new long[][] {{1, 500}});
        String other = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        CostSheetRows.sheet(jdbc, tx, other, accountant, today, today.plusDays(3), new long[][] {{1, 700}});

        assertThat(skus(Map.of("customerId", customer.toString()))).containsExactlyInAnyOrder(sku, other);
        assertThat(skus(Map.of("customerId", customer.toString(), "state", "EXPIRED"))).containsExactly(sku);
        assertThat(skus(Map.of("customerId", customer.toString(), "state", "VALID"))).containsExactly(other);
        assertThat(skus(Map.of("customerId", customer.toString(), "expiringWithinDays", "3"))).containsExactly(other);
        assertThat(skus(Map.of("customerId", customer.toString(), "expiringWithinDays", "2"))).isEmpty();
        assertThat(skus(Map.of("customerId", customer.toString(), "hasOwnBand", "true"))).isEmpty();
        assertThat(skus(Map.of("sku", other.substring(2), "customerId", customer.toString()))).containsExactly(other);

        // The demo SKUs are paper cups (CUP_PAPER_WHITE), which the demo gives a pair of its own.
        UUID paperCup = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = "
                + "'CUP_PAPER_WHITE'", UUID.class);
        List<String> paper = skus(Map.of("printProductTypeId", paperCup.toString(), "size", "200"));
        assertThat(paper).contains("LY-GIAY-DEMO-12OZ-DO").doesNotContain(sku, other);
        assertThat(skus(Map.of("layer", "PRODUCT_TYPE", "sku", "LY-GIAY-DEMO-12OZ-DO")))
                .containsExactly("LY-GIAY-DEMO-12OZ-DO");
        assertThat(skus(Map.of("layer", "DEFAULT", "sku", "LY-GIAY-DEMO-12OZ-DO"))).isEmpty();
        JsonNode demo = data(as(Role.ACCOUNTANT, accountant, get(SHEETS).param("sku", "LY-GIAY-DEMO-12OZ-DO"), null)
                .andExpect(status().isOk())).at("/items/0");
        assertThat(demo.at("/productType/code").asText()).isEqualTo("CUP_PAPER_WHITE");
        assertThat(demo.at("/breaks/0/band/layer").asText()).isEqualTo("PRODUCT_TYPE");
        assertThat(demo.at("/breaks/0/band/minMarkupPercent").decimalValue()).isEqualByComparingTo("15");
    }

    @Test
    @DisplayName("A page of 25 costs the statements a page of 5 does: nothing is read one row at a time")
    void flatQueryCount() throws Exception {
        for (int i = 0; i < 26; i++) {
            String each = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
            CostSheetRows.sheet(jdbc, tx, each, accountant, today, today.plusDays(30),
                    new long[][] {{1, 1000 + i}, {10, 900 + i}});
        }
        UUID someSheet = jdbc.queryForObject("SELECT id FROM ordering.sku_cost_sheet WHERE customer_id = ? LIMIT 1",
                UUID.class, customer);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent,
                    reason, set_by, set_at, version, created_at)
                VALUES (gen_random_uuid(), ?, 20, 50, 'test band', ?, NOW(), 0, NOW())""", someSheet, manager));

        long five = statements(5);
        long twentyFive = statements(25);
        assertThat(twentyFive).as("page of 25 vs page of 5").isEqualTo(five);
        long typed = statements(Map.of("customerId", customer.toString(), "layer", "SKU", "size", "25"));
        assertThat(typed).as("a filter by layer adds a fixed number, still not per row")
                .isEqualTo(statements(Map.of("customerId", customer.toString(), "layer", "SKU", "size", "5")));
    }

    @Test
    @DisplayName("SOAT-CODE-1 F2: a sheet that has already ended is refused and the sheet in force stays; an empty "
            + "break is a 400, not a 500")
    void endedSheetAndEmptyBreak() throws Exception {
        UUID inForce = CostSheetRows.cover(jdbc, tx, entityManager, sku);
        // Backdated with the default length (30 days): it would have ended a month ago.
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry(sku, today.minusDays(60), null, List.of(brk(1, 10)), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_VALIDITY_INVALID"));
        as(Role.ACCOUNTANT, accountant, post(SHEETS),
                entry(sku, today.minusDays(60), today.minusDays(1), List.of(brk(1, 10)), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_VALIDITY_INVALID"));
        as(Role.ACCOUNTANT, accountant, post(SHEETS), entry(sku, null, null, java.util.Collections.singletonList(null),
                null)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForList("SELECT id FROM ordering.sku_cost_sheet WHERE sku = ? AND status = 'ACTIVE'",
                UUID.class, sku)).containsExactly(inForce);

        JsonNode oneDay = data(as(Role.ACCOUNTANT, accountant, post(SHEETS),
                entry(sku, today.minusDays(10), today, List.of(brk(1, 10)), null)).andExpect(status().isOk()));
        assertThat(oneDay.at("/state").asText()).as("a sheet ending today is in force today").isEqualTo("VALID");
    }

    @Test
    @DisplayName("Two people enter a sheet for one SKU at the same moment: both saved in turn, one in force, the other "
            + "superseded by it, nothing lost")
    void twoEntriesAtOnce() throws Exception {
        UUID second = staffOf("ACCOUNTANT");
        CostSheetRows.cover(jdbc, tx, entityManager, sku);
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<UUID>> runs = new ArrayList<>();
            for (UUID who : List.of(accountant, second)) {
                runs.add(pool.submit(() -> {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return costSheets.enter(new com.stockflow.order.internal.service.CostSheetService
                            .EnterCostSheetCommand(sku, today, today.plusDays(20),
                            List.of(new com.stockflow.order.internal.domain.CostBreak(1, BigDecimal.valueOf(800))),
                            null, null), who).id();
                }));
            }
            List<UUID> saved = new ArrayList<>();
            for (java.util.concurrent.Future<UUID> run : runs) {
                saved.add(run.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, status, superseded_by_id FROM "
                    + "ordering.sku_cost_sheet WHERE id IN (?, ?)", saved.get(0), saved.get(1));
            assertThat(rows).hasSize(2);
            Map<String, Object> active = rows.stream().filter(r -> "ACTIVE".equals(r.get("status"))).findFirst()
                    .orElseThrow();
            Map<String, Object> superseded = rows.stream().filter(r -> "SUPERSEDED".equals(r.get("status")))
                    .findFirst().orElseThrow();
            assertThat(superseded.get("superseded_by_id")).as("the later one replaced the earlier")
                    .isEqualTo(active.get("id"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ? AND status = "
                    + "'ACTIVE'", Long.class, sku)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ? AND status = "
                    + "'SUPERSEDED' AND superseded_by_id IS NOT NULL", Long.class, sku))
                    .as("the covering sheet and the earlier entry").isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private long statements(int size) throws Exception {
        return statements(Map.of("customerId", customer.toString(), "size", String.valueOf(size)));
    }

    private long statements(Map<String, String> params) throws Exception {
        list(params);
        ThreadStatements.reset();
        list(params);
        return ThreadStatements.count();
    }

    private JsonNode list(Map<String, String> params) throws Exception {
        MockHttpServletRequestBuilder request = get(SHEETS);
        params.forEach(request::param);
        return data(as(Role.ACCOUNTANT, accountant, request, null).andExpect(status().isOk()));
    }

    private List<String> skus(Map<String, String> params) throws Exception {
        List<String> skus = new ArrayList<>();
        list(params).at("/items").forEach(item -> skus.add(item.at("/sku").asText()));
        return skus;
    }

    private UUID staffOf(String role) {
        return new StaffFixtures(jdbc, tx, entityManager).staff(role);
    }

    private static Map<String, Object> brk(int minCartons, long unitCost) {
        return Map.of("minCartons", minCartons, "unitCost", unitCost);
    }

    private static Map<String, Object> entry(String sku, LocalDate from, LocalDate until,
                                             List<Map<String, Object>> breaks, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", sku);
        body.put("validFrom", from == null ? null : from.toString());
        body.put("validUntil", until == null ? null : until.toString());
        body.put("breaks", breaks);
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
