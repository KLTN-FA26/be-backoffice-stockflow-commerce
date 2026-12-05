package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.OrderShippingWarehouseChanged;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The shipping-warehouse chooser for Sales (role screens W-1, W-2; QUYET-DINH B3) over HTTP with the real security
 * chain and grants: the options carry the capacity board's m³ figures only for a reader of the board, the warning in
 * every case, and why the warehouse cannot be changed now; a change from one warehouse to another publishes
 * {@link OrderShippingWarehouseChanged} once, the first choice and the same warehouse again nothing.
 *
 * <p>Annotated as {@code ProductionOrderFileLinksSecurityIntegrationTest} is, so the two share one application context;
 * the orders, producer and production orders are {@link ProductionOrderDispatchFixtures}'.</p>
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class,
        ProductionOrderFileLinksSecurityIntegrationTest.PresigningStorageConfig.class})
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
@RecordApplicationEvents
class ShippingWarehouseOptionsIntegrationTest extends ProductionOrderDispatchFixtures {

    /** The four m³ figures of an option, sent only to a reader of the capacity board. */
    private static final List<String> FIGURES = List.of("projectedFreeM3", "pendingM3", "freeIfAllApprovedM3",
            "neededM3");

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired ApplicationEvents published;

    private JsonNode options(Role role, UUID user, UUID orderId) throws Exception {
        String body = new SecuredMvc(mockMvc, decoder).asRole(role, user,
                        get("/api/v1/orders/" + orderId + "/shipping-warehouse/options"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("data");
    }

    @Test
    @DisplayName("W-1, B3: Sales get no m³ figure on any option but keep exceedsProjected, exceedsIfAllApproved and "
            + "capacityComputed; the Sales Manager and the warehouse manager get the figures")
    void salesGetTheWarningsWithoutTheFigures() throws Exception {
        UUID orderId = confirmedOrder();
        UUID sale = new SalesOwners(context).salesperson();

        JsonNode forSales = options(Role.SALES_STAFF, sale, orderId);
        assertThat(forSales.path("capacityComputed").asBoolean()).isTrue();
        assertThat(forSales.path("warehouses").size()).isPositive();
        for (JsonNode option : forSales.path("warehouses")) {
            for (String figure : FIGURES) {
                assertThat(option.has(figure)).as(figure + " of " + option.path("warehouseCode")).isFalse();
            }
            assertThat(option.has("exceedsProjected")).isTrue();
            assertThat(option.has("exceedsIfAllApproved")).isTrue();
            assertThat(option.has("availableCartons")).isTrue();
        }

        UUID manager = new SalesOwners(context).account("SALES_MANAGER");
        for (JsonNode figures : List.of(options(Role.SALES_MANAGER, manager, orderId),
                options(Role.WAREHOUSE_MANAGER, warehouseManager, orderId))) {
            JsonNode ofA = optionOf(figures, a.id());
            assertThat(ofA.has("projectedFreeM3")).as("the board's figures for a reader of the board").isTrue();
            assertThat(ofA.has("pendingM3")).isTrue();
            assertThat(ofA.has("freeIfAllApprovedM3")).isTrue();
        }
    }

    @Test
    @DisplayName("W-1 changeLock NONE: a confirmed order of a contract whose warehouse holds nothing and has no "
            + "production order sent may change warehouse")
    void changeLockNone() throws Exception {
        UUID orderId = confirmedOrder();
        assertThat(options(Role.SALES_STAFF, new SalesOwners(context).salesperson(), orderId).path("changeLock")
                .asText()).isEqualTo("NONE");
    }

    @Test
    @DisplayName("W-1 changeLock PRODUCTION_ORDER_SENT: a production order of the order sent to its producer locks the "
            + "warehouse it delivers to")
    void changeLockProductionOrderSent() throws Exception {
        UUID orderId = sent(producer).salesOrderId();
        assertThat(options(Role.SALES_STAFF, new SalesOwners(context).salesperson(), orderId).path("changeLock")
                .asText()).isEqualTo("PRODUCTION_ORDER_SENT");
    }

    @Test
    @DisplayName("W-1 changeLock STOCK_HELD: stock held at the warehouse chosen locks it (BR-22), before a sent "
            + "production order would")
    void changeLockStockHeld() throws Exception {
        ConfirmedOrders confirmedOrders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued held = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        CustomerSkuRows.stock(jdbc, tx, held.sku(), 4);
        UUID orderId = confirmedOrders.confirmed(customer, ConfirmedOrders.Line.cartons(held, 2, 6_000)).orderId();
        confirmedOrders.ship(orderId, DemoData.WAREHOUSE_HCM);

        assertThat(options(Role.SALES_STAFF, new SalesOwners(context).salesperson(), orderId).path("changeLock")
                .asText()).isEqualTo("STOCK_HELD");
    }

    @Test
    @DisplayName("W-1 changeLock ORDER_STATUS: an order of a signed contract not paid yet (PENDING_PAYMENT) is not at "
            + "the step where a warehouse is chosen")
    void changeLockOrderStatus() throws Exception {
        ConfirmedOrders confirmedOrders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued notPaid = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = confirmedOrders.signed(customer, ConfirmedOrders.Line.cartons(notPaid, 2, 6_000)).orderId();
        assertThat(confirmedOrders.status(orderId)).isEqualTo(OrderStatus.PENDING_PAYMENT);

        assertThat(options(Role.SALES_STAFF, new SalesOwners(context).salesperson(), orderId).path("changeLock")
                .asText()).isEqualTo("ORDER_STATUS");
    }

    @Test
    @DisplayName("W-2: OrderShippingWarehouseChanged is published once when the warehouse changes - never on the "
            + "first choice, never for the warehouse already chosen")
    void theChangeIsPublishedOnceAndOnlyOnAChange() {
        published.clear();
        UUID orderId = confirmedOrder();
        assertThat(changesOf(orderId)).as("the first choice").isEmpty();

        shippingWarehouses.choose(orderId, a.id(), sales.userId());
        assertThat(changesOf(orderId)).as("the same warehouse again").isEmpty();

        Warehouse b = warehouse();
        shippingWarehouses.choose(orderId, b.id(), sales.userId());
        assertThat(changesOf(orderId)).singleElement().satisfies(change -> {
            assertThat(change.previousWarehouseId()).isEqualTo(a.id());
            assertThat(change.warehouseId()).isEqualTo(b.id());
            assertThat(change.changedBy()).isEqualTo(sales.userId());
            assertThat(change.changedAt()).isNotNull();
            assertThat(change.orderNumber()).isEqualTo(orders.findById(orderId).orElseThrow().orderNumber());
        });

        shippingWarehouses.choose(orderId, b.id(), sales.userId());
        assertThat(changesOf(orderId)).as("chosen again, nothing changed").hasSize(1);
    }

    @Test
    @DisplayName("2026-12-06: an order no quote became names no quoted warehouse (left out of the answer)")
    void noQuoteNoQuotedWarehouse() throws Exception {
        UUID orderId = confirmedOrder();
        assertThat(options(Role.SALES_STAFF, new SalesOwners(context).salesperson(), orderId).has("quotedWarehouse"))
                .isFalse();
    }

    @Test
    @DisplayName("2026-12-06, the quote's hint over HTTP: Sales get each warehouse's cartons and warnings without the "
            + "m³ figures, a reader of the board with them; a Sales Manager and a portal customer are refused")
    void quoteHintOverHttp() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        CustomerSkuRows.stock(jdbc, tx, issued.sku(), 4);
        String body = "{\"lines\":[{\"sku\":\"" + issued.sku() + "\",\"cartons\":3}]}";
        SecuredMvc mvc = new SecuredMvc(mockMvc, decoder);

        JsonNode forSales = json.readTree(mvc.asRole(Role.SALES_STAFF, new SalesOwners(context).salesperson(),
                        post("/api/v1/quotes/warehouse-availability").contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
        JsonNode hcm = optionOf(forSales, DemoData.WAREHOUSE_HCM);
        assertThat(hcm.path("lines").get(0).path("cartons").asInt()).isEqualTo(3);
        assertThat(hcm.path("lines").get(0).path("availableCartons").asInt()).as("2 cartons of 2 at HCM").isEqualTo(2);
        assertThat(hcm.path("holdsEveryLine").asBoolean(true)).isFalse();
        assertThat(hcm.has("exceedsProjected")).isTrue();
        for (String figure : FIGURES) {
            assertThat(hcm.has(figure)).as(figure).isFalse();
        }

        JsonNode forAdmin = json.readTree(mvc.asRole(Role.SYSTEM_ADMIN, new SalesOwners(context)
                        .account("SYSTEM_ADMIN"), post("/api/v1/quotes/warehouse-availability")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
        assertThat(optionOf(forAdmin, DemoData.WAREHOUSE_HCM).has("projectedFreeM3"))
                .as("a reader of the capacity board gets the m³ figures").isTrue();

        // sales-quotes:UPDATE is what Sales draw a quote up with; the Sales Manager approves prices, never edits one.
        mvc.asRole(Role.SALES_MANAGER, new SalesOwners(context).account("SALES_MANAGER"),
                        post("/api/v1/quotes/warehouse-availability").contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isForbidden());

        mvc.asRole(Role.CUSTOMER, tx.execute(s -> ReferenceRows.user(entityManager)),
                        post("/api/v1/quotes/warehouse-availability").contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isForbidden());
    }

    private List<OrderShippingWarehouseChanged> changesOf(UUID orderId) {
        return published.stream(OrderShippingWarehouseChanged.class)
                .filter(change -> change.orderId().equals(orderId)).toList();
    }

    private static JsonNode optionOf(JsonNode options, UUID warehouseId) {
        for (JsonNode option : options.path("warehouses")) {
            if (option.path("warehouseId").asText().equals(warehouseId.toString())) {
                return option;
            }
        }
        throw new AssertionError("no option for warehouse " + warehouseId);
    }
}
