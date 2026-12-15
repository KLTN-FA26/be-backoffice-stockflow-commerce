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

    private static ProductionRow row(String code, String status, int cartons, int received, Instant openReceipt,
                                     Instant lastReceipt, Instant finished, LocalDate expected, Instant created) {
        return new ProductionRow(ONE, code, status, "DRAFT".equals(status) ? null : created, LocalDate.parse("2026-12-10"),
                expected, created, cartons, received, openReceipt, lastReceipt, finished);
    }

    @Test
    @DisplayName("SOAT-CODE-4 #2: production orders are counted by where each stands - one received says nothing of "
            + "another still at its producer or a draft")
    void productionOfABatch() {
        ProductionRow received = row("PO-1", "RECEIVED", 40, 40, null, T0.plusSeconds(100), T0.plusSeconds(200),
                LocalDate.parse("2026-12-08"), T0);
        ProductionRow atProducer = row("PO-2", "SENT", 5, 0, null, null, null, LocalDate.parse("2026-12-11"),
                T0.plusSeconds(250));
        OrderBatchProgress.Production both = OrderBatchProgressAdapter.production(List.of(received, atProducer));
        assertThat(both.productionOrders()).isEqualTo(2);
        assertThat(both.finished()).isEqualTo(1);
        assertThat(both.atProducer()).isEqualTo(1);
        assertThat(both.latestCode()).isEqualTo("PO-2");
        assertThat(both.sentAt()).as("since the one at its producer was sent").isEqualTo(T0.plusSeconds(250));
        assertThat(both.cartons()).isEqualTo(45);
        assertThat(both.receivedCartons()).isEqualTo(40);
        assertThat(both.expectedCompletionDate()).as("of the one at its producer").isEqualTo(
                LocalDate.parse("2026-12-11"));
        assertThat(both.arrivedAt()).as("not all arrived").isNull();
        assertThat(both.receivedInFullAt()).isNull();

        ProductionRow draft = row("PO-3", "DRAFT", 5, 0, null, null, null, null, T0.plusSeconds(300));
        OrderBatchProgress.Production withDraft = OrderBatchProgressAdapter.production(List.of(atProducer, draft));
        assertThat(withDraft.drafts()).isEqualTo(1);
        assertThat(withDraft.atProducer()).isEqualTo(1);

        ProductionRow atDock = row("PO-2", "PARTIALLY_RECEIVED", 5, 2, T0.plusSeconds(400), T0.plusSeconds(400), null,
                null, T0.plusSeconds(250));
        OrderBatchProgress.Production arriving = OrderBatchProgressAdapter.production(List.of(received, atDock));
        assertThat(arriving.atDock()).isEqualTo(1);
        assertThat(arriving.dockSince()).isEqualTo(T0.plusSeconds(400));
        assertThat(arriving.arrivedAt()).as("the last goods at the dock").isEqualTo(T0.plusSeconds(400));

        ProductionRow partlyBack = row("PO-2", "PARTIALLY_RECEIVED", 5, 2, null, T0.plusSeconds(400), null, null,
                T0.plusSeconds(250));
        assertThat(OrderBatchProgressAdapter.production(List.of(partlyBack)).atProducer())
                .as("received in part, nothing at the dock: the rest is still being made").isEqualTo(1);

        assertThat(OrderBatchProgressAdapter.production(List.of()).productionOrders()).isZero();
    }

    @Test
    @DisplayName("SOAT-CODE-4 #3: one closed short is finished but counted short; received in full only once every "
            + "one is finished")
    void closedShort() {
        ProductionRow closed = row("PO-1", "CLOSED", 40, 30, null, T0.plusSeconds(100), T0.plusSeconds(200), null, T0);
        OrderBatchProgress.Production short1 = OrderBatchProgressAdapter.production(List.of(closed));
        assertThat(short1.finished()).isEqualTo(1);
        assertThat(short1.closedShort()).isEqualTo(1);
        assertThat(short1.receivedInFullAt()).isEqualTo(T0.plusSeconds(200));

        ProductionRow closedFull = row("PO-1", "CLOSED", 40, 40, null, T0.plusSeconds(100), T0.plusSeconds(200), null,
                T0);
        assertThat(OrderBatchProgressAdapter.production(List.of(closedFull)).closedShort()).isZero();
    }

    @Test
    @DisplayName("a production order may be drawn up exactly where the coordinator's own screen allows it")
    void productionAllowed() {
        assertThat(OrderBatchProgressAdapter.productionAllowed("CONFIRMED")).isTrue();
        assertThat(OrderBatchProgressAdapter.productionAllowed("AWAITING_STOCK")).isTrue();
        assertThat(OrderBatchProgressAdapter.productionAllowed("PARTIALLY_FULFILLED")).isTrue();
        assertThat(OrderBatchProgressAdapter.productionAllowed("PENDING_PAYMENT")).isFalse();
        assertThat(OrderBatchProgressAdapter.productionAllowed("ON_HOLD")).isFalse();
        assertThat(OrderBatchProgressAdapter.productionAllowed("DRAFT")).isFalse();
    }

    @Test
    @DisplayName("a whole order without batches waits for every installment before delivery")
    void paymentOfAWholeOrder() {
        List<Due> dues = List.of(new Due(ONE, "BEFORE_DELIVERY", "DUE", LocalDate.parse("2026-12-05"), null),
                new Due(TWO, "BEFORE_DELIVERY", "PAID", null, T0));
        assertThat(OrderBatchProgressAdapter.payment(dues, null).installments()).isEqualTo(2);
    }
}
