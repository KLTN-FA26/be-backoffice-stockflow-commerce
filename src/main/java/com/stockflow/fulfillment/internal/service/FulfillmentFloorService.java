package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.fulfillment.api.FulfillmentFloorQueries;
import com.stockflow.fulfillment.api.PickDestination;
import com.stockflow.fulfillment.internal.repository.PickingFloorReads;
import com.stockflow.order.api.DeliveryBatchWindows;
import com.stockflow.order.api.OrderHoldState;
import com.stockflow.order.api.OrderService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@link FulfillmentFloorQueries}: the check station's queue, the put-backs and the loads are the screens' own reads
 * ({@link CartonChecks#queue}, {@link PickLists#putBacks}, {@link Dispatching#list}), so the dashboard counts exactly
 * what the screen it links to lists; only a picker's own tasks are read here, with their tallies and due dates.
 */
@Service
class FulfillmentFloorService implements FulfillmentFloorQueries {

    /** A person's open tasks are a handful; this bounds the set sorted by due date in memory. */
    private static final int OPEN_TASKS_CAP = 200;
    /** The check sessions in progress read to find the caller's: a station has a few at a time. */
    private static final int SESSIONS_READ = 50;
    /** Loads to load, most advanced first. */
    private static final List<String> LOAD_STATUSES = List.of("LOADING", "VEHICLE_BOOKED", "PLANNED");

    private final PickingFloorReads reads;
    private final DeliveryBatchWindows windows;
    private final OrderService orders;
    private final CartonChecks checks;
    private final PickLists pickLists;
    private final Dispatching dispatching;

    FulfillmentFloorService(PickingFloorReads reads, DeliveryBatchWindows windows, OrderService orders,
                            CartonChecks checks, PickLists pickLists, Dispatching dispatching) {
        this.reads = reads;
        this.windows = windows;
        this.orders = orders;
        this.checks = checks;
        this.pickLists = pickLists;
        this.dispatching = dispatching;
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PickTaskCard> pickTasksOf(UUID userId, UUID warehouseId, int limit) {
        List<PickingFloorReads.OpenTask> open = reads.openTasksOf(userId, warehouseId, OPEN_TASKS_CAP);
        Map<UUID, DeliveryBatchWindows.Window> windowById = windows.of(open.stream()
                .map(PickingFloorReads.OpenTask::deliveryBatchId).filter(Objects::nonNull).toList());
        Map<UUID, OrderHoldState> states = orders.holdStates(open.stream().map(PickingFloorReads.OpenTask::orderId)
                .distinct().toList()).stream().collect(Collectors.toMap(OrderHoldState::orderId, Function.identity(),
                (a, b) -> a));
        List<PickTaskCard> cards = open.stream().map(task -> card(task, windowById.get(task.deliveryBatchId()),
                states.get(task.orderId()))).sorted(Comparator
                // The one in hand first, then the batch whose window ends soonest; without a batch, last.
                .comparing((PickTaskCard card) -> !"PICKING".equals(card.status()))
                .thenComparing(PickTaskCard::windowEnd, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PickTaskCard::assignedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit).toList();
        long total = open.size() < OPEN_TASKS_CAP ? open.size() : reads.countOpenTasksOf(userId, warehouseId);
        return PageResponse.of(cards, 0, limit, total);
    }

    private static PickTaskCard card(PickingFloorReads.OpenTask task, DeliveryBatchWindows.Window window,
                                     OrderHoldState state) {
        return new PickTaskCard(task.taskId(), task.taskNumber(), task.orderId(), task.orderNumber(), task.status(),
                PickDestination.valueOf(task.destination()), task.stagingLocationCode(), task.assignedAt(),
                task.startedAt(), task.cartons(), task.pickedCartons(), task.shortCartons(), task.openCartons(),
                window == null ? null : window.seq(), window == null ? null : window.windowStart(),
                window == null ? null : window.windowEnd(),
                state == null ? null : state.status().name(),
                state == null || state.holdReason() == null ? null : state.holdReason().name());
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PackingCard> packingSessionOf(CurrentUser user, UUID warehouseId) {
        return checks.queue(warehouseId, "IN_PROGRESS", 0, SESSIONS_READ, user).items().stream()
                .filter(row -> user.userId().equals(row.startedBy())).findFirst()
                .map(FulfillmentFloorService::card);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PackingCard> packingQueue(CurrentUser user, UUID warehouseId, int limit) {
        return checks.queue(warehouseId, null, 0, limit, user).map(FulfillmentFloorService::card);
    }

    private static PackingCard card(CartonChecks.QueueRow row) {
        return new PackingCard(row.taskId(), row.taskNumber(), row.orderId(), row.orderNumber(), row.status(),
                row.pickedAt(), row.pickerName(), row.startedBy(), row.startedByName(), row.startedAt(),
                row.cartonCount(), row.checkedCount(), row.labeledCount(), row.holdReason());
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PutBackCard> putBacks(CurrentUser user, UUID warehouseId, int limit) {
        return pickLists.putBacks(warehouseId, 0, limit, user).map(row -> new PutBackCard(row.taskId(),
                row.taskNumber(), row.orderNumber(), row.lineId(), row.sku(), row.lotNumber(), row.lpn(),
                row.fromLocationCode(), row.pickedAt(), row.quarantine(), row.overflowLocationCodes()));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<LoadCard> loadsToLoad(UUID warehouseId, int limit) {
        long total = 0;
        List<LoadCard> cards = new ArrayList<>();
        for (String status : LOAD_STATUSES) {
            PageResponse<Dispatching.LoadRow> page = dispatching.list(warehouseId, status, null, null, 0, limit);
            total += page.totalElements();
            page.items().stream().limit(limit - cards.size()).forEach(row -> cards.add(new LoadCard(row.loadId(),
                    row.code(), row.status(), row.carrierName(), row.vehiclePlate(), row.driverName(),
                    row.shipmentCount(), row.packageCount(), row.loadingStartedAt(), row.loadPlanId(),
                    row.loadPlanCode(), row.vehicleSeq(), row.waybillNo())));
        }
        return PageResponse.of(cards, 0, limit, total);
    }

    @Override
    @Transactional(readOnly = true)
    public Shift shiftOf(UUID userId, UUID warehouseId, Instant from, Instant to) {
        return reads.shiftOf(userId, warehouseId, from, to);
    }
}
