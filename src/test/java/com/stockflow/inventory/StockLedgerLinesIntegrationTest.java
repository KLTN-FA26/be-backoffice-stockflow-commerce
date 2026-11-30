package com.stockflow.inventory;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.inventory.api.AllocateStockCommand;
import com.stockflow.inventory.api.CartonReturns;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.MoveReference;
import com.stockflow.inventory.api.MoveStockPackagesCommand;
import com.stockflow.inventory.api.ReceiveReturnedCartonsCommand;
import com.stockflow.inventory.api.ReceiveStockCommand;
import com.stockflow.inventory.api.ReclassifyStockPackagesCommand;
import com.stockflow.inventory.api.StockAdjustmentReason;
import com.stockflow.inventory.api.StockDisposition;
import com.stockflow.inventory.api.StockLedgerLines;
import com.stockflow.inventory.api.StockLedgerTotals;
import com.stockflow.inventory.api.StockMovementTotals;
import com.stockflow.inventory.api.StockPackageView;
import com.stockflow.inventory.api.StockReservation;
import com.stockflow.inventory.consumption.PickConsumption;
import com.stockflow.inventory.consumption.PutBackCommand;
import com.stockflow.inventory.internal.domain.AdjustmentDirection;
import com.stockflow.inventory.internal.service.StockOperations;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.support.DemoData;
import com.stockflow.support.Holds;
import com.stockflow.support.ProductionReceiptTest;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The ledger lines behind a stock summary row (role screens R-1) over flows that really write the ledger - a production
 * order's goods received, put away, moved, picked for an order, one carton put back, one brought back by a return
 * receipt, cartons written off and one found again - read against the totals of the same period: summed per column the
 * lines are the row, the moves inside the warehouse are not listed, a pick names its order, and the warehouse is the
 * caller's or refused.
 */
@ProductionReceiptTest
class StockLedgerLinesIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String RECEIVING = "HCM-RCV01";
    private static final String BIN = "HCM-B01-1-A";
    private static final String OTHER_BIN = "HCM-B01-1-B";
    private static final String QUARANTINE = "HCM-QC01";
    private static final int PER_CARTON = 10;

    @Autowired ProductionReceivables receivables;
    @Autowired InventoryService inventory;
    @Autowired PickConsumption consumption;
    @Autowired CartonReturns returns;
    @Autowired StockOperations operations;
    @Autowired StockLedgerTotals totals;
    @Autowired StockLedgerLines ledgerLines;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private UUID clerk;
    private UUID manager;
    private ProductionReceivables.Receivable goods;
    private String sku;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        clerk = tx.execute(s -> ReferenceRows.user(entityManager));
        manager = tx.execute(s -> ReferenceRows.user(entityManager));
        goods = receivables.sent(DemoData.WAREHOUSE_HCM, 6, PER_CARTON);
        sku = goods.sku();
        today = LocalDate.now(VIETNAM);
    }

    private List<String> received(int cartons) {
        GoodsReceipts.ReceiptView draft = receivables.draftReceipt(goods, clerk);
        UUID line = receivables.uncountedLine(goods, draft, RECEIVING, cartons);
        List<String> lpns = receivables.countCartons(goods.first(), line, RECEIVING, cartons, clerk).stream()
                .map(StockPackageView::lpn).sorted().toList();
        inventory.receive(new ReceiveStockCommand(line, new Sku(sku), goods.productionCode(), RECEIVING,
                cartons * PER_CARTON, clerk, Instant.now()));
        return lpns;
    }

    private UUID order() {
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                                                     currency, placed_at, version, created_at, contract_signed_at)
                VALUES (?, ?, ?, ?, 'CONFIRMED', 1000, 'VND', NOW(), 0, NOW(), NOW())""",
                order, "SO-20991229-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)),
                DemoData.CUSTOMER_ID, UUID.randomUUID()));
        return order;
    }

    private String lpnPickedBy(UUID pickLine) {
        return jdbc.queryForObject("""
                SELECT p.lpn FROM inventory.stock_movement m
                  JOIN inventory.stock_package p ON p.id = m.stock_package_id
                 WHERE m.movement_type = 'PICK' AND m.reference_id = ?""", String.class, pickLine);
    }

    private void adjust(String lpn, AdjustmentDirection direction, StockAdjustmentReason reason) {
        UUID asked = operations.requestPackageAdjustment(new StockOperations.PackageAdjustmentRequest(lpn, direction,
                reason, null, clerk)).adjustmentId();
        operations.approve(asked, manager);
    }

    private static ErrorCode code(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("R-1: summed per column, a row's lines are the row; moves inside the warehouse are not lines; a pick "
            + "names its order; oldest first, paged")
    void linesAddUpToTheRow() {
        List<String> lpns = received(6);
        tx.executeWithoutResult(s -> inventory.reclassifyStockPackages(new ReclassifyStockPackagesCommand(lpns, BIN,
                StockDisposition.AVAILABLE, MoveReference.PUTAWAY_TASK, Identifiers.newId(), clerk, "putaway")));
        inventory.moveStockPackages(new MoveStockPackagesCommand(List.of(lpns.get(5)), OTHER_BIN,
                MoveReference.MOVE_TASK, Identifiers.newId(), clerk));
        UUID order = order();
        String orderNumber = jdbc.queryForObject("SELECT order_number FROM ordering.customer_order WHERE id = ?",
                String.class, order);
        tx.executeWithoutResult(s -> Holds.units(inventory, order, sku, "HCM", 2 * PER_CARTON));
        List<StockReservation> allocated = tx.execute(s -> inventory.allocate(new AllocateStockCommand(order, "HCM")))
                .allocations().getFirst().holds();
        List<UUID> pickLines = List.of(Identifiers.newId(), Identifiers.newId());
        for (int i = 0; i < 2; i++) {
            UUID hold = allocated.get(i).reservationId();
            UUID line = pickLines.get(i);
            tx.executeWithoutResult(s -> consumption.consumeForPick(hold, line, clerk));
        }
        String putBack = lpnPickedBy(pickLines.get(0));
        String returned = lpnPickedBy(pickLines.get(1));
        tx.executeWithoutResult(s -> consumption.putBack(new PutBackCommand(pickLines.get(0),
                allocated.get(0).reservationId(), putBack, BIN, clerk)));
        tx.executeWithoutResult(s -> returns.receive(new ReceiveReturnedCartonsCommand(Identifiers.newId(), order,
                QUARANTINE, List.of(returned), clerk, Instant.now())));
        List<String> untouched = lpns.stream().filter(lpn -> !lpn.equals(putBack) && !lpn.equals(returned)).toList();
        adjust(untouched.get(0), AdjustmentDirection.WRITE_OFF, StockAdjustmentReason.DAMAGED);
        adjust(untouched.get(1), AdjustmentDirection.WRITE_OFF, StockAdjustmentReason.LOST);
        adjust(untouched.get(1), AdjustmentDirection.RESTOCK, StockAdjustmentReason.FOUND);

        StockMovementTotals row = totals.movementTotals(today, today, List.of("HCM"), List.of(sku)).getFirst();
        PageResponse<StockLedgerLines.Line> page = ledgerLines.lines(DemoData.WAREHOUSE_HCM, sku.toLowerCase(java.util.Locale.ROOT),
                today, today, 0, 100);
        List<StockLedgerLines.Line> lines = page.items();

        Map<StockLedgerLines.Column, Long> sums = new EnumMap<>(StockLedgerLines.Column.class);
        lines.forEach(line -> sums.merge(line.column(), (long) line.units(), Long::sum));
        assertThat(sums.getOrDefault(StockLedgerLines.Column.RECEIVED, 0L)).isEqualTo(row.receivedUnits()).isEqualTo(60);
        assertThat(sums.getOrDefault(StockLedgerLines.Column.RETURNED, 0L)).isEqualTo(row.returnedUnits()).isEqualTo(10);
        assertThat(sums.getOrDefault(StockLedgerLines.Column.PUT_BACK, 0L)).isEqualTo(row.putBackUnits()).isEqualTo(10);
        assertThat(sums.getOrDefault(StockLedgerLines.Column.PICKED, 0L)).isEqualTo(row.pickedUnits()).isEqualTo(20);
        assertThat(sums.getOrDefault(StockLedgerLines.Column.ADJUSTED_IN, 0L)).isEqualTo(row.adjustedInUnits())
                .isEqualTo(10);
        assertThat(sums.getOrDefault(StockLedgerLines.Column.ADJUSTED_OUT, 0L)).isEqualTo(row.adjustedOutUnits())
                .isEqualTo(20);
        assertThat(sums.getOrDefault(StockLedgerLines.Column.OTHER_IN, 0L)).isEqualTo(row.otherInUnits());
        assertThat(sums.getOrDefault(StockLedgerLines.Column.OTHER_OUT, 0L)).isEqualTo(row.otherOutUnits());

        // 6 received + 2 picked + 1 put back + 1 returned + 2 written off + 1 found; putaway and the move are not lines.
        assertThat(page.totalElements()).isEqualTo(13);
        assertThat(lines).extracting(StockLedgerLines.Line::movementType)
                .doesNotContain("PUTAWAY", "MOVE", "STATUS_CHANGE");
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.units()).isEqualTo(PER_CARTON);
            assertThat(line.lpn()).isNotBlank();
        });
        assertThat(lines).filteredOn(line -> line.column() == StockLedgerLines.Column.PICKED).allSatisfy(line -> {
            assertThat(line.orderId()).isEqualTo(order);
            assertThat(line.orderNumber()).isEqualTo(orderNumber);
            assertThat(line.toLocation()).isNull();
            assertThat(line.referenceType()).isEqualTo("PICK_LINE");
        });
        List<Instant> times = new ArrayList<>(lines.stream().map(StockLedgerLines.Line::occurredAt).toList());
        assertThat(times).isSorted();

        PageResponse<StockLedgerLines.Line> second = ledgerLines.lines(DemoData.WAREHOUSE_HCM, sku, today, today, 1, 5);
        assertThat(second.totalElements()).isEqualTo(13);
        assertThat(second.items()).extracting(StockLedgerLines.Line::movementId)
                .containsExactlyElementsOf(lines.subList(5, 10).stream().map(StockLedgerLines.Line::movementId)
                        .toList());
        assertThat(ledgerLines.lines(DemoData.WAREHOUSE_HCM, sku, today.minusDays(7), today.minusDays(1), 0, 20)
                .items()).as("before the period: no line").isEmpty();

        // A caller limited to HCM reads them; one limited elsewhere is refused, not answered "none".
        CurrentUser hcm = new CurrentUser(UUID.randomUUID(), "kho", Set.of(Role.WAREHOUSE_MANAGER), Set.of(),
                DataScope.WAREHOUSE, Set.of("HCM"), Set.of(DemoData.WAREHOUSE_HCM));
        CurrentUser elsewhere = new CurrentUser(UUID.randomUUID(), "kho", Set.of(Role.WAREHOUSE_MANAGER), Set.of(),
                DataScope.WAREHOUSE, Set.of("ZZZ"), Set.of(UUID.randomUUID()));
        assertThat(WithCurrentUser.call(hcm, DataScope.WAREHOUSE, () -> ledgerLines.lines(DemoData.WAREHOUSE_HCM, sku,
                today, today, 0, 100)).totalElements()).isEqualTo(13);
        assertThat(code(catchThrowable(() -> WithCurrentUser.call(elsewhere, DataScope.WAREHOUSE,
                () -> ledgerLines.lines(DemoData.WAREHOUSE_HCM, sku, today, today, 0, 100)))))
                .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
        assertThat(code(catchThrowable(() -> ledgerLines.lines(UUID.randomUUID(), sku, today, today, 0, 100))))
                .isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND);
        assertThat(code(catchThrowable(() -> ledgerLines.lines(DemoData.WAREHOUSE_HCM, sku, today, today.minusDays(1),
                0, 100)))).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
}
