package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.label.ShippingLabelSheet;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.api.PackingCompletion;
import com.stockflow.fulfillment.internal.domain.CartonCheck;
import com.stockflow.fulfillment.internal.domain.PackStatus;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.PickStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.PackJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickLineJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.CartonCheckStore;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickLineJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.CartonRemovals;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderHoldState;
import com.stockflow.order.api.OrderReservations;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.RedeliveryToPick;
import com.stockflow.payment.api.InstallmentStanding;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The carton check and labelling station (team plan 4C-6): see {@link CartonChecks} for the contract and
 * {@link CartonCheck} for the rules. Also completes a session into a shipment ({@link #complete}, for
 * {@code FulfillmentService.completePacking}), stops it when its order is cancelled ({@link #cancelForOrder}), and takes
 * back the cartons of a shipment the warehouse manager cancelled before dispatch ({@link #removeCancelledShipment}).
 *
 * <p><b>Lock order</b>, as everywhere in fulfillment: the pick first ({@code SELECT … FOR UPDATE}), then the order (its
 * service takes the order's row lock: the first label, the completion). The station changes no stock (08 BR-10): a
 * carton left stock when it was picked to the dispatch area, or when its task moved there from the staging area.
 * Cancelling an order takes the order's lock in its own transaction and reaches the pick only afterwards, in the
 * listener.</p>
 *
 * <p>The repack station of before 4C-6 is gone (team plan 4C-7): every parcel a session makes is a shipping carton.</p>
 */
@Service
@Transactional
class CartonCheckService implements CartonChecks {

    private static final Logger log = LoggerFactory.getLogger(CartonCheckService.class);

    /**
     * The order statuses the station may change cartons in: released, picking, or the rest of a split order - and
     * AWAITING_STOCK only when Sales allowed its part held to go first ({@link #workable}; 08 §4.1 step 1).
     */
    private static final Set<OrderStatus> WORKABLE = EnumSet.of(OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING,
            OrderStatus.PARTIALLY_FULFILLED);
    private static final EnumSet<PackStatus> QUEUED = EnumSet.of(PackStatus.PENDING, PackStatus.IN_PROGRESS);
    /** The queue's filter values that stand for more than one check status ({@code status=} on the packing queue). */
    static final String STATUS_ALL = "ALL";
    static final String STATUS_QUEUED = "QUEUED";
    /** Finished checks: the queue shows their task whatever its order became since (packed, shipped, ...). */
    private static final EnumSet<PackStatus> FINISHED = EnumSet.of(PackStatus.COMPLETED, PackStatus.CANCELLED);
    /** The most picked-but-unchecked tasks the queue reads at once; far above what one warehouse has waiting. */
    private static final int QUEUE_WORKING_SET = Pages.MAX_PAGE_SIZE * 10;

    private final PickJpaRepository picks;
    private final PackJpaRepository packs;
    private final PackageJpaRepository packages;
    private final ShipmentJpaRepository shipments;
    private final CartonCheckStore store;
    private final OrderService orders;
    private final PaymentService payments;
    private final IdentityService identities;
    private final WarehouseService warehouses;
    private final ShipmentTimeline timeline;
    private final Clock clock;
    /** The carton spec, the volumetric divisor, and whether a load plan holds a carton. */
    private final CartonMeasures measures;
    private final LoadPlanReleases loadPlans;
    private final PlanVehicles planVehicles;
    /** The units labelled and not handed over, which the closure of an order's rest keeps (WF4-CLOSE-REST). */
    private final LabelledCartons labelledCartons;
    /** A removed carton's line, for its hold; the hold then leaves its delivery batch (08 §4.2 step 4). */
    private final PickLineJpaRepository pickLines;
    private final OrderReservations orderReservations;
    private final CartonRemovals cartonRemovals;
    /** Holds the order for a removed carton, as a short pick report does. */
    private final PickLists pickLists;
    private final ForeignCartonReports foreignCartons;
    /** Tells the warehouse managers and the order's Sales of an installment due before delivery still unpaid. */
    private final PaymentDueReports paymentDueReports;
    /** Draws the session's print set (XUAT3-KT): the labels and the print-all sheet as one PDF. */
    private final CartonPrintSetPdf printSetPdf;

    @SuppressWarnings("java:S107")
    CartonCheckService(PickJpaRepository picks, PackJpaRepository packs, PackageJpaRepository packages,
                       ShipmentJpaRepository shipments, CartonCheckStore store, OrderService orders,
                       CartonMeasures measures, PaymentService payments, IdentityService identities,
                       WarehouseService warehouses, ShipmentTimeline timeline, Clock clock,
                       LoadPlanReleases loadPlans, PlanVehicles planVehicles, LabelledCartons labelledCartons,
                       PickLineJpaRepository pickLines,
                       OrderReservations orderReservations, PickLists pickLists,
                       ForeignCartonReports foreignCartons, PaymentDueReports paymentDueReports,
                       CartonRemovals cartonRemovals, CartonPrintSetPdf printSetPdf) {
        this.printSetPdf = printSetPdf;
        this.paymentDueReports = paymentDueReports;
        this.cartonRemovals = cartonRemovals;
        this.pickLists = pickLists;
        this.foreignCartons = foreignCartons;
        this.labelledCartons = labelledCartons;
        this.pickLines = pickLines;
        this.orderReservations = orderReservations;
        this.loadPlans = loadPlans;
        this.planVehicles = planVehicles;
        this.picks = picks;
        this.packs = packs;
        this.packages = packages;
        this.shipments = shipments;
        this.store = store;
        this.orders = orders;
        this.measures = measures;
        this.payments = payments;
        this.identities = identities;
        this.warehouses = warehouses;
        this.timeline = timeline;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ the queue

    @Override
    @Transactional(readOnly = true)
    public PageResponse<QueueRow> queue(UUID warehouseId, String status, String search, int page, int size,
                                        CurrentUser actor) {
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
        }
        Set<PackStatus> statuses = statusesOf(status);
        var filters = new ArrayList<Specification<PickJpaEntity>>();
        filters.add(WarehouseScope.warehousesIn("warehouseId"));
        filters.add((root, q, cb) -> cb.equal(root.get("status"), PickStatus.PICKED));
        if (warehouseId != null) {
            filters.add((root, q, cb) -> cb.equal(root.get("warehouseId"), warehouseId));
        }
        if (search != null && !search.isBlank()) {
            filters.add(queueMatching(search));
        }
        filters.add((root, q, cb) -> {
            var waiting = q.subquery(UUID.class);
            var pack = waiting.from(PackJpaEntity.class);
            waiting.select(pack.get("pickId")).where(cb.equal(pack.get("pickId"), root.get("id")),
                    pack.get("status").in(statuses));
            return cb.exists(waiting);
        });
        // The pick touched last first (SORT-FIFO-0303; it was the oldest pick first) - and every step of the check touches
        // its pick (PickTouch), so the order just worked on is on top. Orders live in another module, so the candidates -
        // picked, in the caller's warehouses, in the status asked for: a bounded working set, the most recently touched -
        // are read whole, asked about in one call, and paged here; an order out of reach is left out, one on hold is
        // shown with its reason (WF4-K2: the queue never hides it, only labelling and completing are refused). A
        // finished check (status ALL, or COMPLETED) stays whatever its order became.
        List<PickJpaEntity> candidates = picks.findAll(Specification.allOf(filters),
                PageRequest.of(0, QUEUE_WORKING_SET, SortWhitelist.updatedFirst())).getContent();
        Map<UUID, OrderHoldState> states = orders.holdStates(candidates.stream().map(PickJpaEntity::getOrderId)
                .toList()).stream().collect(Collectors.toMap(OrderHoldState::orderId, Function.identity()));
        Set<UUID> replacing = replacingPicks(candidates.stream().filter(pick -> states.get(pick.getOrderId()) != null
                && replacementStatus(states.get(pick.getOrderId()).status(), states.get(pick.getOrderId()).holdReason()))
                .map(PickJpaEntity::getId).toList());
        Set<UUID> finished = finishedPicks(candidates, statuses);
        List<PickJpaEntity> shown = candidates.stream()
                .filter(pick -> states.get(pick.getOrderId()) != null
                        && (finished.contains(pick.getId())
                        || workable(states.get(pick.getOrderId()).status(),
                                states.get(pick.getOrderId()).allowPartialShipment())
                        || states.get(pick.getOrderId()).status() == OrderStatus.ON_HOLD
                        || replacing.contains(pick.getId())))
                .toList();
        var pageable = Pages.of(page, size, SortWhitelist.updatedFirst());
        int from = (int) Math.min(pageable.getOffset(), shown.size());
        Page<PickJpaEntity> found = new PageImpl<>(shown.subList(from, Math.min(from + pageable.getPageSize(),
                shown.size())), pageable, shown.size());
        List<UUID> pickIds = found.getContent().stream().map(PickJpaEntity::getId).toList();
        Map<UUID, PackJpaEntity> packByPick = pickIds.isEmpty() ? Map.of() : packs.findByPickIdIn(pickIds).stream()
                .collect(Collectors.toMap(PackJpaEntity::getPickId, Function.identity()));
        List<UUID> packIds = packByPick.values().stream().map(PackJpaEntity::getId).toList();
        Map<UUID, List<PackageJpaEntity>> cartonsByPack = packIds.isEmpty() ? Map.of()
                : packages.findByPackIdIn(packIds).stream().filter(PackageJpaEntity::isCarton)
                .filter(row -> row.getStatus() != PackageStatus.REMOVED)
                .collect(Collectors.groupingBy(PackageJpaEntity::getPackId));
        Map<UUID, Long> shipmentsByPack = packIds.isEmpty() ? Map.of() : shipments.findByPackIdIn(packIds).stream()
                .filter(s -> s.getStatus() != ShipmentStatus.CANCELLED)
                .collect(Collectors.groupingBy(ShipmentJpaEntity::getPackId, Collectors.counting()));
        List<UUID> people = new ArrayList<>();
        found.getContent().forEach(pick -> people.add(pick.getAssignedUserId()));
        packByPick.values().forEach(pack -> people.add(pack.getStartedBy()));
        Map<UUID, String> names = identities.displayNames(people.stream().filter(Objects::nonNull).distinct().toList());
        Map<UUID, WarehouseView> warehouseById = warehouses.findWarehouses(
                found.getContent().stream().map(PickJpaEntity::getWarehouseId).collect(Collectors.toSet()));
        return Pages.toResponse(found, pick -> {
            PackJpaEntity pack = packByPick.get(pick.getId());
            var warehouse = warehouseById.get(pick.getWarehouseId());
            List<PackageJpaEntity> cartons = cartonsByPack.getOrDefault(pack.getId(), List.of());
            return new QueueRow(pick.getId(), pick.getOrderId(), pick.getOrderNumber(), pick.getWarehouseId(),
                    pack.getStatus().name(), pick.getPickedAt(), nameIn(names, pick.getAssignedUserId()),
                    pack.getStartedBy(), nameIn(names, pack.getStartedBy()), pack.getStartedAt(), cartons.size(),
                    (int) cartons.stream().filter(c -> c.getStatus() != PackageStatus.TO_CHECK).count(),
                    (int) cartons.stream().filter(c -> c.getStatus() == PackageStatus.LABELED).count(),
                    shipmentsByPack.getOrDefault(pack.getId(), 0L).intValue(), pick.getTaskNumber(),
                    warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                    replacing.contains(pick.getId()) ? null : holdReasonOf(states.get(pick.getOrderId())));
        });
    }

    /**
     * The picks whose task number, order number, or one of whose cartons' LPN or label code holds {@code term} - the
     * search box of the queue. A removed carton no longer names its order.
     */
    private static Specification<PickJpaEntity> queueMatching(String term) {
        Specification<PackageJpaEntity> carton = Specs.<PackageJpaEntity>contains("lpn", term)
                .or(Specs.contains("labelCode", term));
        Specification<PickJpaEntity> byCarton = (root, q, cb) -> {
            var named = q.subquery(UUID.class);
            var pack = named.from(PackJpaEntity.class);
            var one = named.from(PackageJpaEntity.class);
            named.select(pack.get("id")).where(cb.equal(pack.get("pickId"), root.get("id")),
                    cb.equal(one.get("packId"), pack.get("id")),
                    cb.notEqual(one.get("status"), PackageStatus.REMOVED), carton.toPredicate(one, q, cb));
            return cb.exists(named);
        };
        return Specs.<PickJpaEntity>contains("taskNumber", term).or(Specs.contains("orderNumber", term))
                .or(byCarton);
    }

    /** A name from {@code displayNames}, which is an immutable map when nobody was asked for: null for no one. */
    private static String nameIn(Map<UUID, String> names, UUID userId) {
        return userId == null ? null : names.get(userId);
    }

    // ------------------------------------------------------------------ the session

    @Override
    public Session start(UUID taskId, CurrentUser actor) {
        Context ctx = forWork(taskId);
        requireWorkableOrHeld(ctx);
        CartonCheck check = load(ctx);
        if (check.start(actor.userId(), isManager(actor), clock.instant())) {
            log.info("Check of order {} started by {}", ctx.pick().getOrderNumber(), actor.userId());
        }
        issueLabelsAtStart(ctx, check, actor);
        store.save(check, ctx.pack());
        return view(ctx, check);
    }

    /**
     * Owner decision LC-MOBPHAT-0212: whoever starts the session - the web station or the mobile app - the server issues
     * the version 1 shipping labels of every carton that has none, in the same transaction ({@link #label} with no
     * carton named). The mobile app never prints; the web station prints afterwards. A second start finds every carton
     * labelled and changes nothing.
     *
     * <p>Starting never fails for want of a label: an order on hold issues none yet (08 §6: "Chờ Sale gỡ rồi in nhãn");
     * the station asks again with {@code carton-labels}, or starts again, once the hold is resolved.
     * {@link CartonCheck#label} refuses before it changes anything, so a refused attempt leaves the session
     * untouched.</p>
     */
    private void issueLabelsAtStart(Context ctx, CartonCheck check, CurrentUser actor) {
        if (check.status() != PackStatus.IN_PROGRESS) {
            return;   // a COMPLETED session answered as it is
        }
        try {
            requireNotHeld(ctx);
            List<CartonCheck.Carton> issued = check.label(null, specs(check.cartons()), measures.divisor(),
                    actor.userId(), clock.instant());
            if (!issued.isEmpty()) {
                log.info("Order {}: {} shipping label(s) issued at the start", ctx.pick().getOrderNumber(),
                        issued.size());
            }
        } catch (BusinessException notYet) {
            if (notYet.errorCode() != ErrorCode.PACK_ORDER_ON_HOLD
                    && notYet.errorCode() != ErrorCode.CARTON_SPEC_UNMEASURED) {
                throw notYet;
            }
            log.info("Order {}: no shipping label at the start ({})", ctx.pick().getOrderNumber(), notYet.errorCode());
        }
    }

    @Override
    public Session reassign(UUID taskId, UUID assignedUserId, CurrentUser actor) {
        actor.require(FulfillmentPermissions.PACKING_ASSIGNMENT, Action.UPDATE);
        Context ctx = forWork(taskId);
        requireWorkableOrHeld(ctx);
        // BR-SEC-002, as for a pick task: an active warehouse staff member or manager of the task's warehouse.
        boolean eligible = assignedUserId != null && identities
                .assignableUsers(FulfillmentServiceImpl.ASSIGNEE_ROLES, ctx.pick().getWarehouseId()).stream()
                .anyMatch(user -> user.userId().equals(assignedUserId));
        if (!eligible) {
            String message = "Assignee must be an active warehouse staff member or warehouse manager "
                    + "assigned to this warehouse";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new FieldError("assignedUserId", message, "NotAssignable")));
        }
        CartonCheck check = load(ctx);
        UUID before = check.reassign(assignedUserId);
        store.save(check, ctx.pack());
        log.info("Check of order {} handed from {} to {} by {}", ctx.pick().getOrderNumber(), before, assignedUserId,
                actor.userId());
        return view(ctx, check);
    }

    @Override
    @Transactional(readOnly = true)
    public Session session(UUID taskId, CurrentUser actor) {
        PickJpaEntity pick = picks.findById(taskId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        WarehouseScope.requireWarehouse(pick.getWarehouseId());
        Context ctx = new Context(pick, requirePack(pick), requireOrder(pick.getOrderId()));
        // Read only: the cartons the task picked that the session has not received are shown TO_CHECK, not written.
        return view(ctx, load(ctx));
    }

    @Override
    public Session check(UUID taskId, String lpn, CurrentUser actor) {
        Context ctx = forWork(taskId);
        CartonCheck check = load(ctx);
        requireNotLegacy(check, lpn);
        requireWorkableOrHeld(ctx);
        check.requireScannable(actor.userId(), isManager(actor));
        CartonCheck.Scan scan;
        try {
            scan = check.check(lpn, actor.userId(), clock.instant());
        } catch (BusinessException refused) {
            if (refused.errorCode() == ErrorCode.CARTON_NOT_IN_TASK) {
                // 08 §4.2 edge case, WF4-LPN-FOREIGN: refused as before, and the warehouse manager is told.
                foreignCartons.report(ctx.pick(), lpn, actor.userId(), clock.instant());
            }
            throw refused;
        }
        store.save(check, ctx.pack());
        if (!scan.repeated()) {
            log.info("Order {}: carton {} checked", ctx.pick().getOrderNumber(), scan.carton().lpn());
        }
        return view(ctx, check);
    }

    @Override
    public Session label(UUID taskId, List<String> lpns, CurrentUser actor) {
        Context ctx = forWork(taskId);
        requireNotHeld(ctx);
        CartonCheck check = load(ctx);
        check.requireWorkable(actor.userId(), isManager(actor));
        List<CartonCheck.Carton> issued = check.label(lpns, specs(check.cartons()), measures.divisor(),
                actor.userId(), clock.instant());
        // Issuing a label locks nothing (owner decisions LC-Q2, LC-KHOA2-0212).
        store.save(check, ctx.pack());
        log.info("Order {}: {} shipping label(s) issued", ctx.pick().getOrderNumber(), issued.size());
        return view(ctx, check);
    }

    /** A carton taken out of the order answers {@code LABEL_CARTON_REMOVED} before any hold or session check. */
    private static void requireNotRemoved(CartonCheck check, String lpn) {
        check.carton(lpn).filter(c -> c.status() == PackageStatus.REMOVED).ifPresent(c -> {
            throw new BusinessException(ErrorCode.LABEL_CARTON_REMOVED,
                    "Carton %s was removed from its order".formatted(c.lpn()), List.of(), Map.of("lpn", c.lpn()));
        });
    }

    /**
     * LC-CU-b: the LPN of a carton labelled the old way - its session is COMPLETED already - leads to reprint, not to a
     * technical refusal of the session's status: {@code LABEL_REPRINT_NEEDED} with the carton's {@code lpn}, which the
     * station answers by printing the label again (the reprint stays open to a carton of a completed session).
     */
    private static void requireNotLegacy(CartonCheck check, String lpn) {
        requireNotRemoved(check, lpn);
        check.carton(lpn).filter(c -> c.legacyLabel() && c.status() != PackageStatus.REMOVED).ifPresent(c -> {
            throw new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED,
                    "Carton %s was labelled the old way: print its label again".formatted(c.lpn()), List.of(),
                    Map.of("lpn", c.lpn()));
        });
    }

    @Override
    public Session scanLabel(UUID taskId, String lpn, String labelCode, CurrentUser actor) {
        Context ctx = forWork(taskId);
        CartonCheck early = load(ctx);
        requireNotLegacy(early, lpn);
        requireNotHeld(ctx);
        CartonCheck check = early;
        check.requireScannable(actor.userId(), isManager(actor));
        CartonCheck.LabelScan scan = check.verifyLabel(lpn, labelCode, actor.userId(), clock.instant());
        // REMAINING (owner confirmed LC-HUY-0212 / LC-SAUXEP / LC-DOIDC, not built yet): cancel and address change refused once the
        // order's first carton is loaded, and an address change after labels re-issuing them at v+1. No label locks the order (owner decision
        // LC-KHOA2-0212): recordFirstLabel is not called, the order's row lock is
        // not taken here, and a cancellation or an address change is not refused because a carton is LABELED.
        store.save(check, ctx.pack());
        if (!scan.repeated()) {
            requireStillWanted(ctx.order().orderId());
            log.info("Order {}: carton {} checked against label version {}", ctx.pick().getOrderNumber(),
                    scan.carton().lpn(), scan.carton().labelVersion());
        }
        return view(ctx, check);
    }

    @Override
    public Session reprint(UUID taskId, String lpn, Integer fromVersion, CartonCheck.ReprintReason reason,
                           CurrentUser actor) {
        Context ctx = forWork(taskId);
        CartonCheck check = load(ctx);
        requireNotRemoved(check, lpn);
        check.requireReprintable(actor.userId(), isManager(actor));
        CartonCheck.Carton carton = check.carton(lpn).orElse(null);
        CartonCheck.Spec spec = carton == null ? null : specs(List.of(carton)).get(carton.lpn());
        boolean planned = carton != null && carton.stored() && measures.planned(carton.id());
        CartonCheck.Carton reprinted = check.reprint(lpn, reason, spec, measures.divisor(), planned, fromVersion,
                actor.userId(), clock.instant());
        store.save(check, ctx.pack());
        log.info("Order {}: label of carton {} printed again, version {}", ctx.pick().getOrderNumber(),
                reprinted.lpn(), reprinted.labelVersion());
        return view(ctx, check);
    }

    @Override
    public Session remove(UUID taskId, String lpn, String note, CurrentUser actor) {
        Context ctx = forWork(taskId);
        CartonCheck check = load(ctx);
        check.requireWorkable(actor.userId(), isManager(actor));
        boolean removedBefore = check.carton(lpn).filter(c -> c.status() == PackageStatus.REMOVED).isPresent();
        CartonCheck.Carton removed = check.remove(lpn, note, actor.userId(), clock.instant());
        store.save(check, ctx.pack());
        // 08 §4.2 step 4: the line lacks this carton now, handled as a shortage (07 §4.4) - its delivery batch no longer
        // counts the hold (17 §5.5), and the warehouse manager replaces it by reallocating the line. Idempotent.
        pickLines.findById(removed.pickLineId()).map(line -> line.getReservationId()).ifPresent(hold ->
                orderReservations.cartonRemoved(ctx.order().orderId(), hold));
        if (!removedBefore) {
            // WF4-F2C (owner 2026-11-28): the order's history says the carton left, whether or not the order is held
            // below - it goes on as a partial shipment when Sales allowed one already (the carton's own record keeps
            // the note and who). Idempotent per package, like the hold below.
            cartonRemovals.record(ctx.order().orderId(), removed.id(), removed.lpn(),
                    removed.removalReason() == null ? "DAMAGED" : removed.removalReason().name(), note,
                    partialShipmentAllowed(ctx.order()), actor.userId(), clock.instant());
            // 07 §4.4 step 9, as a short pick report: the order stops (INVENTORY) at once, whatever stock there is. A
            // reallocation that finds stock resumes it; one that does not keeps it (WF4-BE3-HOLD). Only a removal
            // that happens now: a repeated request must not hold an order whose hold was resolved since.
            pickLists.holdForRemovedCarton(taskId, removed.pickLineId(), actor);
        }
        log.info("Order {}: carton {} removed as damaged; it waits in the put-back queue for quarantine",
                ctx.pick().getOrderNumber(), removed.lpn());
        return view(ctx, check);
    }

    /**
     * The labels of a lone carton, or of every carton not handed over, as the label download wants them - and the print
     * is recorded (XUAT3-KT): each carton printed now has the version it carries printed, by the caller, now. Not a
     * read any more, so it takes the pick's lock like every write of the session; it still asks no owner and no status
     * of the session, so a label can be printed once the check is completed, until the shipment is handed over.
     */
    @Override
    public List<ShippingLabelSheet.ShippingLabel> labels(UUID taskId, List<String> lpns, CurrentUser actor) {
        PickJpaEntity pick = picks.lockById(taskId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        WarehouseScope.requireWarehouse(pick.getWarehouseId());
        OrderSummary order = requireOrder(pick.getOrderId());
        PackJpaEntity pack = requirePack(pick);
        CartonCheck check = store.load(pack, order.orderId(), order.orderNumber());
        List<CartonCheck.Carton> chosen = chosenForPrint(check, lpns, order.orderNumber(), waitingShipments(pick));
        check.markPrinted(chosen, actor.userId(), clock.instant());
        store.save(check, pack);
        log.info("Order {}: {} shipping label(s) printed by {}", order.orderNumber(), chosen.size(), actor.userId());
        return shippingLabels(pick, order, chosen);
    }

    @Override
    public PrintedSet printSet(UUID taskId, CurrentUser actor) {
        Context ctx = forWork(taskId);
        CartonCheck check = load(ctx);
        check.requirePrintable();
        if (check.status() == PackStatus.COMPLETED) {
            // Printed again after "Đã kiểm thùng" (owner decision 05/12/2026): every carton has its label, nothing is
            // issued and no label changes - the order is PACKED now, which the station's other writes refuse - so only
            // a hold stops it, as it stops every print. The cartons handed over are no longer printed (printSet).
            requireNotOnHold(ctx);
        } else {
            requireNotHeld(ctx);
        }
        Instant now = clock.instant();
        // The labels of a carton that has none are issued first (08 §4.3; the same rules and refusals as carton-labels):
        // all or nothing, and a refusal changes nothing, so a set is never printed half issued.
        check.label(null, specs(check.cartons()), measures.divisor(), actor.userId(), now);
        List<CartonCheck.Carton> printed = check.printSet(actor.userId(), now, waitingShipments(ctx.pick()));
        store.save(check, ctx.pack());
        var warehouse = warehouses.findWarehouse(ctx.pick().getWarehouseId());
        CartonChecks.LabelSheetView sheet = new LabelSheetView(ctx.order().orderNumber(), ctx.pick().getTaskNumber(),
                warehouse.map(w -> w.name()).orElse(null), printed.stream()
                .map(c -> new LabelSheetRow(c.lpn(), c.labelBarcode(), c.sku(), c.quantity())).toList());
        byte[] pdf = printSetPdf.render(shippingLabels(ctx.pick(), ctx.order(), printed), sheet);
        log.info("Order {}: print set of {} carton label(s) printed by {}", ctx.order().orderNumber(), printed.size(),
                actor.userId());
        return new PrintedSet(ctx.order().orderNumber(), pdf);
    }

    /** What each label prints: the carton's own facts, the order's recipient and delivery address, the warehouse. */
    private List<ShippingLabelSheet.ShippingLabel> shippingLabels(PickJpaEntity pick, OrderSummary order,
                                                                  List<CartonCheck.Carton> chosen) {
        var address = order.shippingAddress();
        String recipient = address == null || address.recipientName() == null ? order.contactName()
                : address.recipientName();
        String phone = address == null || address.phone() == null ? order.contactPhone() : address.phone();
        String delivery = address == null ? null : joined(address.line1(), address.line2(), address.wardName(),
                address.provinceName(), address.postalCode(), address.countryCode());
        var warehouse = warehouses.findWarehouse(pick.getWarehouseId());
        return chosen.stream().sorted(java.util.Comparator.comparingInt(CartonCheck.Carton::packageNo))
                .map(c -> new ShippingLabelSheet.ShippingLabel(order.orderNumber(), c.lpn(), c.labelCode(),
                        c.labelBarcode(), c.labelVersion(), c.sku(), c.quantity(), c.weightKg(), c.dimWeightKg(), c.lengthCm(),
                        c.widthCm(), c.heightCm(), c.rotatable(), recipient, phone, delivery,
                        warehouse.map(w -> w.name()).orElse(null), warehouse.map(w -> w.address()).orElse(null)))
                .toList();
    }

    /**
     * The cartons whose labels print: the ones named - any that has a label and is not removed, shipped or not, so a
     * label of a carton already in a shipment can be printed again - or every carton with a label, not removed, in no
     * shipment yet.
     */
    private static List<CartonCheck.Carton> chosenForPrint(CartonCheck check, List<String> lpns, String orderNumber,
                                                           Set<UUID> waitingShipments) {
        List<CartonCheck.Carton> chosen;
        if (lpns == null || lpns.isEmpty()) {
            // Not handed over yet: in no shipment, or in one waiting at dispatch (LC-INALL2).
            chosen = check.cartons().stream().filter(c -> c.labelVersion() > 0
                    && c.status() != PackageStatus.REMOVED
                    && (c.shipmentId() == null || waitingShipments.contains(c.shipmentId()))).toList();
        } else {
            Map<UUID, CartonCheck.Carton> named = new LinkedHashMap<>();
            for (String lpn : lpns) {
                CartonCheck.Carton carton = check.carton(lpn).orElseThrow(() -> new BusinessException(
                        ErrorCode.CARTON_NOT_IN_TASK, "Carton %s is not a carton of order %s".formatted(lpn,
                        orderNumber)));
                if (carton.status() == PackageStatus.REMOVED) {
                    throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                            "Carton %s was removed from order %s".formatted(carton.lpn(), orderNumber));
                }
                if (carton.labelVersion() == 0) {
                    throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED,
                            "Carton %s has no shipping label yet".formatted(carton.lpn()));
                }
                named.put(carton.id(), carton);
            }
            chosen = List.copyOf(named.values());
        }
        if (chosen.isEmpty()) {
            throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED,
                    "No carton of order %s has a shipping label to print".formatted(orderNumber));
        }
        return chosen;
    }

    /** The task's shipments still waiting at dispatch: their cartons are not handed over yet. */
    private Set<UUID> waitingShipments(PickJpaEntity pick) {
        return shipments.findByPackIdOrderByReadyAtAscIdAsc(requirePack(pick).getId()).stream()
                .filter(row -> row.getStatus() == ShipmentStatus.READY_TO_DISPATCH).map(ShipmentJpaEntity::getId)
                .collect(Collectors.toSet());
    }

    @Override
    @Transactional(readOnly = true)
    public LabelSheetView labelSheet(UUID taskId, CurrentUser actor) {
        PickJpaEntity pick = picks.findById(taskId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        WarehouseScope.requireWarehouse(pick.getWarehouseId());
        OrderSummary order = requireOrder(pick.getOrderId());
        CartonCheck check = store.load(requirePack(pick), order.orderId(), order.orderNumber());
        // LC-INALL2 (owner decision, 2026-12-02): the sheet keeps every live carton with a label until its shipment is
        // handed over - a carton already in a shipment waiting at dispatch stays on it - at its latest label version;
        // removed cartons are left out. The 100 x 150 mm labels without names take the same cartons.
        List<CartonCheck.Carton> onSheet = chosenForPrint(check, null, order.orderNumber(), waitingShipments(pick));
        List<LabelSheetRow> rows = onSheet.stream()
                .sorted(java.util.Comparator.comparingInt(CartonCheck.Carton::packageNo))
                .map(c -> new LabelSheetRow(c.lpn(), c.labelBarcode(), c.sku(), c.quantity())).toList();
        var warehouse = warehouses.findWarehouse(pick.getWarehouseId());
        return new LabelSheetView(order.orderNumber(), pick.getTaskNumber(), warehouse.map(w -> w.name()).orElse(null),
                rows);
    }

    // ------------------------------------------------------------------ completing

    /**
     * What a completion did: the shipment made (null when a completed check answered a retry without one), the order
     * after it, and the payment warning (08 §4.4 step 9).
     */
    record Completed(UUID shipmentId, OrderSummary order, PaymentDue paymentDue) { }

    /**
     * See {@code FulfillmentService.completePacking}: checked in the order of 08 §4.4 step 8 ({@link CartonCheck#complete}),
     * then the labelled cartons not shipped yet become one shipment READY_TO_DISPATCH, {@code <order>-S<n>}. In full,
     * the order is PACKED and the session COMPLETED; in part, the order is PARTIALLY_FULFILLED at once (08 §4.4 step 8,
     * owner decision WF4-PF-STATUS 2026-11-12) and the session goes on for the cartons picked later. The same request id
     * again answers with the shipment it made. Nothing leaves stock here (08 BR-10).
     */
    public Completed complete(UUID taskId, PackingCompletion request, CurrentUser actor) {
        Context ctx = forWork(taskId);
        if (request.requestId() != null) {
            var replay = shipments.findByRequestId(request.requestId());
            if (replay.isPresent()) {
                if (!ctx.pack().getId().equals(replay.get().getPackId())) {
                    throw new BusinessException(ErrorCode.CONFLICT, "That request id completed another task");
                }
                return new Completed(replay.get().getId(), ctx.order(), paymentDue(ctx.order()));
            }
        }
        CartonCheck check = load(ctx);
        if (check.status() == PackStatus.COMPLETED) {
            // Completed before: answered as it is, with the last shipment it made.
            List<ShipmentJpaEntity> made = shipments.findByPackIdOrderByReadyAtAscIdAsc(ctx.pack().getId());
            return new Completed(made.isEmpty() ? null : made.get(made.size() - 1).getId(), ctx.order(),
                    paymentDue(ctx.order()));
        }
        check.requireWorkable(actor.userId(), isManager(actor));
        requireNotHeld(ctx);
        Map<UUID, Integer> wanted = new LinkedHashMap<>();
        Map<UUID, String> skus = new HashMap<>();
        Map<UUID, Integer> closed = closedUnits(ctx.order());
        Map<UUID, Integer> batch = batchUnits(ctx);
        ctx.order().lines().forEach(line -> {
            wanted.put(line.lineId(), batch != null ? batch.getOrDefault(line.lineId(), 0)
                    : Math.max(0, line.quantity() - closed.getOrDefault(line.lineId(), 0)));
            skus.put(line.lineId(), line.sku());
        });
        CartonCheck.Completion completion = check.complete(request.partial(), request.note(),
                ctx.order().lifecycle() != null && ctx.order().lifecycle().allowPartialShipment(), wanted, skus);
        Instant now = clock.instant();
        // In part: the order is PARTIALLY_FULFILLED at once (08 §4.4 step 8; owner decision WF4-PF-STATUS, 2026-11-12),
        // not only when this part is handed over. In full: PACKED.
        if (!completion.partial() && ctx.order().status() == OrderStatus.ON_HOLD) {
            // RTM-RTDCANCEL step 5 (09 §5.1; 08 §5.1): the replacements of a shipment cancelled before dispatch are
            // checked in full - requireWorkable let only that INVENTORY hold through - so the hold is resolved and the
            // order goes back to the status it was held from (PACKED), then on with the packing as ever.
            orders.resolveHold(ctx.order().orderId(), ("Replacement cartons of the shipment cancelled before dispatch "
                    + "checked and labelled"), actor.userId());
        }
        OrderSummary after = completion.partial()
                ? orders.markPartlyPacked(ctx.order().orderId(), actor.userId())
                : orders.markPacked(ctx.order().orderId(), actor.userId());
        long before = shipments.countByOrderId(ctx.order().orderId());
        Shipment shipment = Shipment.ready(Identifiers.newId(), ctx.order().orderNumber() + "-S" + (before + 1),
                ctx.order().orderId(), ctx.pack().getId(), ctx.pick().getWarehouseId(), request.requestId(),
                completion.cartons().size(), completion.partial() ? request.note().trim() : null, actor.userId(), now);
        shipments.saveAndFlush(ShipmentJpaEntity.of(shipment));
        timeline.record(shipment, null, ctx.order(), null, null);
        check.ship(completion, shipment.id(), actor.userId(), now);
        store.save(check, ctx.pack());
        log.info("Order {}: shipment {} ready to dispatch, {} carton(s){}", ctx.pick().getOrderNumber(),
                shipment.code(), shipment.packageCount(), completion.partial() ? ", part of the order" : "");
        PaymentDue due = paymentDue(after);
        if (due != null) {
            // 08 §4.4 step 9, §2 (RTM-PAYNOTIFY): a warning on the answer, and the managers and Sales told in-app.
            paymentDueReports.report(ctx.order().orderId(), ctx.order().orderNumber(), shipment.id(), shipment.code(),
                    ctx.pick().getWarehouseId(), due.amount(), due.currency(), now, ctx.pick().getDeliveryBatchId());
        }
        return new Completed(shipment.id(), after, due);
    }

    /**
     * The order was cancelled (08 BR-04, BR-05; 17 §4.6 step 32): a shipment still waiting for dispatch is cancelled -
     * out of its load plan first, then off its loads (G4-5, SCRUM-287) - and every carton not in a shipment, or in one
     * the cancellation cancelled, is REMOVED: it goes back onto a bin through the put-back queue. The session is
     * CANCELLED. Called by the cancellation listener under the pick's lock.
     */
    public void cancelForOrder(PickJpaEntity pick, PackJpaEntity pack) {
        cancelForOrder(pick, pack, CartonCheck.RemovalReason.ORDER_CANCELLED, null);
    }

    /**
     * WF-05 redelivery review round 2 N1: whether goods of {@code pack} left the warehouse - a shipment of it handed
     * over (delivered, failed, returned since), or a vehicle of its load plan gone with some of its cartons. Such a
     * task is never cancelled whole: its cartons are with the carrier or the customer, and a put-back of them would make
     * stock that is not there.
     */
    public boolean goodsLeft(PackJpaEntity pack) {
        for (ShipmentJpaEntity row : shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())) {
            ShipmentStatus status = row.getStatus();
            if (status == ShipmentStatus.HANDED_OVER || status == ShipmentStatus.DELIVERED
                    || status == ShipmentStatus.DELIVERY_FAILED || status == ShipmentStatus.RETURNED
                    || status == ShipmentStatus.READY_TO_DISPATCH && planVehicles.partlyGone(row.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * As {@link #cancelForOrder(PickJpaEntity, PackJpaEntity)}, the cartons removed for {@code reason}: a termination of
     * a task part of whose goods left (round 2 N1) removes the rest for {@code REMAINDER_CLOSED}, so they wait in the
     * put-back queue on their own - the task, not cancelled, puts back nothing that left.
     */
    public void cancelForOrder(PickJpaEntity pick, PackJpaEntity pack, CartonCheck.RemovalReason reason, UUID actor) {
        Instant now = clock.instant();
        for (ShipmentJpaEntity row : shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())) {
            Shipment shipment = row.toDomain();
            if (shipment.status() != ShipmentStatus.READY_TO_DISPATCH) {
                continue;
            }
            if (planVehicles.partlyGone(row.getId())) {
                // SCRUM-392 (LP-3): a vehicle of its load plan already left with some of its cartons - they are with
                // the carrier. The order refuses its cancellation once goods left (goodsLeftAt, review of #162), so
                // this is only a net: left as it is for a person to resolve.
                log.error("Order {} cancelled, but shipment {} already left in part on a load plan's vehicle: "
                        + "not cancelled - resolve it by hand", pick.getOrderNumber(), row.getCode());
                continue;
            }
            loadPlans.releaseShipment(row.getId(), now);
            planVehicles.withdraw(row.getId(), now);
            shipment.cancel("The order was cancelled", null, now);
            row.apply(shipment);
            shipments.save(row);
            timeline.record(shipment, ShipmentStatus.READY_TO_DISPATCH, null, pick.getOrderNumber(), null);
        }
        CartonCheck check = store.load(pack, pick.getOrderId(), pick.getOrderNumber());
        Set<UUID> cancelled = shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId()).stream()
                .filter(row -> row.getStatus() == ShipmentStatus.CANCELLED).map(ShipmentJpaEntity::getId)
                .collect(Collectors.toSet());
        List<CartonCheck.Carton> removed = check.cancel(now, cancelled, reason, actor);
        store.save(check, pack);
        if (removed.stream().anyMatch(c -> c.labelVersion() > 0)) {
            // The order refuses a cancellation once a carton is labelled (08 BR-04): a labelled carton here means it
            // was cancelled around that rule, and its labels are void now. Logged for a person to look at.
            log.info("Order {} cancelled with labelled cartons; their labels are void", pick.getOrderNumber());
        }
        log.info("Check of cancelled order {}: {} carton(s) removed to the put-back queue", pick.getOrderNumber(),
                removed.size());
    }

    /**
     * LC-DOIDC (owner decision, 2026-12-02): the order's delivery address changed. The label of a carton prints the
     * address, so every carton of the task that has a label and is not removed gets its label printed again at the next
     * version (reason {@code SPEC_CHANGED}) - the old one is void, and the carton "needs its label printed again" until
     * the new one is printed and stuck on (XUAT3-KT: nothing is scanned; loading still refuses the old version). The order is not on a truck (the order refused the change otherwise), so every
     * live labelled carton qualifies. Called by the address-change listener under the pick's lock; idempotent per call
     * only in that a carton printed again is printed once more by the next change.
     *
     * @return the cartons whose label was replaced
     */
    public List<CartonCheck.Carton> reissueLabelsForAddressChange(PickJpaEntity pick, PackJpaEntity pack) {
        if (pack.getStatus() == PackStatus.CANCELLED) {
            return List.of();
        }
        CartonCheck check = store.load(pack, pick.getOrderId(), pick.getOrderNumber());
        Instant now = clock.instant();
        List<CartonCheck.Carton> reissued = new ArrayList<>();
        for (CartonCheck.Carton carton : check.cartons()) {
            if (carton.labelVersion() == 0 || carton.status() == PackageStatus.REMOVED) {
                continue;
            }
            CartonCheck.Spec spec = specs(List.of(carton)).get(carton.lpn());
            boolean planned = carton.stored() && measures.planned(carton.id());
            reissued.add(check.reprint(carton.lpn(), CartonCheck.ReprintReason.SPEC_CHANGED, spec, measures.divisor(),
                    planned, null, null, now));
        }
        store.save(check, pack);
        log.info("Order {}: delivery address changed - {} label(s) printed again", pick.getOrderNumber(),
                reissued.size());
        return reissued;
    }

    /**
     * The warehouse manager cancelled shipment {@code row} of this task before dispatch (kltn-docs 09 §5.1 "Cancelled";
     * owner decision RTM-RTDCANCEL, 2026-11-19): its cartons leave it - the ones in {@code damaged} into quarantine, the
     * others back onto a bin, both through the put-back queue, their labels void ({@link CartonCheck#cancelShipment}) -
     * and a COMPLETED session is IN_PROGRESS again for the replacements (08 §5.1). Each carton is then handled as one
     * removed at the station (08 §4.2 step 4): its hold no longer stands for its delivery batch
     * ({@code OrderReservations.cartonRemoved}), and the order is held {@code INVENTORY} for the warehouse manager to
     * reallocate the line ({@link PickLists#holdForCancelledShipment}). Called by {@link ShipmentCancellationService}
     * under the pick's lock and the shipment's; the order's is taken last, by the hold.
     *
     * @return the cartons removed
     */
    public List<CartonCheck.Carton> removeCancelledShipment(PickJpaEntity pick, PackJpaEntity pack, OrderSummary order,
                                                            ShipmentJpaEntity row, Set<UUID> damaged, String reason,
                                                            CurrentUser actor) {
        CartonCheck check = store.load(pack, order.orderId(), order.orderNumber());
        List<CartonCheck.Carton> removed = check.cancelShipment(row.getId(), damaged, reason, actor.userId(),
                clock.instant());
        store.save(check, pack);
        Map<UUID, UUID> holds = pickLines.findAllById(removed.stream().map(CartonCheck.Carton::pickLineId).toList())
                .stream().filter(line -> line.getReservationId() != null).collect(Collectors.toMap(
                        PickLineJpaEntity::getId,
                        PickLineJpaEntity::getReservationId));
        removed.forEach(carton -> {
            UUID hold = holds.get(carton.pickLineId());
            if (hold != null) {
                orderReservations.cartonRemoved(order.orderId(), hold);
            }
        });
        removed.forEach(carton -> pickLists.holdForCancelledShipment(pick.getId(), carton.pickLineId(), row.getCode(),
                actor));
        log.info("Order {}: shipment {} cancelled before dispatch - {} carton(s) to the put-back queue ({} damaged), "
                + "the check {}", order.orderNumber(), row.getCode(), removed.size(), removed.stream()
                .filter(c -> c.removalReason() == CartonCheck.RemovalReason.DAMAGED).count(), check.status());
        return removed;
    }

    /**
     * Sales closed the rest of the order (17 §4.8 step 33; owner decision WF4-CLOSE-REST, 2026-11-13): this task's
     * labelled cartons stay - in a shipment waiting at dispatch, or labelled and still to be completed into one - and
     * every carton picked for it and not labelled is REMOVED ({@code REMAINDER_CLOSED}) into the put-back queue. The
     * cartons picked since the session was last written are received first, so none is left out. Called by the closure's
     * listener under the pick's lock.
     *
     * @return whether a labelled carton keeps the task; false - nothing changed - for a session with none, which the
     *         caller cancels whole
     */
    public boolean closeRestForOrder(PickJpaEntity pick, PackJpaEntity pack, UUID closedBy) {
        CartonCheck check = store.load(pack, pick.getOrderId(), pick.getOrderNumber());
        if (!check.anyLabeled()) {
            return false;
        }
        check.receive(store.pickedCartons(pick.getId()), Identifiers::newId);
        List<CartonCheck.Carton> removed = check.closeRest(closedBy, clock.instant());
        store.save(check, pack);
        log.info("Rest of order {} closed: {} carton(s) not labelled removed to the put-back queue; the check is {}",
                pick.getOrderNumber(), removed.size(), check.status());
        return true;
    }

    /**
     * The order's rest closed with this task's cartons not labelled yet, and nothing of it labelled (WF4-CLOSE-REST): the
     * session is CANCELLED and every carton REMOVED ({@code REMAINDER_CLOSED}) into the put-back queue, as a cancelled
     * order's are. It has no shipment to cancel - a shipment is made only of labelled cartons.
     */
    public void cancelForClosedRest(PickJpaEntity pick, PackJpaEntity pack, UUID closedBy) {
        CartonCheck check = store.load(pack, pick.getOrderId(), pick.getOrderNumber());
        List<CartonCheck.Carton> removed = check.cancel(clock.instant(), Set.of(),
                CartonCheck.RemovalReason.REMAINDER_CLOSED, closedBy);
        store.save(check, pack);
        log.info("Rest of order {} closed: the check of task {} cancelled, {} carton(s) removed to the put-back queue",
                pick.getOrderNumber(), pick.getId(), removed.size());
    }

    /**
     * After a label, under the order's lock (taken by {@code recordFirstLabel}): once Sales closed the rest of the order,
     * a carton of the closed part is no longer wanted and is not labelled - the labelled cartons not handed over must
     * stay within what the order still wants of each line (WF4-CLOSE-REST). An order without a closure is not asked.
     */
    private void requireStillWanted(UUID orderId) {
        OrderSummary order = requireOrder(orderId);
        if (order.lifecycle() == null
                || order.lifecycle().lines().stream().noneMatch(line -> line.cancelledQuantity() > 0)) {
            return;
        }
        Map<UUID, Integer> labelled = labelledCartons.unitsOf(orderId);
        Map<UUID, Integer> quantities = order.lines().stream()
                .collect(Collectors.toMap(OrderSummary.LineSummary::lineId, OrderSummary.LineSummary::quantity));
        for (OrderSummary.LineProgress line : order.lifecycle().lines()) {
            int wanted = quantities.getOrDefault(line.lineId(), 0) - line.cancelledQuantity() - line.shippedQuantity();
            if (labelled.getOrDefault(line.lineId(), 0) > wanted) {
                throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT, ("The rest of order %s was closed: its "
                        + "cartons not labelled are no longer wanted, and go back to the put-back queue")
                        .formatted(order.orderNumber()));
            }
        }
    }

    // ------------------------------------------------------------------ internals

    private record Context(PickJpaEntity pick, PackJpaEntity pack, OrderSummary order) { }

    /** Locks the pick, checks the warehouse, needs picking done (08 BR-01) and the order still in fulfilment. */
    private Context forWork(UUID taskId) {
        PickJpaEntity pick = picks.lockById(taskId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        WarehouseScope.requireWarehouse(pick.getWarehouseId());
        if (pick.getStatus() == PickStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT, "The task was cancelled with its order");
        }
        if (pick.getStatus() != PickStatus.PICKED) {
            // A STAGED task's cartons are still in the staging area: they come to the station when the warehouse
            // manager moves the whole task to dispatch (07 BR-11, 08 BR-01).
            throw new BusinessException(ErrorCode.PACKING_NOT_READY, ("Picking is %s; the check starts once every "
                    + "carton is at the dispatch area (08 BR-01)").formatted(pick.getStatus()));
        }
        OrderSummary order = TaskAccess.orderInFulfilment(orders, pick);
        // Every step of the check - start, check, label, print, remove, complete, hand to another worker - goes through
        // here with the task locked: the task is the row the queue lists, and the session's own rows change below it.
        pick.recordActivity(clock.instant());
        return new Context(pick, requirePack(pick), order);
    }

    /** The session with the cartons the task picked since it was last written received as TO_CHECK. */
    private CartonCheck load(Context ctx) {
        CartonCheck check = store.load(ctx.pack(), ctx.order().orderId(), ctx.order().orderNumber());
        check.receive(store.pickedCartons(ctx.pick().getId()), Identifiers::newId);
        return check;
    }

    /**
     * Start and scan (WF4-K2, owner decision P5, 2026-11-25: "always easy to operate, don't block stubbornly"): neither
     * locks the delivery address, so a held order - any reason - is worked as before; any other status the station does
     * not work in is refused as ever.
     */
    private void requireWorkableOrHeld(Context ctx) {
        if (ctx.order().status() != OrderStatus.ON_HOLD) {
            requireWorkable(ctx);
        }
    }

    /**
     * Label and complete: refused while the order is on hold (08 BR-04: the first label locks the address an ADDRESS hold
     * is put on to correct), with {@code PACK_ORDER_ON_HOLD} naming the reason, until Sales resolves the hold - except
     * for the check reopened for the replacement cartons of a cancelled shipment ({@link #requireWorkable(Context)}).
     */
    private void requireNotHeld(Context ctx) {
        requireNotOnHold(ctx);
        requireWorkable(ctx);
    }

    /** {@link #requireNotHeld}'s hold check alone: {@code PACK_ORDER_ON_HOLD} naming the reason. */
    private void requireNotOnHold(Context ctx) {
        if (ctx.order().status() == OrderStatus.ON_HOLD && !reopenedForReplacement(ctx)) {
            HoldReason reason = ctx.order().lifecycle() == null ? null : ctx.order().lifecycle().holdReason();
            throw new BusinessException(ErrorCode.PACK_ORDER_ON_HOLD, ("Order %s is on hold (%s); Sales must resolve the "
                    + "hold before its cartons are labelled or the check is completed").formatted(
                    ctx.order().orderNumber(), reason), java.util.List.of(),
                    reason == null ? java.util.Map.of() : java.util.Map.of("holdReason", reason.name()));
        }
    }

    private boolean reopenedForReplacement(Context ctx) {
        HoldReason reason = ctx.order().lifecycle() == null ? null : ctx.order().lifecycle().holdReason();
        return replacementStatus(ctx.order().status(), reason) && !replacingPicks(List.of(ctx.pick().getId())).isEmpty();
    }

    /**
     * {@link #requireWorkable(OrderSummary)}, with the one exception of RTM-RTDCANCEL (owner decision 2026-11-19; 09
     * §5.1 steps 1-5, 08 §5.1, 07 §4.3 step 7): the check reopened for the replacement cartons of a shipment the
     * warehouse manager cancelled before dispatch is worked while the order waits on the shortage hold that
     * cancellation put on it ({@code ON_HOLD}, {@code INVENTORY}) - completing it in full resolves that hold
     * ({@link #complete}) - or once it is {@code PACKED} again (a hold resolved by hand). Any other held order, and
     * any other session, is refused as before.
     */
    private void requireWorkable(Context ctx) {
        if (reopenedForReplacement(ctx)) {
            return;
        }
        requireWorkable(ctx.order());
    }

    /** The order statuses a check reopened by a cancelled shipment is worked in (RTM-RTDCANCEL). */
    private static boolean replacementStatus(OrderStatus status, HoldReason holdReason) {
        return status == OrderStatus.PACKED || status == OrderStatus.ON_HOLD && holdReason == HoldReason.INVENTORY;
    }

    /**
     * Of these tasks, the ones whose check is live (PENDING or IN_PROGRESS) and one of whose shipments was cancelled:
     * only the warehouse manager's cancellation before dispatch leaves both (RTM-RTDCANCEL) - an order's cancellation
     * cancels the session with its shipments. Two reads, whatever the number of tasks.
     */
    private Set<UUID> replacingPicks(Collection<UUID> pickIds) {
        if (pickIds.isEmpty()) {
            return Set.of();
        }
        Map<UUID, UUID> pickByPack = packs.findByPickIdIn(pickIds).stream()
                .filter(pack -> QUEUED.contains(pack.getStatus()))
                .collect(Collectors.toMap(PackJpaEntity::getId, PackJpaEntity::getPickId));
        if (pickByPack.isEmpty()) {
            return Set.of();
        }
        return shipments.findByPackIdIn(pickByPack.keySet()).stream()
                .filter(row -> row.getStatus() == ShipmentStatus.CANCELLED)
                .map(row -> pickByPack.get(row.getPackId())).collect(Collectors.toSet());
    }

    /**
     * 08 §4.1 step 1: "Đơn còn Awaiting Stock chỉ hiện khi Sale đã cho phép giao một phần" - the part held of an order
     * awaiting stock is checked only to go first (17 §4.5 step 18).
     */
    private static boolean partialShipmentAllowed(OrderSummary order) {
        return order.lifecycle() != null && order.lifecycle().allowPartialShipment();
    }

    private static boolean workable(OrderStatus status, boolean partialShipmentAllowed) {
        return WORKABLE.contains(status) || status == OrderStatus.AWAITING_STOCK && partialShipmentAllowed;
    }

    private static void requireWorkable(OrderSummary order) {
        if (!workable(order.status(), order.lifecycle() != null && order.lifecycle().allowPartialShipment())) {
            String why = order.status() == OrderStatus.ON_HOLD && order.lifecycle() != null
                    && order.lifecycle().holdReason() != null ? " (" + order.lifecycle().holdReason() + ")" : "";
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "The order is %s%s; its cartons cannot change now".formatted(order.status(), why));
        }
    }

    /** The carton spec of each of these cartons, by LPN: the carton each was received in ({@link CartonMeasures#specs}). */
    private Map<String, CartonCheck.Spec> specs(Collection<CartonCheck.Carton> cartons) {
        return measures.specs(cartons.stream().map(CartonCheck.Carton::lpn).toList());
    }

    /**
     * 4B-8 (08 §4.4 step 8.3): a task of one delivery batch expects that batch's units of each line, not the whole
     * order's; null for a task of an order without a schedule.
     */
    private Map<UUID, Integer> batchUnits(Context ctx) {
        UUID redeliveryCase = ctx.pick().getRedeliveryCaseId();
        if (redeliveryCase != null) {
            // WF-05 fix plan, section 2: a redelivery's task expects the units that came back, not the whole batch
            // again (a line it does not carry is expected at 0, as a batch's task expects of the other batches' lines).
            return orders.redelivery(redeliveryCase).map(RedeliveryToPick::units)
                    .orElse(Map.of());
        }
        UUID batchId = ctx.pick().getDeliveryBatchId();
        return batchId == null ? null : orders.batchUnits(ctx.order().orderId(), batchId);
    }

    private static Map<UUID, Integer> closedUnits(OrderSummary order) {
        Map<UUID, Integer> closed = new HashMap<>();
        if (order.lifecycle() != null) {
            order.lifecycle().lines().forEach(p -> closed.put(p.lineId(), p.cancelledQuantity()));
        }
        return closed;
    }

    private Session view(Context ctx, CartonCheck check) {
        OrderSummary order = ctx.order();
        Map<UUID, Integer> closed = closedUnits(order);
        Map<UUID, Integer> batch = batchUnits(ctx);
        List<CartonCheck.Carton> cartons = check.cartons();
        List<Line> lines = order.lines().stream().map(line -> {
            List<CartonCheck.Carton> mine = cartons.stream().filter(c -> c.orderLineId().equals(line.lineId()))
                    .toList();
            int wanted = batch != null ? batch.getOrDefault(line.lineId(), 0)
                    : Math.max(0, line.quantity() - closed.getOrDefault(line.lineId(), 0));
            int labeledUnits = check.labeledUnitsOf(line.lineId());
            return new Line(line.lineId(), line.sku(), wanted,
                    (int) mine.stream().filter(c -> c.status() != PackageStatus.REMOVED).count(),
                    (int) mine.stream().filter(c -> c.status() == PackageStatus.CHECKED
                            || c.status() == PackageStatus.LABELED).count(),
                    (int) mine.stream().filter(c -> c.status() == PackageStatus.LABELED).count(),
                    (int) mine.stream().filter(c -> c.status() == PackageStatus.REMOVED).count(),
                    (int) mine.stream().filter(c -> c.shipmentId() != null).count(),
                    labeledUnits, Math.max(0, wanted - labeledUnits));
        }).toList();
        Set<String> unmeasured = new TreeSet<>();
        List<CartonCheck.Carton> toLabel = cartons.stream()
                .filter(c -> c.labelVersion() == 0 && c.status() != PackageStatus.REMOVED).toList();
        if (!toLabel.isEmpty()) {
            Map<String, CartonCheck.Spec> specs = specs(toLabel);
            toLabel.forEach(c -> {
                CartonCheck.Spec spec = specs.get(c.lpn());
                if (spec == null || !spec.measured()) {
                    unmeasured.add(c.sku());
                }
            });
        }
        List<ShipmentSummary> made = shipments.findByPackIdOrderByReadyAtAscIdAsc(ctx.pack().getId()).stream()
                .map(row -> new ShipmentSummary(row.getId(), row.getCode(), row.getStatus().name(),
                        row.getPackageCount(), row.isPartial(), row.getPartialNote(), row.getReadyAt())).toList();
        CartonCheck.PrintSet printedSet = check.lastPrintSet();
        CartonCheck.PrintSet currentSet = check.currentPrintSet();
        List<CartonCheck.PrintSet> printSets = check.printSets();
        List<UUID> named = java.util.stream.Stream.concat(java.util.stream.Stream.of(check.startedBy()),
                printSets.stream().map(CartonCheck.PrintSet::printedBy)).filter(Objects::nonNull).distinct().toList();
        Map<UUID, String> people = named.isEmpty() ? Map.of() : identities.displayNames(named);
        String startedByName = check.startedBy() == null ? null : people.get(check.startedBy());
        // No label locks the order (owner decision LC-KHOA2-0212); only a packed-for-good order is locked.
        boolean locked = order.lifecycle() != null && order.lifecycle().packedForGood();
        return new Session(ctx.pick().getId(), order.orderId(), order.orderNumber(), ctx.pick().getWarehouseId(),
                check.status().name(), check.startedBy(), startedByName, check.startedAt(), check.completedAt(), locked,
                lines, cartons.stream().map(CartonCheckService::cartonView).toList(), made, paymentDue(order),
                List.copyOf(unmeasured),
                // No reason for the check reopened for replacement cartons (RTM-RTDCANCEL): label and complete are open
                // there although the order waits on the shortage hold, so the station must not read it as a block.
                order.status() == OrderStatus.ON_HOLD && order.lifecycle() != null
                        && order.lifecycle().holdReason() != null && !reopenedForReplacement(ctx)
                        ? order.lifecycle().holdReason().name() : null,
                toLabel.size(), "EXACT", printSetView(printedSet, people), printSetView(currentSet, people),
                check.printSetStale(), printSets.stream().map(p -> printSetView(p, people)).toList());
    }

    private static PrintSet printSetView(CartonCheck.PrintSet printed, Map<UUID, String> people) {
        return printed == null ? null
                : new PrintSet(printed.printedAt(), people.get(printed.printedBy()), printed.cartonCount());
    }

    private static String holdReasonOf(OrderHoldState state) {
        return state.status() == OrderStatus.ON_HOLD && state.holdReason() != null ? state.holdReason().name() : null;
    }

    private static Carton cartonView(CartonCheck.Carton c) {
        return new Carton(c.stored() ? c.id() : null, c.packageNo(), c.labelCode(), c.lpn(), c.pickLineId(),
                c.orderLineId(), c.sku(), c.lotNumber(), c.quantity(), c.status().name(), c.checkedAt(),
                c.labeledAt(), c.labelVersion(), c.lengthCm(), c.widthCm(), c.heightCm(), c.weightKg(),
                c.dimWeightKg(), c.rotatable(), c.shipmentId(),
                c.removalReason() == null ? null : c.removalReason().name(), c.removalNote(), c.labelBarcode(),
                c.labelVerified(), c.labelVerifiedAt(),
                // Its label must be printed (again) before "Đã kiểm thùng": labelled the old way, a first label never
                // printed (labelPrintedAt null), or a version a reprint or an address change made (LC-DOIDC) not
                // printed yet (XUAT3-KT).
                c.needsReprint(), c.labelPrintedAt());
    }

    /**
     * 08 §4.4 step 9, BR-11 (15 BR-08): what the contract's installments due before delivery still owe; for an order
     * without a contract, what its own terms want before the goods leave. A warning only: the station never blocks on
     * it, the handover does (09).
     */
    private PaymentDue paymentDue(OrderSummary order) {
        InstallmentStanding standing = payments.installmentStanding(order.orderId());
        BigDecimal due = standing.opened() ? standing.beforeDeliveryUnpaid()
                : order.lifecycle() == null ? null : order.lifecycle().amountDueBeforeHandover();
        return due == null || due.signum() <= 0 ? null
                : new PaymentDue(due, order.total().currency().getCurrencyCode());
    }

    /** May work another worker's session: {@code fulfillment-packing:APPROVE} (warehouse manager, 08 BR-06). */
    private static boolean isManager(CurrentUser actor) {
        return actor.can(FulfillmentPermissions.PACKING, Action.APPROVE);
    }

    /**
     * What the queue's {@code status} stands for: nothing or {@code QUEUED} the checks still to do (pending and in
     * progress: what the station worked from), {@code ALL} every check, finished ones too, or one {@link PackStatus}.
     */
    private static Set<PackStatus> statusesOf(String status) {
        if (status == null || status.isBlank() || STATUS_QUEUED.equalsIgnoreCase(status.trim())) {
            return QUEUED;
        }
        if (STATUS_ALL.equalsIgnoreCase(status.trim())) {
            return EnumSet.allOf(PackStatus.class);
        }
        return EnumSet.of(parse(status));
    }

    /** Of these picks, the ones whose check is finished - when the queue was asked for finished checks at all. */
    private Set<UUID> finishedPicks(List<PickJpaEntity> candidates, Set<PackStatus> asked) {
        if (candidates.isEmpty() || FINISHED.stream().noneMatch(asked::contains)) {
            return Set.of();
        }
        return packs.findByPickIdIn(candidates.stream().map(PickJpaEntity::getId).toList()).stream()
                .filter(pack -> FINISHED.contains(pack.getStatus())).map(PackJpaEntity::getPickId)
                .collect(Collectors.toSet());
    }

    private static PackStatus parse(String status) {
        try {
            return PackStatus.valueOf(status.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "Unknown check status",
                    List.of(FieldError.of("status", "must be one of " + java.util.Arrays.toString(
                            PackStatus.values()))));
        }
    }

    private static String joined(String... parts) {
        return java.util.Arrays.stream(parts).filter(p -> p != null && !p.isBlank()).map(String::trim)
                .collect(Collectors.joining(", "));
    }

    private PackJpaEntity requirePack(PickJpaEntity pick) {
        return packs.findByPickId(pick.getId()).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private OrderSummary requireOrder(UUID orderId) {
        return orders.findById(orderId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }
}
