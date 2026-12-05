package com.stockflow.payment.internal.service;

import com.stockflow.contracts.InstallmentDue;
import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.payment.api.InstallmentOrder;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InstallmentFeeNoticeTest {
    @Test
    void everyFeeHasThreeDaysAndTheSameCardAndNotificationEvents() {
        Instant at = Instant.parse("2026-12-05T03:00:00Z");
        LocalDate day = LocalDate.of(2026, 12, 5);
        Installment plan = Installment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "HD-TEST", "SO-TEST", 1, "On signing", InstallmentMilestone.ON_SIGNING,
                null, null, BigDecimal.TEN, "VND", 3);
        List<Installment> fees = List.of(
                Installment.openFee(plan, 21, "Cancellation fee", BigDecimal.TEN, at, day),
                Installment.openFailedTripFee(plan, 22, "Trip fee", BigDecimal.TEN, at, day),
                Installment.openAddressChangeFee(plan, 23, "Address fee", BigDecimal.TEN, at, day));
        InstallmentOrders orders = mock(InstallmentOrders.class);
        for (Installment fee : fees) {
            List<Object> published = new ArrayList<>();
            InstallmentDuePublisher.publish(published::add, orders, fee);
            assertThat(fee.dueDays()).isEqualTo(3);
            assertThat(fee.dueDate()).isEqualTo(day.plusDays(3));
            assertThat(published).hasSize(2);
            assertThat(published.getFirst()).isInstanceOf(InstallmentDue.class);
            assertThat(published.getLast()).isInstanceOf(InstallmentReminderDue.class);
            when(orders.find(fee.orderId())).thenReturn(Optional.of(new InstallmentOrder(fee.orderId(), "SO-TEST",
                    fee.customerId(), "ON_HOLD", "VND", false, true)));
            published.clear();
            InstallmentDuePublisher.publish(published::add, orders, fee);
            assertThat(published).isEmpty();
            when(orders.find(fee.orderId())).thenReturn(Optional.empty());
        }
    }
}
