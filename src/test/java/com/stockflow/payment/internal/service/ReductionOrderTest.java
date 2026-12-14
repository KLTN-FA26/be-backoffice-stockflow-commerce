package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.api.OrderReductions;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.domain.ReductionPlan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P8 (kltn-docs 15 §4.6 step 19b, BR-37; TT-2): a reduction lowers the remainder of the reduced batch first, then the
 * unpaid installments from the last; never a fee item, never what was paid; what is left over is payable to the
 * customer. Final (GT-43): nothing gives it back.
 */
class ReductionOrderTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID BATCH_1 = UUID.randomUUID();
    private static final UUID BATCH_2 = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-12-10T03:00:00Z");

    private static Installment of(int seq, InstallmentMilestone milestone, UUID batch, long amount) {
        return Installment.open(UUID.randomUUID(), UUID.randomUUID(), ORDER, UUID.randomUUID(), "HD-20261201-000001-1",
                "SO-20261201-000001", seq, "Đợt " + seq, milestone, batch, batch == null ? null : batch == BATCH_1 ? 1 : 2,
                BigDecimal.valueOf(amount), "VND", milestone == InstallmentMilestone.BEFORE_DELIVERY ? null : 10);
    }

    /** Batch 1's installment after delivery split 600 / 400 by a delivery with exceptions. */
    private static Installment[] split(long amount, long share) {
        Installment original = of(3, InstallmentMilestone.AFTER_DELIVERY, BATCH_1, amount);
        Installment remainder = original.split(BigDecimal.valueOf(share), AT, LocalDate.of(2026, 12, 10),
                "Đợt 3 - phần còn lại").orElseThrow();
        return new Installment[]{original, remainder};
    }

    @Nested
    @DisplayName("the order of what comes off (ReductionPlan)")
    class Plan {

        @Test
        @DisplayName("the batch's remainder first, then from the last up; what was paid stays")
        void remainderFirstThenFromTheLast() {
            Installment signing = of(1, InstallmentMilestone.ON_SIGNING, null, 300);
            signing.reach(AT, LocalDate.of(2026, 12, 1));
            signing.pay(BigDecimal.valueOf(300), AT);
            Installment before = of(2, InstallmentMilestone.BEFORE_DELIVERY, BATCH_2, 500);
            Installment[] pair = split(1000, 600);
            Installment last = of(4, InstallmentMilestone.AFTER_DELIVERY, BATCH_2, 200);
            ReductionPlan.Result plan = ReductionPlan.of(List.of(signing, before, pair[0], pair[1], last),
                    Set.of(BATCH_1), BigDecimal.valueOf(1000));
            assertThat(plan.cuts()).extracting(ReductionPlan.Cut::installmentId, ReductionPlan.Cut::amount)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple(pair[1].id(), BigDecimal.valueOf(400)),
                            org.assertj.core.groups.Tuple.tuple(last.id(), BigDecimal.valueOf(200)),
                            org.assertj.core.groups.Tuple.tuple(pair[0].id(), BigDecimal.valueOf(400)));
            assertThat(plan.excess()).isEqualByComparingTo("0");
        }

        @Test
        @DisplayName("no remainder: the installments tied to the batch first")
        void batchFirst() {
            Installment tied = of(2, InstallmentMilestone.AFTER_DELIVERY, BATCH_1, 500);
            Installment last = of(3, InstallmentMilestone.AFTER_DELIVERY, BATCH_2, 500);
            ReductionPlan.Result plan = ReductionPlan.of(List.of(tied, last), Set.of(BATCH_1), BigDecimal.valueOf(300));
            assertThat(plan.cuts()).singleElement().satisfies(cut -> {
                assertThat(cut.installmentId()).isEqualTo(tied.id());
                assertThat(cut.amount()).isEqualByComparingTo("300");
            });
        }

        @Test
        @DisplayName("everything paid: the whole value is payable to the customer; a fee item is never lowered")
        void excess() {
            Installment paid = of(2, InstallmentMilestone.AFTER_DELIVERY, BATCH_1, 500);
            paid.reach(AT, LocalDate.of(2026, 12, 1));
            paid.pay(BigDecimal.valueOf(500), AT);
            Installment fee = Installment.openFailedTripFee(paid, 21, "Phí giao lại hàng", BigDecimal.valueOf(100),
                    AT, LocalDate.of(2026, 12, 1));
            ReductionPlan.Result plan = ReductionPlan.of(List.of(paid, fee), Set.of(BATCH_1), BigDecimal.valueOf(240));
            assertThat(plan.cuts()).isEmpty();
            assertThat(plan.excess()).isEqualByComparingTo("240");
        }

        @Test
        @DisplayName("a remainder reduced to nothing is CANCELLED; paid in part and reduced to it, PAID")
        void statuses() {
            Installment[] pair = split(1000, 600);
            pair[1].reduce(BigDecimal.valueOf(400), AT);
            assertThat(pair[1].status()).isEqualTo(InstallmentStatus.CANCELLED);
            Installment part = of(4, InstallmentMilestone.AFTER_DELIVERY, BATCH_2, 500);
            part.pay(BigDecimal.valueOf(200), AT);
            part.reduce(BigDecimal.valueOf(300), AT);
            assertThat(part.status()).isEqualTo(InstallmentStatus.PAID);
        }
    }

    @Nested
    @DisplayName("ReductionMoneyService")
    class Money {

        private final InstallmentBook installments = mock(InstallmentBook.class);
        private final CustomerMoneyBook money = mock(CustomerMoneyBook.class);
        private final InstallmentOrders orders = mock(InstallmentOrders.class);
        private final ReductionMoneyService service = new ReductionMoneyService(installments, money, orders);

        @Test
        @DisplayName("settled once: the cuts written with their reduction, the excess a REDUCTION payable")
        void settle() {
            Installment paid = of(2, InstallmentMilestone.AFTER_DELIVERY, BATCH_1, 500);
            paid.pay(BigDecimal.valueOf(400), AT);
            when(installments.lockOfOrder(ORDER)).thenReturn(List.of(paid));
            UUID reduction = UUID.randomUUID();

            service.settle(new OrderReductions.SettleReductionCommand(ORDER, reduction, Set.of(BATCH_1),
                    BigDecimal.valueOf(300), UUID.randomUUID(), AT));

            verify(money).insertReduction(reduction, paid.id(), BigDecimal.valueOf(100));
            ArgumentCaptor<CustomerPayable> payable = ArgumentCaptor.forClass(CustomerPayable.class);
            verify(money).insert(payable.capture());
            assertThat(payable.getValue().amount()).isEqualByComparingTo("200");
            assertThat(payable.getValue().reductionId()).isEqualTo(reduction);
            assertThat(paid.status()).isEqualTo(InstallmentStatus.PAID);
        }

        @Test
        @DisplayName("a replay settles nothing more")
        void replay() {
            Installment open = of(2, InstallmentMilestone.AFTER_DELIVERY, BATCH_1, 500);
            when(installments.lockOfOrder(ORDER)).thenReturn(List.of(open));
            UUID reduction = UUID.randomUUID();
            when(money.reductionSettled(reduction)).thenReturn(true);

            service.settle(new OrderReductions.SettleReductionCommand(ORDER, reduction, Set.of(BATCH_1),
                    BigDecimal.valueOf(300), UUID.randomUUID(), AT));

            verify(money, never()).insertReduction(any(), any(), any());
            assertThat(open.reducedAmount()).isEqualByComparingTo("0");
        }
    }
}
