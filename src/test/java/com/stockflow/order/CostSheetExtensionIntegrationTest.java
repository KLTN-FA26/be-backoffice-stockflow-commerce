package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.service.CostSheetService;
import com.stockflow.order.internal.service.MarginPolicyService;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Gia hạn giá vốn" over HTTP with security on (ADR-0021; KE-HOACH 3.2c T1b; BR-Q36; B2.8): one click keeps the
 * figures, gives a new validity from today, records who clicked, carries the SKU band, fulfils the open pricing
 * request; only the Accountant (and the administrator) may; an extension racing an entry of the same SKU leaves one
 * sheet in force.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class CostSheetExtensionIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired CostSheetService costSheets;
    @Autowired MarginPolicyService marginPolicies;

    private SecuredMvc http;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID customer;
    private String sku;
    private LocalDate today;
    private int validityDays;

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
        validityDays = jdbc.queryForObject("SELECT cost_validity_days FROM ordering.pricing_policy", Integer.class);
    }

    @Test
    @DisplayName("One click: same breaks and costs, valid from today for the default days, EXTENDED from the old sheet, "
            + "by whoever clicked; the old one superseded; its SKU band goes with it")
    void extensionKeepsTheFiguresAndTheBand() throws Exception {
        UUID old = CostSheetRows.sheet(jdbc, tx, sku, accountant, today.minusDays(20), today.plusDays(3),
                new long[][] {{1, 1200}, {50, 1000}});
        marginPolicies.putOverride(old, new MarginPolicyService.PutOverrideCommand(null, new BigDecimal("20"),
                new BigDecimal("45"), Map.of(50, MarginPair.of("15", "30")), "khách lớn", null), manager);
        UUID oldBand = jdbc.queryForObject("SELECT id FROM ordering.sku_margin_override WHERE cost_sheet_id = ?",
                UUID.class, old);

        long version = jdbc.queryForObject("SELECT version FROM ordering.sku_cost_sheet WHERE id = ?", Long.class, old);
        JsonNode extended = data(extend(Role.ACCOUNTANT, accountant, old, version).andExpect(status().isOk()));
        UUID id = UUID.fromString(extended.at("/id").asText());
        assertThat(id).isNotEqualTo(old);
        assertThat(extended.at("/origin").asText()).isEqualTo("EXTENDED");
        assertThat(extended.at("/sourceSheet/id").asText()).isEqualTo(old.toString());
        assertThat(extended.at("/status").asText()).isEqualTo("ACTIVE");
        assertThat(extended.at("/state").asText()).isEqualTo("VALID");
        assertThat(extended.at("/validFrom").asText()).isEqualTo(today.toString());
        assertThat(extended.at("/validUntil").asText()).isEqualTo(today.plusDays(validityDays).toString());
        assertThat(extended.at("/enteredBy").asText()).as("who clicked").isEqualTo(accountant.toString());
        List<String> breaks = new ArrayList<>();
        extended.at("/breaks").forEach(b -> breaks.add(b.at("/minCartons").asInt() + "@"
                + b.at("/unitCost").decimalValue().toBigInteger()));
        assertThat(breaks).containsExactly("1@1200", "50@1000");
        // The band followed: the same pairs and reason, kept from the old band, set by the manager who set it.
        assertThat(extended.at("/override/minMarkupPercent").decimalValue()).isEqualByComparingTo("20");
        assertThat(extended.at("/override/targetMarkupPercent").decimalValue()).isEqualByComparingTo("45");
        assertThat(extended.at("/override/breaks/0/minCartons").asInt()).isEqualTo(50);
        assertThat(extended.at("/override/breaks/0/minMarkupPercent").decimalValue()).isEqualByComparingTo("15");
        assertThat(extended.at("/override/reason").asText()).isEqualTo("khách lớn");
        assertThat(extended.at("/override/keptFromOverrideId").asText()).isEqualTo(oldBand.toString());
        assertThat(extended.at("/override/setBy").asText()).isEqualTo(manager.toString());
        assertThat(extended.at("/breaks/1/band/layer").asText()).isEqualTo("SKU");

        assertThat(jdbc.queryForMap("SELECT status, superseded_by_id FROM ordering.sku_cost_sheet WHERE id = ?", old))
                .containsEntry("status", "SUPERSEDED").containsEntry("superseded_by_id", id);
        assertThat(jdbc.queryForList("SELECT action, changed_by FROM ordering.sku_cost_sheet_change "
                + "WHERE cost_sheet_id = ?", id)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("action", "EXTENDED").containsEntry("changed_by", accountant));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.margin_policy_change WHERE cost_sheet_id = ? "
                + "AND changed_by = ?", Long.class, id, accountant)).as("the band history says who moved it")
                .isEqualTo(2L);
        assertThat(events.stream(CostSheetPublished.class).filter(e -> e.costSheetId().equals(id)))
                .singleElement().satisfies(e -> {
                    assertThat(e.origin()).isEqualTo("EXTENDED");
                    assertThat(e.enteredBy()).isEqualTo(accountant);
                    assertThat(e.previousOverride()).as("the band came along: nothing to look at again").isFalse();
                    assertThat(e.sourceSku()).isNull();
                });

        // The old sheet is replaced: extending it again names the sheet in force.
        extend(Role.ACCOUNTANT, accountant, old, version + 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_SUPERSEDED"))
                .andExpect(jsonPath("$.details.activeSheetId").value(id.toString()));
    }

    @Test
    @DisplayName("An expired sheet is extended: valid again from today; the open pricing request it now prices is "
            + "fulfilled by it")
    void expiredSheetExtendedFulfilsTheRequest() throws Exception {
        UUID old = CostSheetRows.sheet(jdbc, tx, sku, accountant, today.minusDays(40), today.minusDays(5),
                new long[][] {{1, 900}});
        UUID request = UUID.fromString(data(http.asRole(Role.SALES_STAFF, sales, post("/api/v1/cost-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sku\":\"" + sku + "\",\"cartons\":[10]}"))
                .andExpect(status().isOk())).at("/id").asText());
        assertThat(statusOf(request)).isEqualTo("OPEN");

        JsonNode extended = data(extend(Role.SYSTEM_ADMIN, staffOf("SYSTEM_ADMIN"), old, 0)
                .andExpect(status().isOk()));
        UUID id = UUID.fromString(extended.at("/id").asText());
        assertThat(extended.at("/state").asText()).isEqualTo("VALID");
        assertThat(absent(extended.at("/override"))).as("the old sheet had no band").isTrue();
        assertThat(statusOf(request)).isEqualTo("FULFILLED");
        assertThat(events.stream(CostSheetPublished.class).filter(e -> e.costSheetId().equals(id)))
                .singleElement().satisfies(e -> assertThat(e.fulfilledRequestIds()).containsExactly(request));
    }

    @Test
    @DisplayName("An extension never shortens (SOAT-CODE-5 F1): a sheet running past today + the default days, or to "
            + "exactly that day, is refused COST_SHEET_EXTENSION_NOT_LATER with its own last day, and stays in force")
    void anExtensionNeverShortensASheet() throws Exception {
        UUID longSheet = CostSheetRows.sheet(jdbc, tx, sku, accountant, today.minusDays(5), today.plusDays(180),
                new long[][] {{1, 1200}});
        extend(Role.ACCOUNTANT, accountant, longSheet, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_EXTENSION_NOT_LATER"))
                .andExpect(jsonPath("$.details.validUntil").value(today.plusDays(180).toString()));
        assertThat(jdbc.queryForList("SELECT id FROM ordering.sku_cost_sheet WHERE sku = ? AND status = 'ACTIVE'",
                UUID.class, sku)).as("nothing superseded").containsExactly(longSheet);

        UUID sameDay = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(validityDays),
                new long[][] {{1, 1100}});
        extend(Role.ACCOUNTANT, accountant, sameDay, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_EXTENSION_NOT_LATER"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ? AND origin = "
                + "'EXTENDED'", Long.class, sku)).as("no extension written").isZero();

        UUID dayShort = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(validityDays - 1),
                new long[][] {{1, 1000}});
        JsonNode extended = data(extend(Role.ACCOUNTANT, accountant, dayShort, 0).andExpect(status().isOk()));
        assertThat(extended.at("/validUntil").asText()).as("a day later than the sheet it replaces")
                .isEqualTo(today.plusDays(validityDays).toString());
    }

    @Test
    @DisplayName("Only the Accountant and the administrator extend; Sales Staff read none of the shortcuts; a stale "
            + "version, an unknown sheet and a retired SKU are refused, nothing written")
    void whoMayAndRefusals() throws Exception {
        UUID old = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(5), new long[][] {{1, 700}});
        extend(Role.SALES_STAFF, sales, old, 0).andExpect(status().isForbidden());
        extend(Role.SALES_MANAGER, manager, old, 0).andExpect(status().isForbidden());
        extend(Role.PRODUCTION_COORDINATOR, staffOf("PRODUCTION_COORDINATOR"), old, 0)
                .andExpect(status().isForbidden());
        for (String read : List.of("/api/v1/cost-sheets/expiring", "/api/v1/customer-skus/" + sku
                + "/cost-copy-candidates", "/api/v1/cost-requests/by-quote-request/" + UUID.randomUUID())) {
            http.asRole(Role.SALES_STAFF, sales, get(read)).andExpect(status().isForbidden());
        }
        extend(Role.ACCOUNTANT, accountant, old, 7).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        extend(Role.ACCOUNTANT, accountant, UUID.randomUUID(), 0).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_NOT_FOUND"));
        http.asRole(Role.ACCOUNTANT, accountant, post("/api/v1/cost-sheets/" + old + "/extension")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = ?",
                sku));
        extend(Role.ACCOUNTANT, accountant, old, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_SKU_INACTIVE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ?", Long.class, sku))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.sku_cost_sheet WHERE id = ?", String.class, old))
                .isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("An extension races an entry of the same SKU: they queue on cost-sheet:<sku>, no deadlock, one sheet "
            + "in force at the end - the later one, or the extension refused because the entry replaced its sheet")
    void extensionRacesAnEntry() throws Exception {
        for (int round = 0; round < 3; round++) {
            UUID old = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(5),
                    new long[][] {{1, 700 + round}});
            CyclicBarrier start = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<UUID> extension = pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return costSheets.extend(old, 0, accountant).id();
                });
                Future<UUID> entry = pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return costSheets.enter(new CostSheetService.EnterCostSheetCommand(sku, today, today.plusDays(20),
                            List.of(new CostBreak(1, BigDecimal.valueOf(650))), null, null), accountant).id();
                });
                UUID entered = entry.get(30, TimeUnit.SECONDS);
                UUID extended = null;
                try {
                    extended = extension.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException refused) {
                    assertThat(refused.getCause()).isInstanceOf(BusinessException.class);
                    assertThat(((BusinessException) refused.getCause()).errorCode())
                            .isEqualTo(ErrorCode.COST_SHEET_SUPERSEDED);
                }
                List<UUID> active = jdbc.queryForList("SELECT id FROM ordering.sku_cost_sheet WHERE sku = ? AND "
                        + "status = 'ACTIVE'", UUID.class, sku);
                assertThat(active).hasSize(1);
                if (extended == null) {
                    assertThat(active).containsExactly(entered);
                } else {
                    // Both saved in turn: whichever came second is in force, and replaced the first.
                    UUID first = active.get(0).equals(entered) ? extended : entered;
                    assertThat(jdbc.queryForObject("SELECT superseded_by_id FROM ordering.sku_cost_sheet WHERE id = ?",
                            UUID.class, first)).isEqualTo(active.get(0));
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private ResultActions extend(Role role, UUID user, UUID sheet, long version) throws Exception {
        return http.asRole(role, user, post("/api/v1/cost-sheets/" + sheet + "/extension")
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":" + version + "}"));
    }

    private String statusOf(UUID request) {
        return jdbc.queryForObject("SELECT status FROM ordering.cost_request WHERE id = ?", String.class, request);
    }

    private UUID staffOf(String role) {
        return new StaffFixtures(jdbc, tx, entityManager).staff(role);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    /** A null field is left out of the response body. */
    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }
}
