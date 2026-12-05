package com.stockflow.reporting;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The warehouse floor dashboard through the real filter chain, permission aspect, warehouse scope and migrations: a
 * picker sees the task assigned to them - with its tallies - and not a colleague's, the warehouse's queues and their
 * shift; another warehouse is refused, and a role without the page is refused it.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
// The same properties and mock as FulfillmentTaskContextIntegrationTest, so the application context is shared.
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class WarehouseFloorIntegrationTest {

    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String FLOOR = "/api/v1/reports/warehouse-floor";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired OrderService orders;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;

    private UUID hn;
    private UUID coordinator;
    private UUID pickerHcm;
    private UUID otherPickerHcm;
    private UUID salesUser;
    private final List<UUID> placed = new ArrayList<>();
    private ConfirmedOrders confirmedOrders;
    private CustomerSkuRows.Issued cupCarton;

    @BeforeEach
    void setUp() {
        confirmedOrders = new ConfirmedOrders(context);
        cupCarton = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
        CustomerSkuRows.stock(jdbc, tx, new Sku(cupCarton.sku()).code(), 10);
        hn = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Second warehouse', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""",
                hn, "F" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT)));
        coordinator = staff("SYSTEM_ADMIN");
        pickerHcm = staff("WAREHOUSE_STAFF", HCM);
        otherPickerHcm = staff("WAREHOUSE_STAFF", HCM);
        salesUser = staff("SALES_STAFF");
    }

    @AfterEach
    void cleanUp() {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> placed.forEach(id -> {
            if (orders.findById(id).orElseThrow().status() != OrderStatus.CANCELLED) {
                orders.cancel(id, "TEST_CLEANUP");
            }
        }));
    }

    @Test
    @DisplayName("a picker sees the task assigned to them with its cartons, the warehouse's queues and their shift")
    void aPickerSeesTheirTask() throws Exception {
        UUID taskId = assignedTask(pickerHcm);
        String picker = token(pickerHcm, "WAREHOUSE_STAFF");

        mvc.perform(get(FLOOR).param("warehouseId", HCM.toString()).header("Authorization", picker))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.warehouse.id").value(HCM.toString()))
                .andExpect(jsonPath("$.data.businessDate").isNotEmpty())
                .andExpect(jsonPath("$.data.failedSections").isEmpty())
                .andExpect(jsonPath("$.data.myPickTasks.count").value(1))
                .andExpect(jsonPath("$.data.myPickTasks.severity").value(anyOf(is("WARN"), is("CRITICAL"))))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].taskId").value(taskId.toString()))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].status").value("PENDING"))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].destination").value("DISPATCH"))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].cartons").value(1))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].openCartons").value(1))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].pickedCartons").value(0))
                .andExpect(jsonPath("$.data.myPickTasks.items[0].orderStatus").value("PICKING"))
                // The warehouse's queues and the counts are the staff's: present, each with a valid severity.
                .andExpect(jsonPath("$.data.myCycleCounts.count").value(0))
                .andExpect(jsonPath("$.data.putawayWaiting.count").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.data.packingQueue.count").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.data.putBacks.count").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.data.receiptsInProgress.count").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.data.loadsToLoad.count").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.data.incomingProduction.count").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.data..severity").value(everyItem(anyOf(is("INFO"), is("WARN"),
                        is("CRITICAL")))))
                // Never the producer: that is production-dispatch:READ's.
                .andExpect(jsonPath("$.data.incomingProduction.items[*].producerName").isEmpty())
                // Nothing open is absent: the API leaves nulls out.
                .andExpect(jsonPath("$.data.myPutawayTrip").doesNotExist())
                .andExpect(jsonPath("$.data.myPackingSession").doesNotExist())
                .andExpect(jsonPath("$.data.myShift.picked").value(0))
                .andExpect(jsonPath("$.data.myShift.counted").value(0));

        // A colleague in the same warehouse does not see it among their own.
        mvc.perform(get(FLOOR).param("warehouseId", HCM.toString())
                        .header("Authorization", token(otherPickerHcm, "WAREHOUSE_STAFF")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.myPickTasks.items[*].taskId").value(not(hasItem(taskId.toString()))));
    }

    @Test
    @DisplayName("the picker's own tasks: the one changed last first (WF04, SORT-COL-0303) - not the one in hand, nor the "
            + "earliest window, first")
    void ownTasksChangedLastFirst() throws Exception {
        UUID first = assignedTask(pickerHcm);
        UUID second = assignedTask(pickerHcm);
        String picker = token(pickerHcm, "WAREHOUSE_STAFF");
        java.util.function.Supplier<String> top = () -> {
            try {
                return json.readTree(mvc.perform(get(FLOOR).param("warehouseId", HCM.toString())
                                .header("Authorization", picker)).andReturn().getResponse().getContentAsString())
                        .path("data").path("myPickTasks").path("items").path(0).path("taskId").asText();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        assertThat(top.get()).as("assigned last").isEqualTo(second.toString());
        mvc.perform(post("/api/v1/fulfillment/tasks/" + first + "/picking-start").header("Authorization", picker))
                .andExpect(status().isOk());
        assertThat(top.get()).as("A starts picking").isEqualTo(first.toString());
        mvc.perform(post("/api/v1/fulfillment/tasks/" + second + "/picking-start").header("Authorization", picker))
                .andExpect(status().isOk());
        assertThat(top.get()).as("B starts picking last: both are in hand, the last touched is first")
                .isEqualTo(second.toString());
    }

    @Test
    @DisplayName("another warehouse is refused; an unknown one is not found; rows out of range are refused")
    void warehouseAndRows() throws Exception {
        String picker = token(pickerHcm, "WAREHOUSE_STAFF");
        mvc.perform(get(FLOOR).param("warehouseId", hn.toString()).header("Authorization", picker))
                .andExpect(status().isForbidden());
        mvc.perform(get(FLOOR).param("warehouseId", UUID.randomUUID().toString())
                        .header("Authorization", token(coordinator, "SYSTEM_ADMIN")))
                .andExpect(status().isNotFound());
        mvc.perform(get(FLOOR).param("warehouseId", HCM.toString()).param("rows", "21").header("Authorization", picker))
                .andExpect(status().isBadRequest());
        mvc.perform(get(FLOOR).header("Authorization", picker)).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("a role without the page is refused it")
    void salesAreRefused() throws Exception {
        mvc.perform(get(FLOOR).param("warehouseId", HCM.toString())
                        .header("Authorization", token(salesUser, "SALES_STAFF")))
                .andExpect(status().isForbidden());
    }

    /** A confirmed order shipping from HCM, released there, and its pick task assigned to {@code picker}. */
    private UUID assignedTask(UUID picker) throws Exception {
        UUID order = confirmedOrders.confirmed(DemoData.CUSTOMER_ID,
                ConfirmedOrders.Line.cartons(cupCarton, 1, 12_000_000)).orderId();
        placed.add(order);
        OrderSummary released = confirmedOrders.release(order, HCM, coordinator);
        mvc.perform(post("/api/v1/fulfillment/tasks").header("Authorization", token(coordinator, "SYSTEM_ADMIN"))
                        .contentType("application/json")
                        .content("{\"orderId\":\"" + released.orderId() + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated());
        return jdbc.queryForObject("SELECT id FROM fulfillment.pick WHERE order_id = ?", UUID.class, order);
    }

    /** An active account holding one role, assigned to a warehouse when given one. */
    private UUID staff(String role, UUID... warehouses) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            for (UUID warehouse : warehouses) {
                jdbc.update("""
                        INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                        VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, warehouse);
            }
        });
        return user;
    }

    private String token(UUID user, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }
}
