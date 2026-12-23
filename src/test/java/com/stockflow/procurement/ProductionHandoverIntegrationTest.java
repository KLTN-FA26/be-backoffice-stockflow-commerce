package com.stockflow.procurement;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.service.ProductionOrderLabels;
import com.stockflow.procurement.internal.domain.GoodsReceiptStatus;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.procurement.internal.service.GoodsReceipts.HandedOver;
import com.stockflow.procurement.internal.service.GoodsReceipts.ReceiptView;
import com.stockflow.support.ProductionReceiptTest;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ProductionReceivables.Receivable;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The production handover against the real database (design 2026-12-22, section 7): the coordinator hands finished
 * cartons over, the warehouse counts that many at most, and each line of the production order tells ordered, awaited,
 * received and still to make apart.
 */
@ProductionReceiptTest
class ProductionHandoverIntegrationTest {

    private static final String DOCK = "HCM-RCV01";

    @Autowired GoodsReceipts receipts;
    @Autowired ProductionReceivables receivables;
    @Autowired ProductionOrderRepository productionOrders;
    @Autowired ProductionOrderLabels labels;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private UUID coordinator;
    private UUID clerk;
    private Receivable goods;

    @BeforeEach
    void setUp() {
        coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        clerk = tx.execute(s -> ReferenceRows.user(entityManager));
        goods = receivables.sent(WAREHOUSE_HCM, 12, 50);
    }

    private ReceiptView handOver(int cartons) {
        return receipts.handOver(new GoodsReceipts.HandOver(goods.productionOrderId(),
                List.of(new HandedOver(goods.productionOrderLineId(), cartons)), null), coordinator);
    }

    private ReceiptView count(ReceiptView receipt, int cartons) {
        return receipts.replaceLines(receipt.id(), List.of(goods.line(DOCK, cartons)));
    }

    private ProductionOrder reread() {
        return productionOrders.findById(goods.productionOrderId()).orElseThrow();
    }

    /** Ordered / awaited / received / still to make of the first line, the way the production order's screen has them. */
    private List<Integer> progress() {
        ProductionOrder order = reread();
        ProductionOrder.Line line = order.lines().getFirst();
        int awaited = labels.of(List.of(order), null).handovers(order.id()).stream()
                .mapToInt(h -> h.cartonsByLine().get(line.id())).sum();
        return List.of(line.cartons(), awaited, line.receivedCartons(),
                line.cartons() - awaited - line.receivedCartons());
    }

    private static AbstractThrowableAssert<?, ?> refused(ErrorCode code, ThrowingCallable call, String... fields) {
        return assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(code);
            assertThat(e.fieldErrors()).extracting(FieldError::field).containsExactly(fields);
        });
    }

    @Test
    @DisplayName("8 of 12 handed over: a draft at the warehouse, nothing counted; awaited until it is settled")
    void handedOverOpensADraftForTheWarehouse() {
        ReceiptView receipt = handOver(8);

        assertThat(receipt.status()).isEqualTo(GoodsReceiptStatus.DRAFT);
        assertThat(receipt.warehouseId()).isEqualTo(WAREHOUSE_HCM);
        assertThat(receipt.receivedBy()).isEqualTo(coordinator);
        assertThat(receipt.lines()).isEmpty();
        assertThat(receipts.list(null, null, receipt.number(), null, null, null, null, 0, 5, null).items())
                .singleElement().satisfies(row -> {
                    assertThat(row.handedOverCartons()).isEqualTo(8);
                    assertThat(row.cartons()).as("none labelled yet").isZero();
                });
        assertThat(receipts.get(receipt.id()).handover()).containsExactly(new GoodsReceipts.HandoverLineView(
                goods.productionOrderLineId(), goods.sku(), 8, 0));
        assertThat(progress()).containsExactly(12, 8, 0, 4);
    }

    @Test
    @DisplayName("counted short: the cartons missing are to be made again, and a second handover completes the order")
    void countedShortIsStillToBeMade() {
        ReceiptView first = handOver(8);
        ReceiptView counting = count(first, 6);
        assertThat(counting.handover().getFirst().countedCartons()).isEqualTo(6);
        assertThat(counting.lines().getFirst().production().remainingCartons()).as("2 more may be counted, not 6")
                .isEqualTo(2);
        assertThat(progress()).as("a count under way changes nothing").containsExactly(12, 8, 0, 4);

        receipts.confirm(first.id(), clerk);
        assertThat(progress()).containsExactly(12, 0, 6, 6);
        assertThat(reread().status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);

        ReceiptView second = handOver(6);
        count(second, 6);
        receipts.confirm(second.id(), clerk);
        assertThat(progress()).containsExactly(12, 0, 12, 0);
        assertThat(reread().status()).isEqualTo(ProductionOrderStatus.RECEIVED);
    }

    @Test
    @DisplayName("never more handed over than is still to make, every line at fault named")
    void neverMoreThanRemains() {
        handOver(8);
        refused(ErrorCode.HANDOVER_EXCEEDS_PRODUCTION_ORDER, () -> handOver(5), "lines[0].cartons");

        Receivable two = receivables.sentLines(WAREHOUSE_HCM, new int[] {3, 50}, new int[] {2, 40});
        refused(ErrorCode.HANDOVER_EXCEEDS_PRODUCTION_ORDER, () -> receipts.handOver(new GoodsReceipts.HandOver(
                two.productionOrderId(), two.goods().stream().map(g -> new HandedOver(g.productionOrderLineId(), 4))
                .toList(), null), coordinator), "lines[0].cartons", "lines[1].cartons");
    }

    @Test
    @DisplayName("never counted above the handover, nor a line that was not handed over")
    void neverCountedAboveTheHandover() {
        ReceiptView receipt = handOver(8);
        refused(ErrorCode.RECEIPT_EXCEEDS_HANDOVER, () -> count(receipt, 9), "lines[0].packages");

        Receivable two = receivables.sentLines(WAREHOUSE_HCM, new int[] {3, 50}, new int[] {2, 40});
        ReceiptView first = receipts.handOver(new GoodsReceipts.HandOver(two.productionOrderId(),
                List.of(new HandedOver(two.goods().get(0).productionOrderLineId(), 3)), null), coordinator);
        refused(ErrorCode.RECEIPT_EXCEEDS_HANDOVER, () -> receipts.replaceLines(first.id(),
                List.of(two.goods().get(1).line(DOCK, 1))), "lines[0].productionOrderLineId");
    }

    @Test
    @DisplayName("a draft started without a handover and a handover take from the same cartons")
    void sharesTheRoomWithTheOldRoute() {
        ReceiptView old = receivables.counted(goods, DOCK, 5, clerk);
        assertThat(progress()).as("not handed over, so not awaited").containsExactly(12, 0, 0, 12);
        refused(ErrorCode.HANDOVER_EXCEEDS_PRODUCTION_ORDER, () -> handOver(8), "lines[0].cartons");
        ReceiptView handover = handOver(7);

        refused(ErrorCode.RECEIPT_EXCEEDS_PRODUCTION_ORDER, () -> count(old, 6), "lines[0].packages");
        receipts.confirm(old.id(), clerk);
        count(handover, 7);
        receipts.confirm(handover.id(), clerk);
        assertThat(progress()).containsExactly(12, 0, 12, 0);
    }

    @Test
    @DisplayName("two handovers of the same 12 cartons at once: one of them wins")
    void twoHandoversAtOnce() throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<ErrorCode> attempt = () -> {
            together.await();
            return refusalOf(() -> handOver(12));
        };
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<ErrorCode> one = pool.submit(attempt);
            Future<ErrorCode> other = pool.submit(attempt);
            assertThat(new ErrorCode[] {one.get(), other.get()})
                    .containsExactlyInAnyOrder(null, ErrorCode.HANDOVER_EXCEEDS_PRODUCTION_ORDER);
        }
        assertThat(progress()).containsExactly(12, 12, 0, 0);
    }

    @Test
    @DisplayName("a handover withdrawn while its first line is counted: one of them wins, never both")
    void withdrawnWhileCounting() throws Exception {
        ReceiptView receipt = handOver(8);
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<ErrorCode> withdrawal = () -> {
            together.await();
            return refusalOf(() -> receipts.withdrawHandover(receipt.id()));
        };
        Callable<ErrorCode> counting = () -> {
            together.await();
            return refusalOf(() -> count(receipt, 5));
        };
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<ErrorCode> withdrawn = pool.submit(withdrawal);
            Future<ErrorCode> counted = pool.submit(counting);
            assertThat(List.of(String.valueOf(withdrawn.get()), String.valueOf(counted.get()))).isIn(
                    List.of("null", "INVALID_RECEIPT_TRANSITION"), List.of("HANDOVER_COUNTING_STARTED", "null"));
        }
    }

    private static ErrorCode refusalOf(Runnable call) {
        try {
            call.run();
            return null;
        } catch (BusinessException e) {
            return e.errorCode();
        }
    }

    @Test
    @DisplayName("no line, no carton, a line twice, another production order's line: refused")
    void badLinesAreRefused() {
        UUID line = goods.productionOrderLineId();
        refused(ErrorCode.VALIDATION_FAILED, () -> receipts.handOver(new GoodsReceipts.HandOver(
                goods.productionOrderId(), List.of(), null), coordinator), "lines");
        refused(ErrorCode.VALIDATION_FAILED, () -> handOver(0), "lines[0].cartons");
        refused(ErrorCode.DUPLICATE_RECEIPT_LINE, () -> receipts.handOver(new GoodsReceipts.HandOver(
                goods.productionOrderId(), List.of(new HandedOver(line, 1), new HandedOver(line, 1)), null),
                coordinator), "lines[1].productionOrderLineId");
        refused(ErrorCode.RECEIPT_LINE_NOT_ON_PRODUCTION_ORDER, () -> receipts.handOver(new GoodsReceipts.HandOver(
                goods.productionOrderId(), List.of(new HandedOver(UUID.randomUUID(), 1)), null), coordinator),
                "lines[0].productionOrderLineId");
        assertThat(progress()).as("nothing was opened").containsExactly(12, 0, 0, 12);
    }

    @Test
    @DisplayName("withdrawn before counting; refused once counted or settled, and for a receipt that is no handover")
    void withdrawnBeforeCounting() {
        ReceiptView receipt = handOver(8);
        assertThat(receipts.withdrawHandover(receipt.id()).status()).isEqualTo(GoodsReceiptStatus.CANCELLED);
        assertThat(progress()).containsExactly(12, 0, 0, 12);

        ReceiptView counted = handOver(12);
        count(counted, 2);
        refused(ErrorCode.HANDOVER_COUNTING_STARTED, () -> receipts.withdrawHandover(counted.id()));
        receipts.confirm(counted.id(), clerk);
        refused(ErrorCode.INVALID_RECEIPT_TRANSITION, () -> receipts.withdrawHandover(counted.id()));

        UUID old = receivables.draftReceipt(goods, clerk).id();
        refused(ErrorCode.GOODS_RECEIPT_NOT_FOUND, () -> receipts.withdrawHandover(old));
    }

    @Test
    @DisplayName("cancelled by the warehouse half counted: all of it is to be made again, its labels are void")
    void cancelledByTheWarehouseWhileCounting() {
        ReceiptView receipt = handOver(8);
        UUID line = count(receipt, 3).lines().getFirst().id();

        receipts.cancel(receipt.id());

        assertThat(progress()).containsExactly(12, 0, 0, 12);
        assertThat(jdbc.queryForList("SELECT status FROM inventory.stock_package WHERE goods_receipt_line_id = ?",
                String.class, line)).hasSize(3).containsOnly("VOID");
    }
}
