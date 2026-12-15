package com.stockflow.procurement;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.test.context.ActiveProfiles;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Boots <b>only</b> the procurement module and the modules it declares in {@code package-info.java} (product, inventory, warehouse, notification, identity; order for receiving against production orders, 4A-5; fulfillment and order for return receipts, 4D-2; customer for the return voucher's customer name).
 *
 * <p>The point is the boundary: if procurement gains a dependency its {@code package-info.java} does not declare, this
 * context cannot start and the build says so, instead of an import nobody noticed in review. Fix the declaration
 * or the code; do not widen this test.</p>
 */
@ApplicationModuleTest(mode = ApplicationModuleTest.BootstrapMode.DIRECT_DEPENDENCIES)
@ActiveProfiles("test")
@Import(PostgresContainer.class)
class ProcurementModuleTest {

    @Autowired GoodsReceipts receipts;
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
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.product.api.CustomerSkus customerSkusMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.product.api.ProductService productServiceMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.product.api.ProductPublication productPublicationMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.NotificationService notificationServiceMock;
    // order's SalesFollowUpService posts inbox notices (WF-02 A10)
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.Inbox inboxMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.identity.api.PortalAccountService portalAccountServiceMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.identity.api.IdentityService identityServiceMock;
    /** Notification (booted here) asks customer for addresses through this; customer is not booted (SCRUM-352). */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.CustomerDirectory customerDirectory;
    // Order is booted for its production orders (4A-5); what order itself depends on is not: explicit ports only, the
    // slice must not boot more.
    // customer is booted (the return voucher names the customer, business documents): its api is the real one.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.catalog.api.CatalogService catalogServiceMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.DesignService designServiceMock;
    // order draws quotes from design quote requests (FE request, decision 2); design is not booted here.
    @org.springframework.test.context.bean.override.mockito.MockitoBean com.stockflow.design.api.QuoteRequests quoteRequestsMock;
    // QuoteService reads the designs of a quote's project (flow audit 2026-12-03 §2); design is not booted here.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.CustomerDesigns customerDesignsMock;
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
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.PaymentService paymentServiceMock;
    // Redelivery spec PR 2: order opens the redelivery fee item through payment :: api (OrderServiceImpl setter).
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.RedeliveryFees redeliveryFeesMock;
    /** P8 (15 BR-37): a reduction Sales carry out settles its money through payment :: api, in its transaction. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.OrderReductions orderReductionsMock;
    /** The contract liquidation reads payment's books for the order's papers (business documents). */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.ContractLedger contractLedgerMock;
    /** Role screens wave 2 (BS1): order's delivery schedule asks payment which installments hold a batch back. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.HandoverBlocks handoverBlocksMock;
    /** Role screens wave 2 (AC3): an address change after signing opens its surcharge's fee item in payment. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.AddressChangeFees addressChangeFeesMock;
    /** Order's port for the customer's word in their conversation (a delivery window moved on it), chat's to answer. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.order.api.ConsentMessages consentMessagesMock;
    /** Order completion asks invoicing whether every delivery is invoiced (WF-05 condition 5); invoicing is not loaded here. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.order.api.DeliveryInvoices deliveryInvoicesMock;

    @Test
    @DisplayName("procurement starts and answers through its goods receipts with the other modules absent")
    void bootsInIsolation() {
        assertThatThrownBy(() -> receipts.get(UUID.randomUUID())).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.GOODS_RECEIPT_NOT_FOUND);
    }

    /**
     * The negative half: a module procurement has no business with is genuinely not in this context. (Order is one of
     * its dependencies since 4A-5 and fulfillment since 4D-2, for the cartons a shipment carried; reporting, which
     * depends on both, is not.)
     */
    @Test
    @DisplayName("a module outside procurement's declared dependencies is not in this context")
    void unrelatedModulesAreAbsent() {
        assertThatThrownBy(() -> context.getBean(com.stockflow.reporting.api.ReportingService.class))
                .isInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
        assertThat(context.getBean(com.stockflow.order.api.ProductionOrderReceiving.class)).isNotNull();
    }
}
