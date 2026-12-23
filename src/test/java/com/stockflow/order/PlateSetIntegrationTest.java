package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlatePriceRows;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WarehousePrints;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The plate sets over HTTP with security on (B2.0; KE-HOACH 3.11; THIET-KE k.8): the Production Coordinator extends,
 * moves, re-costs, remakes and retires a SKU's set, every reader sees EXPIRED worked out from the method's limits,
 * Sales Staff read nothing, and the Sales Manager only reads.
 *
 * <p>The set is made the way a production order going into production makes it - its MADE history row, then the set
 * IN_USE at the warehouse - written as rows, since the production chain itself is {@code ProductionOrderIntegrationTest}'s.
 * Warehouses are the demo's ({@code DNI}, {@code HCM}).</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class PlateSetIntegrationTest {

    private static final String SETS = "/api/v1/plate-sets";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired com.stockflow.product.internal.service.CustomerSkuLifecycleService lifecycle;
    @Autowired com.stockflow.order.internal.service.PlateSetService plateSets;
    @Autowired com.stockflow.common.web.GlobalExceptionHandler exceptionHandler;
    @Autowired org.flywaydb.core.Flyway flyway;
    @Autowired org.springframework.context.ApplicationContext context;

    private SecuredMvc http;
    private UUID coordinator;
    private UUID manager;
    private UUID sales;
    private UUID customer;
    private String sku;
    private UUID set;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        set = tx.execute(s -> PlateSetRows.notMade(jdbc, sku));
    }

    private UUID workshop(String warehouse) {
        return WarehousePrints.workshopOf(jdbc, warehouse(warehouse));
    }

    private UUID warehouse(String code) {
        return jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE prefix = ?", UUID.class, code);
    }

    /** Made at {@code warehouse} on {@code madeOn}, as the first production order going into production makes it. */
    private void made(String warehouse, LocalDate madeOn) {
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by,
                                                           changed_at)
                    VALUES (gen_random_uuid(), ?, 'MADE', ?, ?, NOW())""", set, workshop(warehouse), coordinator);
            jdbc.update("UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = ?, made_on = ? "
                    + "WHERE id = ?", workshop(warehouse), madeOn, set);
        });
    }

    @Test
    @DisplayName("Sales Staff read no plate set; the Sales Manager reads and corrects a cost, nothing else; the "
            + "coordinator finds it and no longer says what it costs")
    void whoMay() throws Exception {
        as(Role.SALES_STAFF, sales, get(SETS), null).andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, get(SETS + "/" + set), null).andExpect(status().isForbidden());
        as(Role.SALES_MANAGER, manager, get(SETS + "/" + set), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NOT_MADE"));
        Map<String, Object> cost = Map.of("version", 0, "cost", 1600000, "reason", "báo giá mới");
        as(Role.SALES_STAFF, sales, put(SETS + "/" + set + "/cost"), cost).andExpect(status().isForbidden());
        as(Role.PRODUCTION_COORDINATOR, coordinator, put(SETS + "/" + set + "/cost"), cost)
                .andExpect(status().isForbidden());
        as(Role.SALES_MANAGER, manager, post(SETS + "/" + set + "/retirement"),
                Map.of("version", 0, "kind", "OTHER", "reason", "x")).andExpect(status().isForbidden());

        JsonNode page = data(as(Role.PRODUCTION_COORDINATOR, coordinator,
                get(SETS).param("sku", sku).param("status", "NOT_MADE"), null).andExpect(status().isOk()));
        assertThat(page.at("/items")).singleElement().satisfies(item -> {
            assertThat(item.at("/id").asText()).isEqualTo(set.toString());
            assertThat(item.at("/skus/0/sku").asText()).isEqualTo(sku);
            assertThat(item.at("/methodCode").asText()).isEqualTo("FLEXO");
            assertThat(item.at("/expired").asBoolean()).isFalse();
        });
        as(Role.PRODUCTION_COORDINATOR, coordinator, get(SETS + "/" + UUID.randomUUID()), null)
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("PLATE_SET_NOT_FOUND"));
    }

    @Test
    @DisplayName("Before it is made the cost is corrected with why; once made it is moved, extended and retired for good")
    void lifecycle() throws Exception {
        String one = SETS + "/" + set;
        as(Role.SALES_MANAGER, manager, put(one + "/cost"),
                Map.of("version", 0, "cost", 1600000, "reason", " ")).andExpect(status().isBadRequest());
        as(Role.SALES_MANAGER, manager, put(one + "/cost"),
                Map.of("version", 0, "cost", 1600000, "reason", "báo giá xưởng")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cost").value(1600000));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/extension"),
                Map.of("version", 1, "units", 1000, "note", "x")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PLATE_SET_STATE_INVALID"));

        made("DNI", LocalDate.now().minusMonths(1));
        long version = version();
        as(Role.SALES_MANAGER, manager, put(one + "/cost"),
                Map.of("version", version, "cost", 1700000, "reason", "x")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PLATE_SET_STATE_INVALID"));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/transfer"),
                Map.of("version", version, "workshopId", UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("WORKSHOP_NOT_FOUND"));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/transfer"),
                Map.of("version", version, "workshopId", workshop("HCM"), "note", "xưởng mới"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.holderWorkshopId").value(workshop("HCM").toString()));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/extension"),
                Map.of("version", version, "units", 1000, "note", "còn tốt")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/extension"),
                Map.of("version", version(), "units", 1000, "note", "còn tốt")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.extendedUnits").value(1000));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/retirement"),
                Map.of("version", version(), "kind", "WORN", "reason", " ")).andExpect(status().isBadRequest());
        JsonNode retired = data(as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/retirement"),
                Map.of("version", version(), "kind", "WORN", "reason", "mòn")).andExpect(status().isOk()));
        assertThat(retired.at("/status").asText()).isEqualTo("RETIRED");
        assertThat(retired.at("/retired/kind").asText()).isEqualTo("WORN");

        JsonNode detail = data(as(Role.SALES_MANAGER, manager, get(one), null).andExpect(status().isOk()));
        List<String> actions = new ArrayList<>();
        detail.at("/history").forEach(h -> actions.add(h.at("/action").asText()));
        assertThat(actions).containsExactlyInAnyOrder("CREATED", "COST_CORRECTED", "MADE", "TRANSFERRED", "EXTENDED",
                "RETIRED");
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/retirement"),
                Map.of("version", version(), "kind", "OTHER", "reason", "again")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PLATE_SET_STATE_INVALID"));
    }

    @Test
    @DisplayName("EXPIRED is worked out when read: idle past the method's months it is listed so, and made again it is "
            + "replaced")
    void expiredWhenReadThenRemade() throws Exception {
        Integer idle = jdbc.queryForObject("SELECT plate_idle_months FROM product.print_methods WHERE code = 'FLEXO'",
                Integer.class);
        LocalDate madeOn = LocalDate.now().minusMonths(idle).minusDays(10);
        made("DNI", madeOn);

        JsonNode detail = data(as(Role.PRODUCTION_COORDINATOR, coordinator, get(SETS + "/" + set), null)
                .andExpect(status().isOk()));
        assertThat(detail.at("/status").asText()).as("not a stored state").isEqualTo("IN_USE");
        assertThat(detail.at("/expired").asBoolean()).isTrue();
        assertThat(LocalDate.parse(detail.at("/keepUntil").asText())).isEqualTo(madeOn.plusMonths(idle));
        JsonNode expired = data(as(Role.PRODUCTION_COORDINATOR, coordinator,
                get(SETS).param("sku", sku).param("status", "EXPIRED"), null).andExpect(status().isOk()));
        assertThat(expired.at("/items")).singleElement()
                .satisfies(item -> assertThat(item.at("/id").asText()).isEqualTo(set.toString()));
        assertThat(data(as(Role.PRODUCTION_COORDINATOR, coordinator,
                get(SETS).param("sku", sku).param("status", "IN_USE"), null)).at("/items")).isEmpty();

        JsonNode remade = data(as(Role.PRODUCTION_COORDINATOR, coordinator, post(SETS + "/" + set + "/remake"),
                Map.of("version", version(), "cause", "REMAKE_EXPIRED", "companyBorne", false))
                .andExpect(status().isOk()));
        assertThat(remade.at("/status").asText()).isEqualTo("NOT_MADE");
        assertThat(remade.at("/cause").asText()).isEqualTo("REMAKE_EXPIRED");
        assertThat(remade.at("/basedOnSetId").asText()).isEqualTo(set.toString());
        assertThat(jdbc.queryForMap("SELECT status, retired_kind FROM ordering.plate_set WHERE id = ?", set))
                .containsEntry("status", "RETIRED").containsEntry("retired_kind", "REPLACED");
    }

    @Test
    @DisplayName("SOAT-THIET-KE #9: a SKU taken off sale for good, with no order open, retires the sets only it printed "
            + "with, after commit")
    void obsoleteSkuRetiresItsSets() {
        CustomerSkuRows.Issued ended = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false);
        UUID its = tx.execute(s -> PlateSetRows.notMade(jdbc, ended.sku()));
        lifecycle.obsolete(ended.id());
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(jdbc.queryForMap("SELECT status, retired_kind FROM ordering.plate_set WHERE id = ?", its))
                        .containsEntry("status", "RETIRED").containsEntry("retired_kind", "SKU_RETIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set_change WHERE plate_set_id = ? AND "
                + "action = 'RETIRED'", Long.class, its)).isEqualTo(1);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #4: a SKU taken off sale while an order of it is still open keeps its plates; the nightly "
            + "run retires them once the order is done")
    void obsoleteSkuKeepsItsSetsForOpenOrders() {
        UUID skuId = jdbc.queryForObject("SELECT id FROM product.customer_skus WHERE sku = ?", UUID.class, sku);
        lifecycle.obsolete(skuId);
        plateSets.skuRetired(sku);   // what the listener runs after the commit; idempotent
        assertThat(statusOf(set)).as("the CONFIRMED order of the SKU still needs it").isEqualTo("NOT_MADE");
        assertThat(plateSets.obsoleteSkusWithLiveSets()).contains(sku);

        PlateSetRows.endOrdersOf(jdbc, tx, sku);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(context.getBean("plateSetSkuRetirementJob"),
                "retire");
        assertThat(jdbc.queryForMap("SELECT status, retired_kind FROM ordering.plate_set WHERE id = ?", set))
                .containsEntry("status", "RETIRED").containsEntry("retired_kind", "SKU_RETIRED");
    }

    @Test
    @DisplayName("SOAT-CODE-2 #5: a set shared with a SKU that is only BLOCKED stays when the other SKU ends")
    void aBlockedSkuKeepsTheSetItShares() {
        CustomerSkuRows.Issued one = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false);
        CustomerSkuRows.Issued two = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false);
        UUID shared = tx.execute(s -> {
            UUID id = PlateSetRows.notMade(jdbc, one.sku());
            PlateSetRows.share(jdbc, id, two.sku());
            return id;
        });
        lifecycle.block(two.id());
        lifecycle.obsolete(one.id());
        plateSets.skuRetired(one.sku());
        assertThat(statusOf(shared)).as("the blocked SKU may be sold again").isEqualTo("NOT_MADE");

        lifecycle.obsolete(two.id());
        plateSets.skuRetired(two.sku());
        assertThat(statusOf(shared)).isEqualTo("RETIRED");
    }

    @Test
    @DisplayName("SOAT-CODE-2 #6, #9: a set retired for another reason is made again, as the coordinator says who pays; "
            + "a set is made again once")
    void retiredOtherIsMadeAgainOnce() throws Exception {
        made("DNI", LocalDate.now().minusMonths(1));
        String one = SETS + "/" + set;
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/retirement"),
                Map.of("version", version(), "kind", "OTHER", "reason", "khách đổi xưởng in")).andExpect(status().isOk());
        JsonNode remade = data(as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/remake"),
                Map.of("version", version(), "cause", "REMAKE_WORN", "companyBorne", false))
                .andExpect(status().isOk()));
        assertThat(remade.at("/basedOnSetId").asText()).isEqualTo(set.toString());
        assertThat(remade.at("/companyBorne").asBoolean()).isFalse();

        as(Role.PRODUCTION_COORDINATOR, coordinator, post(one + "/remake"),
                Map.of("version", version(), "cause", "REMAKE_WORKSHOP", "companyBorne", true))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PLATE_SET_STATE_INVALID"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set WHERE based_on_set_id = ?", Long.class,
                set)).isEqualTo(1);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #11: a page past the end still says how many sets match")
    void pagePastTheEnd() throws Exception {
        long total = data(as(Role.PRODUCTION_COORDINATOR, coordinator,
                get(SETS).param("sku", sku).param("page", "0").param("size", "1"), null).andExpect(status().isOk()))
                .at("/totalElements").asLong();
        JsonNode page = data(as(Role.PRODUCTION_COORDINATOR, coordinator,
                get(SETS).param("sku", sku).param("page", "50").param("size", "1"), null).andExpect(status().isOk()));
        assertThat(page.at("/items")).isEmpty();
        assertThat(total).isPositive();
        assertThat(page.at("/totalElements").asLong()).isEqualTo(total);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #12: a revision reusing its parent's plates joins the parent's set; one remaking part of "
            + "them is born PARTIAL on it")
    void revisionPlatesWrittenAtApproval() {
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 10);
        UUID parentSet = tx.execute(s -> PlateSetRows.notMade(jdbc, parent.sku()));
        UUID dni = warehouse("DNI");
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, parentSet, dni, LocalDate.now().minusMonths(1)));

        CustomerSkuRows.Issued reusing = com.stockflow.support.RevisionSkus.revise(jdbc, tx, entityManager, customer,
                parent, 2);
        UUID chosen = tx.execute(s -> plateSets.recordAtApproval(new com.stockflow.design.spi.PlateSets.RecordPlates(
                reusing.id(), reusing.sku(), reusing.snapshotId(), "FLEXO", 2, parent.snapshotId(),
                com.stockflow.design.spi.PlateSets.Choice.REUSE_PARENT, null, coordinator)));
        assertThat(chosen).isEqualTo(parentSet);
        assertThat(jdbc.queryForList("SELECT sku FROM ordering.plate_set_sku WHERE plate_set_id = ? ORDER BY sku",
                String.class, parentSet)).containsExactlyInAnyOrder(parent.sku(), reusing.sku());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set_change WHERE plate_set_id = ? AND "
                + "action = 'SKU_ADDED' AND changed_by = ?", Long.class, parentSet, coordinator)).isEqualTo(1);

        CustomerSkuRows.Issued partly = com.stockflow.support.RevisionSkus.revise(jdbc, tx, entityManager, customer,
                parent, 4);
        UUID partial = tx.execute(s -> plateSets.recordAtApproval(new com.stockflow.design.spi.PlateSets.RecordPlates(
                partly.id(), partly.sku(), partly.snapshotId(), "FLEXO", 4, parent.snapshotId(),
                com.stockflow.design.spi.PlateSets.Choice.PARTIAL, 1, coordinator)));
        assertThat(jdbc.queryForMap("SELECT cause, base_set_id, based_on_set_id, plate_count, status, cost, "
                + "origin_snapshot_id FROM ordering.plate_set WHERE id = ?", partial))
                .containsEntry("cause", "PARTIAL").containsEntry("base_set_id", parentSet)
                .containsEntry("based_on_set_id", null)
                .containsEntry("plate_count", 1).containsEntry("status", "NOT_MADE")
                .containsEntry("origin_snapshot_id", partly.snapshotId());
        assertThat(jdbc.queryForList("SELECT sku FROM ordering.plate_set_sku WHERE plate_set_id = ?", String.class,
                partial)).containsExactly(partly.sku());
    }

    @Test
    @DisplayName("D3: a PARTIAL set on a retired base shows it, with the full set it may get and who pays; Sales Staff "
            + "may not make it; the coordinator makes it over HTTP, and a later revision of the SKU builds on it")
    void fullSetOverHttp() throws Exception {
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 10);
        UUID parentSet = tx.execute(s -> PlateSetRows.notMade(jdbc, parent.sku()));
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, parentSet, warehouse("DNI"),
                LocalDate.now().minusMonths(1)));
        CustomerSkuRows.Issued partly = com.stockflow.support.RevisionSkus.revise(jdbc, tx, entityManager, customer,
                parent, 4);
        UUID partial = tx.execute(s -> plateSets.recordAtApproval(new com.stockflow.design.spi.PlateSets.RecordPlates(
                partly.id(), partly.sku(), partly.snapshotId(), "FLEXO", 4, parent.snapshotId(),
                com.stockflow.design.spi.PlateSets.Choice.PARTIAL, 1, coordinator)));
        JsonNode live = data(as(Role.PRODUCTION_COORDINATOR, coordinator, get(SETS + "/" + partial), null)
                .andExpect(status().isOk()));
        assertThat(live.at("/base/setId").asText()).isEqualTo(parentSet.toString());
        assertThat(live.at("/base/missing").asBoolean()).isFalse();
        assertThat(live.at("/base/fullSetCauses")).isEmpty();
        assertThat(live.at("/remakePrice").isObject()).as("nothing to make again").isFalse();

        long parentVersion = jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class,
                parentSet);
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(SETS + "/" + parentSet + "/retirement"),
                Map.of("version", parentVersion, "kind", "WORN", "reason", "mòn")).andExpect(status().isOk());

        JsonNode waiting = data(as(Role.PRODUCTION_COORDINATOR, coordinator, get(SETS + "/" + partial), null)
                .andExpect(status().isOk()));
        assertThat(waiting.at("/base/missing").asBoolean()).isTrue();
        assertThat(waiting.at("/base/status").asText()).isEqualTo("RETIRED");
        assertThat(waiting.at("/base/retiredKind").asText()).isEqualTo("WORN");
        assertThat(waiting.at("/base/fullSetCauses/0").asText()).isEqualTo("REMAKE_WORN");
        assertThat(waiting.at("/base/fullSetCauses")).hasSize(1);
        long onePlate = PlatePriceRows.general(jdbc, "FLEXO").longValueExact();
        assertThat(waiting.at("/remakePrice/plateCount").asInt()).as("the full set: every plate of the revision")
                .isEqualTo(4);
        assertThat(waiting.at("/remakePrice/unitPrice").asLong()).isEqualTo(onePlate);
        assertThat(waiting.at("/remakePrice/amount").asLong()).isEqualTo(4 * onePlate);
        JsonNode listed = data(as(Role.PRODUCTION_COORDINATOR, coordinator, get(SETS).param("sku", partly.sku()),
                null).andExpect(status().isOk()));
        assertThat(listed.at("/items/0/base/missing").asBoolean()).isTrue();
        JsonNode base = data(as(Role.SALES_MANAGER, manager, get(SETS + "/" + parentSet), null)
                .andExpect(status().isOk()));
        assertThat(base.at("/partialSetIds/0").asText()).isEqualTo(partial.toString());

        // A later revision of the revision: its parent prints nothing while the base is gone.
        var refused = plateSets.optionsFor("FLEXO", partly.snapshotId(), null);
        assertThat(refused.refused()).containsEntry(com.stockflow.design.spi.PlateSets.Choice.REUSE_PARENT,
                "PARENT_SET_BASE_RETIRED").containsEntry(com.stockflow.design.spi.PlateSets.Choice.PARTIAL,
                "PARENT_SET_BASE_RETIRED");

        String fullSet = SETS + "/" + partial + "/full-set";
        long version = waiting.at("/version").asLong();
        as(Role.SALES_STAFF, sales, post(fullSet), Map.of("version", version, "cause", "REMAKE_WORN"))
                .andExpect(status().isForbidden());
        as(Role.SALES_MANAGER, manager, post(fullSet), Map.of("version", version, "cause", "REMAKE_WORN"))
                .andExpect(status().isForbidden());
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(fullSet), Map.of("version", version, "cause",
                "REMAKE_EXPIRED")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PLATE_SET_INVALID"));
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(fullSet), Map.of("version", version, "cause",
                "REMAKE_WORKSHOP")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PLATE_SET_STATE_INVALID"))
                .andExpect(jsonPath("$.details.reason").value("CAUSE_NOT_FOR_BASE"));
        JsonNode made = data(as(Role.PRODUCTION_COORDINATOR, coordinator, post(fullSet), Map.of("version", version,
                "cause", "REMAKE_WORN", "note", "làm đủ bộ")).andExpect(status().isOk()));
        assertThat(made.at("/cause").asText()).isEqualTo("REMAKE_WORN");
        assertThat(made.at("/companyBorne").asBoolean()).isFalse();
        assertThat(made.at("/basedOnSetId").asText()).isEqualTo(partial.toString());
        assertThat(made.at("/status").asText()).isEqualTo("NOT_MADE");
        assertThat(made.at("/plateCount").asInt()).as("the revision's own plates, all of them").isEqualTo(4);
        assertThat(made.at("/unitPrice").asLong()).isEqualTo(onePlate);
        assertThat(made.at("/cost").asLong()).isEqualTo(4 * onePlate);
        assertThat(made.at("/skus/0/sku").asText()).isEqualTo(partly.sku());
        assertThat(statusOf(partial)).isEqualTo("RETIRED");
        as(Role.PRODUCTION_COORDINATOR, coordinator, post(fullSet), Map.of("version", version + 1, "cause",
                "REMAKE_WORN")).andExpect(status().isConflict());
        JsonNode after = data(as(Role.PRODUCTION_COORDINATOR, coordinator, get(SETS + "/" + partial), null));
        assertThat(after.at("/base/fullSetCauses")).as("a retired PARTIAL set has no way out left").isEmpty();
        assertThat(after.at("/remakePrice").isObject()).as("nothing to make again").isFalse();

        // The later revision builds on the full set now.
        var options = plateSets.optionsFor("FLEXO", partly.snapshotId(), null);
        assertThat(options.allowed()).contains(com.stockflow.design.spi.PlateSets.Choice.REUSE_PARENT);
        assertThat(options.parent().plateSet().id()).isEqualTo(UUID.fromString(made.at("/id").asText()));
    }

    @Test
    @DisplayName("SOAT-CODE-2 Unconfirmed: a plate set rule the database checks at the commit answers 409 CONFLICT")
    void aRuleCheckedAtTheCommitIsAConflict() {
        Throwable atCommit = org.assertj.core.api.Assertions.catchThrowable(() -> tx.executeWithoutResult(s -> {
            UUID second = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause,
                                                    company_borne, origin_snapshot_id, status, entered_by, entered_at)
                    SELECT ?, 'FLEXO', 'REUSABLE', 4, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id, 'NOT_MADE',
                           ?, NOW() FROM product.customer_skus c WHERE c.sku = ?""", second, coordinator, sku);
            jdbc.update("INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) SELECT ?, c.id, c.sku "
                    + "FROM product.customer_skus c WHERE c.sku = ?", second, sku);
            jdbc.update("INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, "
                    + "changed_at) VALUES (gen_random_uuid(), ?, 'CREATED', 1500000, ?, NOW())", second, coordinator);
        }));
        assertThat(atCommit).as("two sets not made of one SKU, refused by the deferred trigger").isNotNull();
        org.springframework.http.ResponseEntity<?> answer =
                atCommit instanceof org.springframework.dao.DataIntegrityViolationException integrity
                        ? exceptionHandler.handleIntegrity(integrity)
                        : exceptionHandler.handleFailedCommit((Exception) atCommit);
        assertThat(answer.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("SOAT-CODE-2 Unconfirmed: Flyway runs each migration in a transaction of its own (no group), so the "
            + "SET CONSTRAINTS of V20270420000800 ends with it")
    void migrationsAreNotGrouped() {
        assertThat(flyway.getConfiguration().isGroup()).isFalse();
    }

    @Test
    @DisplayName("The notice days are read by every reader and changed by the coordinator within 1-365")
    void noticeDays() throws Exception {
        JsonNode setting = data(as(Role.ACCOUNTANT, new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT"),
                get("/api/v1/plate-settings"), null).andExpect(status().isOk()));
        long version = setting.at("/version").asLong();
        int days = setting.at("/expiryNoticeDays").asInt();
        as(Role.PRODUCTION_COORDINATOR, coordinator, put("/api/v1/plate-settings"),
                Map.of("version", version, "expiryNoticeDays", 0)).andExpect(status().isBadRequest());
        as(Role.SALES_MANAGER, manager, put("/api/v1/plate-settings"),
                Map.of("version", version, "expiryNoticeDays", 45)).andExpect(status().isForbidden());
        as(Role.PRODUCTION_COORDINATOR, coordinator, put("/api/v1/plate-settings"),
                Map.of("version", version, "expiryNoticeDays", 45)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiryNoticeDays").value(45));
        as(Role.PRODUCTION_COORDINATOR, coordinator, put("/api/v1/plate-settings"),
                Map.of("version", version, "expiryNoticeDays", 40)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        // Put back what other tests read.
        as(Role.PRODUCTION_COORDINATOR, coordinator, put("/api/v1/plate-settings"),
                Map.of("version", version + 1, "expiryNoticeDays", days)).andExpect(status().isOk());
    }

    private String statusOf(UUID id) {
        return jdbc.queryForObject("SELECT status FROM ordering.plate_set WHERE id = ?", String.class, id);
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, set);
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request, Map<String, ?> body)
            throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(new LinkedHashMap<>(body)));
        }
        return http.asRole(role, user, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString()).at("/data");
    }
}
