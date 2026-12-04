package com.stockflow.inventory;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.PutawayCompleted;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.MoveReference;
import com.stockflow.inventory.api.MoveStockPackagesCommand;
import com.stockflow.inventory.internal.domain.PutawayRanker;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.service.PutawayService;
import com.stockflow.inventory.internal.service.PutawayService.TaskView;
import com.stockflow.support.Await;
import com.stockflow.support.ProductionReceiptTest;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.ReferenceRows;
import com.stockflow.warehouse.api.PutawayTaskView;
import com.stockflow.warehouse.api.PutawayTasks;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SCRUM-92: confirming a putaway by scan against a real PostgreSQL. A receipt line of 30 units - three cartons of 10,
 * the SKU's carton count - is received into a warehouse of its own whose bins the tests shape, so the hard rules for a
 * bin the clerk chose can each be broken in turn without touching the shared demo stock. Every task is one carton,
 * put away whole by scanning its LPN (kltn-docs 05 BR-08; team plan 4C-2): there are no loose tasks to confirm.
 *
 * <p>Team plan 5-4: the carton unit measures 50 x 40 x 30 cm (0.06 m³) and records no weight, so a carton weighs its
 * 10 units of 0.5 kg - set so here, over the unit {@link ProductionReceivables} makes (60 x 40 x 35 cm, 1.2 kg), so the
 * bins below are cut to this carton. A bin takes it when the carton fits it dimension by dimension - turned on the horizontal if the
 * item allows (06 BR-01) - and its computed volume and weight limit have room (05 BR-03); when no bin takes it, the
 * warehouse's OVERFLOW area does (05 BR-13).</p>
 */
@ProductionReceiptTest
@Import(RecordedEvents.class)
class PutawayConfirmationIntegrationTest {

    @Autowired PutawayService putaway;
    @Autowired PutawayTasks putawayTasks;
    @Autowired ProductionReceivables receivables;
    @Autowired InventoryService inventory;
    @Autowired RecordedEvents.Recorder recorded;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private String sku;
    private String prefix;
    private UUID warehouse;
    private UUID clerk;
    private UUID receiptId;
    private String receiving;
    private String lpn1;
    private String lpn2;
    private UUID cartonTask;
    private int shelfX;

    @BeforeEach
    void setUp() {
        prefix = "P" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);
        receiving = prefix + "-RCV01";
        warehouse = Identifiers.newId();
        clerk = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            warehouse(warehouse, prefix);
            area(warehouse, "RCV01", receiving, "RECEIVING", 1);
        });
        // Three cartons of 10 on the production order, every one labelled: no unit is loose (team plan 4C-2).
        ProductionReceivables.Receivable goods = receivables.sent(warehouse, 3, 10);
        sku = goods.sku();
        ProductionReceivables.Dock dock = receivables.onTheDock(goods, receiving, 3, clerk);
        receiptId = dock.receiptId();
        lpn1 = dock.lpns().get(0);
        lpn2 = dock.lpns().get(1);
        Await.until("three putaway tasks", Duration.ofSeconds(20), () -> tasks().size() >= 3);
        cartonTask = taskOf(lpn1);
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, height_cm = 30, weight_kg = NULL
                 WHERE id = (SELECT uom_conversion_id FROM inventory.stock_package WHERE lpn = ?)""", lpn1));
        recorded.clear();
    }

    private List<PutawayTaskView> tasks() {
        return putawayTasks.tasksOfReceipt(receiptId);
    }

    private UUID taskOf(String lpn) {
        UUID carton = jdbc.queryForObject("select id from inventory.stock_package where lpn = ?", UUID.class, lpn);
        return tasks().stream().filter(t -> carton.equals(t.stockPackageId())).findFirst().orElseThrow().id();
    }

    private void warehouse(UUID id, String code) {
        jdbc.update("INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width,"
                + " map_height, version, created_at) VALUES (?, 'Putaway confirmation', 'ACTIVE', ?, 'Test address',"
                + " 'M', 50, 50, 0, NOW())", id, code);
    }

    private void area(UUID warehouseId, String code, String locationCode, String type, int x) {
        UUID location = Identifiers.newId();
        jdbc.update("INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code,"
                + " is_pickable, is_putaway_target, status) VALUES (?, ?, 'AREA', ?, FALSE, FALSE, 'ACTIVE')",
                location, warehouseId, locationCode);
        jdbc.update("INSERT INTO warehouse.area (id, warehouse_id, location_id, code, type, name, x, y, width, length,"
                + " rotation, is_obstacle, status) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 5, 5, 0, FALSE, 'ACTIVE')",
                Identifiers.newId(), warehouseId, location, code, type, code, x);
    }

    /**
     * A bin on a shelf of its own, a putaway target: {@code width} x {@code length} m on a level {@code clearHeight}
     * m clear (its volume is their product); a null weight limit means none.
     */
    private String bin(UUID warehouseId, String name, String width, String length, String clearHeight,
                       Integer maxWeight, String status) {
        String code = prefix + "-" + name + "-1-A";
        tx.executeWithoutResult(s -> {
            UUID zone = Identifiers.newId();
            UUID shelf = Identifiers.newId();
            UUID level = Identifiers.newId();
            UUID location = Identifiers.newId();
            int x = 5 + 12 * shelfX++;
            jdbc.update("INSERT INTO warehouse.zone (id, warehouse_id, name, color) VALUES (?, ?, ?, '#4F81BD')",
                    zone, warehouseId, "Zone " + name);
            jdbc.update("""
                    INSERT INTO warehouse.shelf (id, warehouse_id, zone_id, code, name, x, y, width, length, rotation,
                                                 is_obstacle, pick_north, pick_east, pick_south, pick_west,
                                                 status)
                    VALUES (?, ?, ?, ?, 'Shelf', ?, 30, 10, 1.2, 0, TRUE, FALSE, FALSE, TRUE, FALSE,
                            'ACTIVE')""", shelf, warehouseId, zone, name, x);
            jdbc.update("""
                    INSERT INTO warehouse.shelf_level (id, shelf_id, level_index, elevation, usable_height, max_weight)
                    VALUES (?, ?, 1, 0, ?::numeric, 500)""", level, shelf, clearHeight);
            jdbc.update("""
                    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, max_weight, is_pickable,
                                                            is_putaway_target, status)
                    VALUES (?, ?, 'BIN', ?, ?, TRUE, TRUE, ?)""", location, warehouseId, code, maxWeight, status);
            jdbc.update("""
                    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
                    VALUES (?, ?, ?, 'A', 0, 0, ?::numeric, ?::numeric, 0, 'PALLET')""", Identifiers.newId(), level,
                    location, width, length);
        });
        return code;
    }

    /** 5 m x 1.2 m x 1.4 m: 8.4 m³, room for a hundred cartons. */
    private String roomyBin(String name) {
        return bin(warehouse, name, "5", "1.2", "1.4", 500, "ACTIVE");
    }

    /** Exactly one carton with the packing's 10 mm all round: 0.42 m x 0.52 m x 0.3 m. */
    private String oneCartonBin(String name) {
        return bin(warehouse, name, "0.42", "0.52", "0.3", 500, "ACTIVE");
    }

    /**
     * The warehouse's OVERFLOW area, pickable like every real one (V20261112000110): its cartons are Available stock
     * an order may be given at once (05 BR-13), so they count in ATP.
     */
    private String overflowArea() {
        String code = prefix + "-OVF01";
        tx.executeWithoutResult(s -> {
            area(warehouse, "OVF01", code, "OVERFLOW", 10);
            jdbc.update("UPDATE warehouse.storage_location SET is_pickable = TRUE WHERE location_code = ?", code);
        });
        return code;
    }

    private void moveByHand(String lpn, String to) {
        inventory.moveStockPackages(new MoveStockPackagesCommand(lpn, to, MoveReference.MOVE_TASK, UUID.randomUUID(),
                clerk));
    }

    private BusinessException refusal(Runnable confirm) {
        return org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class, confirm::run);
    }

    private TaskView confirmCarton(UUID task, String lpn, String bin) {
        return putaway.confirm(task, bin, lpn, clerk);
    }

    private int ledgerLines(UUID task) {
        return jdbc.queryForObject("select count(*) from inventory.stock_movement where movement_type = 'MOVE'"
                + " and reference_type = 'PUTAWAY_TASK' and reference_id = ?", Integer.class, task);
    }

    @Test
    @DisplayName("a carton is confirmed whole: one ledger line naming it both sides, AVAILABLE, task DONE, one event")
    void cartonConfirmedMovesItWholeAsAvailable() {
        String bin = roomyBin("A01");

        TaskView done = confirmCarton(cartonTask, lpn1.toLowerCase(Locale.ROOT), bin.toLowerCase(Locale.ROOT));

        assertThat(done.status()).isEqualTo("DONE");
        assertThat(done.left()).isZero();
        assertThat(done.sourceLocationCode()).isEqualTo(bin);
        assertThat(done.targetLocationCode()).isEqualTo(bin);
        assertThat(ledgerLines(cartonTask)).isEqualTo(1);
        assertThat(jdbc.queryForList("""
                SELECT p.nominal_qty AS quantity, m.to_status, m.to_location_code, p.lpn
                  FROM inventory.stock_movement m
                  JOIN inventory.stock_package p ON p.id = m.stock_package_id
                 WHERE m.reference_type = 'PUTAWAY_TASK' AND m.reference_id = ?""", cartonTask))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("quantity")).isEqualTo(10);
                    assertThat(row.get("to_status")).isEqualTo("AVAILABLE");
                    assertThat(row.get("to_location_code")).isEqualTo(bin);
                    assertThat(row.get("lpn")).isEqualTo(lpn1);
                });
        assertThat(recorded.matching(PutawayCompleted.class, e -> e.putawayTaskId().equals(cartonTask)))
                .singleElement().satisfies(event -> {
                    assertThat(event.goodsReceiptId()).isEqualTo(receiptId);
                    assertThat(event.goodsReceiptLineId()).isEqualTo(done.goodsReceiptLineId());
                });
    }

    @Test
    @DisplayName("every unit of the line is in a carton: one task per carton and no loose task (05 BR-08)")
    void oneTaskPerCartonAndNoLooseTask() {
        assertThat(tasks()).hasSize(3).allSatisfy(task -> {
            assertThat(task.stockPackageId()).isNotNull();
            assertThat(task.quantity()).isEqualTo(10);
        });
    }

    @Test
    @DisplayName("a task that is DONE cannot be confirmed again")
    void confirmAfterDoneRefused() {
        String bin = roomyBin("A01");
        confirmCarton(cartonTask, lpn1, bin);

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, bin)).errorCode()).isEqualTo(ErrorCode.PUTAWAY_TASK_DONE);
        assertThat(ledgerLines(cartonTask)).isEqualTo(1);
    }

    @Test
    @DisplayName("another carton's LPN, or none: PUTAWAY_LPN_MISMATCH")
    void wrongScanRefused() {
        String bin = roomyBin("A01");

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn2, bin)).errorCode()).isEqualTo(ErrorCode.PUTAWAY_LPN_MISMATCH);
        assertThat(refusal(() -> confirmCarton(cartonTask, null, bin)).errorCode()).isEqualTo(ErrorCode.PUTAWAY_LPN_MISMATCH);
        assertThat(ledgerLines(cartonTask)).isZero();
    }

    @Test
    @DisplayName("a storage area is not a bin: PUTAWAY_TARGET_NOT_BIN; an unknown code: LOCATION_NOT_FOUND")
    void areaRefused() {
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, receiving)).errorCode())
                .isEqualTo(ErrorCode.PUTAWAY_TARGET_NOT_BIN);
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, prefix + "-NOPE")).errorCode())
                .isEqualTo(ErrorCode.LOCATION_NOT_FOUND);
    }

    @Test
    @DisplayName("a bin of another warehouse: MOVE_ACROSS_WAREHOUSES")
    void otherWarehouseRefused() {
        UUID elsewhere = Identifiers.newId();
        String otherPrefix = "Q" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);
        tx.executeWithoutResult(s -> warehouse(elsewhere, otherPrefix));
        String code = otherPrefix + "-B01-1-A";
        tx.executeWithoutResult(s -> {
            UUID zone = Identifiers.newId();
            UUID shelf = Identifiers.newId();
            UUID level = Identifiers.newId();
            UUID location = Identifiers.newId();
            jdbc.update("INSERT INTO warehouse.zone (id, warehouse_id, name, color) VALUES (?, ?, 'Zone', '#4F81BD')",
                    zone, elsewhere);
            jdbc.update("""
                    INSERT INTO warehouse.shelf (id, warehouse_id, zone_id, code, name, x, y, width, length, rotation,
                                                 is_obstacle, pick_north, pick_east, pick_south, pick_west,
                                                 status)
                    VALUES (?, ?, ?, 'B01', 'Shelf', 5, 30, 10, 1.2, 0, TRUE, FALSE, FALSE, TRUE, FALSE,
                            'ACTIVE')""", shelf, elsewhere, zone);
            jdbc.update("""
                    INSERT INTO warehouse.shelf_level (id, shelf_id, level_index, elevation, usable_height, max_weight)
                    VALUES (?, ?, 1, 0, 1.4, 500)""", level, shelf);
            jdbc.update("""
                    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, max_weight, is_pickable,
                                                            is_putaway_target, status)
                    VALUES (?, ?, 'BIN', ?, 500, TRUE, TRUE, 'ACTIVE')""", location, elsewhere, code);
            jdbc.update("""
                    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
                    VALUES (?, ?, ?, 'A', 0, 0, 5, 1.2, 0, 'PALLET')""", Identifiers.newId(), level, location);
        });

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, code)).errorCode())
                .isEqualTo(ErrorCode.MOVE_ACROSS_WAREHOUSES);
    }

    @Test
    @DisplayName("a blocked bin: LOCATION_NOT_USABLE")
    void unusableBinRefused() {
        String bin = bin(warehouse, "A01", "5", "1.2", "1.4", 500, "BLOCKED");

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, bin)).errorCode()).isEqualTo(ErrorCode.LOCATION_NOT_USABLE);
    }

    @Test
    @DisplayName("06 BR-01: a bin the carton does not fit either way: CARTON_DOES_NOT_FIT_BIN, nothing moves")
    void cartonDoesNotFitRefused() {
        String narrow = bin(warehouse, "A01", "0.45", "0.45", "1.4", 500, "ACTIVE");
        String low = bin(warehouse, "A02", "5", "1.2", "0.29", 500, "ACTIVE");

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, narrow)).errorCode())
                .isEqualTo(ErrorCode.CARTON_DOES_NOT_FIT_BIN);
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, low)).errorCode())
                .isEqualTo(ErrorCode.CARTON_DOES_NOT_FIT_BIN);
        assertThat(ledgerLines(cartonTask)).isZero();
    }

    @Test
    @DisplayName("06 BR-01: a carton turned on the horizontal fits a bin 0.52 wide x 0.42 long - unless its item may not be turned")
    void turnedOnTheHorizontal() {
        String turned = bin(warehouse, "A01", "0.52", "0.42", "0.3", 500, "ACTIVE");
        tx.executeWithoutResult(s -> jdbc.update("update product.variants set rotatable = false where id = "
                + "(select variant_id from inventory.inventory_items where sku = ?)",
                sku));
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, turned)).errorCode())
                .isEqualTo(ErrorCode.CARTON_DOES_NOT_FIT_BIN);

        tx.executeWithoutResult(s -> jdbc.update("update product.variants set rotatable = true where id = "
                + "(select variant_id from inventory.inventory_items where sku = ?)",
                sku));
        assertThat(confirmCarton(cartonTask, lpn1, turned).status()).isEqualTo("DONE");
    }

    @Test
    @DisplayName("BR-03: a bin whose computed volume is taken by another carton: LOCATION_CAPACITY_EXCEEDED")
    void capacityRefused() {
        String bin = oneCartonBin("A01");
        moveByHand(lpn2, bin);

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, bin)).errorCode())
                .isEqualTo(ErrorCode.LOCATION_CAPACITY_EXCEEDED);
        assertThat(ledgerLines(cartonTask)).isZero();
    }

    @Test
    @DisplayName("BR-03 (2026-12-04): a bin with the volume for two cartons that packs only one refuses the second "
            + "and is not suggested")
    void volumeLeftButNoPlaceRefused() {
        // 0.8 x 0.52 x 0.35 m = 0.146 m³ against two 0.06 m³ cartons, but two 50 x 40 cm cartons need 0.83 m side by
        // side with the 10 mm clearance, either way round, and 0.35 m does not take a second layer.
        String bin = bin(warehouse, "A01", "0.8", "0.52", "0.35", 500, "ACTIVE");
        moveByHand(lpn2, bin);

        assertThat(putaway.get(cartonTask).suggestions()).extracting(PutawayRanker.Suggestion::locationCode)
                .doesNotContain(bin);
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, bin)).errorCode())
                .isEqualTo(ErrorCode.LOCATION_CAPACITY_EXCEEDED);
        assertThat(ledgerLines(cartonTask)).isZero();
    }

    @Test
    @DisplayName("a bin the weight does not fit in: LOCATION_CAPACITY_EXCEEDED")
    void weightRefused() {
        tx.executeWithoutResult(t -> jdbc.update("""
                UPDATE inventory.uom_conversions SET weight_kg = 5
                 WHERE id = (SELECT uom_conversion_id FROM inventory.stock_package WHERE lpn = ?)""", lpn1));
        String bin = bin(warehouse, "A01", "5", "1.2", "1.4", 4, "ACTIVE");   // the full carton weighs 5

        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, bin)).errorCode())
                .isEqualTo(ErrorCode.LOCATION_CAPACITY_EXCEEDED);
    }

    @Test
    @DisplayName("putting goods away makes them available to promise: ATP grows by the units")
    void atpGrowsByThePutaway() {
        String bin = roomyBin("A01");
        int before = inventory.availableToPromise(new Sku(sku));

        confirmCarton(cartonTask, lpn1, bin);
        confirmCarton(taskOf(lpn2), lpn2, bin);

        assertThat(inventory.availableToPromise(new Sku(sku))).isEqualTo(before + 10 + 10);
    }

    @Test
    @DisplayName("a cancelled task reports nothing left and is refused with VALIDATION_FAILED")
    void cancelledTaskIsRefused() {
        tx.executeWithoutResult(s -> jdbc.update(
                "update warehouse.putaway_task set status = 'CANCELLED' where id = ?", cartonTask));
        String bin = roomyBin("A01");

        assertThat(putaway.get(cartonTask).left()).isZero();
        assertThat(putaway.get(cartonTask).suggestions()).isEmpty();
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, bin)).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("a putaway into a bin waits for the bin's advisory lock before it reads the bin's occupancy")
    void putawayWaitsForTheBinLock() throws Exception {
        String bin = roomyBin("A01");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Another putaway into the same bin, still open: it holds the lock the way a running confirmation does.
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.query("select pg_advisory_xact_lock(hashtextextended(?, " + BinOccupancyQuery.BIN_LOCK_SEED + "))",
                        rs -> { }, "putaway-bin:" + bin);
                held.countDown();
                await(release);
            }));
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();

            Future<TaskView> confirmation = pool.submit(() -> confirmCarton(cartonTask, lpn1, bin));
            Await.until("the confirmation waits on an advisory lock", Duration.ofSeconds(30), () ->
                    jdbc.queryForObject("select count(*) from pg_locks where locktype = 'advisory' and not granted",
                            Integer.class) > 0);
            assertThat(confirmation.isDone()).as("blocked behind the bin lock").isFalse();
            assertThat(ledgerLines(cartonTask)).isZero();

            release.countDown();
            holder.get(30, TimeUnit.SECONDS);
            assertThat(confirmation.get(60, TimeUnit.SECONDS).status()).isEqualTo("DONE");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("a carton already moved by hand into the chosen bin is put away in place: AVAILABLE, in stock, DONE,"
            + " one ledger line from the bin to the bin; a bin with room for just this carton is not full of it twice")
    void cartonAlreadyInTheChosenBin() {
        String bin = oneCartonBin("A01");
        moveByHand(lpn1, bin);

        TaskView done = confirmCarton(cartonTask, lpn1, bin);

        assertThat(done.status()).isEqualTo("DONE");
        assertThat(done.sourceLocationCode()).isEqualTo(bin);
        assertThat(ledgerLines(cartonTask)).as("no MOVE between two locations").isZero();
        assertThat(jdbc.queryForList("""
                SELECT p.nominal_qty AS quantity, m.from_status, m.to_status, m.from_location_code, m.to_location_code,
                       p.lpn
                  FROM inventory.stock_movement m
                  JOIN inventory.stock_package p ON p.id = m.stock_package_id
                 WHERE m.movement_type = 'STATUS_CHANGE' AND m.reference_type = 'PUTAWAY_TASK'
                   AND m.reference_id = ?""", cartonTask)).singleElement().satisfies(row -> {
            assertThat(row.get("quantity")).isEqualTo(10);
            assertThat(row.get("from_status")).isEqualTo("INBOUND");
            assertThat(row.get("to_status")).isEqualTo("AVAILABLE");
            assertThat(row.get("from_location_code")).isEqualTo(bin);
            assertThat(row.get("to_location_code")).isEqualTo(bin);
            assertThat(row.get("lpn")).isEqualTo(lpn1);
        });
        assertThat(jdbc.queryForList("""
                SELECT p.stock_status AS status, p.location_code FROM inventory.stock_package p
                 WHERE p.lpn = ?""", lpn1))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("status")).isEqualTo("AVAILABLE");
                    assertThat(row.get("location_code")).isEqualTo(bin);
                });
        assertThat(jdbc.queryForObject("select status from inventory.stock_package where lpn = ?", String.class,
                lpn1)).isEqualTo("IN_STOCK");
        assertThat(recorded.matching(PutawayCompleted.class, e -> e.putawayTaskId().equals(cartonTask))).hasSize(1);
    }

    @Test
    @DisplayName("05 BR-13: reading a task whose carton no bin takes names the OVERFLOW area; confirming into it puts "
            + "the carton away AVAILABLE, the task DONE, and ATP grows")
    void overflowWhenNoBinTakesTheCarton() {
        String narrow = bin(warehouse, "A01", "0.45", "0.45", "1.4", 500, "ACTIVE");
        String overflow = overflowArea();
        int before = inventory.availableToPromise(new Sku(sku));

        TaskView read = putaway.get(cartonTask);
        assertThat(read.suggestions()).isEmpty();
        assertThat(read.overflowLocationCodes()).containsExactly(overflow);

        TaskView done = confirmCarton(cartonTask, lpn1, overflow.toLowerCase(Locale.ROOT));

        assertThat(done.status()).isEqualTo("DONE");
        assertThat(done.targetLocationCode()).isEqualTo(overflow);
        assertThat(jdbc.queryForList("""
                SELECT p.stock_status AS status, p.location_code FROM inventory.stock_package p
                 WHERE p.lpn = ?""", lpn1))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("status")).isEqualTo("AVAILABLE");
                    assertThat(row.get("location_code")).isEqualTo(overflow);
                });
        assertThat(inventory.availableToPromise(new Sku(sku))).isEqualTo(before + 10);
        assertThat(recorded.matching(PutawayCompleted.class, e -> e.putawayTaskId().equals(cartonTask))).hasSize(1);
        assertThat(narrow).isNotNull();
    }

    @Test
    @DisplayName("05 BR-13: OVERFLOW is refused while a bin still takes the carton: PUTAWAY_OVERFLOW_NOT_ALLOWED")
    void overflowRefusedWhileABinTakesIt() {
        roomyBin("A01");
        String overflow = overflowArea();

        assertThat(putaway.get(cartonTask).overflowLocationCodes()).isEmpty();
        assertThat(refusal(() -> confirmCarton(cartonTask, lpn1, overflow)).errorCode())
                .isEqualTo(ErrorCode.PUTAWAY_OVERFLOW_NOT_ALLOWED);
        assertThat(ledgerLines(cartonTask)).isZero();
    }

    @Test
    @DisplayName("11 BR-10: a hand move into a bin the carton does not fit is refused whole; into an area, size is not checked")
    void movesCheckTheFitToo() {
        String narrow = bin(warehouse, "A01", "0.45", "0.45", "1.4", 500, "ACTIVE");
        String overflow = overflowArea();

        assertThat(org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class,
                () -> inventory.moveStockPackages(new MoveStockPackagesCommand(List.of(lpn1, lpn2), narrow,
                        MoveReference.MOVE_TASK, UUID.randomUUID(), clerk))).errorCode())
                .isEqualTo(ErrorCode.CARTON_DOES_NOT_FIT_BIN);
        assertThat(jdbc.queryForList("select location_code from inventory.stock_package where lpn in (?, ?)",
                String.class, lpn1, lpn2)).containsOnly(receiving);

        moveByHand(lpn1, overflow);
        assertThat(jdbc.queryForObject("select location_code from inventory.stock_package where lpn = ?",
                String.class, lpn1)).isEqualTo(overflow);
    }

    @Test
    @DisplayName("tg_stock_package_fits_bin: the database refuses a carton written into a bin it does not fit")
    void theDatabaseSaysItToo() {
        String narrow = bin(warehouse, "A01", "0.45", "0.45", "1.4", 500, "ACTIVE");
        String turned = bin(warehouse, "A02", "0.52", "0.42", "0.3", 500, "ACTIVE");

        String carton = """
                INSERT INTO inventory.stock_package (id, lpn, inventory_item_id, uom_conversion_id, nominal_qty,
                                                     location_code)
                SELECT ?, ?, p.inventory_item_id, p.uom_conversion_id, 10, ? FROM inventory.stock_package p
                 WHERE p.lpn = ?""";
        // Each in a transaction rolled back: only the row trigger is under test, not the carton as stock.
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> tx.executeWithoutResult(s -> {
                    s.setRollbackOnly();
                    jdbc.update(carton, Identifiers.newId(), "T-NARROW-" + prefix, narrow, lpn1);
                }))).hasMessageContaining("does not fit bin");
        tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            assertThat(jdbc.update(carton, Identifiers.newId(), "T-TURNED-" + prefix, turned, lpn1)).isEqualTo(1);
        });
    }
}
