package com.stockflow.inventory.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.StockPackageView;
import com.stockflow.inventory.internal.domain.PutawayRanker;
import com.stockflow.inventory.internal.domain.StockPackage;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.domain.StockPackageRepository;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.CartonLoad;
import com.stockflow.inventory.internal.service.BinSuggestionInputs.Reserved;
import com.stockflow.warehouse.api.PutawayTaskView;
import com.stockflow.warehouse.api.PutawayTasks;
import com.stockflow.warehouse.api.PutawayTripView;
import com.stockflow.warehouse.api.PutawayTrips;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Putting away by the cart (kltn-docs 05 §4.5; Jira SCRUM-531): a clerk scans cartons onto a cart, sets off, and the
 * system gives every carton a bin, holds the space and orders the stops. The warehouse module keeps the trip
 * ({@link PutawayTrips}); which bin takes which carton is a fact of the stock, so it is decided here, with the very
 * rules a single putaway is suggested by ({@link PutawayService#suggest}).
 *
 * <p><b>Assigning the cart</b> ({@link #start}). Cartons are taken lot by lot, in the order each lot first came onto
 * the cart, so the cartons of one lot get their bins one after another (05 §4.5 step 13). Each is given the first
 * bin the ranking offers; what it takes there counts as taken for the next carton, so two cartons are never given
 * the same free space. The space other trips hold counts as taken too (BR-16). A carton no bin takes is given the
 * warehouse's OVERFLOW area (BR-13), or nothing when the warehouse has none.</p>
 *
 * <p><b>Putting a carton away</b> is {@link PutawayService#confirm}, unchanged: the bin scanned is judged by the hard
 * rules whether it is the one assigned or not (BR-07, BR-09), and a hold is not a lock (BR-16). The trip is told by
 * the putaway itself, so a carton of a cart put away from the single-task screen leaves its cart all the same.</p>
 *
 * <p>Lock order: the trip row first, then whatever a putaway locks (task row, bin, SKU, carton).</p>
 *
 * <p>A trip is worked by its own clerk; a warehouse manager may close one left behind (05 §4.5 step 17), which the
 * controller lets through under its own permission.</p>
 */
@Service
public class PutawayTripService {

    private final PutawayTrips trips;
    private final PutawayTasks tasks;
    private final PutawayService putaway;
    private final WarehouseService warehouses;
    private final StockPackageRepository stockPackages;
    private final BinOccupancyQuery occupancy;
    private final BinSuggestionInputs inputs;
    private final com.stockflow.inventory.internal.repository.DispatchReturnQueries dispatchReturns;
    private final org.springframework.beans.factory.ObjectProvider<com.stockflow.inventory.api.HeldOrders> heldOrders;

    public PutawayTripService(PutawayTrips trips, PutawayTasks tasks, PutawayService putaway,
                              WarehouseService warehouses, StockPackageRepository stockPackages,
                              BinOccupancyQuery occupancy, BinSuggestionInputs inputs,
                              com.stockflow.inventory.internal.repository.DispatchReturnQueries dispatchReturns,
                              org.springframework.beans.factory.ObjectProvider<com.stockflow.inventory.api.HeldOrders>
                                      heldOrders) {
        this.dispatchReturns = dispatchReturns;
        this.heldOrders = heldOrders;
        this.inputs = inputs;
        this.trips = trips;
        this.tasks = tasks;
        this.putaway = putaway;
        this.warehouses = warehouses;
        this.stockPackages = stockPackages;
        this.occupancy = occupancy;
    }

    /**
     * @param startLocationCode  the source area the route starts from; null until the trip set off
     * @param originLocationCode where the stops still to visit were ordered from - the last carton's bin, else the
     *                           start area - with its point; the first stop's path starts there (issue #410)
     * @param stops              the places still to visit, in order; empty unless the trip is on its way
     */
    public record TripView(UUID id, UUID warehouseId, UUID operatorId, String status, String startLocationCode,
                           BigDecimal startX, BigDecimal startY, String originLocationCode, BigDecimal originX,
                           BigDecimal originY, Instant startedAt, Instant lastActivityAt, Instant closedAt,
                           UUID closedBy, List<CartonView> cartons, List<StopView> stops) {
    }

    /**
     * @param status               {@code ON_CART}, {@code PLACED} or {@code RETURNED}
     * @param assignedLocationCode the bin (or OVERFLOW area) given when the trip set off; null before
     * @param holding              whether its space there is still held
     */
    public record CartonView(UUID putawayTaskId, String lpn, String sku, String lotNumber, String status,
                             String assignedLocationCode, Integer stopSequence, boolean holding, Instant loadedAt,
                             Instant placedAt) {
    }

    /**
     * A stop of the route: where to stand, the cartons to put there, and the line to walk to it.
     *
     * @param path round shelves, walls and closed doors, both ends included; null when none can be drawn
     */
    public record StopView(int sequence, String locationCode, BigDecimal x, BigDecimal y, List<String> lpns,
                           List<PutawayTripView.MapPoint> path) {
    }

    /**
     * Opens a trip in a warehouse for the caller.
     *
     * @throws BusinessException 403 for a warehouse the caller is not assigned to; {@code PUTAWAY_TRIP_ALREADY_OPEN}
     */
    @Transactional
    public TripView open(UUID warehouseId, UUID actorId) {
        WarehouseScope.requireWarehouse(warehouseId);
        if (warehouses.findWarehouse(warehouseId).isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "No warehouse " + warehouseId);
        }
        return view(trips.open(warehouseId, actorId));
    }

    /** The caller's open trip, if any. */
    @Transactional(readOnly = true)
    public Optional<TripView> current(UUID actorId) {
        return trips.openTripOf(actorId).map(this::view);
    }

    /** @throws BusinessException {@code PUTAWAY_TRIP_NOT_FOUND}; 403 for a trip of another warehouse */
    @Transactional(readOnly = true)
    public TripView get(UUID tripId) {
        PutawayTripView trip = trips.find(tripId).orElseThrow(() -> new BusinessException(
                ErrorCode.PUTAWAY_TRIP_NOT_FOUND, "Putaway trip " + tripId + " not found"));
        WarehouseScope.requireWarehouse(trip.warehouseId());
        return view(trip);
    }

    /**
     * Scans a carton onto the cart (05 §4.5 step 12): one with a pending putaway task, standing in the trip's
     * warehouse, on nobody else's cart.
     *
     * @throws BusinessException {@code PUTAWAY_TRIP_NOT_YOURS}; {@code STOCK_PACKAGE_NOT_FOUND};
     *         {@code PUTAWAY_TASK_NOT_FOUND} for a carton with no open task; {@code MOVE_ACROSS_WAREHOUSES};
     *         {@code PUTAWAY_TASK_ON_ANOTHER_TRIP}; {@code PUTAWAY_TRIP_INVALID_STATE} once the cart has left
     */
    @Transactional
    public TripView load(UUID tripId, String lpn, UUID actorId) {
        PutawayTripView trip = own(trips.lockForUpdate(tripId), actorId);
        StockPackage carton = carton(lpn);
        PutawayTaskView task = tasks.openTaskOf(carton.id().value()).orElseThrow(() -> new BusinessException(
                ErrorCode.PUTAWAY_TASK_NOT_FOUND, "Carton %s has no putaway task waiting".formatted(carton.lpn())));
        if (carton.isHeld()) {
            // WF-05 redelivery (2026-12-02): allocated to its order's redelivery, it is picked where it stands.
            throw new BusinessException(ErrorCode.STOCK_PACKAGE_HELD, ("Carton %s is allocated to its order's "
                    + "redelivery and is picked from where it stands; it is not put away").formatted(carton.lpn()),
                    List.of(), Map.of("lpn", carton.lpn()));
        }
        StorageLocationView stands = warehouses.findLocation(carton.location().code()).orElseThrow(() ->
                new BusinessException(ErrorCode.LOCATION_NOT_FOUND, "No location " + carton.location().code()));
        if (!trip.warehouseId().equals(stands.warehouseId())) {
            throw new BusinessException(ErrorCode.MOVE_ACROSS_WAREHOUSES,
                    "Carton %s stands in another warehouse than this trip".formatted(carton.lpn()));
        }
        return view(trips.load(tripId, task.id()));
    }

    /** Takes a carton off the cart before setting off. */
    @Transactional
    public TripView unload(UUID tripId, String lpn, UUID actorId) {
        own(trips.lockForUpdate(tripId), actorId);
        return view(trips.unload(tripId, taskOnCart(tripId, lpn).id()));
    }

    /**
     * Sets off (05 §4.5 steps 13-14): assigns a bin to every carton on the cart, holds the space and orders the stops.
     *
     * @throws BusinessException {@code PUTAWAY_TRIP_NOT_YOURS}, {@code PUTAWAY_TRIP_EMPTY},
     *         {@code PUTAWAY_TRIP_INVALID_STATE}
     */
    @Transactional
    public TripView start(UUID tripId, UUID actorId) {
        PutawayTripView trip = own(trips.lockForUpdate(tripId), actorId);
        List<PutawayTripView.Carton> cart = trip.cartons().stream().filter(c -> "ON_CART".equals(c.status())).toList();
        Map<UUID, PutawayTaskView> taskOf = new LinkedHashMap<>();
        for (PutawayTripView.Carton c : cart) {
            tasks.find(c.putawayTaskId()).ifPresent(task -> taskOf.put(task.id(), task));
        }
        Map<UUID, StockPackage> cartonOf = cartonsOf(taskOf.values());

        Map<UUID, UUID> assigned = assign(trip.warehouseId(), new ArrayList<>(taskOf.values()));

        // The route starts where the last carton came from (05 §4.5 step 14).
        UUID startLocationId = cart.stream().max(Comparator.comparing(PutawayTripView.Carton::loadedAt))
                .map(last -> taskOf.get(last.putawayTaskId()))
                .map(task -> cartonOf.get(task.stockPackageId()))
                .flatMap(carton -> warehouses.findLocation(carton.location().code()))
                .map(StorageLocationView::id).orElse(null);
        return view(trips.start(tripId, assigned, startLocationId));
    }

    /**
     * Gives each carton of the cart a location: the best bin the ranking offers once the space held by other trips
     * and given to the cartons before it is counted as taken, else the OVERFLOW area. Cartons of one lot follow one
     * another.
     */
    private Map<UUID, UUID> assign(UUID warehouseId, List<PutawayTaskView> cart) {
        Map<UUID, CartonLoad> loads = occupancy.loadsOf(cart.stream().map(PutawayTaskView::stockPackageId).toList());
        Map<UUID, String> lotOf = new HashMap<>();
        cart.forEach(task -> lotOf.put(task.id(), putaway.lotOfTask(task)));
        // Lot by lot, each lot where its first carton came onto the cart.
        Map<String, List<PutawayTaskView>> byLot = new LinkedHashMap<>();
        for (PutawayTaskView task : cart) {
            String lot = lotOf.get(task.id());
            byLot.computeIfAbsent(task.sku() + "|" + (lot == null ? task.id() : lot), key -> new ArrayList<>())
                    .add(task);
        }
        // Every hold in the warehouse is another trip's: this one is still LOADING and holds nothing yet.
        List<Reserved> reserved = new ArrayList<>(inputs.heldByTrips(warehouseId, null));
        Map<String, UUID> binIds = warehouses.putawayCandidates(warehouseId).stream()
                .collect(Collectors.toMap(c -> c.locationCode(), c -> c.locationId(), (a, b) -> a));
        UUID overflow = overflowArea(warehouseId);

        Map<UUID, UUID> assigned = new HashMap<>();
        for (List<PutawayTaskView> lot : byLot.values()) {
            for (PutawayTaskView task : lot) {
                List<PutawayRanker.Suggestion> bins = putaway.suggest(warehouseId, task, lotOf.get(task.id()),
                        reserved);
                if (bins.isEmpty()) {
                    if (overflow != null) {
                        assigned.put(task.id(), overflow);
                    }
                    continue;
                }
                String code = bins.get(0).locationCode();
                assigned.put(task.id(), binIds.get(code));
                CartonLoad load = loads.get(task.stockPackageId());
                if (load != null) {
                    reserved.add(new Reserved(code, load.sku(), lotOf.get(task.id()), load.units(), load.volumeM3(),
                            load.weightKg()));
                }
            }
        }
        return assigned;
    }

    /** The first usable OVERFLOW area of the warehouse by code; null when it has none. */
    private UUID overflowArea(UUID warehouseId) {
        return warehouses.areasOf(warehouseId, StorageLocationView.AreaType.OVERFLOW).stream()
                .filter(StorageLocationView::usable)
                .min(Comparator.comparing(StorageLocationView::locationCode))
                .map(StorageLocationView::id).orElse(null);
    }

    /**
     * Puts a carton of the cart into the scanned bin (05 §4.5 step 15): the assigned one or any other that takes it.
     * The trip is {@code COMPLETED} with its last carton.
     *
     * @throws BusinessException {@code PUTAWAY_TRIP_NOT_YOURS}; {@code PUTAWAY_TRIP_INVALID_STATE} before the cart
     *         left; {@code PUTAWAY_CARTON_NOT_ON_TRIP}; and every refusal of {@link PutawayService#confirm}
     */
    @Transactional
    public TripView place(UUID tripId, String locationCode, String lpn, UUID actorId) {
        PutawayTripView trip = own(trips.lockForUpdate(tripId), actorId);
        if (!"IN_PROGRESS".equals(trip.status())) {
            throw new BusinessException(ErrorCode.PUTAWAY_TRIP_INVALID_STATE,
                    "Putaway trip %s is %s; set off before putting cartons away".formatted(tripId, trip.status()));
        }
        PutawayTaskView task = taskOnCart(tripId, lpn);
        putaway.confirm(task.id(), locationCode, lpn, actorId);
        return view(trips.find(tripId).orElseThrow());
    }

    /**
     * Gives a carton on its way another bin (05 §4.5 step 15: the assigned one was refused when scanned): the best the
     * ranking offers now, the bin it had left out; the OVERFLOW area when no bin takes it.
     */
    @Transactional
    public TripView reassign(UUID tripId, String lpn, UUID actorId) {
        PutawayTripView trip = own(trips.lockForUpdate(tripId), actorId);
        PutawayTaskView task = taskOnCart(tripId, lpn);
        UUID current = trip.onCart(task.id()).map(PutawayTripView.Carton::assignedLocationId).orElse(null);
        String currentCode = current == null ? null
                : warehouses.findLocation(current).map(StorageLocationView::locationCode).orElse(null);
        Map<String, UUID> binIds = warehouses.putawayCandidates(trip.warehouseId()).stream()
                .collect(Collectors.toMap(c -> c.locationCode(), c -> c.locationId(), (a, b) -> a));
        UUID next = putaway.suggest(trip.warehouseId(), task, putaway.lotOfTask(task),
                        inputs.heldByTrips(trip.warehouseId(), task.id())).stream()
                .map(PutawayRanker.Suggestion::locationCode)
                .filter(code -> !code.equals(currentCode))
                .findFirst().map(binIds::get)
                .orElseGet(() -> overflowArea(trip.warehouseId()));
        return view(trips.reassign(tripId, task.id(), next));
    }

    /**
     * Ends the trip (05 §4.5 step 17): what is still on the cart goes back, its tasks pending.
     *
     * @param forAnother a warehouse manager closing a clerk's trip; otherwise only the trip's own clerk
     */
    @Transactional
    public TripView close(UUID tripId, UUID actorId, boolean forAnother) {
        PutawayTripView trip = trips.lockForUpdate(tripId);
        WarehouseScope.requireWarehouse(trip.warehouseId());
        if (!forAnother) {
            own(trip, actorId);
        }
        return view(trips.close(tripId, actorId));
    }

    // ------------------------------------------------------------------ WF-05 redelivery (team decision 2026-12-02)

    /**
     * An order ON_HOLD whose cartons a carrier brought back wait in a dispatch area of the warehouse, with those cartons.
     *
     * @param locations the dispatch areas they wait in, by code
     * @param eligible  how many may go onto a cart now: their task waits and no other open trip carries them (this trip's
     *                  cartons are counted in {@code onThisTrip} instead)
     */
    public record HeldOrderView(UUID orderId, String orderNumber, String status, String holdReason, int eligible,
                                int onThisTrip, List<String> locations, List<HeldCartonView> cartons) {
    }

    /**
     * A carton of a held order, waiting in a dispatch area.
     *
     * @param state {@code ELIGIBLE} (its task waits; scan it onto the cart), {@code ON_THIS_TRIP} (already on the cart
     *              of the trip asked about) or {@code ON_ANOTHER_TRIP} (on another open trip's cart; not offered)
     */
    public record HeldCartonView(UUID putawayTaskId, String lpn, String sku, String lotNumber, int quantity,
                                 String locationCode, String state) {
    }

    /**
     * The orders ON_HOLD with cartons a carrier brought back waiting in a dispatch area of {@code warehouseId}, for the
     * warehouse manager planning a putaway trip (05 §4.5 as amended by WF-05 redelivery, 2026-12-02). A carton counts
     * while its {@code CARRIER_RETURN} task waits (PENDING), it stands AVAILABLE in a DISPATCH area of that warehouse,
     * and its latest return receipt names the order; an order with no such carton is not listed - goods still on their
     * way back, or already put away, give nothing to scan. Putting them away is optional: the order stays ON_HOLD
     * whatever is done here. The scan itself is {@link #load}, with every rule it has.
     *
     * @param tripId the caller's trip being loaded, whose cartons are marked {@code ON_THIS_TRIP}; null for none
     * @throws BusinessException 403 for a warehouse the caller is not assigned to
     */
    @Transactional(readOnly = true)
    public List<HeldOrderView> heldOrders(UUID warehouseId, UUID tripId) {
        WarehouseScope.requireWarehouse(warehouseId);
        Map<UUID, PutawayTaskView> waiting = new LinkedHashMap<>();
        tasks.openTasks().stream()
                .filter(task -> task.source() == com.stockflow.warehouse.api.PutawaySource.CARRIER_RETURN)
                .filter(task -> "PENDING".equals(task.status()) && task.stockPackageId() != null)
                .forEach(task -> waiting.put(task.stockPackageId(), task));
        if (waiting.isEmpty()) {
            return List.of();
        }
        List<com.stockflow.inventory.internal.repository.DispatchReturnQueries.ReturnedCarton> cartons =
                dispatchReturns.returnedCartons(waiting.keySet());
        Map<String, Optional<StorageLocationView>> placeOf = new HashMap<>();
        List<com.stockflow.inventory.internal.repository.DispatchReturnQueries.ReturnedCarton> here = cartons.stream()
                .filter(c -> placeOf.computeIfAbsent(c.locationCode(), warehouses::findLocation)
                        .filter(view -> warehouseId.equals(view.warehouseId())
                                && view.areaType() == StorageLocationView.AreaType.DISPATCH).isPresent())
                .toList();
        com.stockflow.inventory.api.HeldOrders lookup = heldOrders.getIfAvailable();
        Map<UUID, com.stockflow.inventory.api.HeldOrders.HeldOrder> orders = lookup == null || here.isEmpty()
                ? Map.of() : lookup.ordersOf(here.stream()
                .map(com.stockflow.inventory.internal.repository.DispatchReturnQueries.ReturnedCarton::orderId)
                .collect(Collectors.toSet()));
        Map<UUID, List<HeldCartonView>> byOrder = new LinkedHashMap<>();
        for (var carton : here) {
            var order = orders.get(carton.orderId());
            if (order == null || !"ON_HOLD".equals(order.status())) {
                continue;
            }
            PutawayTaskView task = waiting.get(carton.stockPackageId());
            UUID carrying = trips.openTripCarrying(task.id()).orElse(null);
            String state = carrying == null ? "ELIGIBLE"
                    : carrying.equals(tripId) ? "ON_THIS_TRIP" : "ON_ANOTHER_TRIP";
            byOrder.computeIfAbsent(carton.orderId(), id -> new ArrayList<>()).add(new HeldCartonView(task.id(),
                    carton.lpn(), carton.sku(), carton.lotNumber(), carton.quantity(), carton.locationCode(), state));
        }
        return byOrder.entrySet().stream().map(entry -> {
            var order = orders.get(entry.getKey());
            List<HeldCartonView> of = entry.getValue();
            return new HeldOrderView(order.orderId(), order.orderNumber(), order.status(), order.holdReason(),
                    (int) of.stream().filter(c -> "ELIGIBLE".equals(c.state())).count(),
                    (int) of.stream().filter(c -> "ON_THIS_TRIP".equals(c.state())).count(),
                    of.stream().map(HeldCartonView::locationCode).distinct().sorted().toList(), of);
        }).filter(view -> view.eligible() + view.onThisTrip() > 0)
                .sorted(Comparator.comparing(HeldOrderView::orderNumber)).toList();
    }

    /**
     * The bins a carton of the cart may be put into, with what is free in each for it (05 §4.4, 06 §4.4): the putaway
     * ranking, the space other cartons hold - this trip's others included - counted as taken, so cartons of one trip are
     * never offered the same free space twice. Volume is in m³ (06 BR-01), weight in kg.
     *
     * @param assignedLocationCode the bin (or OVERFLOW area) the trip gave the carton - the default choice
     * @param cartonVolumeM3       what the carton itself takes
     * @param options              best first; the assigned one is among them while it still takes the carton
     */
    public record CartonBinOptions(UUID putawayTaskId, String lpn, String assignedLocationCode,
                                   BigDecimal cartonVolumeM3, List<BinOption> options) {
    }

    /** A bin offered for a carton, and what is free in it for that carton. Null free figures: an area, unmeasured. */
    public record BinOption(String locationCode, String reason, BigDecimal freeVolumeM3, BigDecimal freeWeightKg,
                            boolean assigned) {
    }

    /** At most this many bins are offered per carton, the assigned one aside. */
    static final int MAX_BIN_OPTIONS = 20;

    /**
     * The choices of bin for every carton still on the cart of a trip on its way (05 §4.5 step 15; the web screen picks
     * a bin per carton instead of scanning one). Read only: the choice is {@link #assignBin}, the putaway
     * {@link #place}, where the bin is judged again under its lock - the backend is the judge of capacity.
     *
     * @throws BusinessException {@code PUTAWAY_TRIP_NOT_FOUND}; 403 for a trip of another warehouse
     */
    @Transactional(readOnly = true)
    public List<CartonBinOptions> binOptions(UUID tripId) {
        PutawayTripView trip = trips.find(tripId).orElseThrow(() -> new BusinessException(
                ErrorCode.PUTAWAY_TRIP_NOT_FOUND, "Putaway trip " + tripId + " not found"));
        WarehouseScope.requireWarehouse(trip.warehouseId());
        List<PutawayTripView.Carton> onCart = trip.cartons().stream().filter(c -> "ON_CART".equals(c.status()))
                .toList();
        if (onCart.isEmpty()) {
            return List.of();
        }
        Map<UUID, PutawayTaskView> taskOf = new LinkedHashMap<>();
        onCart.forEach(c -> tasks.find(c.putawayTaskId()).ifPresent(task -> taskOf.put(task.id(), task)));
        Map<UUID, StockPackage> cartonOf = cartonsOf(taskOf.values());
        Map<UUID, CartonLoad> loads = occupancy.loadsOf(cartonOf.keySet());
        List<CartonBinOptions> result = new ArrayList<>();
        for (PutawayTripView.Carton c : onCart) {
            PutawayTaskView task = taskOf.get(c.putawayTaskId());
            if (task == null) {
                continue;
            }
            StockPackage carton = cartonOf.get(task.stockPackageId());
            String assigned = c.assignedLocationId() == null ? null
                    : warehouses.findLocation(c.assignedLocationId()).map(StorageLocationView::locationCode)
                    .orElse(null);
            List<PutawayRanker.Suggestion> ranked = putaway.suggest(trip.warehouseId(), task,
                    putaway.lotOfTask(task), inputs.heldByTrips(trip.warehouseId(), task.id()));
            List<BinOption> options = new ArrayList<>();
            ranked.stream().limit(MAX_BIN_OPTIONS).forEach(s -> options.add(new BinOption(s.locationCode(),
                    s.reason().name(), s.freeVolumeM3(), s.freeWeightKg(), s.locationCode().equals(assigned))));
            if (assigned != null && options.stream().noneMatch(BinOption::assigned)) {
                ranked.stream().filter(s -> s.locationCode().equals(assigned)).findFirst().ifPresentOrElse(
                        s -> options.addFirst(new BinOption(s.locationCode(), s.reason().name(), s.freeVolumeM3(),
                                s.freeWeightKg(), true)),
                        () -> {
                            // Not a bin that takes it now: the OVERFLOW area it was given when no bin did, or a bin
                            // filled since - offered as given, for the scan to judge.
                            if (ranked.isEmpty()) {
                                options.add(new BinOption(assigned, "OVERFLOW", null, null, true));
                            }
                        });
            }
            CartonLoad load = carton == null ? null : loads.get(carton.id().value());
            result.add(new CartonBinOptions(task.id(), carton == null ? null : carton.lpn(), assigned,
                    load == null ? null : load.volumeM3(), options));
        }
        return result;
    }

    /**
     * Gives a carton on the cart the bin the warehouse manager chose (the web screen's per-carton choice): its hold moves
     * there and the stops are ordered again. Only a bin the ranking offers it now - fitting it, with room for it once
     * the space held for every other carton is counted - or the OVERFLOW area when no bin takes it; the same rules
     * {@link #place} applies again at the putaway, under the bin's lock.
     *
     * @throws BusinessException {@code PUTAWAY_TRIP_NOT_YOURS}; {@code PUTAWAY_TRIP_INVALID_STATE} before the cart left;
     *         {@code PUTAWAY_CARTON_NOT_ON_TRIP}; {@code LOCATION_NOT_FOUND}; {@code LOCATION_CAPACITY_EXCEEDED} for a
     *         bin that no longer has room for it; {@code LOCATION_NOT_USABLE} for any other place
     */
    @Transactional
    public TripView assignBin(UUID tripId, String lpn, String locationCode, UUID actorId) {
        PutawayTripView trip = own(trips.lockForUpdate(tripId), actorId);
        if (!"IN_PROGRESS".equals(trip.status())) {
            throw new BusinessException(ErrorCode.PUTAWAY_TRIP_INVALID_STATE,
                    "Putaway trip %s is %s; bins are chosen once it set off".formatted(tripId, trip.status()));
        }
        PutawayTaskView task = taskOnCart(tripId, lpn);
        String code = locationCode == null ? "" : locationCode.strip();
        StorageLocationView target = warehouses.findLocation(code).orElseThrow(() ->
                new BusinessException(ErrorCode.LOCATION_NOT_FOUND, "No location " + code));
        List<PutawayRanker.Suggestion> ranked = putaway.suggest(trip.warehouseId(), task, putaway.lotOfTask(task),
                inputs.heldByTrips(trip.warehouseId(), task.id()));
        boolean offered = ranked.stream().anyMatch(s -> s.locationCode().equals(target.locationCode()));
        boolean overflow = target.kind() == StorageLocationView.Kind.AREA
                && target.areaType() == StorageLocationView.AreaType.OVERFLOW && ranked.isEmpty()
                && trip.warehouseId().equals(target.warehouseId()) && target.usable();
        if (!offered && !overflow) {
            boolean aBin = target.kind() == StorageLocationView.Kind.BIN
                    && trip.warehouseId().equals(target.warehouseId())
                    && warehouses.putawayCandidate(trip.warehouseId(), target.locationCode()).isPresent();
            throw aBin ? new BusinessException(ErrorCode.LOCATION_CAPACITY_EXCEEDED, ("%s has no room left for %s once "
                    + "the space held for other cartons is counted").formatted(target.locationCode(), lpn))
                    : new BusinessException(ErrorCode.LOCATION_NOT_USABLE,
                    "%s does not take %s".formatted(target.locationCode(), lpn));
        }
        return view(trips.reassign(tripId, task.id(), target.id()));
    }

    /** The trip, for its own clerk still assigned to its warehouse; anybody else is refused. */
    private static PutawayTripView own(PutawayTripView trip, UUID actorId) {
        WarehouseScope.requireWarehouse(trip.warehouseId());
        if (!trip.operatorId().equals(actorId)) {
            throw new BusinessException(ErrorCode.PUTAWAY_TRIP_NOT_YOURS,
                    "Putaway trip " + trip.id() + " belongs to another clerk");
        }
        return trip;
    }

    /**
     * The scanned carton. One standing in a warehouse the caller is not assigned to is answered as not found (BR-SEC-002,
     * as {@code CycleCountCountingService.addLine} does): what comes next - whether it waits for putaway, whether it is
     * on a cart - is not the caller's to learn of another warehouse's carton.
     */
    private StockPackage carton(String lpn) {
        String normal = StockPackageView.normalLpn(lpn);
        return (normal == null ? Optional.<StockPackage>empty() : stockPackages.findByLpn(normal))
                .filter(found -> WarehouseScope.restriction()
                        .map(allowed -> allowed.prefixes().contains(WarehouseScope.prefixOf(found.location().code())))
                        .orElse(true))
                .orElseThrow(() -> new BusinessException(ErrorCode.STOCK_PACKAGE_NOT_FOUND, "No carton " + lpn));
    }

    /** The task of the scanned carton, which must be on this trip's cart. */
    private PutawayTaskView taskOnCart(UUID tripId, String lpn) {
        StockPackage carton = carton(lpn);
        PutawayTripView trip = trips.find(tripId).orElseThrow();
        return tasks.openTaskOf(carton.id().value())
                .filter(task -> trip.onCart(task.id()).isPresent())
                .orElseThrow(() -> new BusinessException(ErrorCode.PUTAWAY_CARTON_NOT_ON_TRIP,
                        "Carton %s is not on the cart of this trip".formatted(carton.lpn())));
    }

    private Map<UUID, StockPackage> cartonsOf(java.util.Collection<PutawayTaskView> found) {
        return stockPackages.findAllById(found.stream().map(PutawayTaskView::stockPackageId)
                        .filter(java.util.Objects::nonNull).distinct().map(StockPackageId::new).toList()).stream()
                .collect(Collectors.toMap(c -> c.id().value(), Function.identity()));
    }

    private TripView view(PutawayTripView trip) {
        Map<UUID, PutawayTaskView> taskOf = new HashMap<>();
        trip.cartons().forEach(c -> tasks.find(c.putawayTaskId()).ifPresent(task -> taskOf.put(task.id(), task)));
        Map<UUID, StockPackage> cartonOf = cartonsOf(taskOf.values());
        Map<UUID, CartonLoad> loads = occupancy.loadsOf(cartonOf.keySet());
        Map<UUID, String> codeOf = new HashMap<>();
        Function<UUID, String> code = id -> id == null ? null : codeOf.computeIfAbsent(id,
                location -> warehouses.findLocation(location).map(StorageLocationView::locationCode).orElse(null));

        List<CartonView> cartons = trip.cartons().stream().map(c -> {
            PutawayTaskView task = taskOf.get(c.putawayTaskId());
            StockPackage carton = task == null ? null : cartonOf.get(task.stockPackageId());
            CartonLoad load = carton == null ? null : loads.get(carton.id().value());
            return new CartonView(c.putawayTaskId(), carton == null ? null : carton.lpn(),
                    task == null ? null : task.sku(), load == null ? null : load.lotNumber(), c.status(),
                    code.apply(c.assignedLocationId()), c.stopSequence(), c.holding(), c.loadedAt(), c.placedAt());
        }).toList();
        List<StopView> stops = trip.stops().stream().map(stop -> new StopView(stop.sequence(), stop.locationCode(),
                stop.x(), stop.y(), cartons.stream()
                .filter(c -> "ON_CART".equals(c.status()) && stop.locationCode().equals(c.assignedLocationCode()))
                .map(CartonView::lpn).toList(), stop.path())).toList();
        return new TripView(trip.id(), trip.warehouseId(), trip.operatorId(), trip.status(),
                code.apply(trip.startLocationId()), trip.startX(), trip.startY(),
                code.apply(trip.originLocationId()), trip.originX(), trip.originY(), trip.startedAt(),
                trip.lastActivityAt(), trip.closedAt(), trip.closedBy(), cartons, stops);
    }
}
