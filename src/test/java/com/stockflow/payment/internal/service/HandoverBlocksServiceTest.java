package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.HandoverBlocks;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.repository.InstallmentSearch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * HOP-DONG-API-2 §C6 BS1: what the schedule shows holding each batch's handover back is exactly what the handover
 * checks ({@code dueBeforeHandover}) - the unpaid installments on signing, and those before delivery of that batch or of
 * none - read once for the schedule.
 */
class HandoverBlocksServiceTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID BATCH_1 = UUID.randomUUID();
    private static final UUID BATCH_2 = UUID.randomUUID();
    private static final UUID BATCH_3 = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-12-01T03:00:00Z");

    private final InstallmentBook book = mock(InstallmentBook.class);
    private final com.stockflow.payment.internal.repository.HandoverGrantRepository grants =
            mock(com.stockflow.payment.internal.repository.HandoverGrantRepository.class);
    private final HandoverBlocksService blocks = new HandoverBlocksService(book, grants);
    private final InstallmentService installments = new InstallmentService(book, mock(InstallmentSearch.class),
            mock(InstallmentOrders.class), new CompanyBankProperties("Bank", "0001", "StockFlow"),
            Clock.fixed(AT, ZoneOffset.UTC));

    private static Installment of(int seq, InstallmentMilestone milestone, UUID batch, long amount) {
        return Installment.open(UUID.randomUUID(), UUID.randomUUID(), ORDER, UUID.randomUUID(), "HD-1", "SO-1", seq,
                "Part " + seq, milestone, batch, batch == null ? null : batch == BATCH_1 ? 1 : 2,
                BigDecimal.valueOf(amount), "VND", milestone == InstallmentMilestone.BEFORE_DELIVERY ? null : 3);
    }

    /**
     * A live grant lifts only its batch's own installments before delivery: money on signing still holds the batch back,
     * the other batch is untouched, and the unpaid installments stay unpaid and overdue.
     */
    @Test
    void oneGrantLiftsOnlyItsBatchsOwnInstallmentsAndPreservesUnpaidEvidence() {
        var signing = of(1, InstallmentMilestone.ON_SIGNING, null, 300);
        signing.reach(AT, LocalDate.of(2026, 12, 1));
        var first = of(2, InstallmentMilestone.BEFORE_DELIVERY, BATCH_1, 400);
        var second = of(3, InstallmentMilestone.BEFORE_DELIVERY, BATCH_2, 500);
        when(book.ofOrder(ORDER)).thenReturn(List.of(signing, first, second));
        var grant = java.util.UUID.randomUUID();
        when(grants.liveBatches(ORDER)).thenReturn(java.util.Set.of(BATCH_1));
        when(grants.liveGrantIds(ORDER)).thenReturn(java.util.Map.of(BATCH_1, grant));
        installments.handoverGrants(grants);
        var result = blocks.ofOrder(ORDER, List.of(BATCH_1, BATCH_2));
        assertThat(result.get(BATCH_1).amountDue()).as("the signing money still holds it").isEqualByComparingTo("300");
        assertThat(result.get(BATCH_1).handoverGrantId()).isEqualTo(grant);
        assertThat(result.get(BATCH_1).handoverGranted()).isTrue();
        assertThat(result.get(BATCH_1).grantable()).as("held by more than its own money").isFalse();
        assertThat(result.get(BATCH_1).installments()).extracting(HandoverBlocks.BlockingInstallment::seq)
                .containsExactly(1, 2);
        assertThat(result.get(BATCH_2).amountDue()).isEqualByComparingTo("800");
        assertThat(result.get(BATCH_2).handoverGrantId()).isNull();
        assertThat(result.get(BATCH_2).grantable()).isFalse();
        assertThat(installments.dueBeforeHandover(ORDER, BATCH_1)).isEqualByComparingTo("300");
        assertThat(installments.dueBeforeHandover(ORDER, BATCH_2)).isEqualByComparingTo("800");
        assertThat(signing.overdue(LocalDate.of(2026, 12, 5))).isTrue();
        assertThat(signing.outstanding()).isEqualByComparingTo("300");
        assertThat(first.paidAmount()).isZero();
    }

    /** With the signing money paid, a batch held only by its own money is grantable, and its grant opens it. */
    @Test
    void aBatchHeldOnlyByItsOwnMoneyIsGrantableAndItsGrantOpensIt() {
        var signing = of(1, InstallmentMilestone.ON_SIGNING, null, 300);
        signing.reach(AT, LocalDate.of(2026, 12, 1));
        signing.pay(BigDecimal.valueOf(300), AT);
        var first = of(2, InstallmentMilestone.BEFORE_DELIVERY, BATCH_1, 400);
        var untied = of(3, InstallmentMilestone.BEFORE_DELIVERY, null, 50);
        var second = of(4, InstallmentMilestone.BEFORE_DELIVERY, BATCH_2, 500);
        when(book.ofOrder(ORDER)).thenReturn(List.of(signing, first, second));
        installments.handoverGrants(grants);
        assertThat(blocks.ofOrder(ORDER, List.of(BATCH_1)).get(BATCH_1).grantable()).isTrue();

        var grant = java.util.UUID.randomUUID();
        when(grants.liveBatches(ORDER)).thenReturn(java.util.Set.of(BATCH_1));
        when(grants.liveGrantIds(ORDER)).thenReturn(java.util.Map.of(BATCH_1, grant));
        var granted = blocks.ofOrder(ORDER, List.of(BATCH_1, BATCH_2));
        assertThat(granted.get(BATCH_1).amountDue()).isZero();
        assertThat(granted.get(BATCH_1).installments()).extracting(HandoverBlocks.BlockingInstallment::seq)
                .as("the unpaid installment stays listed").containsExactly(2);
        assertThat(installments.dueBeforeHandover(ORDER, BATCH_1)).isZero();
        assertThat(installments.dueBeforeHandover(ORDER, BATCH_2)).isEqualByComparingTo("500");

        when(book.ofOrder(ORDER)).thenReturn(List.of(signing, first, untied, second));
        var withUntied = blocks.ofOrder(ORDER, List.of(BATCH_1)).get(BATCH_1);
        assertThat(withUntied.amountDue()).as("money before delivery of the whole order is not lifted")
                .isEqualByComparingTo("50");
        assertThat(withUntied.grantable()).isFalse();
        assertThat(installments.dueBeforeHandover(ORDER, BATCH_1)).isEqualByComparingTo("50");
    }

    @Test
    @DisplayName("amountDue equals dueBeforeHandover for every batch; the installments are the unpaid ones behind it")
    void amountDueIsWhatTheHandoverChecks() {
        Installment onSigning = of(1, InstallmentMilestone.ON_SIGNING, null, 300);
        onSigning.reach(AT, LocalDate.of(2026, 12, 1));
        onSigning.pay(BigDecimal.valueOf(100), AT);
        Installment untied = of(2, InstallmentMilestone.BEFORE_DELIVERY, null, 50);
        Installment first = of(3, InstallmentMilestone.BEFORE_DELIVERY, BATCH_1, 400);
        first.pay(BigDecimal.valueOf(400), AT);
        Installment second = of(4, InstallmentMilestone.BEFORE_DELIVERY, BATCH_2, 250);
        Installment after = of(5, InstallmentMilestone.AFTER_DELIVERY, BATCH_1, 900);
        Installment cancelled = of(6, InstallmentMilestone.BEFORE_DELIVERY, BATCH_2, 70);
        cancelled.cancel(AT);
        when(book.ofOrder(ORDER)).thenReturn(List.of(onSigning, untied, first, second, after, cancelled));

        Map<UUID, HandoverBlocks.HandoverBlock> found = blocks.ofOrder(ORDER, List.of(BATCH_1, BATCH_2, BATCH_3));

        assertThat(found).containsOnlyKeys(BATCH_1, BATCH_2, BATCH_3);
        for (UUID batch : List.of(BATCH_1, BATCH_2, BATCH_3)) {
            assertThat(found.get(batch).amountDue()).as("batch %s", batch)
                    .isEqualByComparingTo(installments.dueBeforeHandover(ORDER, batch));
            assertThat(found.get(batch).currency()).isEqualTo("VND");
        }
        assertThat(found.get(BATCH_1).amountDue()).as("200 on signing, 50 untied; its own paid").isEqualByComparingTo("250");
        assertThat(found.get(BATCH_1).installments()).extracting(HandoverBlocks.BlockingInstallment::seq)
                .as("the paid one and the one after delivery hold nothing back").containsExactly(1, 2);
        assertThat(found.get(BATCH_2).installments()).extracting(HandoverBlocks.BlockingInstallment::seq)
                .as("never a cancelled one").containsExactly(1, 2, 4);
        assertThat(found.get(BATCH_2).installments().get(2)).satisfies(i -> {
            assertThat(i.installmentId()).isEqualTo(second.id());
            assertThat(i.milestone()).isEqualTo("BEFORE_DELIVERY");
            assertThat(i.deliveryBatchId()).isEqualTo(BATCH_2);
            assertThat(i.outstanding()).isEqualByComparingTo("250");
            assertThat(i.dueDate()).isNull();
            assertThat(i.status()).isEqualTo("NOT_DUE");
        });
        assertThat(found.get(BATCH_1).installments().getFirst().outstanding()).isEqualByComparingTo("200");
        verify(book, times(4)).ofOrder(ORDER);
    }

    @Test
    @DisplayName("an order without installments - not paid by contract - has no block at all")
    void noInstallmentsNoBlock() {
        when(book.ofOrder(ORDER)).thenReturn(List.of());
        assertThat(blocks.ofOrder(ORDER, List.of(BATCH_1))).isEmpty();
    }

    @Test
    @DisplayName("nothing owed: every batch asked is a key, zero due and no installment")
    void nothingOwed() {
        Installment onSigning = of(1, InstallmentMilestone.ON_SIGNING, null, 300);
        onSigning.reach(AT, LocalDate.of(2026, 12, 1));
        onSigning.pay(BigDecimal.valueOf(300), AT);
        when(book.ofOrder(ORDER)).thenReturn(List.of(onSigning));
        assertThat(blocks.ofOrder(ORDER, List.of(BATCH_1)).get(BATCH_1)).satisfies(block -> {
            assertThat(block.amountDue()).isZero();
            assertThat(block.installments()).isEmpty();
        });
    }
}
