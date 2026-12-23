package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PresigningStorage;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.WarehousePrints;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Who accepted the printing, and the receiving warehouse's capacity board, over HTTP with the real grants (role screens
 * P-4, G-2; QUYET-DINH B3, B6, F4): a production order's acceptance note and slip go to holders of
 * {@code production-dispatch:READ} - the coordinator, the Sales Manager, the warehouse manager - and the board to
 * holders of {@code warehouse-capacity:READ}; Sales read the same production orders without either. The fields are left out by the server, not hidden by the screen.
 *
 * <p>Annotated as {@code ProductionOrderDispatchSecurityIntegrationTest} is, so the two share one application context;
 * the production orders are {@link ProductionOrderDispatchFixtures}'.</p>
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class, PresigningStorage.Config.class})
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionInternalsVisibilityIntegrationTest extends ProductionOrderDispatchFixtures {

    private static final String NOTE = "anh Hung, Zalo 0909";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private SecuredMvc http;
    private UUID sale;
    private UUID manager;
    private ProductionOrder accepted;

    @BeforeEach
    void acceptedProductionOrder() {
        http = new SecuredMvc(mockMvc, decoder);
        SalesOwners people = new SalesOwners(context);
        sale = people.salesperson();
        manager = people.account("SALES_MANAGER");
        ProductionOrder sent = sent();
        accepted = productionOrders.accept(sent.id(), sent.version(), LocalDate.now(VIETNAM).plusDays(10), NOTE,
                coordinator);
    }

    private JsonNode read(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(http.asRole(role, user, request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).path("data");
    }

    @Test
    @DisplayName("G-2: Sales read a production order without its acceptance note or capacity board "
            + "(capacityComputed false) - on the detail and on the list - and with its progress")
    void salesGetNoNoteNorBoardOnTheProductionOrder() throws Exception {
        JsonNode detail = read(Role.SALES_STAFF, sale, get("/api/v1/production-orders/" + accepted.id()));
        assertThat(detail.path("code").asText()).isEqualTo(accepted.code());
        assertThat(detail.path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(detail.path("expectedCompletionDate").isMissingNode()).isFalse();
        assertHidesTheNoteAndTheBoard(detail);

        JsonNode list = read(Role.SALES_STAFF, sale, get("/api/v1/production-orders")
                .param("salesOrderId", accepted.salesOrderId().toString()));
        assertThat(list.path("items").size()).isEqualTo(1);
        assertHidesTheNoteAndTheBoard(list.path("items").get(0));
    }

    @Test
    @DisplayName("G-2: the Production Coordinator, the Sales Manager and the warehouse manager get the acceptance "
            + "note and the board")
    void theCoordinatorTheManagerAndTheWarehouseGetThem() throws Exception {
        for (Object[] reader : List.<Object[]>of(new Object[] {Role.PRODUCTION_COORDINATOR, coordinator},
                new Object[] {Role.SALES_MANAGER, manager},
                new Object[] {Role.WAREHOUSE_MANAGER, warehouseManager})) {
            JsonNode detail = read((Role) reader[0], (UUID) reader[1],
                    get("/api/v1/production-orders/" + accepted.id()));
            assertThat(detail.path("acceptanceNote").asText()).as(reader[0].toString()).isEqualTo(NOTE);
            assertThat(detail.path("capacityComputed").asBoolean()).isTrue();
            // Task 3.1: the line carries what its design is printed with (ApprovedPrint: screen, one side, 2 on 2).
            JsonNode print = detail.path("lines").get(0).path("print");
            assertThat(print.path("methodCode").asText()).isEqualTo("SCREEN");
            assertThat(print.path("layout").asText()).isEqualTo("ONE_SIDE");
            assertThat(print.path("colourCount").asInt()).isEqualTo(2);
            assertThat(print.path("plateCount").asInt()).isEqualTo(2);
            assertThat(print.path("methodName").asText()).isNotBlank();
            // The warehouse states no figures of its own: screen printing's seeded 1000 pieces and 5 days
            // are in force, and the line's 12 cartons of 50 are below the minimum - shown, the order still sent.
            assertThat(print.path("minOrderQuantity").asInt()).isEqualTo(1000);
            assertThat(print.path("leadTimeDays").asInt()).isEqualTo(5);
            assertThat(print.path("belowMinimum").asBoolean()).isTrue();
        }
    }

    @Test
    @DisplayName("A production order line shows the warehouse's own minimum for the method, else the method's lead "
            + "time, against the line's pieces; nothing refused")
    void theLineShowsTheWarehousesOwnFigures() throws Exception {
        Warehouse own = warehouse();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.workshop_print_method SET min_order_quantity = 500 "
                + "WHERE workshop_id = ? AND print_method_id = (SELECT id FROM product.print_methods "
                + "WHERE code = 'SCREEN')", WarehousePrints.workshopOf(jdbc, own.id())));
        ProductionOrder draft = productionOrders.drawUp(confirmedOrder(own), 1, ProductionOrderService.WorkshopChoice.NONE, coordinator);
        JsonNode print = read(Role.PRODUCTION_COORDINATOR, coordinator,
                get("/api/v1/production-orders/" + draft.id())).path("lines").get(0).path("print");
        assertThat(print.path("minOrderQuantity").asInt()).as("its own").isEqualTo(500);
        assertThat(print.path("leadTimeDays").asInt()).as("the method's, it states none").isEqualTo(5);
        assertThat(print.path("belowMinimum").asBoolean()).as("12 cartons of 50 = 600 >= 500").isFalse();
    }

    @Test
    @DisplayName("#545: Warehouse Staff, who draw up goods receipts, read the production order without its acceptance note")
    void warehouseStaffGetNoNote() throws Exception {
        UUID staff = assignedTo(a, "WAREHOUSE_STAFF");
        JsonNode detail = read(Role.WAREHOUSE_STAFF, staff, get("/api/v1/production-orders/" + accepted.id()));
        JsonNode listed = read(Role.WAREHOUSE_STAFF, staff, get("/api/v1/production-orders")
                .param("salesOrderId", accepted.salesOrderId().toString())).path("items").get(0);
        for (JsonNode productionOrder : List.of(detail, listed)) {
            assertThat(productionOrder.has("acceptanceNote")).isFalse();
            assertThat(productionOrder.toString()).doesNotContain(NOTE);
        }
    }

    @Test
    @DisplayName("P-4: Sales are refused the slip (403); the coordinator, the Sales Manager and the warehouse manager "
            + "read it (F4)")
    void theSlipIsProductionDispatch() throws Exception {
        String slip = "/api/v1/production-orders/" + accepted.id() + "/slip";
        http.asRole(Role.SALES_STAFF, sale, get(slip)).andExpect(status().isForbidden());
        http.asRole(Role.WAREHOUSE_MANAGER, warehouseManager, get(slip)).andExpect(status().isOk());
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(slip)).andExpect(status().isOk());
        http.asRole(Role.SALES_MANAGER, manager, get(slip)).andExpect(status().isOk());
    }

    private void assertHidesTheNoteAndTheBoard(JsonNode productionOrder) {
        for (String hidden : List.of("acceptanceNote", "capacity")) {
            assertThat(productionOrder.has(hidden)).as(hidden).isFalse();
        }
        assertThat(productionOrder.path("capacityComputed").asBoolean(true)).isFalse();
        assertThat(productionOrder.toString()).doesNotContain(NOTE);
    }

    private JsonNode entryOf(JsonNode schedule) {
        for (JsonNode entry : schedule.path("productionOrders")) {
            if (entry.path("id").asText().equals(accepted.id().toString())) {
                return entry;
            }
        }
        throw new AssertionError("production order " + accepted.code() + " is not on the schedule");
    }
}
