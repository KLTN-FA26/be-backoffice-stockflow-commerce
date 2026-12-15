package com.stockflow.order.internal.service;

import com.stockflow.order.api.OrderBatchProgress;
import com.stockflow.order.internal.repository.OrderBatchProgressQueries.ProductionRow;
import com.stockflow.payment.api.InstallmentsBeforeDelivery.Due;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** How a batch's payment and production facts are summed for its progress (quote rework B4.2). */
class OrderBatchProgressAdapterTest {

    private static final UUID ONE = UUID.randomUUID();
    private static final UUID TWO = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-01T02:00:00Z");

    @Test
    @DisplayName("a batch waits for the installments on signing, its own before delivery and those of no batch - "
            + "never another batch's")
    void paymentOfABatch() {
        List<Due> dues = List.of(
                new Due(null, "ON_SIGNING", "PAID", LocalDate.parse("2026-11-20"), T0),
                new Due(ONE, "BEFORE_DELIVERY", "DUE", LocalDate.parse("2026-12-05"), null),
                new Due(TWO, "BEFORE_DELIVERY", "NOT_DUE", null, null));

        OrderBatchProgress.Payment one = OrderBatchProgressAdapter.payment(dues, ONE);
        assertThat(one.installments()).isEqualTo(2);
        assertThat(one.paid()).isEqualTo(1);
        assertThat(one.anyDue()).isTrue();
        assertThat(one.nextDueDate()).isEqualTo(LocalDate.parse("2026-12-05"));
        assertThat(one.paidInFullAt()).isNull();

        OrderBatchProgress.Payment two = OrderBatchProgressAdapter.payment(dues, TWO);
        assertThat(two.installments()).isEqualTo(2);
        assertThat(two.anyDue()).isFalse();
        assertThat(two.nextDueDate()).isNull();
    }

    @Test
    @DisplayName("paid in full: the moment of the last payment; nothing to pay: zero installments")
    void paidInFull() {
        List<Due> dues = List.of(new Due(null, "ON_SIGNING", "PAID", null, T0),
                new Due(ONE, "BEFORE_DELIVERY", "PAID", null, T0.plusSeconds(60)));
        assertThat(OrderBatchProgressAdapter.payment(dues, ONE).paidInFullAt()).isEqualTo(T0.plusSeconds(60));
        assertThat(OrderBatchProgressAdapter.payment(List.of(), ONE).installments()).isZero();
    }

    @Test
    @DisplayName("production orders of a batch are summed: the first sending, the first receipt, received in full "
            + "only once every one is")
    void productionOfABatch() {
        ProductionRow received = new ProductionRow(ONE, "PO-1", "RECEIVED", T0, LocalDate.parse("2026-12-10"),
                LocalDate.parse("2026-12-08"), T0, 40, 40, T0.plusSeconds(100), T0.plusSeconds(200));
        ProductionRow replacement = new ProductionRow(ONE, "PO-2", "SENT", T0.plusSeconds(300),
                LocalDate.parse("2026-12-12"), LocalDate.parse("2026-12-11"), T0.plusSeconds(250), 5, 0, null, null);

        OrderBatchProgress.Production both = OrderBatchProgressAdapter.production(List.of(received, replacement));
        assertThat(both.productionOrders()).isEqualTo(2);
        assertThat(both.latestCode()).isEqualTo("PO-2");
        assertThat(both.sentAt()).isEqualTo(T0);
        assertThat(both.cartons()).isEqualTo(45);
        assertThat(both.receivedCartons()).isEqualTo(40);
        assertThat(both.firstReceiptAt()).isEqualTo(T0.plusSeconds(100));
        assertThat(both.expectedCompletionDate()).as("of the one still open").isEqualTo(LocalDate.parse("2026-12-11"));
        assertThat(both.receivedInFullAt()).isNull();

        OrderBatchProgress.Production one = OrderBatchProgressAdapter.production(List.of(received));
        assertThat(one.receivedInFullAt()).isEqualTo(T0.plusSeconds(200));
        assertThat(one.drafts()).isZero();

        assertThat(OrderBatchProgressAdapter.production(List.of()).productionOrders()).isZero();
        ProductionRow draft = new ProductionRow(ONE, "PO-3", "DRAFT", null, LocalDate.parse("2026-12-12"), null, T0,
                5, 0, null, null);
        assertThat(OrderBatchProgressAdapter.production(List.of(draft)).drafts()).isEqualTo(1);
    }
}
