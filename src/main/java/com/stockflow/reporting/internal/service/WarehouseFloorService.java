package com.stockflow.reporting.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.api.FulfillmentFloorQueries;
import com.stockflow.inventory.api.InventoryFloorQueries;
import com.stockflow.order.api.ProductionOrderQueries;
import com.stockflow.procurement.api.GoodsReceiptQueries;
import com.stockflow.procurement.api.GoodsReceiptSummary;
import com.stockflow.reporting.internal.domain.BusinessDay;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The warehouse floor dashboard (kltn-docs 00 §2: the Warehouse Staff receive, put away, pick, check cartons, load,
 * take returns in and count): what one person has to do in one warehouse, read now, so that the first screen they
 * open says which task to start and what is about to need them.
 *
 * <p><b>A section is a screen's list, counted.</b> Each is read through its module's floor queries, which read the
 * screen's own list ({@code FulfillmentFloorQueries}, {@code InventoryFloorQueries}) or its module's queue
 * ({@code GoodsReceiptQueries}, {@code ProductionOrderQueries.followUps}), so a count never disagrees with the screen
 * it links to. A section is read only for a caller who holds both the permission of that screen and the one that acts
 * on it - a count of work one cannot do is noise that teaches people to ignore the page (the work queue's lesson,
 * rehearsal 27/11) - and is otherwise null.</p>
 *
 * <p><b>One warehouse.</b> A person works in one warehouse at a time; the putaway list is per warehouse anyway. The
 * caller must be assigned to it (403 OUT_OF_DATA_SCOPE, as every warehouse screen).</p>
 *
 * <p><b>One failure is one section.</b> Not transactional: each read runs in its module's own read-only transaction,
 * so one that fails is listed in {@code failedSections} and does not roll the others back.</p>
 *
 * <p><b>Rich, not worded.</b> Items carry the facts (ids, numbers, counts, dates, statuses) rather than a line of text,
 * so the page lays them out and words them in the viewer's language; {@code severity} is the one judgement made here.</p>
 */
@Service
public class WarehouseFloorService {

    private static final Logger log = LoggerFactory.getLogger(WarehouseFloorService.class);

    /** Rows a shared queue lists by default, and at most. */
    public static final int DEFAULT_ROWS = 5;
    public static final int MAX_ROWS = 20;
    /** A person's own open work is listed in full up to this: it is what they pick their next task from. */
    private static final int OWN_ROWS = 20;
    /** Production orders due within this many days count as arriving. */
    private static final int ARRIVING_WITHIN_DAYS = 2;

    private static final String PICK_LISTS = "fulfillment-pick-lists";
    private static final String PICKING = "fulfillment-picking";
    private static final String PACKAGES = "fulfillment-packages";
    private static final String PACKING = "fulfillment-packing";
    private static final String SHIPMENTS = "fulfillment-shipments";
    private static final String DISPATCH = "fulfillment-dispatch";
    private static final String PUTAWAY_TASKS = "warehouse-putaway-tasks";
    private static final String PUTAWAY_TRIPS = "warehouse-putaway-trips";
    private static final String CYCLE_COUNTS = "inventory-cycle-counts";
    private static final String GOODS_RECEIPTS = "procurement-goods-receipts";
    private static final String PRODUCTION_ORDERS = "production-orders";
    private static final String PRODUCTION_DISPATCH = "production-dispatch";

    private final FulfillmentFloorQueries fulfillment;
    private final InventoryFloorQueries inventory;
    private final GoodsReceiptQueries receipts;
    private final ProductionOrderQueries productionOrders;
    private final WarehouseService warehouses;
    private final Clock clock;

    WarehouseFloorService(FulfillmentFloorQueries fulfillment, InventoryFloorQueries inventory,
                          GoodsReceiptQueries receipts, ProductionOrderQueries productionOrders,
                          WarehouseService warehouses, Clock clock) {
        this.fulfillment = fulfillment;
        this.inventory = inventory;
        this.receipts = receipts;
        this.productionOrders = productionOrders;
        this.warehouses = warehouses;
        this.clock = clock;
    }

    /**
     * {@code user}'s dashboard in {@code warehouseId}.
     *
     * @param rows how many items a shared queue lists, 1..{@value #MAX_ROWS}
     * @throws BusinessException {@code WAREHOUSE_NOT_FOUND}, {@code OUT_OF_DATA_SCOPE} for a warehouse the caller is
     *         not assigned to, {@code VALIDATION_FAILED} for rows out of range
     */
    public WarehouseFloor of(CurrentUser user, UUID warehouseId, int rows) {
        if (rows < 1 || rows > MAX_ROWS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "rows must be between 1 and " + MAX_ROWS + ", not " + rows);
        }
        WarehouseScope.requireWarehouse(warehouseId);
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId).filter(WarehouseView::active)
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No warehouse " + warehouseId));
        Instant now = clock.instant();
        LocalDate today = BusinessDay.of(now);
        Instant dayStart = today.atStartOfDay(BusinessDay.ZONE).toInstant();
        Instant dayEnd = today.plusDays(1).atStartOfDay(BusinessDay.ZONE).toInstant();
        UUID me = user.userId();
        List<String> failed = new ArrayList<>();
        // G-2 / B6: the producer's name only for production-dispatch:READ, as the production order screens send it.
        boolean namesProducers = user.can(PRODUCTION_DISPATCH, Action.READ);

        var myPickTasks = read("myPickTasks", failed, can(user, PICK_LISTS, PICKING), () -> section(
                fulfillment.pickTasksOf(me, warehouseId, OWN_ROWS), Severity.WARN,
                task -> task.windowEnd() != null && !task.windowEnd().isAfter(today)));
        var myTrip = read("myPutawayTrip", failed, can(user, PUTAWAY_TRIPS, PUTAWAY_TRIPS),
                () -> inventory.openTripOf(me, warehouseId).orElse(null));
        var mySession = read("myPackingSession", failed, can(user, PACKAGES, PACKING),
                () -> fulfillment.packingSessionOf(user, warehouseId).orElse(null));
        var myCounts = read("myCycleCounts", failed, can(user, CYCLE_COUNTS, CYCLE_COUNTS), () -> section(
                inventory.countsAssignedTo(me, warehouseId, OWN_ROWS), Severity.WARN,
                count -> count.plannedDate() != null && !count.plannedDate().isAfter(today)));
        var putaway = read("putawayWaiting", failed, can(user, PUTAWAY_TASKS, PUTAWAY_TASKS), () -> section(
                inventory.putawayWaiting(warehouseId, rows), Severity.WARN, card -> false));
        var packing = read("packingQueue", failed, can(user, PACKAGES, PACKING), () -> section(
                fulfillment.packingQueue(user, warehouseId, rows), Severity.WARN, card -> false));
        var putBacks = read("putBacks", failed, can(user, PICKING, PICKING), () -> section(
                fulfillment.putBacks(user, warehouseId, rows), Severity.WARN, card -> false));
        var drafts = read("receiptsInProgress", failed, can(user, GOODS_RECEIPTS, GOODS_RECEIPTS), () -> section(
                receipts.receipts(List.of("DRAFT"), null, warehouseId, rows)
                        .map(receipt -> namesProducers ? receipt : withoutProducer(receipt)), Severity.INFO,
                receipt -> false));
        var loads = read("loadsToLoad", failed, can(user, SHIPMENTS, DISPATCH), () -> {
            PageResponse<FulfillmentFloorQueries.LoadCard> page = fulfillment.loadsToLoad(warehouseId, rows);
            // A trip with its vehicle and driver (XR-2), or a truck at the dock of before, is a call to act - print its
            // documents and hand it over; one only planned is not yet.
            boolean loading = page.items().stream().anyMatch(load -> "LOADING".equals(load.status())
                    || "ASSIGNED".equals(load.status()));
            return section(page, loading ? Severity.WARN : Severity.INFO, load -> false);
        });
        var incoming = read("incomingProduction", failed, user.can(PRODUCTION_ORDERS, Action.READ), () -> section(
                productionOrders.followUps(today, ARRIVING_WITHIN_DAYS, warehouseId, rows)
                        .map(WarehouseFloorService::incoming), Severity.INFO,
                order -> "LATE".equals(order.reason()) || "PRODUCER_OVERDUE".equals(order.reason())));
        var shift = read("myShift", failed, true, () -> {
            var picking = fulfillment.shiftOf(me, warehouseId, dayStart, dayEnd);
            var stock = inventory.shiftOf(me, warehouseId, dayStart, dayEnd);
            return new WarehouseFloor.Shift(stock.receivedCartons(), stock.returnedCartons(), stock.putAwayCartons(),
                    picking.pickedCartons(), picking.checkedCartons(), picking.labeledCartons(),
                    picking.putBackCartons(), stock.countedCartons());
        });
        return new WarehouseFloor(now, today, new WarehouseFloor.Warehouse(warehouse.id(), warehouse.prefix(),
                warehouse.name()), myPickTasks, myTrip, mySession, myCounts, putaway, packing, putBacks, drafts,
                loads, incoming, shift, failed);
    }

    private enum Severity { INFO, WARN, CRITICAL }

    /** The screen's read and the step that acts on it: READ of the first, UPDATE of the second. */
    private static boolean can(CurrentUser user, String readResource, String actResource) {
        return user.can(readResource, Action.READ) && user.can(actResource, Action.UPDATE);
    }

    private static <T> T read(String key, List<String> failed, boolean allowed, Supplier<T> read) {
        if (!allowed) {
            return null;
        }
        try {
            return read.get();
        } catch (RuntimeException e) {
            log.warn("Warehouse floor section {} could not be read", key, e);
            failed.add(key);
            return null;
        }
    }

    /**
     * A page as a section: INFO when nothing waits, CRITICAL when a listed item is {@code urgent}, else {@code base}.
     */
    private static <T> WarehouseFloor.Section<T> section(PageResponse<T> page, Severity base, Predicate<T> urgent) {
        int pressing = (int) page.items().stream().filter(urgent).count();
        Severity severity = page.totalElements() == 0 ? Severity.INFO : pressing > 0 ? Severity.CRITICAL : base;
        return new WarehouseFloor.Section<>(page.totalElements(), severity.name(), pressing, page.items());
    }

    private static GoodsReceiptSummary withoutProducer(GoodsReceiptSummary receipt) {
        return new GoodsReceiptSummary(receipt.receiptId(), receipt.number(), receipt.receiptType(),
                receipt.productionOrderCode(), null, receipt.warehouseCode(), receipt.status(), receipt.receivedAt(),
                receipt.confirmedAt(), receipt.closedAt());
    }

    private static WarehouseFloor.IncomingProduction incoming(ProductionOrderQueries.FollowUp followUp) {
        ProductionOrderQueries.ProductionOrderRow order = followUp.order();
        // The producer's name is left out: it is production-dispatch:READ's (G-2 / B6), and the floor needs the goods.
        return new WarehouseFloor.IncomingProduction(order.id(), order.code(), order.status(),
                order.salesOrderNumber(), order.deliveryBatchSeq(), order.needByDate(),
                order.expectedCompletionDate(), followUp.reason().name(), followUp.daysLate(), order.cartons(),
                order.receivedCartons(), order.lines().stream().map(line -> new WarehouseFloor.IncomingProduction.Line(
                        line.sku(), line.cartons(), line.unitsPerCarton(), line.receivedCartons())).toList());
    }
}
