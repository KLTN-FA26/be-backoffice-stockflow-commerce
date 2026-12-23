package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.contracts.DelayAlertOpened;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DelayAlert;
import com.stockflow.order.internal.domain.DelayAlertEvaluator;
import com.stockflow.order.internal.domain.DelayAlertRepository;
import com.stockflow.order.internal.domain.DelayAlertType;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.ProductionScheduleQuery;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.product.api.CustomerSkus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The delay alerts of the production schedule (4A-7, kltn-docs 17 §4.12 steps 48-49, BR-30): recomputed for one sales
 * order after an operation that may change them ({@code DelayAlertListener}) and for every followed order each night
 * ({@code DelayAlertSweepJob}). The rules are {@link DelayAlertEvaluator}'s; this reads the facts and writes what
 * changed. An alert opening publishes {@link DelayAlertOpened}, which the notification module turns into in-app
 * messages; a close tells nobody.
 *
 * <p><b>Never blocking.</b> A recompute runs in a transaction of its own after the operation committed, so its failure
 * reaches no operation: the listener's event stays incomplete in the registry and is retried, and the nightly sweep is
 * the last net. Nothing reads an alert to refuse anything.</p>
 *
 * <p><b>One at a time per order.</b> A recompute takes the order's advisory lock ({@link DelayAlertRepository#lockSalesOrder})
 * before reading anything, so two of them for one order - a listener and the sweep - run one after the other and the
 * later one sees what the earlier committed; the unique index of open alerts would make a duplicate harmless anyway.</p>
 *
 * <p><b>Which orders are followed.</b> Both while the order still owes batches ({@link #SHORTAGE_FOLLOWED},
 * {@link #DELIVERY_FOLLOWED}): from confirmation until everything left. Not only until release: an order of several
 * batches is released once its first is covered while later ones are still short (17 §4.2 step 5), and PO_NEEDED is
 * what reminds the coordinator to draw them up batch by batch. The shortage counts held stock and what was already
 * picked for the order, earliest batch first, so a batch released or handed over is covered and only later batches can
 * lack anything. An order AWAITING_STOCK (4A-6) is followed by both: its next batch is short and a production order
 * was sent for it, which is exactly what AT_RISK, PRODUCTION_LATE and DELIVERY_LATE watch.</p>
 */
@Service
public class DelayAlertService {

    private static final Logger log = LoggerFactory.getLogger(DelayAlertService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /**
     * 17 §4.2 step 5, §4.3 step 6: the orders whose shortage becomes production orders - confirmed, waiting for stock
     * (4A-6), and on past release while later batches are short. An order on hold is followed by {@link #followed} when it was held from one of
     * these.
     */
    static final Set<OrderStatus> SHORTAGE_FOLLOWED = Collections.unmodifiableSet(EnumSet.of(OrderStatus.CONFIRMED,
            OrderStatus.AWAITING_STOCK, OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING, OrderStatus.PACKED,
            OrderStatus.PARTIALLY_FULFILLED));

    /**
     * Confirmed and not yet all handed over (17 §4.5). Before confirmation the seller is not yet bound to deliver; from
     * SHIPPED on everything has left. An order on hold: as for {@link #SHORTAGE_FOLLOWED}.
     */
    static final Set<OrderStatus> DELIVERY_FOLLOWED = Collections.unmodifiableSet(EnumSet.of(OrderStatus.CONFIRMED,
            OrderStatus.AWAITING_STOCK, OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING, OrderStatus.PACKED,
            OrderStatus.PARTIALLY_FULFILLED));

    /**
     * Whether an order in {@code status} is followed by {@code stages}. An order ON_HOLD is followed only when the
     * status it was held from is: a hold after confirmation (payment, address, customer) still owes its batches, but a
     * credit hold placed when the contract was signed (no status before it) is not confirmed yet - nothing is to be made
     * or delivered for it until the accountant approves.
     */
    static boolean followed(Set<OrderStatus> stages, OrderStatus status, OrderStatus statusBeforeHold) {
        if (status == OrderStatus.ON_HOLD) {
            return statusBeforeHold != null && stages.contains(statusBeforeHold);
        }
        return stages.contains(status);
    }

    /** What one recompute changed. */
    public record Recomputed(int opened, int closed) {
    }

    private final DelayAlertRepository alerts;
    private final ProductionScheduleQuery query;
    private final OrderRepository orders;
    private final ProductionOrderRepository productionOrders;
    private final ProductionOrderService productionOrderService;
    private final SalesContractRepository contracts;
    private final WorkshopRepository workshops;
    private final WarehousePrintCapability printCapability;
    private final CustomerSkus customerSkus;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final int defaultLeadDays;
    private final ProductionNeedBy needBy;

    DelayAlertService(DelayAlertRepository alerts, ProductionScheduleQuery query, OrderRepository orders,
                      ProductionOrderRepository productionOrders, ProductionOrderService productionOrderService,
                      SalesContractRepository contracts, WorkshopRepository workshops,
                      WarehousePrintCapability printCapability, CustomerSkus customerSkus,
                      ApplicationEventPublisher events, Clock clock,
                      @Value("${stockflow.production-schedule.default-lead-days:14}") int defaultLeadDays,
                      ProductionNeedBy needBy) {
        this.needBy = needBy;
        if (defaultLeadDays < 0) {
            throw new IllegalArgumentException("stockflow.production-schedule.default-lead-days must not be negative");
        }
        this.alerts = alerts;
        this.query = query;
        this.orders = orders;
        this.productionOrders = productionOrders;
        this.productionOrderService = productionOrderService;
        this.contracts = contracts;
        this.workshops = workshops;
        this.printCapability = printCapability;
        this.customerSkus = customerSkus;
        this.events = events;
        this.clock = clock;
        this.defaultLeadDays = defaultLeadDays;
    }

    /** The business day now, in Vietnam: what "past the day" is counted against. */
    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE);
    }

    /**
     * Opens and closes the alerts of {@code salesOrderId} to match its facts now. Idempotent: run twice, the second
     * changes nothing.
     *
     * <p>Joins the caller's transaction: the listener's own ({@code @ApplicationModuleListener} is REQUIRES_NEW
     * already) or the one the sweep opens per order. A REQUIRES_NEW here would hold a second pooled connection for the
     * whole recompute while the caller's sat idle.</p>
     */
    @Transactional
    public Recomputed recompute(UUID salesOrderId) {
        Objects.requireNonNull(salesOrderId, "salesOrderId");
        alerts.lockSalesOrder(salesOrderId);
        Order order = orders.findById(new OrderId(salesOrderId)).orElse(null);
        List<DelayAlert> open = alerts.openOf(salesOrderId);
        if (order == null) {
            // Gone: nothing holds for it any more.
            return new Applying(salesOrderId, null, Map.of(), Map.of(), Map.of(), open, Set.of()).run();
        }
        List<ProductionOrder> production = productionOrders.ofSalesOrder(salesOrderId);
        Map<UUID, LocalDate> expected = query.expectedCompletionDates(salesOrderId);
        List<DeliveryBatch> schedule = order.paidByContract()
                ? contracts.findLiveByOrderId(salesOrderId).map(SalesContract::schedule).orElse(List.of())
                : List.of();
        boolean shortageFollowed = followed(SHORTAGE_FOLLOWED, order.status(), order.statusBeforeHold())
                && !schedule.isEmpty();
        boolean deliveryFollowed = followed(DELIVERY_FOLLOWED, order.status(), order.statusBeforeHold())
                && !schedule.isEmpty();
        Map<UUID, Map<UUID, Integer>> lacking = shortageFollowed ? productionOrderService.lackingByBatch(salesOrderId)
                : Map.of();
        Set<UUID> handedOver = DelayAlertEvaluator.handedOver(schedule, settledCartons(order));

        List<DelayAlertEvaluator.Production> productions = production.stream()
                .map(p -> new DelayAlertEvaluator.Production(p.id(), p.status(), p.needByDate(), expected.get(p.id())))
                .toList();
        Map<UUID, Integer> leadDays = leadDays(order, lacking);
        List<DelayAlertEvaluator.Batch> batches = schedule.stream()
                .map(b -> new DelayAlertEvaluator.Batch(b.id(), b.windowStart(), b.windowEnd(),
                        lacking.getOrDefault(b.id(), Map.of()).values().stream().mapToInt(Integer::intValue).sum(),
                        handedOver.contains(b.id()), leadDays.getOrDefault(b.id(), defaultLeadDays)))
                .toList();
        DelayAlertEvaluator.Facts facts = new DelayAlertEvaluator.Facts(productions, batches, shortageFollowed,
                deliveryFollowed, needBy.leadDays());
        Set<DelayAlertEvaluator.Condition> holding = DelayAlertEvaluator.conditions(facts, today());
        Map<UUID, ProductionOrder> productionById = production.stream()
                .collect(Collectors.toMap(ProductionOrder::id, p -> p));
        Map<UUID, DeliveryBatch> batchById = schedule.stream().collect(Collectors.toMap(DeliveryBatch::id, b -> b));
        return new Applying(salesOrderId, order, productionById, batchById, expected, open, holding).run();
    }

    /** Writes what the evaluator decided and announces each alert this recompute was the one to open. */
    private final class Applying {

        private final UUID salesOrderId;
        private final Order order;
        private final Map<UUID, ProductionOrder> production;
        private final Map<UUID, DeliveryBatch> batches;
        private final Map<UUID, LocalDate> expected;
        private final List<DelayAlert> open;
        private final Set<DelayAlertEvaluator.Condition> holding;

        Applying(UUID salesOrderId, Order order, Map<UUID, ProductionOrder> production,
                 Map<UUID, DeliveryBatch> batches, Map<UUID, LocalDate> expected, List<DelayAlert> open,
                 Set<DelayAlertEvaluator.Condition> holding) {
            this.salesOrderId = salesOrderId;
            this.order = order;
            this.production = production;
            this.batches = batches;
            this.expected = expected;
            this.open = open;
            this.holding = holding;
        }

        Recomputed run() {
            DelayAlertEvaluator.Changes changes = DelayAlertEvaluator.reconcile(open, holding);
            Instant now = clock.instant();
            int closed = 0;
            for (DelayAlert alert : changes.toClose()) {
                if (alerts.close(alert.id(), now)) {
                    closed++;
                    log.info("Delay alert {} {} closed: its condition no longer holds", alert.type(), alert.subjectId());
                }
            }
            int opened = 0;
            for (DelayAlertEvaluator.Condition condition : changes.toOpen()) {
                DelayAlert alert = DelayAlert.open(Identifiers.newId(), condition, salesOrderId, now);
                if (alerts.open(alert)) {
                    opened++;
                    events.publishEvent(announcement(alert));
                    log.info("Delay alert {} opened on {} of order {}", alert.type(), alert.subjectId(),
                            order.orderNumber().value());
                }
            }
            return new Recomputed(opened, closed);
        }

        private DelayAlertOpened announcement(DelayAlert alert) {
            ProductionOrder made = alert.productionOrderId() == null ? null : production.get(alert.productionOrderId());
            DeliveryBatch batch = alert.deliveryBatchId() == null ? null : batches.get(alert.deliveryBatchId());
            LocalDate due = switch (alert.type()) {
                case AT_RISK, PRODUCTION_LATE -> made.needByDate();
                case PO_NEEDED -> batch.windowStart();
                case DELIVERY_LATE -> batch.windowEnd();
            };
            return new DelayAlertOpened(alert.id(), alert.type().name(), alert.salesOrderId(),
                    order.orderNumber().value(), alert.productionOrderId(), made == null ? null : made.code(),
                    alert.deliveryBatchId(), batch == null ? null : batch.seq(),
                    made != null ? made.receivingWarehouseId() : order.shippingWarehouseId(), due,
                    alert.type() == DelayAlertType.AT_RISK ? expected.get(made.id()) : null, alert.openedAt());
        }
    }

    /**
     * BR-30, B44: the lead time PO_NEEDED counts each batch with, by batch id: for each line it lacks the shortest standard
     * lead time among the workshops in use printing it, then the longest of its lines - the batch waits for the last. A
     * batch is absent, counted with the configured default (14 days), while its order has no warehouse, and when no
     * workshop in use prints a line of it.
     */
    private Map<UUID, Integer> leadDays(Order order, Map<UUID, Map<UUID, Integer>> lacking) {
        Map<UUID, String> skuOf = new HashMap<>();
        order.lines().forEach(line -> skuOf.put(line.id(), line.sku().code()));
        Set<String> skus = lacking.values().stream().flatMap(lines -> lines.entrySet().stream())
                .filter(line -> line.getValue() > 0).map(line -> skuOf.get(line.getKey())).collect(Collectors.toSet());
        Map<UUID, Integer> days = new HashMap<>();
        if (order.shippingWarehouseId() == null || skus.isEmpty()) {
            return days;
        }
        List<Workshop> active = workshops.activeOf(order.shippingWarehouseId());
        Map<UUID, List<WarehousePrintCapability.Unprintable>> refused = printCapability.unprintableBy(active,
                customerSkus.findAll(skus).values().stream().map(own -> new WarehousePrintCapability.PrintedLine(
                        own.sku(), own.designSnapshotId())).toList());
        Map<String, Integer> shortest = new HashMap<>();
        for (Workshop workshop : active) {
            Set<String> notPrinted = refused.get(workshop.id()).stream()
                    .map(WarehousePrintCapability.Unprintable::sku).collect(Collectors.toSet());
            skus.stream().filter(sku -> !notPrinted.contains(sku))
                    .forEach(sku -> shortest.merge(sku, workshop.standardLeadDays(), Math::min));
        }
        lacking.forEach((batchId, lines) -> {
            List<String> wanted = lines.entrySet().stream().filter(line -> line.getValue() > 0)
                    .map(line -> skuOf.get(line.getKey())).toList();
            if (!wanted.isEmpty() && shortest.keySet().containsAll(wanted)) {
                days.put(batchId, wanted.stream().mapToInt(shortest::get).max().orElseThrow());
            }
        });
        return days;
    }

    /** Per carton line, the cartons handed over (and not come back) or closed: what of the line no batch owes. */
    private static Map<UUID, Integer> settledCartons(Order order) {
        Map<UUID, Integer> settled = new HashMap<>();
        for (OrderLine line : order.lines()) {
            if (line.cartons() == null || line.unitsPerCarton() == null || line.unitsPerCarton() <= 0) {
                continue;
            }
            int units = line.quantity() - order.unshippedUnits(line.id());
            settled.put(line.id(), units / line.unitsPerCarton());
        }
        return settled;
    }

    // ---- the sweep --------------------------------------------------------------------------------------------------

    /** The sales orders the nightly sweep recomputes: followed ones, with an open production order or an open alert. */
    @Transactional(readOnly = true)
    public List<UUID> sweepCandidates() {
        Set<String> statuses = new java.util.TreeSet<>();
        SHORTAGE_FOLLOWED.forEach(status -> statuses.add(status.name()));
        DELIVERY_FOLLOWED.forEach(status -> statuses.add(status.name()));
        return alerts.salesOrdersToSweep(statuses);
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    /**
     * Alerts for the order page and the list (step 49), newest first; a warehouse-bound caller sees those whose
     * warehouse is one of theirs. Every type, for a caller who follows delivery too.
     */
    @Transactional(readOnly = true)
    public PageResponse<ProductionScheduleQuery.AlertView> list(UUID salesOrderId, DelayAlertType type,
                                                                boolean openOnly, int page, int size) {
        return list(salesOrderId, type, true, openOnly, page, size);
    }

    /**
     * As {@link #list(UUID, DelayAlertType, boolean, int, int)}, leaving out {@code DELIVERY_LATE} unless
     * {@code withDeliveryLate}: 17 §3 and BR-30 give the Production Coordinator every alert but the delivery one, which
     * is for those who deliver. Asking for that type alone without it finds nothing.
     */
    @Transactional(readOnly = true)
    public PageResponse<ProductionScheduleQuery.AlertView> list(UUID salesOrderId, DelayAlertType type,
                                                                boolean withDeliveryLate, boolean openOnly, int page,
                                                                int size) {
        EnumSet<DelayAlertType> types = type == null ? EnumSet.allOf(DelayAlertType.class) : EnumSet.of(type);
        if (!withDeliveryLate) {
            types.remove(DelayAlertType.DELIVERY_LATE);
        }
        Pageable pageable = Pages.of(page, size);
        ProductionScheduleQuery.AlertPage found = query.alerts(salesOrderId, types, openOnly,
                WarehouseScope.restriction().map(AssignedWarehouses::ids).orElse(null), pageable.getPageSize(),
                pageable.getOffset());
        return PageResponse.of(found.items(), page, size, found.total());
    }

    /**
     * The open delay flags of each production order, by its id, as the production schedule shows them (17 §4.12 step
     * 47): its own (AT_RISK, PRODUCTION_LATE) and its delivery batch's DELIVERY_LATE - the rule
     * {@code alertsOnly} filters on. One read for all of them; a production order with none is absent.
     *
     * @param batchOf each production order's delivery batch, by production order id; null for one whose batch's
     *                DELIVERY_LATE is not its concern (closed, its goods in): its own flags only
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<DelayAlert>> flagsOfProductionOrders(Map<UUID, UUID> batchOf) {
        if (batchOf.isEmpty()) {
            return Map.of();
        }
        Set<UUID> subjects = new java.util.HashSet<>(batchOf.keySet());
        batchOf.values().stream().filter(Objects::nonNull).forEach(subjects::add);
        Map<UUID, List<DelayAlert>> bySubject = alerts.openOn(subjects).stream()
                .collect(Collectors.groupingBy(DelayAlert::subjectId));
        Map<UUID, List<DelayAlert>> flags = new HashMap<>();
        batchOf.forEach((productionOrderId, batchId) -> {
            List<DelayAlert> own = new ArrayList<>(bySubject.getOrDefault(productionOrderId, List.of()));
            (batchId == null ? List.<DelayAlert>of() : bySubject.getOrDefault(batchId, List.<DelayAlert>of())).stream()
                    .filter(alert -> alert.type() == DelayAlertType.DELIVERY_LATE).forEach(own::add);
            if (!own.isEmpty()) {
                flags.put(productionOrderId, own);
            }
        });
        return flags;
    }

    /** The open alerts on these production orders and batches. */
    @Transactional(readOnly = true)
    public List<DelayAlert> openOn(java.util.Collection<UUID> subjectIds) {
        return new ArrayList<>(alerts.openOn(subjectIds));
    }
}
