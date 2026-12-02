package com.stockflow.order;

import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.service.CustomerOrders;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.TestUsers;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SORT-COL-0303 for the lists built on the order: the customer's own orders (portal cards, and the order summaries other
 * modules read) and the contract list. With no sort asked for, the one changed last comes first; a row never modified
 * comes where its creation puts it; two rows with one stamp come by id, newest id first; a sort asked for wins.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class OrderRelatedListsOrderIntegrationTest {

    @Autowired OrderService orders;
    @Autowired CustomerOrders customerOrders;
    @Autowired SalesContracts contracts;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    @Test
    @DisplayName("orders/me, the customer's order summaries and the contract list: changed last first; a sort asked for wins")
    void customerAndContractLists() {
        ConfirmedOrders confirmedOrders = new ConfirmedOrders(context);
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, 50);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.Line.cartons(sku, 1, 12_000)).orderId());
        }
        List<UUID> contractIds = ids.stream().map(id -> jdbc.queryForObject(
                "SELECT id FROM ordering.sales_contract WHERE order_id = ?", UUID.class, id)).toList();
        var orderFive = UpdatedOrderProbe.arrange(jdbc, tx, "ordering.customer_order", ids);
        var contractFive = UpdatedOrderProbe.arrange(jdbc, tx, "ordering.sales_contract", contractIds);

        var cards = customerOrders.myOrders(DemoData.CUSTOMER_ID,
                new CustomerOrders.Query(0, 200, List.of(), null, null, null, null)).items();
        UpdatedOrderProbe.assertDefault(orderFive, cards.stream().map(CustomerOrders.Card::orderId).toList());
        assertThat(customerOrders.myOrders(DemoData.CUSTOMER_ID,
                new CustomerOrders.Query(0, 200, List.of(), null, null, null, "orderNumber,asc")).items())
                .as("a sort the customer asks for replaces the default").extracting(CustomerOrders.Card::orderNumber)
                .isSorted();
        UpdatedOrderProbe.assertDefault(orderFive, orders.myOrders(DemoData.CUSTOMER_ID, 0, 200).items().stream()
                .map(OrderSummary::orderId).toList());

        var rows = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> contracts.list(
                new SalesContracts.ContractQuery(Set.of(), null, null, null, null, 0, 200,
                        Set.of(DemoData.CUSTOMER_ID)))).items();
        UpdatedOrderProbe.assertDefault(contractFive, rows.stream().map(SalesContracts.ContractRow::contractId).toList());

        ids.forEach(id -> WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> orders.cancel(id, "TEST_CLEANUP")));
        orderFive.restore();
        contractFive.restore();
    }
}
