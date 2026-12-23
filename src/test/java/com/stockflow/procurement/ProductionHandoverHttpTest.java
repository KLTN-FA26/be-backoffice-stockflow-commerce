package com.stockflow.procurement;

import com.jayway.jsonpath.JsonPath;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.ProductionHandedOver;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.support.Await;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ProductionReceivables.Receivable;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The production handover through the real filter chain: the coordinator hands over and cannot count, the warehouse
 * counts and cannot hand over, the production order shows the four figures, and each side is told.
 */
@SecuredProductionReceiptTest
class ProductionHandoverHttpTest {

    private static final String HANDOVERS = "/api/v1/goods-receipts/production/handovers";
    private static final Duration SOON = Duration.ofSeconds(20);

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ProductionReceivables receivables;
    @Autowired OrderService orders;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc mvc;
    private UUID coordinator;
    private UUID clerk;
    private UUID elsewhere;
    private StaffFixtures staff;
    private Receivable goods;

    @BeforeEach
    void setUp() {
        mvc = new SecuredMvc(mockMvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        clerk = staff.staff("WAREHOUSE_STAFF", WAREHOUSE_HCM);
        elsewhere = staff.staff("WAREHOUSE_STAFF", staff.otherWarehouse().id());
        goods = receivables.sentLines(WAREHOUSE_HCM, new int[] {4, 50}, new int[] {2, 40});
    }

    /** The titles of the handovers waiting to be counted; the production order itself was announced too. */
    private List<String> waiting(UUID user) {
        return jdbc.queryForList("SELECT title FROM notification.user_notification WHERE recipient_id = ? "
                + "AND link LIKE '/procurement/goods-receipts/%'", String.class, user);
    }

    private long shortfalls(UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND severity = 'WARN'", Long.class, user);
    }

    private ResultActions handOver(Role role, UUID user, String lines) throws Exception {
        return mvc.asRole(role, user, post(HANDOVERS).contentType(MediaType.APPLICATION_JSON).content(
                "{\"productionOrderId\":\"%s\",\"lines\":[%s]}".formatted(goods.productionOrderId(), lines)));
    }

    private String line(int index, int cartons) {
        return "{\"productionOrderLineId\":\"%s\",\"cartons\":%d}".formatted(
                goods.goods().get(index).productionOrderLineId(), cartons);
    }

    private ResultActions count(Role role, UUID user, String receiptId, int cartons) throws Exception {
        return mvc.asRole(role, user, put("/api/v1/goods-receipts/" + receiptId + "/lines")
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"lines":[{"productionOrderLineId":"%s","locationCode":"HCM-RCV01","packages":[%s]}]}"""
                        .formatted(goods.productionOrderLineId(), "{},".repeat(cartons - 1) + "{}")));
    }

    private ResultActions act(Role role, UUID user, String receiptId, String action) throws Exception {
        return mvc.asRole(role, user, post("/api/v1/goods-receipts/" + receiptId + "/" + action));
    }

    @Test
    @DisplayName("handed over, counted short and confirmed, each by its own role; both sides told, once")
    void handedOverCountedShortAndTold() throws Exception {
        String receipt = JsonPath.read(handOver(Role.PRODUCTION_COORDINATOR, coordinator, line(0, 3) + "," + line(1, 2))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.lines.length()").value(0))
                .andExpect(jsonPath("$.data.handover.length()").value(2))
                .andReturn().getResponse().getContentAsString(), "$.data.id");
        String first = "$.data.lines[?(@.id == '" + goods.productionOrderLineId() + "')].";
        mvc.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get("/api/v1/production-orders/" + goods.productionOrderId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath(first + "awaitingReceiptCartons").value(3))
                .andExpect(jsonPath(first + "remainingCartons").value(1))
                .andExpect(jsonPath("$.data.openHandovers[0].receiptId").value(receipt))
                .andExpect(jsonPath("$.data.openHandovers[0].lines.length()").value(2));

        Await.until("the warehouse is told", SOON, () -> waiting(clerk).size() >= 1);
        assertThat(waiting(clerk).getFirst()).contains("5 thùng", goods.productionCode());
        assertThat(waiting(elsewhere).size()).as("another warehouse").isZero();

        count(Role.PRODUCTION_COORDINATOR, coordinator, receipt, 1).andExpect(status().isForbidden());
        act(Role.PRODUCTION_COORDINATOR, coordinator, receipt, "confirmation").andExpect(status().isForbidden());
        act(Role.WAREHOUSE_STAFF, clerk, receipt, "handover-withdrawal").andExpect(status().isForbidden());
        handOver(Role.WAREHOUSE_STAFF, clerk, line(0, 1)).andExpect(status().isForbidden());

        // The second line is not counted at all: its 2 cartons are short too.
        count(Role.WAREHOUSE_STAFF, clerk, receipt, 3).andExpect(status().isOk());
        act(Role.WAREHOUSE_STAFF, clerk, receipt, "confirmation").andExpect(status().isOk());
        Await.until("the coordinator is told", SOON, () -> shortfalls(coordinator) == 1);
        assertThat(jdbc.queryForMap("SELECT severity, title, body, link FROM notification.user_notification "
                + "WHERE recipient_id = ? AND severity = 'WARN'", coordinator)).containsEntry("severity", "WARN")
                .containsEntry("link", "/production/orders/" + goods.productionOrderId())
                .hasEntrySatisfying("title", t -> assertThat((String) t).contains("thiếu 2 thùng"))
                .hasEntrySatisfying("body", b -> assertThat((String) b).contains("bàn giao 5 thùng", "đếm 3 thùng"));
    }

    @Test
    @DisplayName("counted in full: nobody is warned; the same event again tells nobody twice")
    void countedInFullWarnsNobody() throws Exception {
        String receipt = handedOver(4);
        Await.until("told once", SOON, () -> waiting(clerk).size() >= 1);
        count(Role.WAREHOUSE_STAFF, clerk, receipt, 4).andExpect(status().isOk());
        act(Role.WAREHOUSE_STAFF, clerk, receipt, "confirmation").andExpect(status().isOk());

        // Published after the confirmation: once the last one has arrived, those before it have been seen.
        publish(UUID.fromString(receipt));
        publish(UUID.randomUUID());
        Await.until("the next handover's message", SOON, () -> waiting(clerk).size() >= 2);
        assertThat(waiting(clerk).size()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_publication WHERE event_type LIKE "
                + "'%ProductionHandoverCountedShort' AND serialized_event LIKE ?", Long.class, "%" + receipt + "%"))
                .as("nothing was short").isZero();
    }

    private void publish(UUID receiptId) {
        tx.executeWithoutResult(s -> publisher.publishEvent(new ProductionHandedOver(UUID.randomUUID(), receiptId,
                "GR-1", goods.productionOrderId(), goods.productionCode(), WAREHOUSE_HCM, 4, Instant.now())));
    }

    @Test
    @DisplayName("cancelled by the warehouse, nothing counted in: the coordinator is told all of it is to be made again")
    void cancelledByTheWarehouseIsTold() throws Exception {
        String receipt = handedOver(4);
        act(Role.WAREHOUSE_STAFF, clerk, receipt, "cancellation").andExpect(status().isOk());
        Await.until("the coordinator is told", SOON, () -> shortfalls(coordinator) == 1);
        assertThat(jdbc.queryForObject("SELECT body FROM notification.user_notification WHERE recipient_id = ? "
                + "AND severity = 'WARN'", String.class, coordinator)).contains("bàn giao 4 thùng", "đếm 0 thùng");
    }

    @Test
    @DisplayName("its order cancelled while it was open: the coordinator takes the handover back, which stops the "
            + "production order; nothing is left to make")
    void withdrawnAfterItsOrderWasCancelled() throws Exception {
        String receipt = handedOver(4);
        asCoordinator(() -> orders.cancel(goods.salesOrderId(), new CancelOrderCommand(
                CancellationReasonCode.CUSTOMER_REQUEST, "Customer changed supplier", null, coordinator)));
        assertThat(productionOrderStatus()).as("an open handover keeps it open").isEqualTo("SENT");

        act(Role.PRODUCTION_COORDINATOR, coordinator, receipt, "handover-withdrawal").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        assertThat(productionOrderStatus()).isEqualTo("CANCELLED");
        mvc.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get("/api/v1/production-orders/" + goods.productionOrderId()))
                .andExpect(jsonPath("$.data.lines[0].remainingCartons").value(0));
    }

    @Test
    @DisplayName("its order cancelled, then counted short: the production order is closed and nobody is told to make "
            + "the rest")
    void countedShortAfterItsOrderWasCancelled() throws Exception {
        String receipt = handedOver(4);
        asCoordinator(() -> orders.cancel(goods.salesOrderId(), new CancelOrderCommand(
                CancellationReasonCode.CUSTOMER_REQUEST, "Customer changed supplier", null, coordinator)));
        count(Role.WAREHOUSE_STAFF, clerk, receipt, 3).andExpect(status().isOk());
        act(Role.WAREHOUSE_STAFF, clerk, receipt, "confirmation").andExpect(status().isOk());

        assertThat(productionOrderStatus()).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_publication WHERE event_type LIKE "
                + "'%ProductionHandoverCountedShort' AND serialized_event LIKE ?", Long.class, "%" + receipt + "%"))
                .isZero();
    }

    @Test
    @DisplayName("the rest of its order closed while it was open: settling the handover stops the production order")
    void withdrawnAfterTheRestOfItsOrderWasClosed() throws Exception {
        String receipt = handedOver(4);
        // Closing the rest asks for a delivery first; what it leaves on the order is this moment.
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.customer_order SET remainder_closed_at = NOW() WHERE id = ?",
                    goods.salesOrderId());
        });

        act(Role.PRODUCTION_COORDINATOR, coordinator, receipt, "handover-withdrawal").andExpect(status().isOk());

        assertThat(productionOrderStatus()).isEqualTo("CANCELLED");
    }

    private String handedOver(int cartons) throws Exception {
        return JsonPath.read(handOver(Role.PRODUCTION_COORDINATOR, coordinator, line(0, cartons))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.id");
    }

    private void asCoordinator(Runnable action) {
        WithCurrentUser.run(new CurrentUser(coordinator, "coordinator", Set.of(Role.PRODUCTION_COORDINATOR), Set.of(),
                DataScope.ALL, Set.of(), Set.of()), action);
    }

    private String productionOrderStatus() {
        return jdbc.queryForObject("SELECT status FROM ordering.production_order WHERE id = ?", String.class,
                goods.productionOrderId());
    }

    @Test
    @DisplayName("no line, or a line of no carton: 400")
    void emptyHandoversAreRefused() throws Exception {
        handOver(Role.PRODUCTION_COORDINATOR, coordinator, "").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        handOver(Role.PRODUCTION_COORDINATOR, coordinator, line(0, 0)).andExpect(status().isBadRequest());
    }
}
