package com.stockflow.invoicing;

import com.stockflow.invoicing.internal.service.EInvoiceSettingsService;
import com.stockflow.support.PostgresContainer;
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
 * Boots <b>only</b> the invoicing module and the modules it declares in {@code package-info.java} (order and customer).
 *
 * <p>The point is the boundary: if invoicing gains a dependency its {@code package-info.java} does not declare, this
 * context cannot start and the build says so, instead of an import nobody noticed in review. Fix the declaration
 * or the code; do not widen this test.</p>
 */
@ApplicationModuleTest(mode = ApplicationModuleTest.BootstrapMode.DIRECT_DEPENDENCIES)
@ActiveProfiles("test")
@Import(PostgresContainer.class)
class InvoicingModuleTest {

    @Autowired EInvoiceSettingsService settings;
    @Autowired ApplicationContext context;
    // Dependencies of the bootstrapped dependencies (order, customer), not of this module: explicit ports only, the
    // slice must not boot more.
    // order's quote shipping estimate: its SPI is implemented by fulfillment, which is not booted here.
    @MockitoBean com.stockflow.product.api.PrintConfigs printConfigsMock;
    @MockitoBean com.stockflow.inventory.api.InventoryService inventoryServiceMock;
    @MockitoBean com.stockflow.inventory.api.UomConversionService uomConversionServiceMock;
    @MockitoBean com.stockflow.inventory.api.PackagingSpecResolver packagingSpecResolverMock;
    @MockitoBean com.stockflow.design.api.DesignService designServiceMock;
    // order draws quotes from design quote requests (FE request, decision 2); design is not booted here.
    @MockitoBean com.stockflow.design.api.QuoteRequests quoteRequestsMock;
    // QuoteService reads the designs of a quote's project (flow audit 2026-12-03 §2); design is not booted here.
    @MockitoBean com.stockflow.design.api.CustomerDesigns customerDesignsMock;
    // R5-3: order names each line's design through design :: api, and reads a contract's installment due days
    // through payment :: api; neither module is booted here.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.SkuDesigns skuDesignsMock;
    // ADR-0020: order reads the approved print of a line's design and the print methods a warehouse declares;
    // neither design nor product is booted here.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.design.api.DesignPrints designPrintsMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.product.api.PrintMethods printMethodsMock;
    // ADR-0021: order's margin policy reads the print product type of a SKU's variant; product is not booted here.
    @MockitoBean com.stockflow.product.api.PrintProductTypes printProductTypesMock;
    // B2.2: order marks a pricing request of a revised SKU through the snapshot it revises; design is not booted here.
    @MockitoBean com.stockflow.design.api.DesignRevisions designRevisionsMock;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.CustomerInstallments customerInstallmentsMock;
    /** Order's progress by batch reads the installments before delivery (quote rework B4.2). */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.payment.api.InstallmentsBeforeDelivery installmentsBeforeDeliveryMock;
    @MockitoBean com.stockflow.warehouse.api.WarehouseService warehouseServiceMock;
    // order's WarehouseCapacityService (BE1: the capacity board behind the shipping-warehouse options and production
    // order approval) reads the map's room and the cartons standing in each warehouse.
    @MockitoBean com.stockflow.warehouse.api.WarehouseCapacities warehouseCapacitiesMock;
    @MockitoBean com.stockflow.inventory.api.WarehouseOccupancy warehouseOccupancyMock;
    // order's ProductionOrderService reads the damaged write-offs a replacement production order makes up (SCRUM-839).
    @MockitoBean com.stockflow.inventory.api.DamagedWriteOffs damagedWriteOffsMock;
    // ... and the cartons a make-up's production orders brought that are not put away yet.
    @MockitoBean com.stockflow.inventory.api.ProductionCartons productionCartonsMock;
    // order's ReturnRequestService settles whose a returned carton is when the refund is decided (WF-05 Q-4).
    @MockitoBean com.stockflow.inventory.api.CartonReturns cartonReturnsMock;
    // order's SalesFollowUpService posts inbox notices (WF-02 A10)
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.Inbox inboxMock;
    @MockitoBean com.stockflow.product.api.ProductService productServiceMock;
    @MockitoBean com.stockflow.product.api.CustomerSkus customerSkusMock;
    @MockitoBean com.stockflow.payment.api.PaymentService paymentServiceMock;
    // Redelivery spec PR 2: order opens the redelivery fee item through payment :: api (OrderServiceImpl setter).
    @MockitoBean com.stockflow.payment.api.RedeliveryFees redeliveryFeesMock;
    /** P8 (15 BR-37): a reduction Sales carry out settles its money through payment :: api, in its transaction. */
    @MockitoBean com.stockflow.payment.api.OrderReductions orderReductionsMock;
    // The contract liquidation reads payment's books for the order's papers (business documents).
    @MockitoBean com.stockflow.payment.api.ContractLedger contractLedgerMock;
    // Role screens wave 2: order's delivery schedule asks payment which installments hold a batch back (BS1); payment
    // is not booted here.
    @MockitoBean com.stockflow.payment.api.HandoverBlocks handoverBlocksMock;
    // ... and an address change after signing opens its surcharge's fee item in payment (AC3).
    @MockitoBean com.stockflow.payment.api.AddressChangeFees addressChangeFeesMock;
    @MockitoBean com.stockflow.catalog.api.CatalogService catalogServiceMock;
    @MockitoBean com.stockflow.identity.api.IdentityService identityServiceMock;
    @MockitoBean com.stockflow.identity.api.PortalAccountService portalAccountServiceMock;
    @MockitoBean com.stockflow.notification.api.NotificationService notificationServiceMock;
    // Order's own port for the customer's chat consent, implemented by chat, which is not booted here.
    @MockitoBean com.stockflow.order.api.ConsentMessages consentMessagesMock;

    @Test
    @DisplayName("invoicing starts and reads its settings with the other modules absent")
    void bootsInIsolation() {
        var current = settings.get();
        assertThat(current.provider().provider()).as("the sandbox is the provider in use").isEqualTo("SANDBOX");
        assertThat(current.series()).isNotEmpty();
    }

    /** The negative half: a module invoicing has no business with is genuinely not in this context. */
    @Test
    @DisplayName("a module outside invoicing's declared dependencies is not in this context")
    void unrelatedModulesAreAbsent() {
        assertThatThrownBy(() -> context.getBean(com.stockflow.reporting.api.ReportingService.class))
                .isInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
        assertThatThrownBy(() -> context.getBean(com.stockflow.fulfillment.api.FulfillmentService.class))
                .isInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
    }
}
