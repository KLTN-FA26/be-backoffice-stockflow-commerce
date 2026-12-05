package com.stockflow.order;

import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.FulfillmentCandidates;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.internal.service.CancellationRequestService;
import com.stockflow.order.internal.service.CreditHoldService;
import com.stockflow.order.internal.service.CustomerOrders;
import com.stockflow.order.internal.service.DelayAlertService;
import com.stockflow.order.internal.service.DeliveryFailureService;
import com.stockflow.order.internal.service.ProducerService;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.ReturnRequestQueries;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Set;


/**
 * Owner decision SORT-COL-0303: every list with no sort asked for returns its rows by
 * {@code coalesce(last_modified_at, created_at) DESC, id DESC}. This class reads the {@code ORDER BY} each list of the
 * order module really sends to the database ({@link SqlLog}); the order as the rows fall - a never-modified row, a tie, a
 * sort asked for - is checked where a list has rows to show it ({@code AdminOrderListIntegrationTest}).
 *
 * <p>The exceptions are as decided: the work queues (credit holds, contract credit reviews, task candidates) follow the
 * rule too (SORT-FIFO-0303); the delay alerts, which have no {@code created_at}, fall back to {@code opened_at}
 * (SORT-CA-0303 gave both them and the delivery failures a {@code last_modified_at}).</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class OrderListsDefaultOrderIntegrationTest {

    private static final String ORDER = "ordering.customer_order";

    @Autowired OrderService orders;
    @Autowired CustomerOrders customerOrders;
    @Autowired Quotes quotes;
    @Autowired SalesContracts contracts;
    @Autowired ProductionOrderService productionOrders;
    @Autowired ProducerService producers;
    @Autowired ReturnRequestQueries returns;
    @Autowired CancellationRequestService cancellationRequests;
    @Autowired CreditHoldService creditHolds;
    @Autowired DelayAlertService delayAlerts;
    @Autowired DeliveryFailureService deliveryFailures;
    @Autowired FulfillmentCandidates candidates;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /orders, GET /orders/me: changed last first; the order list's client sort wins")
    void orderLists() {
        SqlLog.assertUpdatedFirst(ORDER, () -> orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 20, null,
                List.of(), null, null, null, null)));
        SqlLog.assertUpdatedFirst(ORDER, () -> customerOrders.myOrders(DemoData.CUSTOMER_ID,
                new CustomerOrders.Query(0, 20, List.of(), null, null, null, null)));
        SqlLog.assertUpdatedFirst(ORDER, () -> orders.myOrders(DemoData.CUSTOMER_ID, 0, 20));
        SqlLog.assertOrder(ORDER, () -> orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 20, null,
                List.of(), null, null, null, "totalAmount,desc")), SqlLog.descendingBy("total_amount"));
        SqlLog.assertOrder(ORDER, () -> orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 20, null,
                List.of(), null, null, null, "lastModifiedAt,asc")), SqlLog.UPDATED_ASC);
    }

    @Test
    @DisplayName("GET /quotes, GET /sales-contracts, GET /production-orders: changed last first")
    void documentLists() {
        SqlLog.assertUpdatedFirst("ordering.quote", () -> asAdmin(() -> quotes.list(TestUsers.admin(),
                new Quotes.Criteria(null, List.of(), null, 0, 20, null))));
        SqlLog.assertUpdatedFirst("ordering.sales_contract", () -> asAdmin(() -> contracts.list(
                new SalesContracts.ContractQuery(Set.of(), null, null, null, null, 0, 20))));
        SqlLog.assertUpdatedFirst("ordering.production_order", () -> asAdmin(() -> productionOrders.list(null, null,
                null, null, false, 0, 20, null)));
    }

    @Test
    @DisplayName("GET /returns, /returns/me, GET /cancellation-requests: changed last first")
    void requestLists() {
        SqlLog.assertUpdatedFirst("ordering.return_request", () -> asAdmin(() -> returns.list(List.of(), null, null,
                null, null, null, 0, 20, null)));
        SqlLog.assertUpdatedFirst("ordering.return_request", () -> asAdmin(() -> returns.mine(DemoData.CUSTOMER_ID,
                List.of(), null, 0, 20, null)));
        SqlLog.assertUpdatedFirst("ordering.order_cancellation_request", () -> asAdmin(() -> cancellationRequests.list(
                null, null, null, null, 0, 20, null)));
        // "Khách tôi phụ trách" (responsibleToMe): the customers the caller owns, and a status - the order does not change
        SqlLog.assertUpdatedFirst("ordering.order_cancellation_request", () -> asAdmin(() -> cancellationRequests.list(
                null, null, null, java.util.Set.of(DemoData.CUSTOMER_ID), 0, 20, null)));
        SqlLog.assertUpdatedFirst("ordering.order_cancellation_request", () -> asAdmin(() -> cancellationRequests.list(
                com.stockflow.order.internal.domain.CancellationRequestStatus.PENDING, null, null,
                java.util.Set.of(DemoData.CUSTOMER_ID), 0, 20, null)));
    }

    @Test
    @DisplayName("WF-05: delivery failure cases and returns keep the order under every filter of their screens - status, "
            + "the customer's own (Khách của tôi), overdue, vatAdjustment - and Accounting's redelivery refund list")
    void filtersKeepTheOrder() {
        var customers = Set.of(DemoData.CUSTOMER_ID);
        SqlLog.assertUpdatedFirst("ordering.delivery_failure_case", () -> asAdmin(() -> deliveryFailures.list(
                com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN, null, null, false, 20)));
        SqlLog.assertUpdatedFirst("ordering.delivery_failure_case", () -> asAdmin(() -> deliveryFailures.list(null, null,
                customers, false, 20)));
        SqlLog.assertUpdatedFirst("ordering.delivery_failure_case", () -> asAdmin(() -> deliveryFailures.list(
                com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN, null, customers, true, 20)));
        for (var statuses : List.of(
                List.of(com.stockflow.order.internal.domain.ReturnStatus.REQUESTED,
                        com.stockflow.order.internal.domain.ReturnStatus.AWAITING_RETURN),
                List.<com.stockflow.order.internal.domain.ReturnStatus>of())) {
            SqlLog.assertUpdatedFirst("ordering.return_request", () -> asAdmin(() -> returns.list(statuses, null,
                    customers, null, null, null, 0, 20, null)));
            SqlLog.assertUpdatedFirst("ordering.return_request", () -> asAdmin(() -> returns.list(statuses, null, null,
                    null, "RMA", true, 0, 20, null)));
        }
    }

    @Test
    @DisplayName("work queues: credit holds, contract credit reviews, task candidates follow the rule (SORT-FIFO-0303)")
    void workQueues() {
        SqlLog.assertUpdatedFirst(ORDER, () -> creditHolds.heldOrders(0, 20));
        SqlLog.assertUpdatedFirst("ordering.contract_credit_review", () -> asAdmin(() -> contracts
                .creditReviewsWaiting(0, 20)));
        SqlLog.assertUpdatedFirst(ORDER, () -> asAdmin(() -> candidates.awaitingTask(DemoData.WAREHOUSE_HCM, List.of(),
                0, 20)));
    }

    @Test
    @DisplayName("delay alerts (coalesce(last_modified_at, opened_at)) and delivery failures: changed last first (SORT-CA-0303)")
    void tablesWithoutLastModified() {
        SqlLog.assertOrder("ordering.delay_alert", () -> asAdmin(() -> delayAlerts.list(null, null, false, false, 0, 20)),
                java.util.regex.Pattern.compile("coalesce\\(a\\.last_modified_at, a\\.opened_at\\) desc, a\\.id desc"));
        SqlLog.assertUpdatedFirst("ordering.delivery_failure_case", () -> asAdmin(() -> deliveryFailures.list(null, 20)));
    }

    @Test
    @DisplayName("GET /producers (a catalog, SORT-DM-0303): changed last first; a picker asks for name,asc")
    void producerList() {
        SqlLog.assertUpdatedFirst("ordering.producer", () -> asAdmin(() -> producers.list(null, null, 0, 20, null)));
        SqlLog.assertOrder("ordering.producer", () -> asAdmin(() -> producers.list(null, null, 0, 20, "name,asc")),
                SqlLog.ascendingBy("name"));
    }
}
