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
import com.stockflow.contracts.ShortfallMakeUpAwaited;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.api.DesignService;
import com.stockflow.design.api.DesignVerification;
import com.stockflow.inventory.api.DamagedWriteOff;
import com.stockflow.inventory.api.DamagedWriteOffs;
import com.stockflow.inventory.api.ProductionCartons;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.repository.ProductionOrderSearch;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.common.id.Identifiers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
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
import java.util.Optional;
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
 *       batch still bring. Printed at a workshop of the shipping warehouse - the coordinator's choice, with the lines
 *       and cartons it prints, while it has several in use (owner 22/12) - and received there; needed by
 *       the batch's window start (BR-26); a sample required when one of its SKUs was never produced (BR-24).</li>
 *   <li><b>Draw up a replacement</b> (Production Coordinator; 17 §4.13, BR-31): for cartons of a production order
 *       written off as damaged after they were received, for the earliest batch of its sales order still short of
 *       them, never more than were written off - on edit and on sending too.</li>
 *   <li><b>Edit</b> while a draft (B33), and <b>send</b> it (Production Coordinator; BR-23 as rewritten on
 *       2026-11-20 - no approval step, the one who drew it up included): the print files are checked byte by byte
 *       first, then the slip drawn ({@link ProductionOrderDispatch}, 4A-3).</li>
 *   <li><b>Cancel</b> before mass printing, <b>close</b> after it started (BR-06), with a reason - never while a goods
 *       receipt against it is a draft (4A-5, kltn-docs 03 edge cases).</li>
 *   <li><b>Accept</b> with the warehouse's expected completion day, move that day, and <b>start production</b> when no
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

    /**
     * The workshop a production order is for, and the cartons of each line (by order line id) it prints - the
     * coordinator's to say while the warehouse has several workshops in use (owner 22/12).
     *
     * @param workshopId     null for the warehouse's only workshop in use
     * @param cartonsByLine  empty for every carton lacking
     */
    public record WorkshopChoice(UUID workshopId, Map<UUID, Integer> cartonsByLine) {

        /** Nothing chosen: the warehouse's only workshop makes all that is lacking. */
        public static final WorkshopChoice NONE = new WorkshopChoice(null, Map.of());

        public WorkshopChoice {
            cartonsByLine = cartonsByLine == null ? Map.of() : Map.copyOf(cartonsByLine);
        }
    }

    /** What a production order is drawn up for: its workshop, and the lines it makes. */
    private record Chosen(Workshop workshop, List<Candidate> candidates) {
    }

    private final ProductionOrderRepository productionOrders;
    private final ProductionOrderReceiptRepository receipts;
    private final ProductionOrderSearch search;
    private final OrderRepository orders;
    private final SalesContractRepository contracts;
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
    private final ProductionCartons productionCartons;
    private final com.stockflow.order.internal.domain.ProductionScheduleQuery schedule;
    /** A notice that must outlive the refusal it goes with (L6): its own transaction. */
    private final ProductionNeedBy needBy;
    private final WarehousePrintCapability printCapability;
    private final PlateSetService plateSets;
    private final WorkshopService workshops;
    private final ApplicationEventPublisher events;

    ProductionOrderService(ProductionOrderRepository productionOrders, ProductionOrderReceiptRepository receipts,
                           ProductionOrderSearch search, OrderRepository orders, SalesContractRepository contracts,
                           ShippingWarehouseService shippingWarehouses,
                           WarehouseDirectory warehouses, CustomerSkus customerSkus, DesignService designs,
                           ProductionOrderDispatch dispatch, Clock clock, PlatformTransactionManager transactions,
                           com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords,
                           WarehouseCapacityService capacity, DamagedWriteOffs damagedWriteOffs,
                           ProductionCartons productionCartons,
                           com.stockflow.order.internal.domain.ProductionScheduleQuery schedule,
                           ProductionNeedBy needBy,
                           WarehousePrintCapability printCapability, PlateSetService plateSets,
                           WorkshopService workshops, ApplicationEventPublisher events) {
        this.workshops = workshops;
        this.events = events;
        this.plateSets = plateSets;
        this.needBy = needBy;
        this.printCapability = printCapability;
        this.schedule = schedule;
        this.capacity = capacity;
        this.damagedWriteOffs = damagedWriteOffs;
        this.productionCartons = productionCartons;
        this.batchRecords = batchRecords;
        this.productionOrders = productionOrders;
        this.receipts = receipts;
        this.search = search;
        this.orders = orders;
        this.contracts = contracts;
        this.shippingWarehouses = shippingWarehouses;
        this.warehouses = warehouses;
        this.customerSkus = customerSkus;
        this.designs = designs;
        this.dispatch = dispatch;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    /**
     * Draws up a production order for what delivery batch {@code batchSeq} of the order lacks (17 §4.3 step 6), printed
     * at the workshop {@code choice} names. What a workshop is not given stays lacking, for another to be drawn up.
     *
     * @throws BusinessException {@code NOT_FOUND}; {@code PRODUCTION_ORDER_NOT_ALLOWED} for an order neither confirmed
     *         nor waiting for stock, not of a contract, or with no shipping warehouse;
     *         {@code PRODUCTION_ORDER_NOTHING_SHORT} when the batch lacks nothing; {@code PRINT_FILE_MISSING} /
     *         {@code PRINT_FILE_MISMATCH} when a line's design no longer has its approved files (12 BR-10);
     *         {@code WAREHOUSE_CANNOT_PRINT} when the order's warehouse stopped printing the method of a line since it
     *         was chosen; {@code WORKSHOP_CHOICE_REQUIRED}, {@code WORKSHOP_CANNOT_PRINT}, {@code WORKSHOP_NOT_FOUND},
     *         {@code WORKSHOP_INACTIVE} and {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE} for the choice made
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "production-order", resourceId = "#result?.id()")
    public ProductionOrder drawUp(UUID salesOrderId, int batchSeq, WorkshopChoice choice, UUID by) {
        Order order = orders.findByIdForUpdate(new OrderId(salesOrderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + salesOrderId));
        if (order.paidByContract() && PRODUCIBLE.contains(order.status()) && order.shippingWarehouseId() == null) {
            // Flow audit L6: production delivers to the shipping warehouse, which the coordinator chooses first (since
            // 18/12 nobody else may). Nobody is told here: the coordinator asking is the one who chooses it, and the
            // hourly reminder of a confirmed order with no warehouse (SalesFollowUpService, FLOW-2) already tells them.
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
        // The workshop prints all it is given (owner 22/12) - checked before the print files, which are only of use where
        // the goods are printed.
        Chosen chosen = choose(order, lacking, choice);
        List<ProductionOrder.Line> made = linesOf(order, chosen);
        Set<String> producedBefore = productionOrders.producedBefore(made.stream().map(ProductionOrder.Line::sku)
                .toList());
        boolean firstTime = made.stream().anyMatch(line -> !producedBefore.contains(line.sku()));
        Instant now = clock.instant();
        ProductionOrder drawn = ProductionOrder.drawUp(productionOrders.nextCode(LocalDate.ofInstant(now,
                        BUSINESS_ZONE)), salesOrderId, batch.id(), order.customerId(),
                // BR-26: needed some days before the batch's window in force - after a move, the new one (4B-8) -
                // for the warehouse to receive, pick and load the goods by then (plan 2 of 2026-12-04, section B).
                order.shippingWarehouseId(), chosen.workshop().id(),
                needBy.of(batchRecords.windowInForce(salesOrderId, batch).start()), firstTime, made,
                by, now);
        ProductionOrder saved = productionOrders.save(drawn);
        log.info("Production order {} drawn up for batch {} of order {}: {} line(s)", saved.code(), batchSeq,
                order.orderNumber(), made.size());
        return saved;
    }

    /**
     * The workshop and the lines of a production order for what {@code lacking} says is lacking, by order line. The
     * warehouse is judged before the workshop, so one with none in use says so rather than asking for a choice.
     */
    private Chosen choose(Order order, Map<UUID, Integer> lacking, WorkshopChoice choice) {
        Map<UUID, Integer> named = choice.cartonsByLine();
        named.forEach((lineId, cartons) -> {
            if (cartons == null || cartons < 1) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A line makes at least one carton");
            }
            String sku = order.lines().stream().filter(line -> line.id().equals(lineId)).findFirst()
                    .map(line -> line.sku().code()).orElseThrow(() -> new BusinessException(
                            ErrorCode.VALIDATION_FAILED, "Order %s has no line %s".formatted(order.orderNumber(),
                            lineId)));
            ProductionOrder.requireWithin(sku, cartons, lacking.getOrDefault(lineId, 0));
        });
        List<Candidate> candidates = candidatesFor(order, named.isEmpty() ? lacking : named);
        List<WarehousePrintCapability.PrintedLine> printed = candidates.stream().map(Candidate::printed).toList();
        printCapability.requirePrints(order.shippingWarehouseId(), printed);
        Workshop workshop = workshops.choose(order.shippingWarehouseId(), choice.workshopId(), !named.isEmpty());
        printCapability.requireWorkshopPrints(workshop, printed);
        return new Chosen(workshop, candidates);
    }

    /** An order line to make cartons of, with its customer SKU: the design it is printed to. */
    private record Candidate(OrderLine line, CustomerSku sku, int cartons) {

        WarehousePrintCapability.PrintedLine printed() {
            return new WarehousePrintCapability.PrintedLine(sku.sku(), sku.designSnapshotId());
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
     * again when it is sent - printing with the plate set chosen for its workshop (THIET-KE c.12; a SKU with no
     * live set is refused, {@code PLATE_SET_STATE_INVALID}). The sales order is held already, so the plate sets'
     * locks come after it.
     */
    private List<ProductionOrder.Line> linesOf(Order order, Chosen chosen) {
        Map<String, PlateSetService.Assignment> plates = plateSets.assign(chosen.workshop().id(), chosen.candidates()
                .stream().map(c -> c.sku().sku()).toList());
        List<ProductionOrder.Line> made = new ArrayList<>();
        for (Candidate candidate : chosen.candidates()) {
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
            // The print file named first when it is among the missing: it is the one the warehouse prints from.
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
     * It is printed at one workshop of the order's shipping warehouse and received there, needed by the batch's
     * window start (BR-26), and asks for no print sample by default - the SKU has been produced.
     *
     * <p>Not drawn up when nothing is short - the cartons were surplus, no order needing them - or for an order
     * cancelled, closed for the rest or on hold (step 54; {@link #PRODUCIBLE}): only the write-off stands then. The
     * sales order is locked first, as everywhere: two replacements of the same write-offs, or a replacement and a
     * production order of the same batch, are decided one after the other.</p>
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code PRODUCTION_ORDER_NOT_ALLOWED};
     *         {@code PRODUCTION_ORDER_WRITE_OFF_INVALID}; {@code PRODUCTION_ORDER_WRITE_OFF_MADE_UP};
     *         {@code PRODUCTION_ORDER_NOTHING_SHORT}; {@code WAREHOUSE_CANNOT_PRINT}; {@code VALIDATION_FAILED} with no
     *         write-off; {@code WORKSHOP_CHOICE_REQUIRED} with no {@code workshopId} where several are in use;
     *         {@code WORKSHOP_CANNOT_PRINT} when it does not print every SKU written off - the coordinator draws them up
     *         in two
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "production-order", resourceId = "#result?.id()")
    public ProductionOrder drawUpReplacement(UUID replacedId, Set<UUID> adjustmentIds, UUID workshopId, UUID by) {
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
        Chosen chosen = choose(order, lacking, new WorkshopChoice(workshopId, cartons));
        Instant now = clock.instant();
        ProductionOrder drawn = ProductionOrder.drawUpReplacement(productionOrders.nextCode(LocalDate.ofInstant(now,
                        BUSINESS_ZONE)), order.id().value(), batch.id(), order.customerId(),
                order.shippingWarehouseId(), chosen.workshop().id(),
                needBy.of(batchRecords.windowInForce(order.id().value(), batch).start()),
                linesOf(order, chosen), replacement, by, now);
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
     *         {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE}; {@code VALIDATION_FAILED};
     *         {@code WORKSHOP_NOT_FOUND}, {@code WORKSHOP_INACTIVE}, {@code WORKSHOP_CANNOT_PRINT} for another workshop
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder edit(UUID id, long version, ProductionOrder.Draft draft) {
        Locked locked = lockedWithOrder(id, version);
        ProductionOrder production = locked.production();
        boolean moved = draft.workshopId() != null && !draft.workshopId().equals(production.workshopId());
        if (moved) {
            printCapability.requireWorkshopPrints(workshops.choose(production.receivingWarehouseId(),
                    draft.workshopId(), true), printed(production));
        }
        production.edit(draft, production.maxCartons(lacking(locked)));
        production.assignPlates(plates(production, draft, moved));
        return productionOrders.save(production);
    }

    /**
     * The plate set of each line after an edit (THIET-KE c.12): new plates for the lines the coordinator
     * asks them for ({@code NEW_AT_PRODUCER}, with their cost; only when the set is kept by another workshop), the
     * others chosen again. Nothing when none is asked and the order stays at its workshop: the lines keep their sets.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a plate cost without new plates;
     *         {@code PLATE_SET_STATE_INVALID}; {@code PLATE_SET_INVALID}
     */
    private Map<UUID, UUID> plates(ProductionOrder production, ProductionOrder.Draft draft, boolean moved) {
        Map<UUID, ProductionOrder.LineEdit> edits = draft.lines() == null ? Map.of() : draft.lines();
        edits.values().forEach(edit -> {
            if (edit.plateCost() != null && edit.plateAction() != ProductionOrder.PlateAction.NEW_AT_PRODUCER) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A plate cost goes with new plates at the "
                        + "workshop (NEW_AT_PRODUCER)");
            }
        });
        boolean newPlates = edits.values().stream()
                .anyMatch(edit -> edit.plateAction() == ProductionOrder.PlateAction.NEW_AT_PRODUCER);
        Map<UUID, UUID> setByLine = new HashMap<>();
        if (!newPlates && !moved) {
            return setByLine;
        }
        Map<String, PlateSetService.Assignment> chosen = plateSets.assign(production.workshopId(),
                production.lines().stream().map(ProductionOrder.Line::sku).toList());
        for (ProductionOrder.Line line : production.lines()) {
            ProductionOrder.LineEdit edit = edits.get(line.orderLineId());
            UUID set = edit != null && edit.plateAction() == ProductionOrder.PlateAction.NEW_AT_PRODUCER
                    ? plateSets.newAtWorkshop(line.sku(), production.workshopId(), edit.plateCost(),
                    Objects.requireNonNull(draft.by(), "by"))
                    : chosen.get(line.sku()).setId();
            setByLine.put(line.id(), set);
        }
        return setByLine;
    }

    /**
     * Sent to its workshop by the coordinator (17 §4.3 step 7; BR-23 as rewritten on 2026-11-20: no approval step, and
     * the one who drew it up may send it): DRAFT → SENT, while the batch still lacks what it makes - stock that arrived
     * since it was drawn up (a top-up, goods returned, another shipping warehouse) may have covered part of it. Everything approval did is still done here, in the same order. The print files of every
     * line are re-read and re-hashed first, before any row is locked (a full download of each bundle, each in its own
     * read-only transaction): a production order is not sent to print a file that changed. Its slip is drawn and stored
     * then too, still with no lock held; the transaction keeps it and publishes {@code ProductionOrderSent} (4A-3), or
     * the stored slip is deleted when it fails. The capacity board is read again at this moment (06 §4.6 step 6): when
     * sending takes the warehouse's projected free room below zero, the transaction also publishes
     * {@code WarehouseCapacityTurnedNegative} (BE1, C42). Never a refusal (BR-21).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code PRODUCTION_ORDER_STATUS_INVALID};
     *         {@code OPTIMISTIC_LOCK}; {@code WAREHOUSE_CANNOT_PRINT}; {@code WORKSHOP_INACTIVE};
     *         {@code WORKSHOP_CANNOT_PRINT}; {@code PRINT_FILE_MISSING}; {@code PRINT_FILE_MISMATCH}; {@code
     *         PRODUCTION_ORDER_EXCEEDS_SHORTAGE}; {@code PLATE_SET_STATE_INVALID} when a line would print with plates
     *         retired or expired today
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
        // A workshop out of use, or that stopped declaring a line's method since the draw-up, is not sent it.
        Workshop workshop = requirePrintable(read);
        Map<UUID, ProductionOrder.Line> snapshots = new LinkedHashMap<>();
        read.lines().forEach(line -> snapshots.putIfAbsent(line.designSnapshotId(), line));
        for (ProductionOrder.Line line : snapshots.values()) {
            requirePrintFiles(designs.verifyForPrinting(line.designSnapshotId(), line.printFileChecksum()),
                    line.sku());
        }
        // 4A-3: the slip is drawn and stored with no lock held, from the version read - which the transaction checks.
        Instant now = clock.instant();
        try (ProductionOrderDispatch.PreparedSlip slip = dispatch.prepareSlip(read, workshop, now)) {
            return tx.execute(status -> {
                Locked locked = lockedWithOrder(id, version);
                ProductionOrder production = locked.production();
                // Checked again under the lock: what the workshop prints, or whether it and its warehouse are in use,
                // may have changed while the files downloaded.
                requirePrintable(production);
                production.requireWithin(production.maxCartons(lacking(locked)));
                // SOAT-CODE-2 #1: no plates retired or expired are promised to the warehouse. The plate locks come
                // before the warehouse's capacity lock.
                plateSets.requireSendable(production.id());
                // BE1 (06 §4.6 step 8, C42): read while it is still a draft, under the warehouse's capacity lock.
                capacity.warnIfSendingTurnsNegative(production, now);
                // The name the slip was drawn with, whatever it was changed to since.
                production.send(workshop.name(), by, now);
                ProductionOrder saved = productionOrders.save(production);
                dispatch.sent(saved, slip);
                log.info("Production order {} sent", saved.code());
                return saved;
            });
        }
    }

    /** Its warehouse is in use, and its workshop is and prints every line; {@code tg_production_order_printable} again. */
    private Workshop requirePrintable(ProductionOrder production) {
        List<WarehousePrintCapability.PrintedLine> printed = printed(production);
        printCapability.requirePrints(production.receivingWarehouseId(), printed);
        Workshop workshop = workshops.require(production.workshopId());
        printCapability.requireWorkshopPrints(workshop, printed);
        return workshop;
    }

    /**
     * Cancelled before mass printing, with a reason (BR-06), while no goods receipt against it is a draft (03 edge
     * cases: the draft is confirmed or cancelled first).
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
     * against it is a draft (03 edge cases).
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
     * The warehouse accepted it and gave its expected completion day (17 §4.3 step 8): SENT → ACCEPTED, recorded by the
     * coordinator by hand (owner 22/12: nobody who prints has an account).
     *
     * @param note what to keep with the acceptance (who at the warehouse said it); optional
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code VALIDATION_FAILED} with no day or a
     *         note over 500 characters; {@code OPTIMISTIC_LOCK}
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "production-order", resourceId = "#id")
    public ProductionOrder accept(UUID id, long version, LocalDate expectedCompletion, String note,
                                  UUID by) {
        requireNotPast(expectedCompletion);
        ProductionOrder production = lockedAfterItsOrder(id, version);
        production.accept(expectedCompletion, note, by, clock.instant());
        log.info("Production order {} accepted by its warehouse, expected done on {}", production.code(),
                expectedCompletion);
        return productionOrders.save(production);
    }

    /**
     * The warehouse moved its expected completion day (17 §4.3 steps 8, 10), from acceptance until the goods are in.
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
        log.info("Production order {}: its warehouse now expects it done on {}", production.code(), expectedCompletion);
        return productionOrders.save(production);
    }

    /**
     * The warehouse started mass printing, with no print sample to approve (17 §4.3 step 10): ACCEPTED →
     * IN_PRODUCTION, its expected completion day updated if the warehouse gave a new one. The sales order records that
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
        plateSets.prepareForProduction(production.id(), production.workshopId());
        log.info("Production order {} in mass production", production.code());
        return productionOrders.save(production);
    }

    /**
     * A warehouse says when the goods will be done, never when they would have been: a day already gone is a slip of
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
    public PageResponse<ProductionOrder> list(UUID receivingWarehouseId, UUID workshopId, ProductionOrderStatus status,
                                              UUID salesOrderId, boolean alertsOnly, int page, int size, String sort) {
        return Pages.toResponse(search.search(receivingWarehouseId, workshopId, status, salesOrderId,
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
            // A make-up's cartons are its shortfall card's, held for it when they arrive: no batch counts on them.
            if (other.id().equals(excluding) || seq == null || other.makeUpCardId().isPresent()) {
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
            return shortfallCards.find(locked.production().makeUpCardId().get())
                    .map(card -> makeUpLacking(locked.order(), card, locked.production().id()).sure())
                    .orElse(Map.of());
        }
        return lacking(locked.order(), locked.schedule(), batchOf(locked.production(), locked.schedule()),
                locked.production().id());
    }

    /**
     * P7c: per order line, the cartons a make-up's production orders may still make - its card says what is missing,
     * not its (old) batch, which was delivered. A carton is made once (owner 22/12: a card may have several orders, one
     * per workshop), counted two ways, whichever leaves less: what its other orders order - a closed one, what it
     * received - less the cartons of the SKU written off as damaged at the make-up's warehouse since it was carried out,
     * as {@code check_production_order_make_up_cartons} counts it; and what is held for the card already with what the
     * others still bring, a carton received and not put away yet included. The first alone would print again for another
     * order's damaged carton, the second for a carton of the card's that went to another order.
     *
     * <p>A carton lost - a count did not find it - is made again like a damaged one once the coordinator confirmed it
     * gone, which they do on a production order of the card for all that was lost by then: it may turn up, and one found
     * meanwhile is not made again.</p>
     *
     * @param excluding the production order being edited or sent; null for none
     */
    private MakeUpShortage makeUpLacking(Order order, ShortfallCard card, UUID excluding) {
        List<ProductionOrder> ofCard = productionOrders.ofSalesOrder(order.id().value()).stream()
                .filter(p -> p.makeUpCardId().filter(card.id()::equals).isPresent()).toList();
        List<ProductionOrder> others = ofCard.stream()
                .filter(p -> !p.id().equals(excluding) && p.status() != ProductionOrderStatus.CANCELLED).toList();
        Map<UUID, Integer> unheld = shippingWarehouses.makeUpShortCartons(order, card);
        Map<UUID, Integer> missing = new LinkedHashMap<>();
        Map<UUID, String> skuOf = new HashMap<>();
        card.lines().forEach(line -> {
            missing.merge(line.orderLineId(), line.missingCartons(), Integer::sum);
            skuOf.put(line.orderLineId(), line.sku());
        });
        Map<String, Integer> damaged = Map.of();
        Map<String, Integer> lost = Map.of();
        Map<String, Integer> unconfirmed = Map.of();
        if (!others.isEmpty()) {
            Set<String> skus = Set.copyOf(skuOf.values());
            String warehouse = warehouses.find(card.makeUpWarehouseId()).orElseThrow().code();
            damaged = damagedWriteOffs.cartonsSince(skus, warehouse, card.executedAt());
            lost = damagedWriteOffs.lostSince(skus, warehouse, card.executedAt());
            // A cancelled order's confirmation stands: what it said of the cartons is as true without it.
            Instant confirmedAt = ofCard.stream().map(ProductionOrder::lostCartonsConfirmedAt).filter(Objects::nonNull)
                    .max(Comparator.naturalOrder()).orElse(null);
            unconfirmed = confirmedAt == null ? lost : damagedWriteOffs.lostSince(skus, warehouse, confirmedAt);
        }
        Map<String, Integer> inbound = others.isEmpty() ? Map.of()
                : productionCartons.awaitingPutaway(others.stream().map(ProductionOrder::id).toList());
        Map<UUID, Integer> sure = new LinkedHashMap<>();
        Map<UUID, Integer> withLost = new LinkedHashMap<>();
        for (Map.Entry<UUID, Integer> missed : missing.entrySet()) {
            UUID lineId = missed.getKey();
            String sku = skuOf.get(lineId);
            int made = -damaged.getOrDefault(sku, 0) - lost.getOrDefault(sku, 0);
            int coming = inbound.getOrDefault(sku, 0);
            for (ProductionOrder other : others) {
                coming += other.outstandingCartons(lineId);
                made += other.lines().stream().filter(line -> line.orderLineId().equals(lineId))
                        .mapToInt(line -> other.status() == ProductionOrderStatus.CLOSED ? line.receivedCartons()
                                : line.cartons()).sum();
            }
            int unmade = missed.getValue() - made;
            int wanted = unheld.getOrDefault(lineId, 0) - coming;
            withLost.put(lineId, Math.max(0, Math.min(unmade, wanted)));
            sure.put(lineId, Math.max(0, Math.min(unmade - unconfirmed.getOrDefault(sku, 0), wanted)));
        }
        return new MakeUpShortage(sure, withLost);
    }

    /**
     * Per order line, the cartons a make-up lacks: {@code sure} without those lost and not confirmed gone, which the
     * coordinator may make again too by confirming them ({@code withLost}).
     */
    private record MakeUpShortage(Map<UUID, Integer> sure, Map<UUID, Integer> withLost) {
    }

    /**
     * Cartons of {@code sku} were lost at a warehouse: the coordinator is told of each make-up there that lacks some now
     * and that nothing on its way brings - only they can say the carton will not turn up and is made again.
     */
    public void announceMakeUpsShort(String sku, String warehouseCode) {
        for (UUID orderId : shortfallCards.ordersWantingMakeUpHeld(List.of(sku))) {
            Order order = orders.findById(new OrderId(orderId)).orElseThrow();
            for (ShortfallCard card : shortfallCards.makeUpsOf(orderId)) {
                if (!awaitsCartons(card) || warehouses.find(card.makeUpWarehouseId())
                        .filter(warehouse -> warehouse.code().equals(warehouseCode)).isEmpty()) {
                    continue;
                }
                Map<UUID, Integer> lacking = makeUpLacking(order, card, null).withLost();
                if (card.lines().stream().anyMatch(line -> line.sku().equals(sku)
                        && lacking.getOrDefault(line.orderLineId(), 0) > 0)) {
                    events.publishEvent(new ShortfallMakeUpAwaited(Identifiers.newId(), orderId,
                            order.orderNumber().value(), card.id(), card.code(), card.makeUpWarehouseId(), List.of(sku),
                            clock.instant()));
                }
            }
        }
    }

    /**
     * P7c (owner 12/12/2026; 17 §4.13 step 54a, §4.16 step 74): a make-up delivery carried out that its warehouse cannot
     * hold in full gets a DRAFT production order of the kind MAKE_UP for the cartons it still lacks - for the card's
     * batch, received at the order's shipping warehouse, no write-off needed - while the warehouse has one workshop in
     * use, for the lines it prints. Which workshop prints what is otherwise the coordinator's to say ({@link
     * #drawUpMakeUp(UUID, WorkshopChoice, String, UUID)}), so they are told ({@link ShortfallMakeUpAwaited}). Idempotent: a card
     * with a production order not cancelled gets no other. The goods it brings are put away and held for the card first
     * ({@code ShippingWarehouseService.topUpWaiting}). Called after the execution's commit
     * ({@link ShortfallMakeUpProductionListener}), in a transaction of its own: the sales order is locked first, as
     * everywhere.
     *
     * @return the production order drawn up, or the card's own; empty when nothing is short or none was drawn up
     */
    public Optional<ProductionOrder> drawUpMakeUp(UUID cardId) {
        MakeUp makeUp = shortfallCards == null || shippingWarehouses == null ? null : lockMakeUp(cardId);
        if (makeUp == null || !makeUp.card().makeUpAwaitingRelease()) {
            return Optional.empty();
        }
        Order order = makeUp.order();
        Optional<ProductionOrder> live = productionOrders.ofSalesOrder(order.id().value()).stream()
                .filter(p -> p.makeUpCardId().filter(cardId::equals).isPresent())
                .filter(p -> p.status() != ProductionOrderStatus.CANCELLED).findFirst();
        if (live.isPresent()) {
            return live;
        }
        // Held what the warehouse had already, at the execution; the rest is what is short. The order is saved only
        // when something more was held or a production order was drawn up: a save moves the order's version, and this
        // listener runs beside the warehouse's next step on the order (the release, the task) - a needless write
        // answered that step OPTIMISTIC_LOCK.
        boolean heldMore = shippingWarehouses.holdMakeUps(order);
        List<Candidate> candidates = candidatesFor(order, makeUpLacking(order, makeUp.card(), null).sure());
        List<Workshop> active = candidates.isEmpty() ? List.of() : workshops.activeOf(order.shippingWarehouseId());
        Set<String> notPrinted = active.size() != 1 ? null : printCapability.unprintableBy(active, candidates.stream()
                .map(Candidate::printed).toList()).get(active.getFirst().id()).stream()
                .map(WarehousePrintCapability.Unprintable::sku).collect(Collectors.toSet());
        List<Candidate> made = notPrinted == null ? List.of()
                : candidates.stream().filter(c -> !notPrinted.contains(c.sku().sku())).toList();
        if (made.size() < candidates.size()) {
            events.publishEvent(new ShortfallMakeUpAwaited(Identifiers.newId(), order.id().value(),
                    order.orderNumber().value(), cardId, makeUp.card().code(), order.shippingWarehouseId(),
                    candidates.stream().filter(c -> !made.contains(c)).map(c -> c.sku().sku()).distinct().sorted()
                            .toList(), clock.instant()));
        }
        if (made.isEmpty()) {
            if (heldMore) {
                orders.save(order);
            }
            return Optional.empty();
        }
        return Optional.of(saveMakeUp(makeUp, new Chosen(active.getFirst(), made), null, makeUp.card().executedBy()));
    }

    /**
     * The coordinator draws up, by hand, a production order for what shortfall card {@code cardId}'s make-up delivery
     * still lacks (owner 22/12): where several workshops could print it, or the one drawn up before was cancelled,
     * closed short, or brought a carton damaged or lost since - before the make-up's release or after it, until it is
     * handed over, as many times as it takes. As {@link #drawUp} for a batch: {@code choice} names the workshop and the
     * cartons.
     *
     * @param lostCartonsNote why the coordinator is sure the lost cartons made again will not be found; kept only when
     *                        some are ({@link #makeUpLacking})
     * @throws BusinessException {@code NOT_FOUND} for no such card; {@code PRODUCTION_ORDER_NOT_ALLOWED} unless it is a
     *         make-up carried out and not handed over; {@code PRODUCTION_ORDER_NOTHING_SHORT};
     *         {@code MAKE_UP_LOST_CARTONS_NOTE_REQUIRED}; as {@link #drawUp} for the choice
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "production-order", resourceId = "#result?.id()")
    public ProductionOrder drawUpMakeUp(UUID cardId, WorkshopChoice choice, String lostCartonsNote, UUID by) {
        if (shortfallCards.find(cardId).isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "No shortfall card " + cardId);
        }
        MakeUp makeUp = lockMakeUp(cardId);
        if (makeUp == null) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED, ("Shortfall card %s has no make-up "
                    + "delivery waiting for its cartons").formatted(cardId));
        }
        shippingWarehouses.holdMakeUps(makeUp.order());
        MakeUpShortage shortage = makeUpLacking(makeUp.order(), makeUp.card(), null);
        Map<UUID, Integer> lacking = shortage.withLost();
        if (lacking.values().stream().noneMatch(cartons -> cartons > 0)) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT, ("The make-up of shortfall card %s "
                    + "lacks nothing: its stock is held, or on its way").formatted(makeUp.card().code()));
        }
        Chosen chosen = choose(makeUp.order(), lacking, choice);
        List<String> lost = chosen.candidates().stream()
                .filter(c -> c.cartons() > shortage.sure().getOrDefault(c.line().id(), 0))
                .map(c -> "%s (%d)".formatted(c.sku().sku(),
                        c.cartons() - shortage.sure().getOrDefault(c.line().id(), 0))).toList();
        if (!lost.isEmpty() && (lostCartonsNote == null || lostCartonsNote.isBlank())) {
            throw new BusinessException(ErrorCode.MAKE_UP_LOST_CARTONS_NOTE_REQUIRED, ("Cartons counted missing may still "
                    + "be found: %s. Say why they are made again, or ask for fewer").formatted(String.join(", ", lost)));
        }
        return saveMakeUp(makeUp, chosen, lost.isEmpty() ? null : lostCartonsNote, by);
    }

    /** A shortfall card's make-up waiting for its cartons, its order locked. */
    private record MakeUp(Order order, ShortfallCard card) {
    }

    /** The card's make-up, read again under its order's lock; null unless carried out and not handed over or cancelled. */
    private MakeUp lockMakeUp(UUID cardId) {
        ShortfallCard unlocked = shortfallCards.find(cardId).filter(ProductionOrderService::awaitsCartons).orElse(null);
        if (unlocked == null) {
            return null;
        }
        Order order = orders.findByIdForUpdate(new OrderId(unlocked.orderId())).orElseThrow();
        // Read again: a handover or a cancellation that took the lock first leaves nothing to draw up.
        return shortfallCards.find(cardId).filter(ProductionOrderService::awaitsCartons)
                .map(card -> new MakeUp(order, card)).orElse(null);
    }

    private static boolean awaitsCartons(ShortfallCard card) {
        return card.makeUpToCome() && card.executedBy() != null;
    }

    private ProductionOrder saveMakeUp(MakeUp makeUp, Chosen chosen, String lostCartonsNote, UUID by) {
        Order order = makeUp.order();
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, BUSINESS_ZONE);
        ProductionOrder drawn = ProductionOrder.drawUpMakeUp(productionOrders.nextCode(today), order.id().value(),
                makeUp.card().deliveryBatchId(), order.customerId(), order.shippingWarehouseId(),
                chosen.workshop().id(), today, linesOf(order, chosen), makeUp.card().id(), by, now);
        if (lostCartonsNote != null) {
            drawn.confirmLostCartons(lostCartonsNote, now);
        }
        orders.save(order);
        ProductionOrder saved = productionOrders.save(drawn);
        log.info("Order {}: production order {} drawn up for the make-up of shortfall card {}: {} line(s)",
                order.orderNumber(), saved.code(), makeUp.card().code(), saved.lines().size());
        return saved;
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
     * for it to be chosen - a refusal of its own, which tells the coordinator to choose it on the order first.
     */
    private static BusinessException awaitingShippingWarehouse(Order order) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE, ("Order %s has no shipping "
                + "warehouse: choose it and hold its stock first - production makes only what is missing there")
                .formatted(order.orderNumber())).localized("refusal.productionOrder.awaitingShippingWarehouse",
                order.orderNumber().value());
    }

    /** A production order's lines as the print capability check reads them. */
    private static List<WarehousePrintCapability.PrintedLine> printed(ProductionOrder production) {
        return production.lines().stream().map(line -> new WarehousePrintCapability.PrintedLine(line.sku(),
                line.designSnapshotId())).toList();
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
     * What a production order could be drawn up for now: the order, and the cartons each of its lines lacks, by line id.
     *
     * @param sureByLine of {@code cartonsByLine}, those made without a note on lost cartons (a make-up's only)
     */
    public record Lacking(Order order, Map<UUID, Integer> cartonsByLine, Map<UUID, Integer> sureByLine) {
    }

    /**
     * What {@link #drawUp} would find lacking for delivery batch {@code batchSeq}; empty lines when nothing is.
     *
     * @throws BusinessException {@code NOT_FOUND} for no such order of a contract, or no such batch
     */
    @Transactional(readOnly = true)
    public Lacking lackingOf(UUID salesOrderId, int batchSeq) {
        Shortage shortage = shortage(salesOrderId);
        DeliveryBatch batch = shortage == null ? null : shortage.schedule().stream()
                .filter(b -> b.seq() == batchSeq).findFirst().orElse(null);
        if (batch == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "No delivery batch %d of order %s".formatted(batchSeq,
                    salesOrderId));
        }
        Map<UUID, Integer> lacking = shortage.lackingByBatch().getOrDefault(batch.id(), Map.of());
        return new Lacking(shortage.order(), lacking, lacking);
    }

    /**
     * What {@link #drawUpMakeUp(UUID, WorkshopChoice, String, UUID)} would find lacking, no lock taken; empty lines when
     * nothing is, or the card has no make-up waiting for its cartons.
     *
     * @throws BusinessException {@code NOT_FOUND} for no such card
     */
    @Transactional(readOnly = true)
    public Lacking makeUpLackingOf(UUID cardId) {
        ShortfallCard card = shortfallCards.find(cardId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND,
                "No shortfall card " + cardId));
        Order order = orders.findById(new OrderId(card.orderId())).orElseThrow();
        MakeUpShortage shortage = awaitsCartons(card) ? makeUpLacking(order, card, null)
                : new MakeUpShortage(Map.of(), Map.of());
        return new Lacking(order, shortage.withLost(), shortage.sure());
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
