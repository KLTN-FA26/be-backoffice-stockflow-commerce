package com.stockflow.notification;

import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.NotificationService;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Boots <b>only</b> the notification module and the modules it declares in {@code package-info.java} (nothing).
 *
 * <p>The point is the boundary: if notification gains a dependency its {@code package-info.java} does not declare, this
 * context cannot start and the build says so, instead of an import nobody noticed in review. Fix the declaration
 * or the code; do not widen this test.</p>
 */
@ApplicationModuleTest(mode = ApplicationModuleTest.BootstrapMode.DIRECT_DEPENDENCIES)
@ActiveProfiles("test")
@Import(PostgresContainer.class)
class NotificationModuleTest {

    @Autowired NotificationService notification;
    @Autowired ApplicationContext context;
    /**
     * Notification's own interface, implemented by the customer module (dependency inversion: customer depends on
     * notification). Customer is not in this context, so its implementation is stood in for, as payment's module
     * test does for InstallmentOrders. Not a widening: no other module is booted.
     */
    @MockitoBean CustomerDirectory customerDirectory;
    @MockitoBean com.stockflow.notification.api.ProductionOrderDirectory productionOrderDirectory;
    /** Implemented by order (sales-owner plan): who on Sales' side hears about a customer. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.SalesAudiences salesAudiencesMock;
    /** Implemented by order (quote rework B4.3): an order's number for the Sales notices. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.stockflow.notification.api.SalesOrderDirectory salesOrderDirectoryMock;
    // WF-05 E5: the e-invoice mail reads the invoice through this port, implemented by invoicing (not booted here).
    @MockitoBean com.stockflow.notification.api.EInvoiceDirectory einvoiceDirectory;

    @Test
    @DisplayName("notification starts and answers through its api with the other modules absent")
    void bootsInIsolation() {
        assertThat(notification.productionOrderDeliveries(UUID.randomUUID(), 0, 10).items()).isEmpty();
    }

    /** The negative half: a module notification has no business with is genuinely not in this context. */
    @Test
    @DisplayName("a module outside notification's declared dependencies is not in this context")
    void unrelatedModulesAreAbsent() {
        assertThatThrownBy(() -> context.getBean(com.stockflow.order.api.OrderService.class))
                .isInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
    }
}
