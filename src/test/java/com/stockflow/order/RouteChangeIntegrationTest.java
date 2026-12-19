package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.PricingRequests;
import com.stockflow.support.ReferenceRows;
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

import java.nio.charset.StandardCharsets;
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
 * Route changes over HTTP, security on (quote rework 18/12; HOP-DONG-API §5; THIET-KE-BE §1.3, §1.4): the coordinator
 * asks, the Accountant costs - no cost risen applies at once (a new route version, ROUTE_CHANGE sheets superseding the
 * ones in force), a cost risen waits for the Sales Manager, who approves or rejects; whoever asked or costed never
 * decides (four eyes), and each step is refused to the roles that do not hold it.
 */
@SecuredIntegrationTest
@org.springframework.test.context.TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class RouteChangeIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired PricingRequestRepository requests;
    @Autowired SkuCostSheetJpaRepository sheetRows;
    @Autowired org.springframework.context.ApplicationContext context;

    private SecuredMvc http;
    private PricingRequests fixtures;
    private UUID coordinator;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID admin;
    private PricingRequest costed;
    private UUID line;
    private UUID otherProducer;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        accountant = staff.staff("ACCOUNTANT");
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        admin = staff.staff("SYSTEM_ADMIN");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        fixtures = new PricingRequests(requests, sheetRows, tx, jdbc, entityManager);
        costed = fixtures.costedForSkus(customer, sku);
        line = costed.lines().getFirst().id();
        otherProducer = fixtures.producer();
    }

    @Test
    @DisplayName("no cost risen: applied at the costing - route 2 with the new producer, a ROUTE_CHANGE sheet in force "
            + "and the old one superseded; Sales, the Accountant and the Sales Manager may not ask")
    void appliedAtOnceWhenNoCostRises() throws Exception {
        for (Map.Entry<Role, UUID> refused : List.of(Map.entry(Role.SALES_STAFF, sales),
                Map.entry(Role.ACCOUNTANT, accountant), Map.entry(Role.SALES_MANAGER, manager))) {
            send(refused.getKey(), refused.getValue(), post("/api/v1/pricing-requests/" + costed.id()
                    + "/route-changes"), ask(costed.version())).andExpect(status().isForbidden());
        }
        JsonNode asked = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/pricing-requests/"
                + costed.id() + "/route-changes"), ask(costed.version())).andExpect(status().isCreated()));
        UUID change = UUID.fromString(asked.path("id").asText());
        assertThat(asked.path("status").asText()).isEqualTo("REQUESTED");
        assertThat(asked.at("/lines/0/toProducer/id").asText()).isEqualTo(otherProducer.toString());
        assertThat(asked.at("/fromRoute/routeNo").asInt()).isEqualTo(1);

        send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/pricing-requests/" + costed.id()
                + "/route-changes"), ask(requestVersion())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.reason").value("ALREADY_OPEN"));
        send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/route-changes/" + change + "/costing"),
                cost(asked.path("version").asLong(), CostSheetRows.UNIT_COST)).andExpect(status().isForbidden());

        JsonNode applied = data(send(Role.ACCOUNTANT, accountant, post("/api/v1/route-changes/" + change + "/costing"),
                cost(asked.path("version").asLong(), CostSheetRows.UNIT_COST)).andExpect(status().isOk()));
        assertThat(applied.path("status").asText()).isEqualTo("APPLIED");
        assertThat(applied.path("costRose").asBoolean()).isFalse();
        assertThat(applied.path("appliedRouteNo").asInt()).isEqualTo(2);
        assertThat(applied.at("/orderEffects/cancelledProductionOrderIds")).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT rl.producer_id FROM ordering.pricing_request r
                  JOIN ordering.pricing_request_route_line rl ON rl.route_id = r.current_route_id
                 WHERE r.id = ?""", UUID.class, costed.id())).isEqualTo(otherProducer);
        assertThat(jdbc.queryForList("SELECT origin FROM ordering.sku_cost_sheet WHERE pricing_request_id = ? "
                + "AND status = 'ACTIVE'", String.class, costed.id())).containsExactly("ROUTE_CHANGE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE pricing_request_id = ? "
                + "AND status = 'SUPERSEDED'", Long.class, costed.id())).isEqualTo(1L);
        assertThat(data(send(Role.SALES_MANAGER, manager, get("/api/v1/pricing-requests/" + costed.id()
                + "/route-changes"), null).andExpect(status().isOk())).path("items")).hasSize(1);
        send(Role.SALES_STAFF, sales, get("/api/v1/route-changes/" + change), null)
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a cost risen waits for the Sales Manager: the coordinator and the Accountant may not decide, whoever "
            + "asked may not approve (403 ROUTE_CHANGE_SAME_PERSON), the Sales Manager approves - applied")
    void aRisenCostIsApprovedByTheSalesManager() throws Exception {
        UUID change = UUID.fromString(data(send(Role.SYSTEM_ADMIN, admin, post("/api/v1/pricing-requests/"
                + costed.id() + "/route-changes"), ask(costed.version())).andExpect(status().isCreated()))
                .path("id").asText());
        JsonNode waiting = data(send(Role.ACCOUNTANT, accountant, post("/api/v1/route-changes/" + change
                + "/costing"), cost(0, CostSheetRows.UNIT_COST + 200)).andExpect(status().isOk()));
        assertThat(waiting.path("status").asText()).isEqualTo("AWAITING_APPROVAL");
        assertThat(waiting.at("/lines/0/rose").asBoolean()).isTrue();
        long version = waiting.path("version").asLong();

        send(Role.ACCOUNTANT, accountant, post("/api/v1/route-changes/" + change + "/approval"),
                Map.of("version", version)).andExpect(status().isForbidden());
        send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/route-changes/" + change + "/approval"),
                Map.of("version", version)).andExpect(status().isForbidden());
        send(Role.SYSTEM_ADMIN, admin, post("/api/v1/route-changes/" + change + "/approval"),
                Map.of("version", version)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ROUTE_CHANGE_SAME_PERSON"));

        JsonNode approved = data(send(Role.SALES_MANAGER, manager, post("/api/v1/route-changes/" + change
                + "/approval"), Map.of("version", version, "note", "Xuong cu het cong suat"))
                .andExpect(status().isOk()));
        assertThat(approved.path("status").asText()).isEqualTo("APPLIED");
        assertThat(approved.path("decidedBy").path("id").asText()).isEqualTo(manager.toString());
        assertThat(jdbc.queryForObject("SELECT b.unit_cost FROM ordering.sku_cost_sheet s "
                + "JOIN ordering.sku_cost_break b ON b.cost_sheet_id = s.id WHERE s.pricing_request_id = ? "
                + "AND s.status = 'ACTIVE'", Long.class, costed.id())).isEqualTo(CostSheetRows.UNIT_COST + 200);
    }

    @Test
    @DisplayName("a cost risen rejected by the Sales Manager keeps the route and the costs; a withdrawn change is "
            + "closed; nothing to change is refused (NOTHING_CHANGES)")
    void rejectedWithdrawnAndNothingToChange() throws Exception {
        UUID change = UUID.fromString(data(send(Role.PRODUCTION_COORDINATOR, coordinator, post(
                "/api/v1/pricing-requests/" + costed.id() + "/route-changes"), ask(costed.version()))
                .andExpect(status().isCreated())).path("id").asText());
        long version = data(send(Role.ACCOUNTANT, accountant, post("/api/v1/route-changes/" + change + "/costing"),
                cost(0, CostSheetRows.UNIT_COST + 1)).andExpect(status().isOk())).path("version").asLong();
        send(Role.SALES_MANAGER, manager, post("/api/v1/route-changes/" + change + "/rejection"),
                Map.of("version", version)).andExpect(status().isBadRequest());
        JsonNode rejected = data(send(Role.SALES_MANAGER, manager, post("/api/v1/route-changes/" + change
                + "/rejection"), Map.of("version", version, "reason", "Khong tang gia von")).andExpect(status().isOk()));
        assertThat(rejected.path("status").asText()).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.pricing_request_route WHERE pricing_request_id = ?",
                Long.class, costed.id())).isEqualTo(1L);
        assertThat(jdbc.queryForList("SELECT origin FROM ordering.sku_cost_sheet WHERE pricing_request_id = ? "
                + "AND status = 'ACTIVE'", String.class, costed.id())).doesNotContain("ROUTE_CHANGE");

        JsonNode again = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/pricing-requests/"
                + costed.id() + "/route-changes"), ask(requestVersion())).andExpect(status().isCreated()));
        JsonNode withdrawn = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/route-changes/"
                + again.path("id").asText() + "/withdrawal"), Map.of("version", again.path("version").asLong(),
                "reason", "Hoi nham")).andExpect(status().isOk()));
        assertThat(withdrawn.path("status").asText()).isEqualTo("WITHDRAWN");

        Map<String, Object> same = new LinkedHashMap<>();
        same.put("version", requestVersion());
        same.put("lines", List.of(Map.of("lineId", line, "producerId", currentProducer())));
        same.put("reason", "Khong doi gi");
        send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/pricing-requests/" + costed.id()
                + "/route-changes"), same).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.reason").value("NOTHING_CHANGES"));
    }

    @Test
    @DisplayName("a change of a request an order follows names the order by its number, as every screen shows it")
    void namesTheOrderByItsNumber() throws Exception {
        Map<String, Object> order = jdbc.queryForMap("""
                SELECT id, customer_id, order_number FROM ordering.customer_order
                 WHERE pricing_request_id IS NULL ORDER BY id LIMIT 1""");
        UUID of = (UUID) order.get("customer_id");
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, of, 10).sku();
        PricingRequest followed = fixtures.costedForSkus(of, sku);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET pricing_request_id = ? "
                + "WHERE id = ?", followed.id(), order.get("id")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", followed.version());
        body.put("lines", List.of(Map.of("lineId", followed.lines().getFirst().id(), "producerId", otherProducer)));
        body.put("reason", "Xuong hien tai qua tai");
        JsonNode asked = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/pricing-requests/"
                + followed.id() + "/route-changes"), body).andExpect(status().isCreated()));
        assertThat(asked.path("orderId").asText()).isEqualTo(order.get("id").toString());
        assertThat(asked.path("orderNumber").asText()).isEqualTo(order.get("order_number"));
    }

    @Test
    @DisplayName("decision of 19/12: a change moving the warehouse while stock is held for the order at the old one is "
            + "refused at the ask - 409 ORDER_SHIPPING_WAREHOUSE_LOCKED, as applying answers; nothing is asked")
    void warehouseMoveRefusedAtTheAskWhileStockIsHeld() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued cup = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 10);
        com.stockflow.support.ConfirmedOrders orders = new com.stockflow.support.ConfirmedOrders(context);
        UUID orderId = orders.confirmed(customer, com.stockflow.support.ConfirmedOrders.Line.cartons(cup, 2, 2_000))
                .orderId();
        orders.ship(orderId, com.stockflow.support.DemoData.WAREHOUSE_HCM);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.stock_reservation WHERE order_id = ? "
                + "AND status = 'HELD'", Long.class, orderId)).as("stock held at HCM").isPositive();
        PricingRequest followed = fixtures.costedForSkus(customer, cup.sku());
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET pricing_request_id = ? "
                + "WHERE id = ?", followed.id(), orderId));
        UUID other = jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE status = 'ACTIVE' AND id <> ? "
                + "ORDER BY prefix LIMIT 1", UUID.class, com.stockflow.support.DemoData.WAREHOUSE_HCM);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", followed.version());
        body.put("warehouseId", other);
        body.put("lines", List.of());
        body.put("reason", "Chuyen kho xuat");
        send(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/pricing-requests/" + followed.id()
                + "/route-changes"), body).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_SHIPPING_WAREHOUSE_LOCKED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.route_change_request WHERE pricing_request_id = ?",
                Long.class, followed.id())).isZero();
    }

    private Map<String, Object> ask(long version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("lines", List.of(Map.of("lineId", line, "producerId", otherProducer)));
        body.put("reason", "Xuong hien tai qua tai, chuyen sang xuong khac");
        return body;
    }

    private Map<String, Object> cost(long version, long unitCost) {
        return Map.of("version", version, "lines", List.of(Map.of("lineId", line, "unitCost", unitCost)));
    }

    private long requestVersion() {
        return jdbc.queryForObject("SELECT version FROM ordering.pricing_request WHERE id = ?", Long.class,
                costed.id());
    }

    private UUID currentProducer() {
        return jdbc.queryForObject("""
                SELECT rl.producer_id FROM ordering.pricing_request r
                  JOIN ordering.pricing_request_route_line rl ON rl.route_id = r.current_route_id
                 WHERE r.id = ?""", UUID.class, costed.id());
    }

    private ResultActions send(Role role, UUID user, MockHttpServletRequestBuilder request, Object body)
            throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return http.asRole(role, user, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }
}
