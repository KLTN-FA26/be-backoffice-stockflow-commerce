package com.stockflow.order;

import com.jayway.jsonpath.JsonPath;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ProductionReceivables.Receivable;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WarehousePrints;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /workshops/progress} through the real filter chain: the four figures of a production order's line, summed
 * per workshop over what was sent and is not over. Each test has a warehouse of its own.
 */
@SecuredProductionReceiptTest
class WorkshopProgressIntegrationTest {

    private static final String PROGRESS = "/api/v1/workshops/progress";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ProductionReceivables receivables;
    @Autowired ProductionOrderService productionOrders;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc mvc;
    private StaffFixtures staff;
    private StaffFixtures.Warehouse warehouse;
    private UUID workshop;
    private UUID coordinator;
    private UUID clerk;

    @BeforeEach
    void aWarehouseOfItsOwn() {
        mvc = new SecuredMvc(mockMvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        warehouse = staff.otherWarehouse();
        workshop = WarehousePrints.workshopOf(jdbc, warehouse.id());
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        clerk = staff.staff("WAREHOUSE_STAFF", warehouse.id());
    }

    private String done(Role role, UUID user, MockHttpServletRequestBuilder request, String body) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.asRole(role, user, request).andExpect(status().is2xxSuccessful()).andReturn().getResponse()
                .getContentAsString();
    }

    private List<Map<String, Object>> progress(Role role, UUID user, String query) throws Exception {
        return JsonPath.read(done(role, user, get(PROGRESS + query), null), "$.data");
    }

    private List<Map<String, Object>> here() throws Exception {
        return progress(Role.PRODUCTION_COORDINATOR, coordinator, "?warehouseId=" + warehouse.id());
    }

    private static Map<String, Object> of(List<Map<String, Object>> rows, UUID workshop) {
        return rows.stream().filter(r -> workshop.toString().equals(r.get("workshopId"))).findFirst().orElseThrow();
    }

    private static void assertFigures(Map<String, Object> row, int orders, int cartons, int awaiting, int received,
                                      int remaining) {
        assertThat(row).containsEntry("openProductionOrders", orders).containsEntry("cartons", cartons)
                .containsEntry("awaitingReceiptCartons", awaiting).containsEntry("receivedCartons", received)
                .containsEntry("remainingCartons", remaining);
    }

    private String handOver(Receivable goods, int cartons) throws Exception {
        return JsonPath.read(done(Role.PRODUCTION_COORDINATOR, coordinator,
                post("/api/v1/goods-receipts/production/handovers"), """
                        {"productionOrderId":"%s","lines":[{"productionOrderLineId":"%s","cartons":%d}]}"""
                        .formatted(goods.productionOrderId(), goods.productionOrderLineId(), cartons)), "$.data.id");
    }

    private void countAndConfirm(Receivable goods, String receipt, int cartons) throws Exception {
        done(Role.WAREHOUSE_STAFF, clerk, put("/api/v1/goods-receipts/" + receipt + "/lines"), """
                {"lines":[{"productionOrderLineId":"%s","locationCode":"%s","packages":[%s]}]}""".formatted(
                goods.productionOrderLineId(), warehouse.area(), "{},".repeat(cartons - 1) + "{}"));
        done(Role.WAREHOUSE_STAFF, clerk, post("/api/v1/goods-receipts/" + receipt + "/confirmation"), null);
    }

    private long version(UUID productionOrder) {
        return jdbc.queryForObject("SELECT version FROM ordering.production_order WHERE id = ?", Long.class,
                productionOrder);
    }

    private String statusOf(UUID productionOrder) {
        return jdbc.queryForObject("SELECT status FROM ordering.production_order WHERE id = ?", String.class,
                productionOrder);
    }

    @Test
    @DisplayName("several orders and lines are summed; two open handovers of one line count its cartons once; what is "
            + "counted short is to be made again")
    void sumsTheLinesOfItsOrders() throws Exception {
        assertFigures(of(here(), workshop), 0, 0, 0, 0, 0);
        Receivable first = receivables.sentLines(warehouse.id(), new int[] {10, 50}, new int[] {4, 40});
        receivables.sent(warehouse.id(), 6, 50);
        assertFigures(of(here(), workshop), 2, 20, 0, 0, 20);

        String counted = handOver(first, 3);
        handOver(first, 2);
        assertFigures(of(here(), workshop), 2, 20, 5, 0, 15);

        countAndConfirm(first, counted, 2);
        assertFigures(of(here(), workshop), 2, 20, 2, 2, 16);
        assertThat(of(here(), workshop)).containsEntry("warehouseId", warehouse.id().toString())
                .containsEntry("warehouseName", "Test warehouse").containsEntry("warehouseCode", warehouse.prefix())
                .containsEntry("workshopName", "Xưởng in").containsEntry("status", "ACTIVE");
    }

    @Test
    @DisplayName("a draft, a cancelled, a closed and a received production order count for nothing")
    void onlyWhatWasSentAndIsNotOver() throws Exception {
        Receivable cancelled = receivables.sent(warehouse.id(), 3, 50);
        productionOrders.cancel(cancelled.productionOrderId(), version(cancelled.productionOrderId()), "Test", coordinator);
        ProductionOrder draft = productionOrders.drawUp(cancelled.salesOrderId(), 1,
                ProductionOrderService.WorkshopChoice.NONE, coordinator);
        Receivable received = receivables.sent(warehouse.id(), 2, 50);
        countAndConfirm(received, handOver(received, 2), 2);
        Receivable closed = receivables.sent(warehouse.id(), 5, 50);
        countAndConfirm(closed, handOver(closed, 1), 1);
        productionOrders.close(closed.productionOrderId(), version(closed.productionOrderId()), "Test", coordinator);

        assertThat(List.of(statusOf(cancelled.productionOrderId()), statusOf(draft.id()),
                statusOf(received.productionOrderId()), statusOf(closed.productionOrderId())))
                .containsExactly("CANCELLED", "DRAFT", "RECEIVED", "CLOSED");
        assertFigures(of(here(), workshop), 0, 0, 0, 0, 0);
    }

    @Test
    @DisplayName("each workshop of a warehouse has its own figures; one out of use is listed only while it still prints")
    void workshopsApart() throws Exception {
        Receivable old = receivables.sent(warehouse.id(), 7, 50);
        // The fixture names no workshop, so the second order goes to the only one then in use.
        String[] methods = jdbc.queryForList("SELECT code FROM product.print_methods", String.class)
                .toArray(String[]::new);
        UUID second = tx.execute(s -> {
            jdbc.update("UPDATE ordering.workshop SET status = 'INACTIVE' WHERE id = ?", workshop);
            return WarehousePrints.another(jdbc, warehouse.id(), "Xưởng hai", methods);
        });
        receivables.sent(warehouse.id(), 4, 50);

        assertThat(here()).hasSize(2);
        assertFigures(of(here(), workshop), 1, 7, 0, 0, 7);
        assertThat(of(here(), workshop)).containsEntry("status", "INACTIVE");
        assertFigures(of(here(), second), 1, 4, 0, 0, 4);

        productionOrders.cancel(old.productionOrderId(), version(old.productionOrderId()), "Test", coordinator);
        assertThat(here()).extracting(r -> r.get("workshopId")).containsExactly(second.toString());
    }

    @Test
    @DisplayName("a warehouse manager sees the workshops of their warehouses only, also when naming another")
    void boundToTheirWarehouses() throws Exception {
        StaffFixtures.Warehouse other = staff.otherWarehouse();
        UUID manager = staff.staff("WAREHOUSE_MANAGER", warehouse.id());

        assertThat(progress(Role.WAREHOUSE_MANAGER, manager, "")).extracting(r -> r.get("warehouseId"))
                .containsExactly(warehouse.id().toString());
        assertThat(progress(Role.WAREHOUSE_MANAGER, manager, "?warehouseId=" + other.id())).isEmpty();
        assertThat(progress(Role.PRODUCTION_COORDINATOR, coordinator, "")).extracting(r -> r.get("warehouseId"))
                .contains(warehouse.id().toString(), other.id().toString());
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(PROGRESS)).andExpect(status().isForbidden());
    }
}
