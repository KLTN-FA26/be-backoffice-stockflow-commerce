package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.domain.TransferReference;
import com.stockflow.payment.internal.repository.InstallmentSearch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P8 (kltn-docs 15 §4.1 step 2a, BR-34, BR-38; TT-6, TT-9, TT-10, TT-20, TT-21): an installment after delivery tied to a
 * batch delivered with exceptions is split by value - the original keeps the share of the cartons received, rounded
 * down, due from the delivery; the remainder the rest, not due until the batch is delivered in full - and what was paid
 * early belongs to the original first. A correction moves the share; a decision to keep the goods for the customer
 * makes the batch's installments due from the decision day.
 */
class InstallmentSplitTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID BATCH = UUID.randomUUID();
    private static final Instant DELIVERED = Instant.parse("2026-12-02T03:00:00Z");
    private static final Instant MADE_UP = Instant.parse("2026-12-20T03:00:00Z");

    private final InstallmentBook book = mock(InstallmentBook.class);
    private final InstallmentOrders orders = mock(InstallmentOrders.class);
    private final InstallmentService service = new InstallmentService(book, mock(InstallmentSearch.class), orders,
            new CompanyBankProperties("Bank", "0001", "StockFlow"),
            Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));
    private final List<Installment> rows = new ArrayList<>();

    private static Installment afterDelivery(int seq, long amount) {
        return Installment.open(UUID.randomUUID(), UUID.randomUUID(), ORDER, UUID.randomUUID(), "HD-20261201-000001-1",
                "SO-20261201-000001", seq, "Đợt " + seq, InstallmentMilestone.AFTER_DELIVERY, BATCH, 1,
                BigDecimal.valueOf(amount), "VND", 10);
    }

    private void book(Installment... installments) {
        rows.addAll(List.of(installments));
        when(book.lockOfOrder(ORDER)).thenAnswer(call -> List.copyOf(rows));
        when(book.ofOrder(ORDER)).thenAnswer(call -> List.copyOf(rows));
        when(book.save(any())).thenAnswer(call -> {
            Installment saved = call.getArgument(0);
            if (rows.stream().noneMatch(r -> r.id().equals(saved.id()))) {
                rows.add(saved);
            }
            return saved;
        });
    }

    private void received(long carried, long received) {
        when(orders.batchReceipts(ORDER)).thenReturn(Map.of(BATCH, new InstallmentOrders.BatchReceipt(BATCH,
                BigDecimal.valueOf(carried), BigDecimal.valueOf(received), DELIVERED)));
    }

    private Installment remainder() {
        return rows.stream().filter(Installment::isRemainder).findFirst().orElseThrow();
    }

    @Nested
    @DisplayName("the split (BR-38, TT-10)")
    class Split {

        @Test
        @DisplayName("the original keeps the share received, rounded down, due from the delivery; the remainder the "
                + "rest, the odd dong with it, not due")
        void byValue() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(3_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());

            service.deliveredWithExceptions(ORDER, false);

            assertThat(original.amount()).as("1,000,000 x 2/3, rounded down").isEqualByComparingTo("666666");
            assertThat(original.splitRole()).isEqualTo(Installment.SplitRole.ORIGINAL);
            assertThat(original.status()).isEqualTo(InstallmentStatus.DUE);
            assertThat(original.dueDate()).as("the delivery day + 10").isEqualTo(LocalDate.of(2026, 12, 12));
            Installment rest = remainder();
            assertThat(rest.amount()).as("the rest, the odd dong with it").isEqualByComparingTo("333334");
            assertThat(rest.status()).isEqualTo(InstallmentStatus.NOT_DUE);
            assertThat(rest.dueDate()).as("no due day until the make-up").isNull();
            assertThat(rest.seq()).isEqualTo(42);
            assertThat(rest.parentInstallmentId()).isEqualTo(original.id());
            assertThat(rest.contractInstallmentId()).as("a remainder names no plan row").isNull();
            assertThat(rest.name()).isEqualTo("Đợt 2 - phần còn lại");
            assertThat(rest.transferReference()).isEqualTo("HD-20261201-000001-1 DOT2CL");
            assertThat(original.amount().add(rest.amount())).isEqualByComparingTo("1000000");
        }

        @Test
        @DisplayName("paid early above the share: the original keeps what was paid (PAID), the remainder only the unpaid")
        void prepaidFirstToTheOriginal() {
            Installment original = afterDelivery(2, 1_000_000);
            original.pay(BigDecimal.valueOf(800_000), Instant.parse("2026-11-20T03:00:00Z"));
            book(original);
            received(3_000_000, 1_500_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());

            service.deliveredWithExceptions(ORDER, false);

            assertThat(original.amount()).isEqualByComparingTo("800000");
            assertThat(original.status()).isEqualTo(InstallmentStatus.PAID);
            assertThat(remainder().amount()).as("the 200,000 unpaid waits for the make-up").isEqualByComparingTo(
                    "200000");
        }

        @Test
        @DisplayName("paid in full early: nothing to split, the installment is only reached")
        void paidInFull() {
            Installment original = afterDelivery(2, 1_000_000);
            original.pay(BigDecimal.valueOf(1_000_000), Instant.parse("2026-11-20T03:00:00Z"));
            book(original);
            received(3_000_000, 1_500_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());

            service.deliveredWithExceptions(ORDER, false);

            assertThat(original.splitRole()).isNull();
            assertThat(original.reached()).isTrue();
            assertThat(rows).hasSize(1);
        }

        @Test
        @DisplayName("nothing received, nothing paid: it waits whole for the batch")
        void nothingReceived() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(3_000_000, 0);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());

            service.deliveredWithExceptions(ORDER, false);

            assertThat(original.splitRole()).isNull();
            assertThat(original.status()).isEqualTo(InstallmentStatus.NOT_DUE);
        }

        @Test
        @DisplayName("heard again: nothing more is split")
        void idempotent() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(3_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());

            service.deliveredWithExceptions(ORDER, false);
            service.deliveredWithExceptions(ORDER, false);

            assertThat(rows).hasSize(2);
            assertThat(original.amount()).isEqualByComparingTo("666666");
        }

        @Test
        @DisplayName("the make-up delivered: the remainder is due from that day, the original keeps its own (TT-21)")
        void remainderFallsDueWithTheMakeUp() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(3_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.deliveredWithExceptions(ORDER, false);

            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of(BATCH, MADE_UP));
            service.delivered(ORDER, MADE_UP, false);

            assertThat(remainder().status()).isEqualTo(InstallmentStatus.DUE);
            assertThat(remainder().dueDate()).isEqualTo(LocalDate.of(2026, 12, 30));
            assertThat(original.dueDate()).as("never moved to the make-up's day").isEqualTo(LocalDate.of(2026, 12, 12));
        }

        @Test
        @DisplayName("a batch already delivered in full when heard is not split: it falls due whole")
        void alreadySettled() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(3_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of(BATCH, MADE_UP));
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());

            service.deliveredWithExceptions(ORDER, false);

            assertThat(original.splitRole()).isNull();
            assertThat(original.status()).isEqualTo(InstallmentStatus.DUE);
            assertThat(original.dueDate()).isEqualTo(LocalDate.of(2026, 12, 30));
        }

        @Test
        @DisplayName("a share is rounded down to the dong")
        void roundsDown() {
            assertThat(InstallmentService.share(BigDecimal.valueOf(100), new InstallmentOrders.BatchReceipt(BATCH,
                    BigDecimal.valueOf(3), BigDecimal.valueOf(2), DELIVERED))).isEqualByComparingTo("66");
            assertThat(InstallmentService.share(BigDecimal.valueOf(100), new InstallmentOrders.BatchReceipt(BATCH,
                    BigDecimal.ZERO, BigDecimal.ZERO, DELIVERED))).isEqualByComparingTo("0");
        }

        @Test
        @DisplayName("a long name keeps the 100 characters a name has")
        void longName() {
            assertThat(InstallmentService.remainderName("x".repeat(100))).hasSize(100).endsWith("phần còn lại");
        }

        @Test
        @DisplayName("the bank feed reads DOT2CL as the remainder of installment 2")
        void transferReference() {
            assertThat(TransferReference.read("CK HD-20261201-000001-1 DOT2CL thanh toan"))
                    .containsExactly(new TransferReference(List.of("HD-20261201-000001-1"), 42));
            assertThat(TransferReference.read("HD-20261201-000001-1 DOT2"))
                    .containsExactly(new TransferReference(List.of("HD-20261201-000001-1"), 2));
        }
    }

    @Nested
    @DisplayName("a correction (TT-9, TT-20)")
    class Correction {

        @Test
        @DisplayName("more received while something is still missing: the share moves to the original")
        void moreReceived() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(4_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.deliveredWithExceptions(ORDER, false);
            assertThat(original.amount()).isEqualByComparingTo("500000");

            received(4_000_000, 3_000_000);
            service.deliveredWithExceptions(ORDER, true);

            assertThat(original.amount()).isEqualByComparingTo("750000");
            assertThat(remainder().amount()).isEqualByComparingTo("250000");
            assertThat(original.dueDate()).isEqualTo(LocalDate.of(2026, 12, 12));
        }

        @Test
        @DisplayName("fewer received: the share moves to the remainder, never below what the original was paid")
        void fewerReceived() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(4_000_000, 3_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.deliveredWithExceptions(ORDER, false);
            original.pay(BigDecimal.valueOf(600_000), Instant.parse("2026-12-03T03:00:00Z"));

            received(4_000_000, 1_000_000);
            service.deliveredWithExceptions(ORDER, true);

            assertThat(original.amount()).as("250,000 is the share, 600,000 was paid").isEqualByComparingTo("600000");
            assertThat(original.status()).isEqualTo(InstallmentStatus.PAID);
            assertThat(remainder().amount()).isEqualByComparingTo("400000");
        }

        @Test
        @DisplayName("everything received after all: the remainder is due at once by the first delivery's day")
        void nothingMissing() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(4_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.deliveredWithExceptions(ORDER, false);

            received(4_000_000, 4_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of(BATCH, DELIVERED));
            service.deliveredWithExceptions(ORDER, true);

            assertThat(remainder().status()).isEqualTo(InstallmentStatus.DUE);
            assertThat(remainder().dueDate()).isEqualTo(LocalDate.of(2026, 12, 12));
            assertThat(original.amount()).as("the money stays where it was split").isEqualByComparingTo("500000");
        }

        @Test
        @DisplayName("corrected to a failure: the original is not due until the goods are delivered again")
        void toAFailure() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(4_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.deliveredWithExceptions(ORDER, false);

            when(orders.batchReceipts(ORDER)).thenReturn(Map.of());
            service.deliveredWithExceptions(ORDER, true);

            assertThat(original.status()).isEqualTo(InstallmentStatus.NOT_DUE);
            assertThat(original.dueDate()).isNull();
        }

        @Test
        @DisplayName("a correction of another shipment does not take an original's milestone back")
        void otherCorrections() {
            Installment original = afterDelivery(2, 1_000_000);
            book(original);
            received(4_000_000, 2_000_000);
            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of());
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.deliveredWithExceptions(ORDER, false);

            service.deliveryCorrected(ORDER);

            assertThat(original.status()).isEqualTo(InstallmentStatus.DUE);
        }
    }

    @Nested
    @DisplayName("goods kept for the customer (BR-34, TT-6)")
    class HeldForCustomer {

        @Test
        @DisplayName("the batch's installment after delivery is due from the decision day, and stays so")
        void dueFromTheDecision() {
            Installment ofBatch = afterDelivery(2, 1_000_000);
            Installment other = Installment.open(UUID.randomUUID(), UUID.randomUUID(), ORDER, UUID.randomUUID(),
                    "HD-20261201-000001-1", "SO-20261201-000001", 3, "Đợt 3", InstallmentMilestone.AFTER_DELIVERY,
                    UUID.randomUUID(), 2, BigDecimal.valueOf(500_000), "VND", 10);
            book(ofBatch, other);
            Instant decided = Instant.parse("2026-12-05T03:00:00Z");

            service.heldForCustomer(ORDER, BATCH, decided, LocalDate.of(2026, 12, 5));

            assertThat(ofBatch.status()).isEqualTo(InstallmentStatus.DUE);
            assertThat(ofBatch.dueBasis()).isEqualTo(Installment.DueBasis.HOLD_FOR_CUSTOMER);
            assertThat(ofBatch.dueDate()).isEqualTo(LocalDate.of(2026, 12, 15));
            assertThat(other.status()).as("another batch's").isEqualTo(InstallmentStatus.NOT_DUE);

            when(orders.batchesDeliveredAt(ORDER)).thenReturn(Map.of(BATCH, MADE_UP));
            when(orders.deliveredInFullAt(ORDER)).thenReturn(Optional.empty());
            service.delivered(ORDER, MADE_UP, false);
            assertThat(ofBatch.dueDate()).as("the redelivery does not move it").isEqualTo(LocalDate.of(2026, 12, 15));
        }
    }
}
