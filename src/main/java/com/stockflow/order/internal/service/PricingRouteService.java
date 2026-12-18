package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.contracts.PricingRequestCosted;
import com.stockflow.contracts.PricingRequestRouted;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.domain.PricingRequestStatus;
import com.stockflow.order.internal.domain.PricingRoute;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerPrintTerms;
import com.stockflow.order.internal.domain.ProducerRepository;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The Production Coordinator's step (quote rework 18/12, QUYET-DINH step 3; HOP-DONG-API §3): the facts they decide
 * on, and the lock of the warehouse and of a producer per line. The system suggests nothing - there is no schedule, no
 * capacity and no cost per producer to choose by (owner, 18/12) - it lays out what it knows and fills in what was chosen
 * last time for the same customer's SKUs.
 *
 * <p>Locking AWAITING_ROUTE makes the request AWAITING_COST, version 1 (INITIAL); locking again while AWAITING_COST and
 * before any cost is a CORRECTION (D14); a costed route changes only by a route change request (lane L3). At the end of
 * either, in the same transaction, the costs of an identical earlier request are reused (D13, {@link PricingCostReuse}).
 * Lock order: the request's row, then the sheets it writes.</p>
 */
@Service
public class PricingRouteService {

    private static final Logger log = LoggerFactory.getLogger(PricingRouteService.class);

    /** The coordinator's choice (HOP-DONG-API §3.2). */
    public record Lock(long version, UUID warehouseId, String productionNote, Map<UUID, UUID> producerByLine) {
    }

    private final PricingRequestRepository requests;
    private final PricingRequestService requestService;
    private final PricingRequestQueries queries;
    private final PricingRequestReads reads;
    private final PricingCostReuse reuse;
    private final WarehouseService warehouses;
    private final WarehouseCapacityService capacity;
    private final ProducerRepository producers;
    private final ProducerService producerService;
    private final ProducerPrintCapability capability;
    private final PrintMethods printMethods;
    private final DesignPrints prints;
    private final PlateSetService plateSets;
    private final OrderRepository orders;
    private final MarginPolicyReader policies;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    PricingRouteService(PricingRequestRepository requests, PricingRequestService requestService,
                        PricingRequestQueries queries, PricingRequestReads reads, PricingCostReuse reuse,
                        WarehouseService warehouses, WarehouseCapacityService capacity, ProducerRepository producers,
                        ProducerService producerService, ProducerPrintCapability capability,
                        PrintMethods printMethods, DesignPrints prints, PlateSetService plateSets,
                        OrderRepository orders, MarginPolicyReader policies, ApplicationEventPublisher events,
                        Clock clock) {
        this.requests = requests;
        this.requestService = requestService;
        this.queries = queries;
        this.reads = reads;
        this.reuse = reuse;
        this.warehouses = warehouses;
        this.capacity = capacity;
        this.producers = producers;
        this.producerService = producerService;
        this.capability = capability;
        this.printMethods = printMethods;
        this.prints = prints;
        this.plateSets = plateSets;
        this.orders = orders;
        this.policies = policies;
        this.events = events;
        this.clock = clock;
    }

    // ---- the routing view (§3.1) ------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PricingRequestViews.Routing routing(CurrentUser user, UUID id) {
        PricingRequest r = requestService.readable(user, id);
        PricingRequestReads.Measures measures = reads.measures(r.lines());
        List<PricingRequestViews.Batch> batches = PricingRequestReads.batches(r, measures);
        BigDecimal totalVolume = BigDecimal.ZERO;
        BigDecimal totalWeight = BigDecimal.ZERO;
        for (PricingRequestLine line : r.lines()) {
            totalVolume = PricingRequestReads.add(totalVolume, PricingRequestReads.multiply(measures.volumeOf(line),
                    line.cartons()));
            totalWeight = PricingRequestReads.add(totalWeight, PricingRequestReads.multiply(measures.weightOf(line),
                    line.cartons()));
        }
        BigDecimal volume = PricingRequestReads.scale(totalVolume);
        List<PricingRequestViews.RoutingWarehouse> warehouseRows = warehouseRows(volume);
        Map<UUID, DesignPrint> printOf = prints.ofSnapshots(r.lines().stream()
                .map(PricingRequestLine::designSnapshotId).toList());
        List<Producer> active = activeProducers();
        Map<String, Optional<PrintMethodSummary>> methods = new HashMap<>();
        List<PricingRequestViews.RoutingLine> lines = new ArrayList<>();
        for (PricingRequestLine line : r.lines()) {
            DesignPrint print = printOf.get(line.designSnapshotId());
            PlateSetService.PlateSetView set = livePlateSet(line.sku(), r.customerId());
            UUID holder = set == null ? null : set.holderId();
            Optional<PrintMethodSummary> method = print == null ? Optional.empty()
                    : methods.computeIfAbsent(print.methodCode(), printMethods::methodByCode);
            List<PricingRequestViews.RoutingProducer> able = new ArrayList<>();
            for (Producer producer : active) {
                if (method.isPresent() && !producer.printMethodIds().isEmpty()
                        && !producer.prints(method.get().id())) {
                    continue;
                }
                ProducerPrintTerms terms = method.map(m -> producer.printTermsOf(m.id())).orElse(ProducerPrintTerms.NONE);
                able.add(new PricingRequestViews.RoutingProducer(PricingRequestReads.producerRef(producer),
                        producer.standardLeadDays(),
                        terms.leadTimeDays() != null ? terms.leadTimeDays()
                                : method.map(PrintMethodSummary::leadTimeDays).orElse(null),
                        terms.minOrderQuantity() != null ? terms.minOrderQuantity()
                                : method.map(PrintMethodSummary::minOrderQuantity).orElse(null),
                        producer.id().equals(holder), holder != null && !producer.id().equals(holder),
                        !producer.routable()));
            }
            lines.add(new PricingRequestViews.RoutingLine(line.id(), line.sku(), measures.skus().get(line.sku()) == null
                    ? null : measures.skus().get(line.sku()).name(),
                    measures.designs().get(line.sku()) == null ? null : measures.designs().get(line.sku()).name(),
                    print == null ? null : print.methodCode(), print == null ? null : print.methodName(),
                    print == null ? null : print.layout(), print == null ? null : print.colourCount(),
                    print == null ? null : print.plateCount(), line.cartons(),
                    PricingRequestReads.scale(PricingRequestReads.multiply(measures.volumeOf(line), line.cartons())),
                    set == null ? null : new PricingRequestViews.PlateSetRef(set.id(), set.status().name(),
                            set.expired(), holder == null ? null : reads.producerRefs(List.of(holder)).get(holder)),
                    able));
        }
        PricingRequestViews.Prefill prefill = queries.lastRoute(r.customerId(),
                r.lines().stream().map(PricingRequestLine::sku).toList(), r.id())
                .map(last -> new PricingRequestViews.Prefill(last.requestId(), last.requestNumber(),
                        last.warehouseId(), last.producerBySku())).orElse(null);
        PricingRequestViews.Detail detail = reads.detail(user, r);
        return new PricingRequestViews.Routing(r.id(), r.requestNumber(), r.status().name(), r.version(),
                PricingRequestReads.totalCartons(r), volume, PricingRequestReads.scale(totalWeight),
                PricingRequestReads.address(r.address()), batches.stream()
                .map(b -> new PricingRequestViews.RoutingBatch(b.batchNo(), b.cartons(), b.volumeM3())).toList(),
                warehouseRows, lines, prefill, detail.route(), detail.routeHistory(), r.belowMoqNote());
    }

    private List<PricingRequestViews.RoutingWarehouse> warehouseRows(BigDecimal volume) {
        List<WarehouseView> active = warehouses.activeWarehouses();
        Map<UUID, WarehouseCapacityService.Computed> boards = capacity.boardsOf(active.stream()
                .map(WarehouseView::id).toList());
        return active.stream().map(w -> {
            WarehouseCapacityService.Computed computed = boards.get(w.id());
            WarehouseCapacityService.Board board = computed == null ? null : computed.view();
            BigDecimal free = board == null ? null : board.projectedFreeM3();
            return new PricingRequestViews.RoutingWarehouse(w.id(), w.prefix(), w.name(), w.address(), w.active(),
                    board == null ? null : board.capacityM3(), board == null ? null : board.occupiedM3(),
                    board == null ? null : board.incomingM3(), free,
                    board == null ? null : board.freeIfAllApprovedM3(),
                    free == null || volume == null ? null : free.compareTo(volume) >= 0);
        }).toList();
    }

    private List<Producer> activeProducers() {
        return producerService.list(null, Producer.Status.ACTIVE, 0, 200, null).items();
    }

    /** The SKU's plate set still standing (not retired), if any. */
    private PlateSetService.PlateSetView livePlateSet(String sku, UUID customerId) {
        return plateSets.list(new PlateSetService.Filter(null, null, null, sku, customerId), 0, 20).items().stream()
                .filter(set -> set.status() != com.stockflow.order.internal.domain.PlateSetStatus.RETIRED)
                .findFirst().orElse(null);
    }

    // ---- the lock (§3.2) --------------------------------------------------------------------------------------------

    /**
     * Locks (AWAITING_ROUTE) or corrects (AWAITING_COST, no cost yet) the route, then reuses the costs of an identical
     * earlier request when there is one: the answer is then already COSTED.
     */
    @Transactional
    public PricingRequestViews.Detail lock(CurrentUser user, UUID id, Lock command) {
        PricingRequest request = requests.findForUpdate(id).orElseThrow(PricingRequestService::notFound);
        PricingRequestService.requireVersion(request, command.version());
        Map<UUID, UUID> byLine = command.producerByLine() == null ? Map.of() : command.producerByLine();
        for (UUID lineId : byLine.keySet()) {
            PricingRequestService.lineOf(request, lineId);
        }
        PricingRequest.RouteFacts facts = facts(request, command.warehouseId(), byLine);
        Instant now = clock.instant();
        int costDueHours = policies.company().costRequestDueHours();
        PricingRoute route = request.status() == PricingRequestStatus.AWAITING_COST
                ? request.correctRoute(Identifiers.newId(), command.warehouseId(), command.productionNote(), byLine,
                facts, user.userId(), BusinessHours.standard(), costDueHours, now)
                : request.lockRoute(Identifiers.newId(), command.warehouseId(), command.productionNote(), byLine,
                facts, user.userId(), BusinessHours.standard(), costDueHours, now);
        PricingRequest saved = requests.save(request);
        Optional<PricingRequest> reusedFrom = reuse.reuse(saved, now);
        events.publishEvent(new PricingRequestRouted(saved.id(), saved.requestNumber(), saved.customerId(),
                route.routeNo(), route.cause().name(), saved.costDueAt(), reusedFrom.isPresent(), now));
        if (reusedFrom.isPresent()) {
            events.publishEvent(new PricingRequestCosted(saved.id(), saved.requestNumber(), saved.customerId(),
                    saved.confirmedBy(), reusedFrom.get().id(), queries.costValidUntil(List.of(saved.id()))
                    .get(saved.id()), List.of(), now));
            log.info("Pricing request {} routed and costed by reuse of {}", saved.requestNumber(),
                    reusedFrom.get().requestNumber());
        } else {
            log.info("Pricing request {} routed (route {}, {})", saved.requestNumber(), route.routeNo(),
                    route.cause());
        }
        return requestService.get(user, id);
    }

    /**
     * What the lock checks and only this service can read: the warehouse ACTIVE (and, for a supplement, the order's),
     * each producer's state and address, the lines whose producer does not print their method.
     */
    /** Also read by {@link RouteChangeService}: a route change checks its route as a lock does. */
    PricingRequest.RouteFacts facts(PricingRequest request, UUID warehouseId, Map<UUID, UUID> byLine) {
        if (warehouseId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The route names its warehouse",
                    List.of(com.stockflow.common.api.FieldError.of("warehouseId", "required")));
        }
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No warehouse " + warehouseId));
        UUID required = request.source() == PricingRequestSource.SUPPLEMENT ? supplementWarehouse(request) : null;
        Map<UUID, PricingRequest.ProducerFacts> producerFacts = new LinkedHashMap<>();
        Map<UUID, Producer> loaded = new HashMap<>();
        for (UUID producerId : byLine.values().stream().filter(Objects::nonNull).distinct().toList()) {
            Producer producer = producers.findById(producerId).orElseThrow(() -> new BusinessException(
                    ErrorCode.PRICING_ROUTE_PRODUCER_INVALID, "No producer " + producerId, List.of(),
                    Map.<String, Object>of("reason", "INACTIVE", "producerId", producerId.toString())));
            loaded.put(producerId, producer);
            producerFacts.put(producerId, new PricingRequest.ProducerFacts(producer.takesOrders(),
                    producer.routable()));
        }
        List<PricingRequest.Unprintable> unprintable = new ArrayList<>();
        for (PricingRequestLine line : request.lines()) {
            Producer producer = loaded.get(byLine.get(line.id()));
            if (producer == null) {
                continue;
            }
            capability.unmade(producer, List.of(new ProducerPrintCapability.PrintedLine(line.sku(),
                    line.designSnapshotId()))).forEach(unmade -> unprintable.add(new PricingRequest.Unprintable(
                    line.id(), producer.id(), unmade.methodCode())));
        }
        return new PricingRequest.RouteFacts(warehouse.active(), required, producerFacts, unprintable);
    }

    /** The warehouse a supplement ships from: the order's chosen one, else its own request's routed one. */
    private UUID supplementWarehouse(PricingRequest request) {
        Order order = orders.findById(new OrderId(request.amendsOrderId())).orElse(null);
        if (order == null) {
            return null;
        }
        if (order.shippingWarehouseId() != null) {
            return order.shippingWarehouseId();
        }
        return order.pricingRequestId() == null ? null : requests.findById(order.pricingRequestId())
                .flatMap(PricingRequest::currentRoute).map(PricingRoute::warehouseId).orElse(null);
    }
}
