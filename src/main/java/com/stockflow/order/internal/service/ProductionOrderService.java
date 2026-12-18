package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.i18n.Label;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.api.DesignService;
import com.stockflow.design.api.DesignVerification;
import com.stockflow.inventory.api.DamagedWriteOff;
import com.stockflow.inventory.api.DamagedWriteOffs;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.repository.ProductionOrderSearch;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.common.id.Identifiers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Production orders (4A-2, kltn-docs 17 §4.3 steps 6-7, 12-13, §5.3; BR-05, BR-06, BR-23, BR-24, BR-26).
 *
 * <ul>
 *   <li><b>Draw up</b> (Production Coordinator): from a confirmed order of a contract with a shipping warehouse - or
 *       one already waiting for stock, for its other batches (4A-6) - for one delivery batch, its lines filled with what
 *       the batch lacks there after the stock held for it (17 §4.2 step 3) and what other open production orders of the
 *       batch still bring. Received at the shipping warehouse; needed by
 *       the batch's window start (BR-26); a sample required when one of its SKUs was never produced (BR-24).</li>
 *   <li><b>Draw up a replacement</b> (Production Coordinator; 17 §4.13, BR-31): for cartons of a production order
 *       written off as damaged after they were received, for the earliest batch of its sales order still short of
 *       them, never more than were written off - on edit and on sending too.</li>
 *   <li><b>Edit</b> while a draft (B33), and <b>send</b> it (Production Coordinator; BR-23 as rewritten on
 *       2026-11-20 - no approval step, the one who drew it up included): the print files are checked byte by byte
 *       first, then the slip drawn and its producer told ({@link ProductionOrderDispatch}, 4A-3).</li>
 *   <li><b>Cancel</b> before mass printing, <b>close</b> after it started (BR-06), with a reason - never while a goods
 *       receipt against it is a draft (4A-5, kltn-docs 03 edge cases); its producer is told to stop (4A-3).</li>
 *   <li><b>Accept</b> with the producer's expected completion day, move that day, and <b>start production</b> when no
 *       print sample is to be approved (4A-4, 17 §4.3 steps 8 and 10); the print sample rounds are
 *       {@code ProductionSampleService}'s.</li>
 * </ul>
 *
 * <p>Every write locks the sales order first and the production order after it - the order {@code drawUp} locks in,
 * and the one receiving takes ({@code ProductionOrderReceivingService}). One order everywhere: a path taking the
 * production order before its sales order would deadlock against a send.</p>
 *
 * <p>The capacity warning (BR-25; 06 §4.6 steps 5-6) is {@link WarehouseCapacityService}'s: shown with the production
 * order when it is drawn up and read again when it is sent, a warning and never a refusal. Sending one that takes its
 * warehouse's projected free room below zero tells the warehouse manager, once (C42) - under the advisory lock
 * {@code warehouse-capacity:<warehouseId>}, taken after the sales order and the production order: customer_order,
 * production_order, warehouse capacity.</p>
 */
@Service
@Transactional
public class ProductionOrderService {

    private static final Logger log = LoggerFactory.getLogger(ProductionOrderService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    /** The label group of a file of a design's approved bundle in a refusal ({@code label.PrintFile.*}). */
    private static final String PRINT_FILE_LABELS = "PrintFile";
    /** A customer's original image, in that group; the other names are {@link DesignArtifactRole}'s. */
    private static final String CUSTOMER_IMAGE = "CUSTOMER_IMAGE";
    private static final SortWhitelist SORT = SortWhitelist.of("createdAt", "needByDate", "code", "status")
            .withDefaultUpdated();

    /**
     * The orders a production order may be drawn up for (17 §4.3 step 6, §4.2 step 5): confirmed, and - for an order of
     * several batches - on after it was released for its first batch, while later batches are still short ("lập dần
     * theo từng đợt"), and AWAITING_STOCK (4A-6): an order waiting for stock has one production order sent and may need
     * more - another batch, or what a production order closed short no longer brings (17 §4.4 step 16). Not an order
     * on hold: what it is made for waits until the hold is resolved.
     */
    static final Set<OrderStatus> PRODUCIBLE = java.util.Collections.unmodifiableSet(java.util.EnumSet.of(
            OrderStatus.CONFIRMED, OrderStatus.AWAITING_STOCK, OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING,
            OrderStatus.PACKED, OrderStatus.PARTIALLY_FULFILLED));

    /** A production order and its history of status, for display. */
    public record Detail(ProductionOrder order, List<ProductionOrderRepository.HistoryEntry> history) {
    }

    private final ProductionOrderRepository productionOrders;
    private final ProductionOrderReceiptRepository receipts;
    private final ProductionOrderSearch search;
    private final OrderRepository orders;
    private final SalesContractRepository contracts;
    private final ProducerRepository producers;
    private final ShippingWarehouseService shippingWarehouses;
    private final WarehouseDirectory warehouses;
    private final CustomerSkus customerSkus;
    private final DesignService designs;
    private final ProductionOrderDispatch dispatch;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords;
    private final WarehouseCapacityService capacity;
    private final DamagedWriteOffs damagedWriteOffs;
    private final com.stockflow.order.internal.domain.ProductionScheduleQuery schedule;
    /** A notice that must outlive the refusal it goes with (L6): its own transaction. */
    private final TransactionTemplate notices;
    private final SalesFollowUpService followUps;
    private final ProductionNeedBy needBy;
    private final ProducerPrintCapability printCapability;
    private final PlateSetService plateSets;
    /** Quote rework 18/12 (D7): the producer a pricing request's route gives an order line. */
    private com.stockflow.order.internal.repository.RouteProducerQueries routeQueries;

    /** Set by the container; a service built by hand (unit tests) reads no route - every line is free. */
    @org.springframework.beans.factory.annotation.Autowired
    void routes(com.stockflow.order.internal.repository.RouteProducerQueries routeQueries) {
        this.routeQueries = routeQueries;
    }

    /** Order line id to its routed producer; empty for lines no route names. */
    private final RoutedProducers routes = lineIds -> routeQueries == null || lineIds.isEmpty() ? Map.of()
            : routeQueries.producersOf(lineIds);

    @FunctionalInterface
    private interface RoutedProducers {
        Map<UUID, UUID> producersOf(java.util.Collection<UUID> orderLineIds);
    }

    ProductionOrderService(ProductionOrderRepository productionOrders, ProductionOrderReceiptRepository receipts,
                           ProductionOrderSearch search, OrderRepository orders, SalesContractRepository contracts,
                           ProducerRepository producers, ShippingWarehouseService shippingWarehouses,
                           WarehouseDirectory warehouses, CustomerSkus customerSkus, DesignService designs,
                           ProductionOrderDispatch dispatch, Clock clock, PlatformTransactionManager transactions,
                           com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords,
                           WarehouseCapacityService capacity, DamagedWriteOffs damagedWriteOffs,
                           com.stockflow.order.internal.domain.ProductionScheduleQuery schedule,
                           SalesFollowUpService followUps, ProductionNeedBy needBy,
                           ProducerPrintCapability printCapability, PlateSetService plateSets) {
        this.plateSets = plateSets;
        this.needBy = needBy;
        this.printCapability = printCapability;
        this.schedule = schedule;
        this.capacity = capacity;
        this.damagedWriteOffs = damagedWriteOffs;
        this.batchRecords = batchRecords;
        this.productionOrders = productionOrders;
        this.receipts = receipts;
        this.search = search;
        this.orders = orders;
        this.contracts = contracts;
        this.producers = producers;
        this.shippingWarehouses = shippingWarehouses;
        this.warehouses = warehouses;
        this.customerSkus = customerSkus;
        this.designs = designs;
        this.dispatch = dispatch;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.notices = new TransactionTemplate(transactions);
        this.notices.setPropagationBehavior(org.springframework.transaction.TransactionDefinition
                .PROPAGATION_REQUIRES_NEW);
        this.followUps = followUps;
    }

    /**
     * Draws up a production order for what delivery batch {@code batchSeq} of the order lacks (17 §4.3 step 6).
     *
     * @throws BusinessException {@code NOT_FOUND}; {@code PRODUCTION_ORDER_NOT_ALLOWED} for an order neither confirmed
     *         nor waiting for stock, not of a contract, or with no shipping warehouse; {@code PRODUCER_NOT_FOUND};
     *         {@code PRODUCER_INACTIVE};
     *         {@code PRODUCTION_ORDER_NOTHING_SHORT} when the batch lacks nothing; {@code PRINT_FILE_MISSING} /
     *         {@code PRINT_FILE_MISMATCH} when a line's design no longer has its approved files (12 BR-10);
     *         {@code PRODUCER_PRINT_METHOD_NOT_DECLARED} when the producer makes none of what the batch lacks (task 3.5:
     *         it takes only the lines whose print method it declares, the rest are left for another producer)
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "production-order", resourceId = "#result?.id()")
    public ProductionOrder drawUp(UUID salesOrderId, int batchSeq, UUID producerId, UUID by) {
        Order order = orders.findByIdForUpdate(new OrderId(salesOrderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + salesOrderId));
        if (order.paidByContract() && PRODUCIBLE.contains(order.status()) && order.shippingWarehouseId() == null) {
            // Flow audit L6: the coordinator waits for Sales - who are told, in a transaction of its own, since the
            // refusal rolls this one back. Once per order.
            UUID customerId = order.customerId();
            String number = order.orderNumber().value();
            notices.executeWithoutResult(status -> followUps.productionAwaitsWarehouse(salesOrderId, number,
                    customerId));
            throw awaitingShippingWarehouse(order);
        }
        requireProducible(order);
        SalesContract contract = contracts.findLiveByOrderId(salesOrderId).orElseThrow(() ->
                new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, "Order %s has no signed contract"
                        .formatted(order.orderNumber())));
        DeliveryBatch batch = contract.schedule().stream().filter(b -> b.seq() == batchSeq).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Order %s has no delivery batch %d"
                        .formatted(order.orderNumber(), batchSeq)));
        Map<UUID, Integer> lacking = lacking(order, contract.schedule(), batch, null);
        if (lacking.values().stream().noneMatch(cartons -> cartons > 0)) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT, ("Delivery batch %d of order %s lacks "
                    + "nothing: its stock is held, or on its way").formatted(batchSeq, order.orderNumber()));
        }
        List<Candidate> candidates = candidatesFor(order, lacking);
        // Quote rework 18/12 (D7): a line routed by its pricing request goes to the route's producer, read after the
        // order's lock - which a route change takes first too, so the route cannot move under this draw-up.
        Map<UUID, UUID> routed = routes.producersOf(candidates.stream().map(c -> c.line().id()).toList());
        if (!routed.isEmpty()) {
            producerId = routedProducer(order, batchSeq, candidates, routed, producerId);
            UUID chosen = producerId;
            candidates = candidates.stream().filter(c -> !routed.containsKey(c.line().id())
                    || chosen.equals(routed.get(c.line().id()))).toList();
        } else if (producerId == null) {
            throw producerRequired(order, batchSeq, List.of());
        }
        Producer producer = activeProducer(producerId);
        // Task 3.5, decision QC: the lines this producer cannot print are left lacking, for a production order of their
        // own to another producer - checked before their print files, which are that other order's to check.
        List<ProducerPrintCapability.Unmade> unmade = printCapability.unmade(producer, candidates.stream()
                .map(Candidate::printed).toList());
        if (!unmade.isEmpty()) {
            Set<UUID> left = unmade.stream().map(ProducerPrintCapability.Unmade::designSnapshotId)
                    .collect(Collectors.toSet());
            List<Candidate> kept = candidates.stream().filter(c -> !left.contains(c.sku().designSnapshotId())).toList();
            if (kept.isEmpty()) {
                throw printCapability.refusal(producer, unmade);
            }
            log.info("Batch {} of order {}: producer {} does not print {}; left for another production order",
                    batchSeq, order.orderNumber(), producer.code(), unmade);
            candidates = kept;
        }
        List<ProductionOrder.Line> made = linesOf(order, candidates, producer.id());
        Set<String> producedBefore = productionOrders.producedBefore(made.stream().map(ProductionOrder.Line::sku)
                .toList());
        boolean firstTime = made.stream().anyMatch(line -> !producedBefore.contains(line.sku()));
        Instant now = clock.instant();
        ProductionOrder drawn = ProductionOrder.drawUp(productionOrders.nextCode(LocalDate.ofInstant(now,
                        BUSINESS_ZONE)), salesOrderId, batch.id(), order.customerId(), producer.id(),
                // BR-26: needed some days before the batch's window in force - after a move, the new one (4B-8) -
                // for the warehouse to receive, pick and load the goods by then (plan 2 of 2026-12-04, section B).
                order.shippingWarehouseId(), needBy.of(batchRecords.windowInForce(salesOrderId, batch).start()),
                firstTime, made,
                by, now);
        ProductionOrder saved = productionOrders.save(drawn);
        log.info("Production order {} drawn up for batch {} of order {}: {} line(s), producer {}", saved.code(),
                batchSeq, order.orderNumber(), made.size(), producer.code());
        return saved;
    }

    /**
     * The producer a draw-up goes to on an order whose lines are routed (HOP-DONG-API §8.3): the one named, if the
     * route gives it a line the batch lacks; with none named, the route's only producer of those lines.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_PRODUCER_REQUIRED} (details.producerIds) when none is named and
     *         the route gives the lacking lines several; {@code PRODUCTION_ORDER_PRODUCER_NOT_ROUTED} when the one named
     *         is given none of them
     */
    private static UUID routedProducer(Order order, int batchSeq, List<Candidate> candidates, Map<UUID, UUID> routed,
                                       UUID named) {
        List<UUID> producers = candidates.stream().map(c -> routed.get(c.line().id())).filter(java.util.Objects::nonNull)
                .distinct().sorted().toList();
        if (named == null) {
            if (producers.size() == 1) {
                return producers.getFirst();
            }
            throw producerRequired(order, batchSeq, producers);
        }
        if (!producers.contains(named)) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_PRODUCER_NOT_ROUTED, ("The route of order %s gives "
                    + "producer %s no line delivery batch %d lacks").formatted(order.orderNumber(), named, batchSeq),
                    List.of(), Map.<String, Object>of("producerIds", producers.stream().map(UUID::toString).toList()));
        }
        return named;
    }

    /**
     * The one producer the route gives {@code lineIds}; null when none of them is routed (the producer is free).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_PRODUCER_FROM_ROUTE} when the lines are routed to several
     *         producers, some are routed and some not, or {@code named} is another producer
     */
    private UUID fromRoute(Order order, List<UUID> lineIds, UUID named) {
        Map<UUID, UUID> routed = routes.producersOf(lineIds);
        if (routed.isEmpty()) {
            return null;
        }
        Set<UUID> producers = new java.util.HashSet<>(routed.values());
        if (producers.size() != 1 || routed.size() != new java.util.HashSet<>(lineIds).size()
                || named != null && !producers.contains(named)) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_PRODUCER_FROM_ROUTE, ("The producer of order %s's "
                    + "production orders comes from its pricing request's route").formatted(order.orderNumber()),
                    List.of(), Map.<String, Object>of("producerIds", producers.stream().map(UUID::toString).sorted()
                    .toList()));
        }
        return producers.iterator().next();
    }

    private static BusinessException producerRequired(Order order, int batchSeq, List<UUID> producers) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_PRODUCER_REQUIRED, ("Name the producer of delivery batch "
                + "%d of order %s").formatted(batchSeq, order.orderNumber()), List.of(),
                Map.<String, Object>of("producerIds", producers.stream().map(UUID::toString).toList()));
    }

    /** An order line to make cartons of, with its customer SKU: the design it is printed to. */
    private record Candidate(OrderLine line, CustomerSku sku, int cartons) {

        ProducerPrintCapability.PrintedLine printed() {
            return new ProducerPrintCapability.PrintedLine(sku.sku(), sku.designSnapshotId());
        }
    }

    /** The order lines given cartons, each with its customer SKU; a line given no carton is left out. */
    private List<Candidate> candidatesFor(Order order, Map<UUID, Integer> cartons) {
        Map<UUID, OrderLine> lines = new HashMap<>();
        order.lines().forEach(line -> lines.put(line.id(), line));
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<UUID, Integer> entry : cartons.entrySet()) {
            if (entry.getValue() <= 0) {
                continue;
            }
            OrderLine line = lines.get(entry.getKey());
            CustomerSku sku = customerSkus.find(line.sku().code()).orElseThrow(() -> new BusinessException(
                    ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, "%s is not a customer's own SKU: it is not produced to order"
                    .formatted(line.sku().code())));
            candidates.add(new Candidate(line, sku, entry.getValue()));
        }
        return candidates;
    }

    /**
     * The candidates' cartons to make, as production order lines (17 §4.3 step 6): each of the customer's own SKU, at
     * the order line's standard count, to the design its SKU was issued for - its print files hashed now, checked
     * again when it is sent - printing with the plate set chosen at {@code producerId} (THIET-KE c.12; a SKU with no
     * live set is refused, {@code PLATE_SET_STATE_INVALID}). The sales order is held already, so the plate sets'
     * locks come after it.
     */
    private List<ProductionOrder.Line> linesOf(Order order, List<Candidate> candidates, UUID producerId) {
        Map<String, PlateSetService.Assignment> plates = plateSets.assign(producerId, candidates.stream()
                .map(c -> c.sku().sku()).toList());
        List<ProductionOrder.Line> made = new ArrayList<>();
        for (Candidate candidate : candidates) {
            OrderLine line = candidate.line();
            CustomerSku sku = candidate.sku();
            String checksum = designs.verifySnapshotForSku(sku.designSnapshotId(), order.customerId(), sku.sku())
                    .checksum();
            // 12 §4.6 step 20, BR-10: attaching the design to a production order checks its stored files against the
            // checksum frozen at approval - by the store's recorded digest, no download (the bytes are re-hashed when
            // it is sent) - so a file gone or changed is told to the coordinator now, not only when sending.
            requirePrintFiles(designs.verifyForFulfillment(sku.designSnapshotId(), checksum), sku.sku());
            made.add(new ProductionOrder.Line(Identifiers.newId(), line.id(), line.sku().code(), candidate.cartons(),
                    line.unitsPerCarton(), sku.designSnapshotId(), checksum, null, 0,
                    plates.get(sku.sku()).setId()));
        }
        return made;
    }

    /**
     * Refuses a production order line whose design's stored files are not the approved ones (kltn-docs 12 BR-10, 17
     * BR-23 "không khớp → chặn"), naming the SKU and what is wrong: a file the store no longer holds is
     * {@code PRINT_FILE_MISSING}, one that no longer hashes to the frozen checksum {@code PRINT_FILE_MISMATCH}. Both are
     * 409: a store that cannot be reached never gets here - it is thrown as {@code STORAGE_ERROR} (503), which a retry
     * may cure; these a retry does not. The remedy is the one 12 §6 gives ("File trong kho lưu trữ bị thay / hỏng
     * sau khi duyệt"): the customer creates a revision of the design and has it approved - a new SKU.
     */
    private static void requirePrintFiles(DesignVerification verified, String sku) {
        if (verified.anyMissing()) {
            // The print file named first when it is among the missing: it is the one the producer prints from.
            List<String> kinds = new ArrayList<>();
            verified.missingFiles().stream()
                    .sorted(Comparator.comparing(role -> role != DesignArtifactRole.PRINT_READY))
                    .forEach(role -> kinds.add(role.name()));
            verified.missingImages().forEach(image -> kinds.add(CUSTOMER_IMAGE));
            throw new BusinessException(ErrorCode.PRINT_FILE_MISSING, ("SKU %s: the store no longer holds %s of design "
                    + "%s (images: %s)").formatted(sku, verified.missingFiles(), verified.snapshotId(),
                    verified.missingImages()), List.of(), Map.of("sku", sku,
                    "missingFiles", verified.missingFiles().stream().map(Enum::name).toList(),
                    "missingImages", verified.missingImages()),
                    "refusal.productionOrder.printFileMissing", sku,
                    new Label(PRINT_FILE_LABELS, kinds.get(0)), kinds.size() - 1);
        }
        if (!verified.matching()) {
            throw new BusinessException(ErrorCode.PRINT_FILE_MISMATCH, ("SKU %s: the files of design %s no longer "
                    + "match what was approved").formatted(sku, verified.snapshotId()), List.of(),
                    Map.of("sku", sku), "refusal.productionOrder.printFileMismatch", sku);
        }
    }

    /**
     * Draws up a replacement production order (17 §4.13 step 52, BR-31) for the cartons of production order
     * {@code replacedId} written off as damaged after they were received - {@code adjustmentIds}, each a posted
     * {@code DAMAGED} write-off of one whole carton of its lot, none already made up by a live replacement. It is for
     * the same sales order and, as any production order, for one delivery batch: the earliest that lacks one of the
     * SKUs written off (step 52), each line the cartons written off of its SKU and never more than that batch lacks.
     * Its producer is the one replaced unless another is named; it is received at the order's shipping warehouse, needed
     * by the batch's window start (BR-26), and asks for no print sample by default - the SKU has been produced.
     *
     * <p>Not drawn up when nothing is short - the cartons were surplus, no order needing them - or for an order
     * cancelled, closed for the rest or on hold (step 54; {@link #PRODUCIBLE}): only the write-off stands then. The
     * sales order is locked first, as everywhere: two replacements of the same write-offs, or a replacement and a
     * production order of the same batch, are decided one after the other.</p>
     *
     * @param producerId the producer, or null for the replaced production order's
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code PRODUCTION_ORDER_NOT_ALLOWED};
     *         {@code PRODUCTION_ORDER_WRITE_OFF_INVALID}; {@code PRODUCTION_ORDER_WRITE_OFF_MADE_UP};
     *         {@code PRODUCTION_ORDER_NOTHING_SHORT}; {@code PRODUCER_NOT_FOUND}; {@code PRODUCER_INACTIVE};
     *         {@code PRODUCER_PRINT_METHOD_NOT_DECLARED}; {@code VALIDATION_FAILED} with no write-off
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "production-order", resourceId = "#result?.id()")
    public ProductionOrder drawUpReplacement(UUID replacedId, Set<UUID> adjustmentIds, UUID producerId, UUID by) {
        if (adjustmentIds == null || adjustmentIds.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A replacement production order names the "
                    + "write-offs it makes up (BR-31)");
        }
        Order order = lockOrderOf(replacedId);
        ProductionOrder replaced = productionOrders.findById(replacedId).orElseThrow(() -> notFound(replacedId));
        requireProducible(order);
        SalesContract contract = contracts.findLiveByOrderId(order.id().value()).orElseThrow(() ->
                new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, "Order %s has no signed contract"
                        .formatted(order.orderNumber())));
        List<ProductionOrder.WriteOff> writeOffs = writeOffsOf(replaced, adjustmentIds);
        Map<UUID, String> madeUp = productionOrders.madeUpBy(adjustmentIds);
        if (!madeUp.isEmpty()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_WRITE_OFF_MADE_UP, ("A damaged carton is made up "
                    + "once (BR-31): %s").formatted(madeUp.entrySet().stream().map(made -> "%s by %s".formatted(
                    made.getKey(), made.getValue())).collect(Collectors.joining(", "))));
        }
        ProductionOrder.Replacement replacement = new ProductionOrder.Replacement(replacedId, writeOffs);
        // The order lines of the SKUs written off: the lines of the production order replaced, of the same sales order.
        Map<UUID, String> skuOfLine = new LinkedHashMap<>();
        replaced.lines().stream().filter(line -> replacement.cartonsOf(line.sku()) > 0)
                .forEach(line -> skuOfLine.put(line.orderLineId(), line.sku()));
        Map<Integer, Map<UUID, Integer>> lackingPerBatch = lackingPerBatch(order, contract.schedule(), null);
        DeliveryBatch batch = contract.schedule().stream().sorted(Comparator.comparingInt(DeliveryBatch::seq))
                .filter(b -> skuOfLine.keySet().stream().anyMatch(line -> lackingPerBatch
                        .getOrDefault(b.seq(), Map.of()).getOrDefault(line, 0) > 0))
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT, ("Order %s "
                        + "lacks none of the cartons written off: they were surplus, only the write-off stands "
                        + "(17 §4.13 step 54)").formatted(order.orderNumber())));
        Map<UUID, Integer> lacking = lackingPerBatch.get(batch.seq());
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        skuOfLine.forEach((line, sku) -> cartons.put(line, Math.min(lacking.getOrDefault(line, 0),
                replacement.cartonsOf(sku))));
        // A write-off of a SKU this batch lacks none of would be claimed as made up with nothing remade: refused, for a
        // replacement of its own (another batch), or for none (surplus).
        List<String> unmade = skuOfLine.entrySet().stream().filter(line -> cartons.get(line.getKey()) == 0)
                .map(Map.Entry::getValue).distinct().sorted().toList();
        if (!unmade.isEmpty()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT, ("Delivery batch %d of order %s, the "
                    + "earliest short of the cartons written off, lacks none of %s: draw their write-offs up in a "
                    + "replacement of their own").formatted(batch.seq(), order.orderNumber(), unmade));
        }
        List<Candidate> candidates = candidatesFor(order, cartons);
        // Quote rework 18/12 (HOP-DONG-API §8.4): routed lines are remade by the route's producer, never another.
        UUID routedProducer = fromRoute(order, candidates.stream().map(c -> c.line().id()).toList(), producerId);
        Producer producer = activeProducer(routedProducer != null ? routedProducer
                : producerId == null ? replaced.producerId() : producerId);
        // Task 3.5: a replacement remakes exactly the cartons written off, so it is not split - its producer must
        // print every line of it.
        printCapability.requirePrints(producer, candidates.stream().map(Candidate::printed).toList());
        Instant now = clock.instant();
        ProductionOrder drawn = ProductionOrder.drawUpReplacement(productionOrders.nextCode(LocalDate.ofInstant(now,
                        BUSINESS_ZONE)), order.id().value(), batch.id(), order.customerId(), producer.id(),
                order.shippingWarehouseId(), needBy.of(batchRecords.windowInForce(order.id().value(), batch).start()),
                linesOf(order, candidates, producer.id()), replacement, by, now);
        ProductionOrder saved = productionOrders.save(drawn);
        log.info("Replacement production order {} drawn up for batch {} of order {}: {} write-off(s) of {}",
                saved.code(), batch.seq(), order.orderNumber(), writeOffs.size(), replaced.code());
        return saved;
    }

    /**
     * The write-offs named, each a posted {@code DAMAGED} write-off of a whole carton of the lots {@code replaced}
     * opened (17 §4.13 step 52).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_WRITE_OFF_INVALID} naming every one that is not
     */
    private List<ProductionOrder.WriteOff> writeOffsOf(ProductionOrder replaced, Set<UUID> adjustmentIds) {
        Map<UUID, DamagedWriteOff> found = new HashMap<>();
        damagedWriteOffs.ofProductionOrder(replaced.id()).forEach(writeOff -> found.put(writeOff.adjustmentId(),
                writeOff));
        List<UUID> invalid = adjustmentIds.stream().filter(id -> !found.containsKey(id)).sorted().toList();
        if (!invalid.isEmpty()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_WRITE_OFF_INVALID, ("Not a posted damaged "
                    + "write-off of a carton of production order %s: %s").formatted(replaced.code(), invalid));
        }
        return adjustmentIds.stream().map(found::get).sorted(Comparator.comparing(DamagedWriteOff::adjustmentNumber))
                .map(writeOff -> new ProductionOrder.WriteOff(writeOff.adjustmentId(), writeOff.sku())).toList();
    }

    /**
     * The posted damaged write-offs of production order {@code id}'s goods (17 §4.13 step 52), each with the live
     * replacement production order that makes it up, if one does: what the coordinator picks the write-offs of a
     * replacement from.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public List<WriteOffMadeUp> writeOffs(UUID id) {
        ProductionOrder production = productionOrders.findById(id).filter(this::visible).orElseThrow(() -> notFound(id));
        List<DamagedWriteOff> writeOffs = damagedWriteOffs.ofProductionOrder(production.id());
        Map<UUID, String> madeUp = productionOrders.madeUpBy(writeOffs.stream().map(DamagedWriteOff::adjustmentId)
                .toList());
        return writeOffs.stream().map(writeOff -> new WriteOffMadeUp(writeOff, madeUp.get(writeOff.adjustmentId())))
                .toList();
    }

    /** A damaged write-off, and the code of the live replacement production order making it up, or null. */
    public record WriteOffMadeUp(DamagedWriteOff writeOff, String madeUpBy) {
    }

    /**
     * The coordinator's changes to a draft read at {@code version} (B33). The sales order is locked first, as drawing up
     * locks it: two drafts of one batch edited or drawn up together would otherwise each see the other's old cartons and
     * together make more than the batch lacks.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code OPTIMISTIC_LOCK};
     *         {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code PRODUCER_INACTIVE};
     *         {@code PRODUCER_PRINT_METHOD_NOT_DECLARED} when given to a producer that cannot print one of its lines;
     *         {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE}; {@code VALIDATION_FAILED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder edit(UUID id, long version, ProductionOrder.Draft draft) {
        Locked locked = lockedWithOrder(id, version);
        UUID current = locked.production().producerId();
        if (draft.producerId() == null) {
            // Quote rework 18/12 (HOP-DONG-API §8.4): no producer sent keeps the one it has.
            draft = new ProductionOrder.Draft(current, draft.needByDate(), draft.note(),
                    draft.sampleApprovalRequired(), draft.sampleWaiverReason(), draft.lines(), draft.by());
        }
        if (!draft.producerId().equals(current) && !routes.producersOf(locked.production().lines().stream()
                .map(ProductionOrder.Line::orderLineId).toList()).isEmpty()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_PRODUCER_FROM_ROUTE, ("Production order %s goes to "
                    + "the producer of its pricing request's route; ask for a route change to move it")
                    .formatted(locked.production().code()));
        }
        Producer producer = activeProducer(draft.producerId());
        if (!producer.id().equals(locked.production().producerId())) {
            // Task 3.5: another producer takes the lines as they are; the one it had is checked again when it is sent.
            printCapability.requirePrints(producer, printed(locked.production()));
        }
        boolean producerChanged = !producer.id().equals(locked.production().producerId());
        locked.production().edit(draft, locked.production().maxCartons(lacking(locked)));
        locked.production().assignPlates(plates(locked.production(), draft, producerChanged));
        return productionOrders.save(locked.production());
    }

    /**
     * The plate set of each line after an edit (THIET-KE c.12): chosen again at the producer when it changed, and new
     * plates for the lines the coordinator asks them for ({@code NEW_AT_PRODUCER}, with their cost; only when the set
     * is kept by another producer). Nothing when neither: the lines keep their sets.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a plate cost without new plates;
     *         {@code PLATE_SET_STATE_INVALID}; {@code PLATE_SET_INVALID}
     */
    private Map<UUID, UUID> plates(ProductionOrder production, ProductionOrder.Draft draft, boolean producerChanged) {
        Map<UUID, ProductionOrder.LineEdit> edits = draft.lines() == null ? Map.of() : draft.lines();
        edits.values().forEach(edit -> {
            if (edit.plateCost() != null && edit.plateAction() != ProductionOrder.PlateAction.NEW_AT_PRODUCER) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A plate cost goes with new plates at the "
                        + "producer (NEW_AT_PRODUCER)");
            }
        });
        boolean newPlates = edits.values().stream()
                .anyMatch(edit -> edit.plateAction() == ProductionOrder.PlateAction.NEW_AT_PRODUCER);
        Map<UUID, UUID> setByLine = new HashMap<>();
        if (!producerChanged && !newPlates) {
            return setByLine;
        }
        Map<String, PlateSetService.Assignment> chosen = plateSets.assign(production.producerId(),
                production.lines().stream().map(ProductionOrder.Line::sku).toList());
        for (ProductionOrder.Line line : production.lines()) {
            ProductionOrder.LineEdit edit = edits.get(line.orderLineId());
            UUID set = edit != null && edit.plateAction() == ProductionOrder.PlateAction.NEW_AT_PRODUCER
                    ? plateSets.newAtProducer(line.sku(), production.producerId(), edit.plateCost(),
                    Objects.requireNonNull(draft.by(), "by"))
                    : chosen.get(line.sku()).setId();
            setByLine.put(line.id(), set);
        }
        return setByLine;
    }

    /**
     * Sent to its producer by the coordinator (17 §4.3 step 7; BR-23 as rewritten on 2026-11-20: no approval step, and
     * the one who drew it up may send it): DRAFT → SENT, while the batch still lacks what it makes - stock that arrived
     * since it was drawn up (a top-up, goods returned, another shipping warehouse) may have covered part of it - and to
     * a producer still active. Everything approval did is still done here, in the same order. The print files of every
     * line are re-read and re-hashed first, before any row is locked (a full download of each bundle, each in its own
     * read-only transaction): a production order is not sent to print a file that changed. Its slip is drawn and stored
     * then too, still with no lock held; the transaction keeps it and publishes {@code ProductionOrderSent} (4A-3), or
     * the stored slip is deleted when it fails. The capacity board is read again at this moment (06 §4.6 step 6): when
     * sending takes the warehouse's projected free room below zero, the transaction also publishes
     * {@code WarehouseCapacityTurnedNegative} (BE1, C42). Never a refusal (BR-21).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code PRODUCTION_ORDER_STATUS_INVALID};
     *         {@code OPTIMISTIC_LOCK}; {@code PRODUCER_INACTIVE}; {@code PRODUCER_PRINT_METHOD_NOT_DECLARED};
     *         {@code PRINT_FILE_MISSING}; {@code PRINT_FILE_MISMATCH}; {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE};
     *         {@code PLATE_SET_STATE_INVALID} when a line would print with plates retired or expired today
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder send(UUID id, long version, UUID by) {
        ProductionOrder read = productionOrders.findById(id).filter(this::visible).orElseThrow(() -> notFound(id));
        // What does not need the bytes is refused before the download, where they would not change the answer.
        if (read.status() != ProductionOrderStatus.DRAFT) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID, ("Production order %s is %s and "
                    + "cannot be sent").formatted(read.code(), read.status()));
        }
        // A stale request is refused before the files are downloaded and a slip drawn for a version nobody sends.
        if (read.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Production order %s changed since it was read"
                    .formatted(read.code()));
        }
        // Task 3.5: a producer that stopped declaring a line's method since the draw-up is not sent it.
        printCapability.requirePrints(activeProducer(read.producerId()), printed(read));
        Map<UUID, ProductionOrder.Line> snapshots = new LinkedHashMap<>();
        read.lines().forEach(line -> snapshots.putIfAbsent(line.designSnapshotId(), line));
        for (ProductionOrder.Line line : snapshots.values()) {
            requirePrintFiles(designs.verifyForPrinting(line.designSnapshotId(), line.printFileChecksum()),
                    line.sku());
        }
        // 4A-3: the slip is drawn and stored with no lock held, from the version read - which the transaction checks.
        Instant now = clock.instant();
        try (ProductionOrderDispatch.PreparedSlip slip = dispatch.prepareSlip(read, now)) {
            return tx.execute(status -> {
                Locked locked = lockedWithOrder(id, version);
                ProductionOrder production = locked.production();
                // Checked again under the lock: the producer may have been deactivated, or its print methods changed,
                // while the files downloaded.
                printCapability.requirePrints(activeProducer(production.producerId()), printed(production));
                production.requireWithin(production.maxCartons(lacking(locked)));
                // SOAT-CODE-2 #1: no plates retired or expired are promised to the producer. The plate locks come
                // before the warehouse's capacity lock.
                plateSets.requireSendable(production.id());
                // BE1 (06 §4.6 step 8, C42): read while it is still a draft, under the warehouse's capacity lock.
                capacity.warnIfSendingTurnsNegative(production, now);
                production.send(by, now);
                ProductionOrder saved = productionOrders.save(production);
                dispatch.sent(saved, slip);
                log.info("Production order {} sent", saved.code());
                return saved;
            });
        }
    }

    /**
     * Cancelled before mass printing, with a reason (BR-06), while no goods receipt against it is a draft (03 edge
     * cases: the draft is confirmed or cancelled first). A producer it was sent to is told to stop (4A-3).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS}; {@code PRODUCTION_ORDER_STATUS_INVALID};
     *         {@code VALIDATION_FAILED}; {@code OPTIMISTIC_LOCK}
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder cancel(UUID id, long version, String reason, UUID by) {
        ProductionOrder production = lockedAfterItsOrder(id, version);
        requireNoDraftReceipt(production, "cancelled");
        production.cancel(reason, by, clock.instant());
        log.info("Production order {} cancelled", production.code());
        ProductionOrder saved = productionOrders.save(production);
        dispatch.stopped(saved);
        return saved;
    }

    /**
     * Closed after mass printing started, short or before anything came, with a reason (BR-06), while no goods receipt
     * against it is a draft (03 edge cases). Its producer is told to stop (4A-3).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS}; {@code PRODUCTION_ORDER_STATUS_INVALID};
     *         {@code VALIDATION_FAILED}; {@code OPTIMISTIC_LOCK}
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder close(UUID id, long version, String reason, UUID by) {
        ProductionOrder production = lockedAfterItsOrder(id, version);
        requireNoDraftReceipt(production, "closed");
        production.close(reason, by, clock.instant());
        log.info("Production order {} closed", production.code());
        ProductionOrder saved = productionOrders.save(production);
        dispatch.stopped(saved);
        return saved;
    }

    /**
     * The producer accepted it and gave its expected completion day (17 §4.3 step 8): SENT → ACCEPTED, recorded by the
     * coordinator by hand - there is no producer system to hear it from.
     *
     * @param note what to keep with the acceptance (who at the producer said it); optional
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code VALIDATION_FAILED} with no day or a
     *         note over 500 characters; {@code OPTIMISTIC_LOCK}
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder accept(UUID id, long version, LocalDate expectedCompletion, String note,
                                  UUID by) {
        requireNotPast(expectedCompletion);
        ProductionOrder production = lockedAfterItsOrder(id, version);
        production.accept(expectedCompletion, note, by, clock.instant());
        log.info("Production order {} accepted by its producer, expected done on {}", production.code(),
                expectedCompletion);
        return productionOrders.save(production);
    }

    /**
     * The producer moved its expected completion day (17 §4.3 steps 8, 10), from acceptance until the goods are in.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code VALIDATION_FAILED};
     *         {@code OPTIMISTIC_LOCK}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder expectCompletion(UUID id, long version, LocalDate expectedCompletion) {
        requireNotPast(expectedCompletion);
        ProductionOrder production = lockedAfterItsOrder(id, version);
        if (!production.expectCompletion(expectedCompletion)) {
            return production;
        }
        log.info("Production order {}: its producer now expects it done on {}", production.code(), expectedCompletion);
        return productionOrders.save(production);
    }

    /**
     * The producer started mass printing, with no print sample to approve (17 §4.3 step 10): ACCEPTED →
     * IN_PRODUCTION, its expected completion day updated if the producer gave a new one. The sales order records that
     * printing started (BR-11) in the same transaction ({@code ProductionOrderProgressListener}).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_SAMPLE_REQUIRED}; {@code PRODUCTION_ORDER_STATUS_INVALID};
     *         {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_STATE_INVALID} when a line prints with retired plates
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder startProduction(UUID id, long version, LocalDate expectedCompletion, UUID by) {
        requireNotPast(expectedCompletion);
        ProductionOrder production = lockedAfterItsOrder(id, version);
        production.startProduction(expectedCompletion, by, clock.instant());
        // SOAT-CODE-2 #1, #3, #8: the plate locks before the save, and each line's set settled while it may still change.
        plateSets.prepareForProduction(production.id(), production.producerId());
        log.info("Production order {} in mass production", production.code());
        return productionOrders.save(production);
    }

    /**
     * A producer says when the goods will be done, never when they would have been: a day already gone is a slip of
     * the keyboard, and it would raise or hide the AT_RISK alert that reads it (17 §4.12). Checked here, against the
     * business day, not in the aggregate or the database, which have no clock.
     */
    private void requireNotPast(LocalDate expectedCompletion) {
        if (expectedCompletion != null && expectedCompletion.isBefore(LocalDate.ofInstant(clock.instant(),
                BUSINESS_ZONE))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("The expected completion day %s is in the past")
                    .formatted(expectedCompletion));
        }
    }

    /**
     * 03 edge cases: a receipt counted against it while it is cancelled or closed would be posted against a
     * production order that no longer takes goods. Decided under the production order's lock, which a receipt is
     * started and confirmed under too, so no draft appears between this answer and the change.
     */
    private void requireNoDraftReceipt(ProductionOrder production, String what) {
        List<String> drafts = receipts.drafts(production.id());
        if (!drafts.isEmpty()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS, ("Production order %s has draft "
                    + "receipt(s) %s: confirm or cancel them before it is %s").formatted(production.code(),
                    String.join(", ", drafts), what));
        }
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    /** One production order and its history; a warehouse-bound caller sees those received at their warehouses only. */
    @Transactional(readOnly = true)
    public Detail detail(UUID id) {
        ProductionOrder production = productionOrders.findById(id).filter(this::visible).orElseThrow(() -> notFound(id));
        return new Detail(production, productionOrders.history(id));
    }

    /**
     * The production orders, filtered; a warehouse-bound caller sees those received at their warehouses. With
     * {@code alertsOnly}, only those carrying an open delay flag of their own, or open with a DELIVERY_LATE on their
     * batch - the production schedule's rule - so the list can stand in for the schedule's tab of open production
     * orders, paged by the database.
     */
    @Transactional(readOnly = true)
    public PageResponse<ProductionOrder> list(UUID receivingWarehouseId, ProductionOrderStatus status, UUID producerId,
                                              UUID salesOrderId, boolean alertsOnly, int page, int size, String sort) {
        return Pages.toResponse(search.search(receivingWarehouseId, status, producerId, salesOrderId,
                WarehouseScope.restriction().map(AssignedWarehouses::ids).orElse(null),
                alertsOnly ? schedule.productionOrdersWithOpenAlerts() : null,
                Pages.of(page, size, SORT.parse(sort))));
    }

    /** What each line of the batch still lacks for a production order, in cartons (the draft's own cartons count). */
    @Transactional(readOnly = true)
    public Map<UUID, Integer> lacking(UUID productionOrderId) {
        ProductionOrder production = productionOrders.findById(productionOrderId).orElseThrow(() ->
                notFound(productionOrderId));
        Order order = orders.findById(new OrderId(production.salesOrderId())).orElseThrow();
        List<DeliveryBatch> schedule = scheduleOf(production);
        return lacking(order, schedule, batchOf(production, schedule), production.id());
    }

    // ---- the batch's shortage -----------------------------------------------------------------------------------------

    /**
     * Per order line of {@code batch}, the cartons it lacks (BR-05). What is held at the shipping warehouse counts for
     * the earliest batch first (17 §4.2 step 3, the coverage). So do the cartons open production orders still bring:
     * walking the batches in order, a production order's cartons cover its own batch, and what is left of them once that
     * batch is covered goes on to the next - goods arriving fill the earliest batch still short, so a surplus is never
     * produced twice. {@code excluding} leaves one production order out (a draft being edited or checked counts against
     * what remains without it).
     */
    private Map<UUID, Integer> lacking(Order order, List<DeliveryBatch> schedule, DeliveryBatch batch, UUID excluding) {
        return lackingPerBatch(order, schedule, excluding).getOrDefault(batch.seq(), new LinkedHashMap<>());
    }

    /**
     * {@link #lacking(Order, List, DeliveryBatch, UUID)} for every batch at once, by batch number: one read of the
     * production orders and one of the coverage for the whole order, where asking batch by batch read both again for
     * each batch.
     */
    private Map<Integer, Map<UUID, Integer>> lackingPerBatch(Order order, List<DeliveryBatch> schedule,
                                                             UUID excluding) {
        Map<Integer, Map<UUID, Integer>> lacking = new LinkedHashMap<>();
        breakdown(order, schedule, excluding).perSeq().forEach((seq, lines) -> {
            Map<UUID, Integer> cartons = lacking.computeIfAbsent(seq, key -> new LinkedHashMap<>());
            lines.forEach((lineId, line) -> cartons.put(lineId, line.lacking()));
        });
        return lacking;
    }

    /**
     * How one line of a delivery batch's shortage is counted (17 §4.3 step 6), in cartons: what the batch needs, what is
     * held for it at the shipping warehouse, what open production orders bring that counts for it - their own batch's
     * cartons plus what earlier batches did not need, never more than the batch still lacks once held stock counts - and
     * what is left, so {@code lacking == needed - held - arriving}, never below zero.
     */
    public record LineShortage(int needed, int held, int arriving, int lacking) {
    }

    /** The coverage's batches with each line's {@link LineShortage}, by batch number, and the coverage itself. */
    private record Breakdown(Map<Integer, Map<UUID, LineShortage>> perSeq,
                             ShippingWarehouseService.Coverage coverage) {
    }

    private Breakdown breakdown(Order order, List<DeliveryBatch> schedule, UUID excluding) {
        return breakdown(schedule, excluding, productionOrders.ofSalesOrder(order.id().value()),
                shippingWarehouses.coverage(order.id().value()));
    }

    /** {@link #breakdown(Order, List, UUID)} from the order's production orders and coverage, already read. */
    private static Breakdown breakdown(List<DeliveryBatch> schedule, UUID excluding, List<ProductionOrder> production,
                                       ShippingWarehouseService.Coverage coverage) {
        Map<UUID, Integer> seqOf = new HashMap<>();
        schedule.forEach(b -> seqOf.put(b.id(), b.seq()));
        Map<Integer, Map<UUID, Integer>> coming = new HashMap<>();
        for (ProductionOrder other : production) {
            Integer seq = seqOf.get(other.deliveryBatchId());
            if (other.id().equals(excluding) || seq == null) {
                continue;
            }
            Map<UUID, Integer> bySeq = coming.computeIfAbsent(seq, key -> new HashMap<>());
            other.lines().forEach(line -> bySeq.merge(line.orderLineId(), other.outstandingCartons(line.orderLineId()),
                    Integer::sum));
        }
        return new Breakdown(count(coverage.batches(), coming), coverage);
    }

    /**
     * The pure count of {@link #breakdown}: walking the batches in order, a line's arriving cartons are its own batch's
     * plus what earlier batches did not need; each batch takes what it still lacks once held stock counts, and the rest
     * goes on.
     *
     * @param coming per batch number, per order line, the cartons open production orders of that batch still bring
     */
    static Map<Integer, Map<UUID, LineShortage>> count(List<ShippingWarehouseService.BatchCoverage> batches,
                                                       Map<Integer, Map<UUID, Integer>> coming) {
        Map<UUID, Integer> carried = new HashMap<>();
        Map<Integer, Map<UUID, LineShortage>> perSeq = new LinkedHashMap<>();
        for (ShippingWarehouseService.BatchCoverage covered : batches.stream()
                .sorted(Comparator.comparingInt(ShippingWarehouseService.BatchCoverage::seq)).toList()) {
            Map<UUID, Integer> here = coming.getOrDefault(covered.seq(), Map.of());
            Map<UUID, LineShortage> lines = perSeq.computeIfAbsent(covered.seq(), seq -> new LinkedHashMap<>());
            for (ShippingWarehouseService.LineCoverage line : covered.lines()) {
                int arriving = carried.getOrDefault(line.lineId(), 0) + here.getOrDefault(line.lineId(), 0);
                carried.put(line.lineId(), Math.max(0, arriving - line.shortCartons()));
                // One entry per order line: uk_delivery_batch_line.
                lines.put(line.lineId(), new LineShortage(line.cartons(), line.heldCartons(),
                        Math.min(arriving, line.shortCartons()), Math.max(0, line.shortCartons() - arriving)));
            }
        }
        return perSeq;
    }

    private Map<UUID, Integer> lacking(Locked locked) {
        if (locked.production().makeUpCardId().isPresent() && shortfallCards != null) {
            // P7c: a make-up's production order makes no more than its card's missing cartons, whatever its (old)
            // batch says - that batch was delivered; the card is what is short.
            Map<UUID, Integer> missing = new HashMap<>();
            shortfallCards.find(locked.production().makeUpCardId().get()).ifPresent(card -> card.lines()
                    .forEach(line -> missing.merge(line.orderLineId(), line.missingCartons(), Integer::sum)));
            return missing;
        }
        return lacking(locked.order(), locked.schedule(), batchOf(locked.production(), locked.schedule()),
                locked.production().id());
    }

    /**
     * P7c (owner 12/12/2026; 17 §4.13 step 54a, §4.16 step 74): a make-up delivery carried out that its warehouse cannot
     * hold in full gets a DRAFT production order of the kind MAKE_UP for the cartons it still lacks - for the card's
     * batch, received at the order's shipping warehouse, no write-off needed - once per card (a live one is kept: the
     * draw-up is idempotent). Its producer is the one of the latest production order of the same sales order making
     * one of the SKUs; with none, nothing is drawn up and the coordinator is left to do it. The goods it brings are put
     * away and held for the card first ({@code ShippingWarehouseService.topUpWaiting}). Called after the execution's
     * commit ({@link ShortfallMakeUpProductionListener}), in a transaction of its own: the sales order is locked first,
     * as everywhere.
     *
     * @return the production order drawn up, or the live one of the card; empty when nothing is short or no producer
     *         is known
     */
    public java.util.Optional<ProductionOrder> drawUpMakeUp(UUID cardId) {
        if (shortfallCards == null || shippingWarehouses == null) {
            return java.util.Optional.empty();
        }
        var unlocked = shortfallCards.find(cardId).orElse(null);
        if (unlocked == null || !unlocked.makeUpAwaitingRelease() || unlocked.executedBy() == null) {
            return java.util.Optional.empty();
        }
        Order order = orders.findByIdForUpdate(new com.stockflow.order.internal.domain.OrderId(unlocked.orderId()))
                .orElseThrow();
        // Read again under the order's lock: this runs after the execution's commit, beside whatever the warehouse does
        // next - a release that took the lock first has released the make-up, and nothing is left to draw up for it.
        var card = shortfallCards.find(cardId).orElse(null);
        if (card == null || !card.makeUpAwaitingRelease() || card.executedBy() == null) {
            return java.util.Optional.empty();
        }
        UUID by = card.executedBy();
        List<ProductionOrder> ofOrder = productionOrders.ofSalesOrder(order.id().value());
        java.util.Optional<ProductionOrder> live = ofOrder.stream()
                .filter(p -> p.makeUpCardId().filter(cardId::equals).isPresent())
                .filter(p -> p.status() != com.stockflow.order.internal.domain.ProductionOrderStatus.CANCELLED)
                .findFirst();
        if (live.isPresent()) {
            return live;
        }
        // Held what the warehouse had already, at the execution; the rest is what is short. The order is saved only
        // when something more was held: a save moves the order's version, and this listener runs beside the warehouse's
        // next step on the order (the release, the task) - a needless write answered that step OPTIMISTIC_LOCK.
        boolean heldMore = shippingWarehouses.holdMakeUps(order);
        Map<UUID, Integer> shortOf = shippingWarehouses.makeUpShortCartons(order, card);
        if (shortOf.isEmpty()) {
            if (heldMore) {
                orders.save(order);
            }
            return java.util.Optional.empty();
        }
        java.util.Set<String> skus = new java.util.HashSet<>();
        card.lines().stream().filter(line -> shortOf.containsKey(line.orderLineId()))
                .forEach(line -> skus.add(line.sku()));
        // Quote rework 18/12: lines routed by a pricing request are made up by the route's one producer; lines routed
        // to several are left to the coordinator, one production order per producer.
        Map<UUID, UUID> routed = routes.producersOf(shortOf.keySet());
        Set<UUID> routedProducers = new java.util.HashSet<>(routed.values());
        java.util.Optional<UUID> producer = !routed.isEmpty()
                ? (routedProducers.size() == 1 && routed.size() == shortOf.size()
                        ? java.util.Optional.of(routedProducers.iterator().next()) : java.util.Optional.empty())
                : ofOrder.stream()
                .filter(p -> p.status() != com.stockflow.order.internal.domain.ProductionOrderStatus.CANCELLED)
                .filter(p -> p.lines().stream().anyMatch(line -> skus.contains(line.sku())))
                .reduce((first, second) -> second).map(ProductionOrder::producerId);
        if (producer.isEmpty()) {
            log.warn("Order {}: the make-up of shortfall card {} lacks {} carton(s) and no production order of the order "
                    + "names a producer; the coordinator draws one up", order.orderNumber(), card.code(), shortOf);
            if (heldMore) {
                orders.save(order);
            }
            return java.util.Optional.empty();
        }
        // Task 3.5: the producer is taken from an earlier production order, and may have stopped declaring a line's
        // print method since - then nothing is drawn up, as with no producer: the coordinator chooses another.
        List<Candidate> candidates = candidatesFor(order, shortOf);
        List<ProducerPrintCapability.Unmade> unmade = printCapability.unmade(producers.findById(producer.get()).orElseThrow(),
                candidates.stream().map(Candidate::printed).toList());
        if (!unmade.isEmpty()) {
            log.warn("Order {}: the make-up of shortfall card {} lacks {} carton(s) and its producer does not print "
                    + "{}; the coordinator draws one up", order.orderNumber(), card.code(), shortOf, unmade);
            if (heldMore) {
                orders.save(order);
            }
            return java.util.Optional.empty();
        }
        Instant now = clock.instant();
        ProductionOrder drawn = ProductionOrder.drawUpMakeUp(productionOrders.nextCode(LocalDate.ofInstant(now,
                        BUSINESS_ZONE)), order.id().value(), card.deliveryBatchId(), order.customerId(), producer.get(),
                order.shippingWarehouseId(), LocalDate.ofInstant(now, BUSINESS_ZONE),
                linesOf(order, candidates, producer.get()), cardId,
                by, now);
        orders.save(order);
        ProductionOrder saved = productionOrders.save(drawn);
        log.info("Order {}: production order {} drawn up for the make-up of shortfall card {}: {}", order.orderNumber(),
                saved.code(), card.code(), shortOf);
        return java.util.Optional.of(saved);
    }

    /**
     * Owner decision 12/12/2026: a make-up cancelled with the rest of its order stops its MAKE_UP production order as a
     * closure of the rest stops the order's others ({@code SalesOrderCancellationListener}) - not mass printing yet:
     * cancelled; printing or partly received: closed. In the name of whoever carried the make-up out (the card keeps no
     * canceller). Idempotent: a production order no longer open is left as it is.
     */
    public void stopMakeUp(UUID cardId) {
        if (shortfallCards == null) {
            return;
        }
        var card = shortfallCards.find(cardId).orElse(null);
        if (card == null || card.makeUpCancelledAt() == null || card.executedBy() == null) {
            return;
        }
        orders.findByIdForUpdate(new com.stockflow.order.internal.domain.OrderId(card.orderId())).orElseThrow();
        String reason = "The make-up of shortfall card %s was cancelled with the rest of the order".formatted(card.code());
        for (ProductionOrder production : productionOrders.ofSalesOrder(card.orderId())) {
            if (production.makeUpCardId().filter(cardId::equals).isEmpty() || !production.status().open()) {
                continue;
            }
            ProductionOrder locked = productionOrders.findByIdForUpdate(production.id()).orElseThrow();
            if (locked.status().cancellable()) {
                cancel(locked.id(), locked.version(), reason, card.executedBy());
            } else if (locked.status().canTransitionTo(com.stockflow.order.internal.domain.ProductionOrderStatus.CLOSED)) {
                close(locked.id(), locked.version(), reason, card.executedBy());
            }
        }
    }

    private com.stockflow.order.internal.domain.ShortfallCards shortfallCards;

    /** Injected by setter (P7c): the constructor is the one the module's tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void makeUps(com.stockflow.order.internal.domain.ShortfallCards shortfallCards) {
        this.shortfallCards = shortfallCards;
    }

    private List<DeliveryBatch> scheduleOf(ProductionOrder production) {
        return contracts.findLiveByOrderId(production.salesOrderId()).map(SalesContract::schedule)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, ("Production order %s: "
                        + "its order's contract is gone").formatted(production.code())));
    }

    private static DeliveryBatch batchOf(ProductionOrder production, List<DeliveryBatch> schedule) {
        return schedule.stream().filter(batch -> batch.id().equals(production.deliveryBatchId())).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, ("Production order %s: "
                        + "its delivery batch is gone").formatted(production.code())));
    }

    /** {@link #PRODUCIBLE}, of a contract, with its shipping warehouse chosen. */
    private static void requireProducible(Order order) {
        if (!order.paidByContract() || !PRODUCIBLE.contains(order.status())) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, ("Order %s is %s: production orders are "
                    + "drawn up for a confirmed order of a contract still owing batches").formatted(order.orderNumber(),
                    order.status()));
        }
        if (order.shippingWarehouseId() == null) {
            throw awaitingShippingWarehouse(order);
        }
    }

    /**
     * Flow audit L6: production delivers to the order's shipping warehouse (17 §4.3 step 6), so a production order waits
     * for Sales to choose it - a refusal of its own, which says whom the coordinator waits for.
     */
    private static BusinessException awaitingShippingWarehouse(Order order) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE, ("Order %s has no shipping "
                + "warehouse: Sales choose it and its stock is held first - production makes only what is missing there")
                .formatted(order.orderNumber())).localized("refusal.productionOrder.awaitingShippingWarehouse",
                order.orderNumber().value());
    }

    /** A production order's lines as the print capability check reads them. */
    private static List<ProducerPrintCapability.PrintedLine> printed(ProductionOrder production) {
        return production.lines().stream().map(line -> new ProducerPrintCapability.PrintedLine(line.sku(),
                line.designSnapshotId())).toList();
    }

    private Producer activeProducer(UUID producerId) {
        Producer producer = producers.findById(producerId).orElseThrow(() -> new BusinessException(
                ErrorCode.PRODUCER_NOT_FOUND, "No producer " + producerId));
        if (!producer.takesOrders()) {
            throw new BusinessException(ErrorCode.PRODUCER_INACTIVE, "Producer %s takes no new order"
                    .formatted(producer.code()));
        }
        return producer;
    }

    /** A production order locked with its sales order, the sales order first - the order {@code drawUp} locks in. */
    private record Locked(Order order, ProductionOrder production, List<DeliveryBatch> schedule) {
    }

    private Locked lockedWithOrder(UUID id, long version) {
        Order order = lockOrderOf(id);
        ProductionOrder production = locked(id, version);
        return new Locked(order, production, scheduleOf(production));
    }

    /**
     * The production order locked after its sales order, for a change that reads nothing of the order (returning,
     * cancelling, closing): the same lock order as {@link #lockedWithOrder}, without needing the contract's schedule -
     * a production order is still cancelled after its order's contract is gone.
     */
    private ProductionOrder lockedAfterItsOrder(UUID id, long version) {
        lockOrderOf(id);
        return locked(id, version);
    }

    /** The sales order of a production order the caller may see, locked. */
    private Order lockOrderOf(UUID id) {
        UUID salesOrderId = productionOrders.findById(id).filter(this::visible).orElseThrow(() -> notFound(id))
                .salesOrderId();
        return orders.findByIdForUpdate(new OrderId(salesOrderId)).orElseThrow();
    }

    private ProductionOrder locked(UUID id, long version) {
        ProductionOrder production = productionOrders.findByIdForUpdate(id).filter(this::visible)
                .orElseThrow(() -> notFound(id));
        if (production.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Production order %s changed since it was read"
                    .formatted(production.code()));
        }
        return production;
    }

    /** A warehouse-bound caller (the warehouse manager) sees the production orders coming to their warehouses. */
    private boolean visible(ProductionOrder production) {
        return WarehouseScope.restriction().map(allowed -> allowed.ids().contains(production.receivingWarehouseId()))
                .orElse(true);
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_FOUND, "No production order " + id);
    }

    /** The production orders of a sales order, for the order's own view. */
    @Transactional(readOnly = true)
    public List<ProductionOrder> ofSalesOrder(UUID salesOrderId) {
        return productionOrders.ofSalesOrder(salesOrderId).stream().filter(this::visible)
                .collect(Collectors.toList());
    }

    /**
     * Per delivery batch of the order's contract (by batch id), the cartons each line still lacks once held stock and
     * every open production order are counted - what a production order would be drawn up for (4A-7: the batches the
     * production schedule lists as short, and PO_NEEDED). Empty for an order with no contract. Not scoped: the caller
     * decides who sees which order.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Map<UUID, Integer>> lackingByBatch(UUID salesOrderId) {
        Shortage shortage = shortage(salesOrderId);
        return shortage == null ? new LinkedHashMap<>() : shortage.lackingByBatch();
    }

    /**
     * An order of a contract, its live schedule, and per batch (by id) the cartons each line still lacks; with how each
     * line's shortage was counted ({@code linesByBatch}) and each batch's window in force (17 BR-28), the one the
     * production schedule shows and filters on.
     */
    public record Shortage(Order order, List<DeliveryBatch> schedule, Map<UUID, Map<UUID, Integer>> lackingByBatch,
                           Map<UUID, Map<UUID, LineShortage>> linesByBatch,
                           Map<UUID, DeliveryBatchRecords.Window> windows) {
    }

    /**
     * {@link #lackingByBatch} with the order and schedule it was counted from: one order's shortage, for drawing up and
     * the delay alerts; a caller listing many orders (the production schedule) uses {@link #shortages}. Null for an
     * order that is gone or has no live contract.
     */
    @Transactional(readOnly = true)
    public Shortage shortage(UUID salesOrderId) {
        Order order = orders.findById(new OrderId(salesOrderId)).orElse(null);
        SalesContract contract = contracts.findLiveByOrderId(salesOrderId).orElse(null);
        if (order == null || contract == null || !order.paidByContract()) {
            return null;
        }
        return shortageOf(order, contract, breakdown(order, contract.schedule(), null));
    }

    /**
     * {@link #shortage} of several orders in a fixed number of statements whatever their number (#525: the production
     * schedule counted up to 200 candidates one by one): the orders, their live contracts, their production orders and
     * their coverage are each read once for all, then every order is counted as {@link #shortage} counts one. An order
     * that is gone or has no live contract is absent.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Shortage> shortages(Collection<UUID> salesOrderIds) {
        if (salesOrderIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, SalesContract> live = contracts.findLiveByOrderIds(salesOrderIds);
        List<Order> counted = orders.findAllForReading(live.keySet()).stream().filter(Order::paidByContract).toList();
        List<UUID> ids = counted.stream().map(o -> o.id().value()).toList();
        Map<UUID, List<ProductionOrder>> production = productionOrders.ofSalesOrders(ids);
        Map<UUID, ShippingWarehouseService.Coverage> coverages = shippingWarehouses.coverages(counted, live);
        Map<UUID, Shortage> shortages = new HashMap<>();
        for (Order order : counted) {
            UUID id = order.id().value();
            SalesContract contract = live.get(id);
            shortages.put(id, shortageOf(order, contract, breakdown(contract.schedule(), null,
                    production.getOrDefault(id, List.of()), coverages.get(id))));
        }
        return shortages;
    }

    private static Shortage shortageOf(Order order, SalesContract contract, Breakdown breakdown) {
        Map<Integer, ShippingWarehouseService.BatchCoverage> coverageOf = new HashMap<>();
        breakdown.coverage().batches().forEach(covered -> coverageOf.put(covered.seq(), covered));
        Map<UUID, Map<UUID, Integer>> lacking = new LinkedHashMap<>();
        Map<UUID, Map<UUID, LineShortage>> lines = new LinkedHashMap<>();
        Map<UUID, DeliveryBatchRecords.Window> windows = new HashMap<>();
        for (DeliveryBatch batch : contract.schedule().stream().sorted(Comparator.comparingInt(DeliveryBatch::seq))
                .toList()) {
            Map<UUID, LineShortage> counted = breakdown.perSeq().getOrDefault(batch.seq(), new LinkedHashMap<>());
            Map<UUID, Integer> cartons = new LinkedHashMap<>();
            counted.forEach((lineId, line) -> cartons.put(lineId, line.lacking()));
            lacking.put(batch.id(), cartons);
            lines.put(batch.id(), counted);
            ShippingWarehouseService.BatchCoverage covered = coverageOf.get(batch.seq());
            // The coverage read each window in force already; a batch it does not list keeps the signed one.
            windows.put(batch.id(), covered == null ? new DeliveryBatchRecords.Window(batch.windowStart(),
                    batch.windowEnd()) : new DeliveryBatchRecords.Window(covered.windowStart(), covered.windowEnd()));
        }
        return new Shortage(order, contract.schedule(), lacking, lines, windows);
    }
}
