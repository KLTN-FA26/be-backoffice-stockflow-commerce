package com.stockflow.payment.internal.controller;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerSearch;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.payment.api.BatchDeliveries;
import com.stockflow.payment.internal.service.InstallmentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SORT-KH-0303: the one list that keeps its own order when every other list moves to "changed last first" - the
 * customer's installments, which stay by due date, the earliest first. The back-office list asks for no sort and gets
 * the default; this one asks for {@code dueDate,asc}, because what a customer reads there is what to pay next.
 */
class MyInstallmentsSortTest {

    private final InstallmentService installments = mock(InstallmentService.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final InstallmentController controller = new InstallmentController(installments, customers,
            mock(CustomerSearch.class), mock(SalesReach.class), mock(BatchDeliveries.class),
            mock(com.stockflow.payment.internal.service.RefundService.class),
            mock(com.stockflow.payment.internal.service.HandoverGrantService.class));
    private final CurrentUser customer = new CurrentUser(UUID.randomUUID(), "customer", Set.of(Role.CUSTOMER),
            Set.of(), DataScope.OWN, Set.of(), Set.of());

    @Test
    @DisplayName("my installments ask for the earliest due first; the back-office list asks for no sort")
    void myInstallmentsKeepTheirDueDateOrder() {
        UUID customerId = UUID.randomUUID();
        CustomerSummary summary = mock(CustomerSummary.class);
        when(summary.customerId()).thenReturn(customerId);
        when(customers.findByUserId(customer.userId())).thenReturn(Optional.of(summary));
        when(installments.today()).thenReturn(LocalDate.of(2026, 12, 3));
        when(installments.installments(any(UUID.class), any(), any(), any(), any(), any(), any(), anyInt(), anyInt(),
                any())).thenReturn(PageResponse.of(List.of(), 0, 20, 0));

        controller.mine(null, null, 0, 20, customer);

        ArgumentCaptor<String> sort = ArgumentCaptor.forClass(String.class);
        verify(installments).installments(any(UUID.class), any(), any(), any(), any(), any(), any(), anyInt(), anyInt(),
                sort.capture());
        assertThat(sort.getValue()).isEqualTo("dueDate,asc");
    }
}
