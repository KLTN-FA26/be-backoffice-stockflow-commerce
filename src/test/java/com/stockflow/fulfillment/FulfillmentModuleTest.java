package com.stockflow.fulfillment;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.api.FulfillmentService;
import com.stockflow.fulfillment.api.FulfillmentTaskQuery;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Boots <b>only</b> the fulfillment module and the modules it declares in {@code package-info.java} (order, inventory, warehouse and identity).
 *
 * <p>The point is the boundary: if fulfillment gains a dependency its {@code package-info.java} does not declare, this
 * context cannot start and the build says so, instead of an import nobody noticed in review. Fix the declaration
 * or the code; do not widen this test.</p>
 */
@ApplicationModuleTest(mode = ApplicationModuleTest.BootstrapMode.DIRECT_DEPENDENCIES)
@ActiveProfiles("test")
@Import(PostgresContainer.class)
class FulfillmentModuleTest {

    @Autowired FulfillmentService fulfillment;
    @Autowired ApplicationContext context;
    // notification (booted here) asks the order module for production orders; order is not booted.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.ProductionOrderDirectory productionOrderDirectoryMock;
    /** Implemented by order (sales-owner plan): who on Sales' side hears about a customer. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.SalesAudiences salesAudiencesMock;
    /** Implemented by order (quote rework B4.3): an order's number for the Sales notices. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.SalesOrderDirectory salesOrderDirectoryMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.ProductionOrderResends productionOrderResendsMock;
    // notification boots with the order module it serves; its e-invoice mails ask invoicing, which is not booted.
    @MockitoBean com.stockflow.notification.api.EInvoiceDirectory einvoiceDirectoryMock;
    // A dependency of a bootstrapped dependency, not of this module: explicit ports only, the slice must not boot more.
    @MockitoBean com.stockflow.payment.api.PaymentService paymentServiceMock;
    // Redelivery spec PR 2: order opens the redelivery fee item through payment :: api (OrderServiceImpl setter).
    @MockitoBean com.stockflow.payment.api.RedeliveryFees redeliveryFeesMock;
    // The contract liquidation reads payment's books for the order's papers (business documents).
    @MockitoBean com.stockflow.payment.api.ContractLedger contractLedgerMock;
    @MockitoBean com.stockflow.catalog.api.CatalogService catalogServiceMock;
    @MockitoBean com.stockflow.customer.api.CustomerService customerServiceMock;
    // order's SalesFollowUpService posts inbox notices (WF-02 A10)
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.Inbox inboxMock;
    // 3-6: fulfillment reads customer :: api (the portal's tracking), so customer is bootstrapped with it.
    @MockitoBean com.stockflow.notification.api.NotificationService notificationServiceMock;
    @MockitoBean com.stockflow.warehouse.api.WarehouseService warehouseServiceMock;
    // Order completion asks invoicing whether every delivery is invoiced (WF-05 condition 5); invoicing is not loaded here.
    @MockitoBean com.stockflow.order.api.DeliveryInvoices deliveryInvoicesMock;
    @MockitoBean com.stockflow.warehouse.api.PutawayTasks putawayTasksMock;
    @MockitoBean com.stockflow.product.api.ProductService productServiceMock;
    @MockitoBean com.stockflow.product.api.CustomerSkus customerSkusMock;
    // Order's, not fulfillment's, since packing no longer checks designs (V20261108000500).
    @MockitoBean com.stockflow.design.api.DesignService designServiceMock;
    // order draws quotes from design quote requests (FE request, decision 2); design is not booted here.
    @MockitoBean com.stockflow.design.api.QuoteRequests quoteRequestsMock;
    // QuoteService reads the designs of a quote's project (flow audit 2026-12-03 §2); design is not booted here.
    @MockitoBean com.stockflow.design.api.CustomerDesigns customerDesignsMock;
    // R5-3: order names each line's design through design :: api, and reads a contract's installment due days
    // through payment :: api; neither module is booted here.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.SkuDesigns skuDesignsMock;
    // ADR-0020: order reads the approved print of a line's design; design is not booted here (product is, and
    // answers for the print methods itself).
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.DesignPrints designPrintsMock;
    // B2.2: order marks a pricing request of a revised SKU through the snapshot it revises; design is not booted here.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.DesignRevisions designRevisionsMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.CustomerInstallments customerInstallmentsMock;
    /** Order's progress by batch reads the installments before delivery (quote rework B4.2). */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.InstallmentsBeforeDelivery installmentsBeforeDeliveryMock;
    // R4 (4B-8): order's own port for the customer's chat consent, implemented by chat, which is not booted here.
    @MockitoBean com.stockflow.order.api.ConsentMessages consentMessagesMock;

    @Test
    @DisplayName("fulfillment starts and answers through its api with the other modules absent")
    void bootsInIsolation() {
        // Services ask for permissions, not role names: the manager's oversight grant (V20261022000200).
        var manager = TestUsers.builder().role(Role.WAREHOUSE_MANAGER).scope(DataScope.ALL)
                .can(com.stockflow.fulfillment.internal.service.FulfillmentPermissions.TASK_OVERSIGHT,
                        com.stockflow.common.security.Action.READ)
                .build();
        var page = WithCurrentUser.call(manager, DataScope.ALL, () -> fulfillment.listTasks(manager, new FulfillmentTaskQuery(null, null, null, 0, 10)));
        assertThat(page.items()).isNotNull();
        // A role with no business in the warehouse is refused before any row is read.
        var customer = TestUsers.customer();
        assertThatThrownBy(() -> WithCurrentUser.call(customer, DataScope.OWN, () -> fulfillment.listTasks(customer, new FulfillmentTaskQuery(null, null, null, 0, 10))))
                .isInstanceOf(BusinessException.class);
    }

    /** The negative half: a module fulfillment has no business with is genuinely not in this context. */
    @Test
    @DisplayName("a module outside fulfillment's declared dependencies is not in this context")
    void unrelatedModulesAreAbsent() {
        assertThatThrownBy(() -> context.getBean(com.stockflow.reporting.api.ReportingService.class))
                .isInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
    }
}
