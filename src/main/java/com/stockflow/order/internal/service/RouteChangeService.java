package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.RouteChangeCosted;
import com.stockflow.contracts.RouteChangeDecided;
import com.stockflow.contracts.RouteChangeRequested;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRoute;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.RouteChangeRequest;
import com.stockflow.order.internal.domain.RouteChangeRequestRepository;
import com.stockflow.order.internal.domain.RouteChangeStatus;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.RouteChangeQueries;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * A route change as an exception (quote rework 18/12; THIET-KE-BE §1.3, §1.4; owner decision step 8): the Production
 * Coordinator asks to change a costed request's warehouse or some lines' producers, with a reason; the Accountant costs
 * the lines it touches; no cost risen applies it at once, a cost risen waits for the Sales Manager - never whoever asked
 * or costed (four eyes, {@link RouteChangeRequest}).
 *
 * <p>Applying it writes a new route version ({@link PricingRequest#changeRoute}), names it on the change, gives each
 * touched line a ROUTE_CHANGE cost sheet superseding the one in force (the untouched keep theirs), and carries the
 * change to the order the request governs: refused once a production order past DRAFT carries what it moves - another
 * warehouse while any production order of the order is past DRAFT and not cancelled or closed, or while stock is held
 * there; another producer while a production order carrying that line is SENT, ACCEPTED, SAMPLE_PENDING,
 * IN_PRODUCTION or PARTIALLY_RECEIVED ({@code ROUTE_CHANGE_PRODUCTION_SENT}) - the DRAFT production orders it concerns
 * are cancelled ({@link RouteChangeQueries#CANCELLED_PREFIX}), and the order moves to the new warehouse
 * ({@link ShippingWarehouseService#followRoute}).</p>
 *
 * <p>Lock order (THIET-KE-BE §3): asking and withdrawing - the request's row, then the open change's. Costing and
 * deciding - the order the request governs (looked up unlocked, then locked: it comes first in every chain that
 * touches it), the request's row, the change's, the request's sheets in id order, the order's production orders in id
 * order, then the SKU locks and cartons of the warehouse move. The pricing request row sits right after the order's,
 * before anything the order owns.</p>
 */
@Service
@Transactional
public class RouteChangeService {

    private static final Logger log = LoggerFactory.getLogger(RouteChangeService.class);

    /** A production order carrying a line whose producer changes refuses the change in these statuses (§1.4). */
    private static final Set<ProductionOrderStatus> PRODUCER_FIXED = EnumSet.of(ProductionOrderStatus.SENT,
            ProductionOrderStatus.ACCEPTED, ProductionOrderStatus.SAMPLE_PENDING, ProductionOrderStatus.IN_PRODUCTION,
            ProductionOrderStatus.PARTIALLY_RECEIVED);
    /** Any production order of the order in another status than these refuses a warehouse change (§1.4). */
    private static final Set<ProductionOrderStatus> WAREHOUSE_FREE = EnumSet.of(ProductionOrderStatus.DRAFT,
            ProductionOrderStatus.CANCELLED, ProductionOrderStatus.CLOSED);

    /** What the coordinator asks: another warehouse (null: unchanged) and/or line id to producer, with a reason. */
    public record AskCommand(long version, UUID warehouseId, Map<UUID, UUID> producerByLine, String reason) {
    }

    /** What the Accountant types: each touched line's proposed unit cost, valid until (null: the policy's default). */
    public record CostCommand(long version, LocalDate validUntil, String note, Map<UUID, BigDecimal> unitCostByLine) {
    }

    /** What applying did to the order the request governs. */
    public record Effects(List<UUID> cancelledProductionOrderIds, boolean shippingWarehouseChanged) {
    }

    private final PricingRequestRepository requests;
    private final RouteChangeRequestRepository changes;
    private final OrderRepository orders;
    private final ProductionOrderRepository productionOrders;
    private final SkuCostSheetJpaRepository sheets;
    private final CostSheetService costSheets;
    private final PricingRouteService routes;
    private final ShippingWarehouseService shippingWarehouses;
    private final RouteChangeQueries queries;
    private final MarginPolicyReader policy;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    RouteChangeService(PricingRequestRepository requests, RouteChangeRequestRepository changes, OrderRepository orders,
                       ProductionOrderRepository productionOrders, SkuCostSheetJpaRepository sheets,
                       CostSheetService costSheets, PricingRouteService routes,
                       ShippingWarehouseService shippingWarehouses, RouteChangeQueries queries,
                       MarginPolicyReader policy, ApplicationEventPublisher events, Clock clock) {
        this.requests = requests;
        this.changes = changes;
        this.orders = orders;
        this.productionOrders = productionOrders;
        this.sheets = sheets;
        this.costSheets = costSheets;
        this.routes = routes;
        this.shippingWarehouses = shippingWarehouses;
        this.queries = queries;
        this.policy = policy;
        this.events = events;
        this.clock = clock;
    }

    // ---- ask / withdraw -------------------------------------------------------------------------------------------

    /**
     * The coordinator asks. The new route is checked now as a lock checks it (warehouse active, producers active with
     * an address, each printing its lines), on a copy of the request read apart, and the order's production orders are
     * checked as applying will check them - so a change that could never apply is refused at once, not after costing;
     * so is one moving the warehouse while stock is held for the order at the old one (decision of 19/12/2026,
     * {@code ORDER_SHIPPING_WAREHOUSE_LOCKED}, as applying answers).
     *
     * @throws BusinessException {@code PRICING_REQUEST_NOT_FOUND}; {@code OPTIMISTIC_LOCK} (the request's version);
     *         {@code ROUTE_CHANGE_NOT_ALLOWED} (details.reason NOT_COSTED, ALREADY_OPEN, NOTHING_CHANGES);
     *         {@code ROUTE_CHANGE_PRODUCTION_SENT}; {@code ORDER_SHIPPING_WAREHOUSE_LOCKED}; the route lock's refusals
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "route-change-request", resourceId = "#result?.id()")
    public RouteChangeRequest ask(UUID requestId, AskCommand command, UUID by) {
        PricingRequest request = requests.findForUpdate(requestId).orElseThrow(PricingRequestService::notFound);
        PricingRequestService.requireVersion(request, command.version());
        Map<UUID, UUID> producerByLine = command.producerByLine() == null ? Map.of() : command.producerByLine();
        if (!producerByLine.keySet().stream().allMatch(lineId -> request.line(lineId).isPresent())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A line named is not of pricing request "
                    + request.requestNumber(), List.of(com.stockflow.common.api.FieldError.of("lines",
                    "a line of the request")));
        }
        Instant now = clock.instant();
        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, command.warehouseId(),
                producerByLine, changes.openExists(requestId), command.reason(), by, now);
        queries.orderOf(requestId).flatMap(id -> orders.findById(new OrderId(id))).ifPresent(order -> {
            requireOrderAllows(order, request, change, false);
            // Decision of 19/12/2026: stock held at the old warehouse refuses the move here, as applying would.
            shippingWarehouses.requireRouteMovable(order, change.warehouseId());
        });
        PricingRequest copy = requests.findById(requestId).orElseThrow(PricingRequestService::notFound);
        copy.changeRoute(Identifiers.newId(), change, facts(copy, change), by, now);
        RouteChangeRequest saved = changes.save(change);
        events.publishEvent(new RouteChangeRequested(saved.id(), requestId, request.requestNumber(), now));
        log.info("Route change {} asked on pricing request {} ({} line(s){})", saved.id(), request.requestNumber(),
                saved.lines().size(), saved.warehouseId() == null ? "" : ", another warehouse");
        return saved;
    }

    /**
     * The coordinator withdraws a change still waiting, with a reason.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_NOT_FOUND}; {@code OPTIMISTIC_LOCK} for another version;
     *         {@code ROUTE_CHANGE_NOT_ALLOWED} (STATE)
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "route-change-request", resourceId = "#id")
    public RouteChangeRequest withdraw(UUID id, long version, String reason, UUID by) {
        RouteChangeRequest unlocked = find(id);
        requests.findForUpdate(unlocked.pricingRequestId()).orElseThrow(PricingRequestService::notFound);
        RouteChangeRequest change = lockedAt(id, version);
        change.withdraw(by, reason, clock.instant());
        return changes.save(change);
    }

    // ---- cost / decide --------------------------------------------------------------------------------------------

    /**
     * The Accountant costs the change. No proposed cost above its current one: applied at once, in this transaction;
     * otherwise AWAITING_APPROVAL for the Sales Manager.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code ROUTE_CHANGE_NOT_ALLOWED};
     *         {@code PRICING_COSTS_INCOMPLETE}; {@code VALIDATION_FAILED}; and when it applies, as {@link #approve}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "route-change-request", resourceId = "#id")
    public RouteChangeRequest cost(UUID id, CostCommand command, UUID by) {
        Locked locked = lockForDecision(id, command.version());
        Instant now = clock.instant();
        LocalDate validUntil = command.validUntil() != null ? command.validUntil()
                : CostSheet.defaultValidUntil(BusinessCalendar.date(now), policy.company().costValidityDays());
        boolean rose = locked.change().cost(currentCosts(locked), command.unitCostByLine() == null ? Map.of()
                : command.unitCostByLine(), validUntil, command.note(), by, now);
        if (rose) {
            RouteChangeRequest saved = changes.save(locked.change());
            events.publishEvent(new RouteChangeCosted(saved.id(), saved.pricingRequestId(),
                    locked.request().requestNumber(), true, now));
            return saved;
        }
        RouteChangeRequest saved = apply(locked, by, now, route -> locked.change().applyWithoutApproval(route));
        events.publishEvent(new RouteChangeCosted(saved.id(), saved.pricingRequestId(),
                locked.request().requestNumber(), false, now));
        return saved;
    }

    /**
     * The Sales Manager approves a change whose cost rose; the current costs are read again and must be those costed.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_SAME_PERSON} (403); {@code ROUTE_CHANGE_NOT_ALLOWED};
     *         {@code ROUTE_CHANGE_STALE}; {@code ROUTE_CHANGE_PRODUCTION_SENT}; {@code ORDER_SHIPPING_WAREHOUSE_LOCKED};
     *         the route lock's refusals
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "route-change-request", resourceId = "#id")
    public RouteChangeRequest approve(UUID id, long version, String note, UUID by) {
        Locked locked = lockForDecision(id, version);
        Instant now = clock.instant();
        locked.change().requireCurrentUnchanged(currentCosts(locked));
        return apply(locked, by, now, route -> locked.change().approve(by, note, route, now));
    }

    /**
     * The Sales Manager rejects a change whose cost rose, with a reason: the route and the costs stay.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_SAME_PERSON} (403); {@code ROUTE_CHANGE_NOT_ALLOWED}
     */
    @Auditable(action = AuditAction.REJECT, resourceType = "route-change-request", resourceId = "#id")
    public RouteChangeRequest reject(UUID id, long version, String reason, UUID by) {
        RouteChangeRequest unlocked = find(id);
        PricingRequest request = requests.findForUpdate(unlocked.pricingRequestId())
                .orElseThrow(PricingRequestService::notFound);
        RouteChangeRequest change = lockedAt(id, version);
        Instant now = clock.instant();
        change.reject(by, reason, now);
        RouteChangeRequest saved = changes.save(change);
        events.publishEvent(new RouteChangeDecided(saved.id(), saved.pricingRequestId(), request.requestNumber(),
                "REJECTED", queries.orderOf(saved.pricingRequestId()).orElse(null), now));
        return saved;
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public RouteChangeRequest get(UUID id) {
        return find(id);
    }

    /** What applying did; null for a change not applied. */
    @Transactional(readOnly = true)
    public Effects effectsOf(RouteChangeRequest change) {
        if (change.status() != RouteChangeStatus.APPLIED) {
            return null;
        }
        Instant appliedAt = change.decidedAt() != null ? change.decidedAt() : change.costedAt();
        boolean moved = change.warehouseId() != null && queries.orderOf(change.pricingRequestId())
                .flatMap(id -> orders.findById(new OrderId(id)))
                .filter(o -> change.warehouseId().equals(o.shippingWarehouseId())
                        && o.shippingWarehouseChosenAt() != null && !o.shippingWarehouseChosenAt().isBefore(appliedAt))
                .isPresent();
        return new Effects(queries.cancelledBy(change.id()), moved);
    }

    // ---- applying ---------------------------------------------------------------------------------------------------

    private record Locked(Order order, PricingRequest request, RouteChangeRequest change,
                          Map<UUID, CostSheet> sheetByLine) {
    }

    @FunctionalInterface
    private interface Decision {
        void apply(UUID routeId);
    }

    /** The locks of a costing or a decision, in order: order, request, change, the request's sheets in id order. */
    private Locked lockForDecision(UUID id, long version) {
        RouteChangeRequest unlocked = find(id);
        Optional<UUID> orderId = queries.orderOf(unlocked.pricingRequestId());
        Order order = orderId.flatMap(o -> orders.findByIdForUpdate(new OrderId(o))).orElse(null);
        PricingRequest request = requests.findForUpdate(unlocked.pricingRequestId())
                .orElseThrow(PricingRequestService::notFound);
        // Re-checked under the request's lock: the order the request governs is written once, never moved.
        if (!Objects.equals(orderId.orElse(null), queries.orderOf(request.id()).orElse(null))) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The order of pricing request "
                    + request.requestNumber() + " changed meanwhile; try again");
        }
        RouteChangeRequest change = lockedAt(id, version);
        Map<String, UUID> lineOfSku = new HashMap<>();
        request.lines().forEach(l -> lineOfSku.put(l.sku(), l.id()));
        Map<UUID, CostSheet> sheetByLine = new HashMap<>();
        sheets.findActiveOfRequest(request.id()).stream().map(CostSheetPersistenceMapper::toDomain)
                .sorted(Comparator.comparing(CostSheet::id))
                .forEach(sheet -> {
                    sheets.findByIdForUpdate(sheet.id());
                    UUID line = lineOfSku.get(sheet.sku());
                    if (line != null) {
                        sheetByLine.put(line, sheet);
                    }
                });
        return new Locked(order, request, change, sheetByLine);
    }

    /** Each touched line's cost in force: its sheet's one break. */
    private static Map<UUID, BigDecimal> currentCosts(Locked locked) {
        Map<UUID, BigDecimal> current = new HashMap<>();
        locked.change().lines().forEach(line -> {
            CostSheet sheet = locked.sheetByLine().get(line.pricingRequestLineId());
            if (sheet != null) {
                current.put(line.pricingRequestLineId(), sheet.breaks().getFirst().unitCost());
            }
        });
        return current;
    }

    /**
     * The order of THIET-KE-BE's L0 notes: the order's production orders checked, the new route written, the change
     * applied naming it (never saved REQUESTED and costed), the request then the change saved (the change's trigger
     * reads the route), the touched lines' sheets replaced, then the order: drafts cancelled, warehouse followed.
     */
    private RouteChangeRequest apply(Locked locked, UUID by, Instant now, Decision decision) {
        PricingRequest request = locked.request();
        RouteChangeRequest change = locked.change();
        List<ProductionOrder> concerned = locked.order() == null ? List.of()
                : requireOrderAllows(locked.order(), request, change, true);
        PricingRoute route = request.changeRoute(Identifiers.newId(), change, facts(request, change), by, now);
        decision.apply(route.id());
        requests.save(request);
        RouteChangeRequest saved = changes.save(change);
        LocalDate costedOn = BusinessCalendar.date(change.costedAt());
        for (RouteChangeRequest.Line line : change.lines()) {
            CostSheet current = locked.sheetByLine().get(line.pricingRequestLineId());
            if (current == null) {
                // The costing and the approval refuse a line with no sheet in force before this point (PRICING_COSTS_
                // INCOMPLETE, ROUTE_CHANGE_STALE); stated here too, so a later path cannot answer a 500.
                throw new BusinessException(ErrorCode.ROUTE_CHANGE_STALE, "Line " + line.pricingRequestLineId()
                        + " of route change " + change.id() + " has no cost in force", List.of(),
                        Map.<String, Object>of("lineId", line.pricingRequestLineId().toString()));
            }
            CostSheet changed = current.routeChanged(Identifiers.newId(), line.proposedUnitCost(), costedOn,
                    change.costValidUntil(), route.id(), by, now);
            costSheets.replaceForRouteChange(changed, current, by, now);
        }
        if (locked.order() != null) {
            for (ProductionOrder draft : concerned) {
                draft.cancel(RouteChangeQueries.CANCELLED_PREFIX + change.id() + ": " + abbreviate(change.reason()),
                        by, now);
                productionOrders.save(draft);
            }
            if (change.warehouseId() != null) {
                shippingWarehouses.followRoute(locked.order(), change.warehouseId(), by);
            }
        }
        events.publishEvent(new RouteChangeDecided(saved.id(), saved.pricingRequestId(), request.requestNumber(),
                "APPLIED", locked.order() == null ? null : locked.order().id().value(), now));
        log.info("Route change {} applied to pricing request {}: route {}, {} draft production order(s) cancelled",
                saved.id(), request.requestNumber(), route.routeNo(), concerned.size());
        return saved;
    }

    /**
     * The §1.4 refusals against the order's production orders, answering the DRAFT ones the change concerns.
     *
     * @param lock whether to lock them, in id order: applying does (after the order, the request and the sheets);
     *             asking only reads, holding no order lock
     */
    private List<ProductionOrder> requireOrderAllows(Order order, PricingRequest request, RouteChangeRequest change,
                                                     boolean lock) {
        Set<UUID> movedLines = new HashSet<>();
        change.lines().stream().filter(l -> l.producerId() != null)
                .forEach(l -> movedLines.add(l.pricingRequestLineId()));
        Set<UUID> movedOrderLines = new HashSet<>();
        order.lines().forEach(l -> {
            if (l.pricingRequestLineId() != null && movedLines.contains(l.pricingRequestLineId())) {
                movedOrderLines.add(l.id());
            }
        });
        boolean warehouseMoves = change.warehouseId() != null;
        List<ProductionOrder> all = productionOrders.ofSalesOrder(order.id().value()).stream()
                .sorted(Comparator.comparing(ProductionOrder::id))
                .map(p -> lock ? productionOrders.findByIdForUpdate(p.id()).orElse(p) : p).toList();
        List<UUID> blocking = new ArrayList<>();
        List<ProductionOrder> drafts = new ArrayList<>();
        for (ProductionOrder p : all) {
            boolean carriesMoved = p.lines().stream().anyMatch(l -> movedOrderLines.contains(l.orderLineId()));
            if (warehouseMoves && !WAREHOUSE_FREE.contains(p.status())
                    || carriesMoved && PRODUCER_FIXED.contains(p.status())) {
                blocking.add(p.id());
            } else if (p.status() == ProductionOrderStatus.DRAFT && (warehouseMoves || carriesMoved)) {
                drafts.add(p);
            }
        }
        if (!blocking.isEmpty()) {
            throw new BusinessException(ErrorCode.ROUTE_CHANGE_PRODUCTION_SENT, ("Pricing request %s: production "
                    + "order(s) of order %s already sent carry what the change moves").formatted(request.requestNumber(),
                    order.orderNumber()), List.of(), Map.<String, Object>of("productionOrderIds",
                    blocking.stream().map(UUID::toString).toList()));
        }
        return drafts;
    }

    private PricingRequest.RouteFacts facts(PricingRequest request, RouteChangeRequest change) {
        PricingRoute current = request.currentRoute().orElseThrow();
        Map<UUID, UUID> producers = new HashMap<>(current.producers());
        change.lines().stream().filter(l -> l.producerId() != null)
                .forEach(l -> producers.put(l.pricingRequestLineId(), l.producerId()));
        return routes.facts(request, change.warehouseId() == null ? current.warehouseId() : change.warehouseId(),
                producers);
    }

    private RouteChangeRequest find(UUID id) {
        return changes.findById(id).orElseThrow(() -> notFound(id));
    }

    private RouteChangeRequest lockedAt(UUID id, long version) {
        RouteChangeRequest change = changes.findForUpdate(id).orElseThrow(() -> notFound(id));
        if (change.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Route change " + id
                    + " changed since it was read (version " + change.version() + ")");
        }
        return change;
    }

    static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.ROUTE_CHANGE_NOT_FOUND, "No route change " + id);
    }

    private static String abbreviate(String reason) {
        return reason.length() <= 400 ? reason : reason.substring(0, 400);
    }

    /** The line of the request, for views. */
    static Optional<PricingRequestLine> line(PricingRequest request, UUID lineId) {
        return request.line(lineId);
    }
}
