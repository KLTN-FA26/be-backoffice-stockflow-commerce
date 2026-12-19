package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.internal.service.OrderOperations;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.order.internal.service.ShippingAddressChanges;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Decision of 19/12/2026: the Accountant enters no fee on a cancelled order. An address changed after signing waits for
 * its surcharge on Accounting's list; once the order is cancelled it leaves the list and the entry is refused 409
 * {@code ORDER_FEE_ENTRY_ORDER_CANCELLED}, while the same entry on an order still running goes through. The redelivery
 * fee's twin rule is stated by the same service check and by {@code tools/db/qa/99_fee_entry_not_on_cancelled_order.sql}.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class FeeEntryOnCancelledOrderIntegrationTest {

    private static final String ORDERS = "/api/v1/orders";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired ApplicationContext context;
    @Autowired OrderOperations operations;
    @Autowired OrderService orders;
    @Autowired CustomerService customers;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;

    private SecuredMvc http;
    private ConfirmedOrders confirmedOrders;
    private UUID customer;
    private UUID accountant;
    private CustomerSkuRows.Issued sku;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        accountant = new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        confirmedOrders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50);
    }

    @Test
    @DisplayName("an address change after signing: on the list and entered while the order runs; the order cancelled - "
            + "off the list, and the entry refused 409 ORDER_FEE_ENTRY_ORDER_CANCELLED")
    void noSurchargeOnACancelledOrder() throws Exception {
        UUID running = signedOrder();
        UUID runningChange = changeAddress(running, "9 Hai Ba Trung");
        assertThat(pending()).contains(runningChange.toString());
        enterSurcharge(running, runningChange).andExpect(status().isOk());

        UUID cancelled = signedOrder();
        UUID change = changeAddress(cancelled, "12 Ly Tu Trong");
        assertThat(pending()).contains(change.toString());
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> orders.cancel(cancelled, "CUSTOMER_REQUEST"));
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class,
                cancelled)).isEqualTo("CANCELLED");

        assertThat(pending()).doesNotContain(change.toString());
        enterSurcharge(cancelled, change).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_FEE_ENTRY_ORDER_CANCELLED"));
        assertThat(jdbc.queryForObject("SELECT surcharge_entered_at IS NULL FROM ordering.order_address_change "
                + "WHERE id = ?", Boolean.class, change)).isTrue();
    }

    /** One carton, all paid on signing: CONFIRMED. */
    private UUID signedOrder() {
        ConfirmedOrders.Signed signed = confirmedOrders.sign(confirmedOrders.draft(customer,
                List.of(ConfirmedOrders.Line.cartons(sku, 1, 2_000))), List.of(new SalesContracts.Installment(
                "Deposit", "ON_SIGNING", null, new BigDecimal("100"), 0, null)));
        confirmedOrders.pay(signed);
        return signed.orderId();
    }

    /** Sales move the delivery with the customer's consent in chat; the surcharge then waits for the Accountant. */
    private UUID changeAddress(UUID orderId, String line1) {
        CurrentUser sales = confirmedOrders.sales();
        UUID address = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Kho " + line1, "0907654321", line1, null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null, false,
                null)).addressId();
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(sales, DataScope.ALL, () -> operations.changeShippingAddress(sales, orderId,
                new ShippingAddressChanges.AddressChange(address, "Khach doi kho nhan", null, consent)));
        return jdbc.queryForObject("SELECT id FROM ordering.order_address_change WHERE order_id = ? "
                + "ORDER BY changed_at DESC, id DESC LIMIT 1", UUID.class, orderId);
    }

    private List<String> pending() throws Exception {
        JsonNode body = mapper.readTree(http.asRole(Role.ACCOUNTANT, accountant,
                        get(ORDERS + "/address-changes/surcharges-pending").param("limit", "200"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        return body.path("data").findValuesAsText("changeId");
    }

    private org.springframework.test.web.servlet.ResultActions enterSurcharge(UUID orderId, UUID change)
            throws Exception {
        return http.asRole(Role.ACCOUNTANT, accountant, post(ORDERS + "/" + orderId + "/address-changes/" + change
                + "/surcharge").contentType(MediaType.APPLICATION_JSON).content("{\"amount\":0}"));
    }
}
