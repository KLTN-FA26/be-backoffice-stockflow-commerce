package com.stockflow.payment.internal.controller;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerSearch;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.payment.api.BatchDeliveries;
import com.stockflow.payment.internal.controller.dto.InstallmentResponse;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.service.InstallmentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * HOP-DONG-API-2 §C6 BS3: the installment lists carry the batch each installment is tied to and when it was delivered
 * in full - asked of the order module once per page, for every batch of the page together, never once per row.
 */
class InstallmentBatchDeliveriesTest {

    private static final UUID BATCH_1 = UUID.randomUUID();
    private static final UUID BATCH_2 = UUID.randomUUID();
    private static final Instant DELIVERED = Instant.parse("2026-12-02T08:00:00Z");

    private final InstallmentService installments = mock(InstallmentService.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final BatchDeliveries deliveries = mock(BatchDeliveries.class);
    private final InstallmentController controller = new InstallmentController(installments, customers,
            mock(CustomerSearch.class), mock(SalesReach.class), deliveries,
            mock(com.stockflow.payment.internal.service.RefundService.class),
            mock(com.stockflow.payment.internal.service.HandoverGrantService.class));
    private final CurrentUser accountant = new CurrentUser(UUID.randomUUID(), "accountant", Set.of(Role.ACCOUNTANT),
            Set.of(), DataScope.ALL, Set.of(), Set.of());

    private static Installment of(int seq, InstallmentMilestone milestone, UUID batch) {
        return Installment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "HD-1",
                "SO-1", seq, "Part " + seq, milestone, batch, batch == null ? null : seq, BigDecimal.TEN, "VND",
                milestone == InstallmentMilestone.BEFORE_DELIVERY ? null : 10);
    }

    @Test
    @DisplayName("a page of installments: one BatchDeliveries call for its batches; each row its batch and delivery")
    @SuppressWarnings("unchecked")
    void oneCallPerPage() {
        List<Installment> page = List.of(of(1, InstallmentMilestone.AFTER_DELIVERY, BATCH_1),
                of(2, InstallmentMilestone.BEFORE_DELIVERY, BATCH_2), of(3, InstallmentMilestone.AFTER_DELIVERY, BATCH_1),
                of(4, InstallmentMilestone.ON_SIGNING, null));
        when(installments.today()).thenReturn(LocalDate.of(2026, 12, 3));
        when(installments.installments(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), any())).thenReturn(PageResponse.of(page, 0, 20, 4));
        when(customers.labels(any())).thenReturn(Map.of());
        when(deliveries.of(any())).thenReturn(Map.of(BATCH_1, new BatchDeliveries.BatchDelivery(DELIVERED, false),
                BATCH_2, new BatchDeliveries.BatchDelivery(null, true)));

        List<InstallmentResponse> rows = controller.list(null, null, null, null, InstallmentMilestone.AFTER_DELIVERY,
                null, null, null, null, null, false, 0, 20, null, accountant).data().items();

        ArgumentCaptor<Collection<UUID>> asked = ArgumentCaptor.forClass(Collection.class);
        verify(deliveries, times(1)).of(asked.capture());
        assertThat(asked.getValue()).containsExactlyInAnyOrder(BATCH_1, BATCH_2);
        assertThat(rows).extracting(InstallmentResponse::deliveryBatchId)
                .containsExactly(BATCH_1, BATCH_2, BATCH_1, null);
        assertThat(rows).extracting(InstallmentResponse::deliveryBatchDeliveredAt)
                .containsExactly(DELIVERED, null, DELIVERED, null);
        assertThat(rows).extracting(InstallmentResponse::deliveryBatchClosed).as("batch 2 closed, never delivered: "
                + "\"đã đóng\", not \"chưa giao\"").containsExactly(false, true, false, null);
    }

    @Test
    @DisplayName("BE-2 review m3: \"delivered, not collected\" (AFTER_DELIVERY and owing) leaves out the installments "
            + "of a batch closed with nothing delivered, as the order module picks them from the list's own batches; "
            + "other lists leave out nothing")
    @SuppressWarnings("unchecked")
    void deliveredNotCollectedLeavesOutClosedUndeliveredBatches() {
        when(installments.today()).thenReturn(LocalDate.of(2026, 12, 3));
        when(installments.installments(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), any())).thenReturn(PageResponse.of(List.of(), 0, 20, 0));
        when(deliveries.closedUndelivered(any())).thenReturn(Set.of(BATCH_2));

        controller.list(null, null, null, null, InstallmentMilestone.AFTER_DELIVERY, null, null, null, true, null,
                false, 0, 20, null, accountant);

        ArgumentCaptor<java.util.function.UnaryOperator<Set<UUID>>> leaveOut =
                ArgumentCaptor.forClass(java.util.function.UnaryOperator.class);
        verify(installments).installments(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), leaveOut.capture(), anyInt(), anyInt(), any());
        assertThat(leaveOut.getValue()).as("the preset picks what to leave out").isNotNull();
        assertThat(leaveOut.getValue().apply(Set.of(BATCH_1, BATCH_2))).as("the order module's closed, never "
                + "delivered").containsExactly(BATCH_2);
        verify(deliveries).closedUndelivered(Set.of(BATCH_1, BATCH_2));

        org.mockito.Mockito.clearInvocations(installments, deliveries);
        controller.list(null, null, null, null, InstallmentMilestone.AFTER_DELIVERY, null, null, null, null, null,
                false, 0, 20, null, accountant);
        verify(installments).installments(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), isNull(), anyInt(), anyInt(), any());
        verify(deliveries, never()).closedUndelivered(any());
    }

    @Test
    @DisplayName("a page with no installment tied to a batch asks nothing")
    void noBatchNoCall() {
        when(installments.today()).thenReturn(LocalDate.of(2026, 12, 3));
        when(installments.installments(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                isNull(), isNull(), anyInt(), anyInt(), any())).thenReturn(PageResponse.of(
                List.of(of(1, InstallmentMilestone.ON_SIGNING, null)), 0, 20, 1));
        when(customers.labels(any())).thenReturn(Map.of());

        controller.list(null, null, null, null, null, null, null, null, null, null, false, 0, 20, null, accountant);

        verify(deliveries, never()).of(any());
    }
}
