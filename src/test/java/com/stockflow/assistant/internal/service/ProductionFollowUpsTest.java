package com.stockflow.assistant.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.ProductionOrderQueries;
import com.stockflow.order.api.ProductionOrderQueries.FollowUpReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The Production Coordinator's follow-ups and the draft to the producer (contract 3.3). */
class ProductionFollowUpsTest {

    private static final Instant NOW = Instant.parse("2026-11-27T02:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 27);
    private static final UUID PO = UUID.randomUUID();
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final String CUSTOMER_NAME = "Công ty Bao Bì Khách";

    private final ProductionOrderQueries queries = mock(ProductionOrderQueries.class);
    private final CustomerService customers = mock(CustomerService.class);

    private static CurrentUser user(String... resources) {
        Set<PermissionCode> permissions = new java.util.HashSet<>();
        for (String resource : resources) {
            permissions.add(PermissionCode.of(resource, Action.READ));
        }
        return new CurrentUser(UUID.randomUUID(), "u", Set.of(Role.SYSTEM_ADMIN), permissions, DataScope.ALL,
                Set.of(), Set.of());
    }

    private static ProductionOrderQueries.FollowUp followUp(String status, FollowUpReason reason) {
        ProductionOrderQueries.ProductionOrderRow row = new ProductionOrderQueries.ProductionOrderRow(PO,
                "PRD-20261110-0001", status, UUID.randomUUID(), "SO-20261101-000042", 2, "Xưởng in Việt", 10, "HCM",
                TODAY.minusDays(2), TODAY.plusDays(1), NOW, null, false, 0, null,
                List.of(new ProductionOrderQueries.Line("CUP-12OZ-KH", 40, 50, 15)));
        return new ProductionOrderQueries.FollowUp(row, CUSTOMER, TODAY.minusDays(2), TODAY.plusDays(3), reason,
                reason == FollowUpReason.LATE ? 2 : null);
    }

    private ProductionFollowUps followUps() {
        return new ProductionFollowUps(queries, customers, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("the list asks for late, at risk and due within 3 days, and names order and customer only to who "
            + "may read orders")
    void listNamesOrdersOnlyForWhoMayReadThem() {
        when(queries.followUps(eq(TODAY), eq(3), eq(null), anyInt())).thenReturn(PageResponse.of(
                List.of(followUp("IN_PRODUCTION", FollowUpReason.LATE)), 0, 50, 1));
        when(customers.labels(anyCollection())).thenReturn(Map.of(CUSTOMER,
                new CustomerLabel(CUSTOMER, CUSTOMER_NAME, "KH01")));

        ProductionFollowUps.FollowUpList sales = followUps().list(user(ToolPermissions.PRODUCTION_ORDERS,
                ToolPermissions.SALES_ORDERS));
        ProductionFollowUps.FollowUpList coordinator = followUps().list(user(ToolPermissions.PRODUCTION_ORDERS));

        ProductionFollowUps.Item item = sales.items().getFirst();
        assertThat(item.priority()).isEqualTo("HIGH");
        assertThat(item.daysLate()).isEqualTo(2);
        assertThat(item.href()).isEqualTo("/admin/production-orders/" + PO);
        assertThat(item.affects()).singleElement().satisfies(affected -> {
            assertThat(affected.orderNumber()).isEqualTo("SO-20261101-000042");
            assertThat(affected.customerName()).isEqualTo(CUSTOMER_NAME);
            assertThat(affected.batchSeq()).isEqualTo(2);
        });
        assertThat(coordinator.items().getFirst().affects().getFirst().orderNumber()).isNull();
        assertThat(coordinator.items().getFirst().affects().getFirst().customerName()).isNull();
        assertThat(coordinator.total()).isEqualTo(1);
        assertThat(coordinator.truncated()).isFalse();
    }

}
