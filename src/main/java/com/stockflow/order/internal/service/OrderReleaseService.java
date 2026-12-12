package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * Releasing an order to a warehouse (SCRUM-423, kltn-docs 17 §4.2): its SKU reservations become allocations on bins
 * of that warehouse and it is READY_TO_FULFILL - from CONFIRMED, or from AWAITING_STOCK once every carton is held at
 * the order's shipping warehouse (4A-6). Since 4B-8 an order with a signed delivery schedule is released one batch at a
 * time (17 §4.5, BR-29): the next batch, held in full, once the one before it was handed over - only that batch's holds
 * are allocated, and a later batch leaves the order PARTIALLY_FULFILLED.
 *
 * <p>A line of the customer's own SKU is stock like any other (team plan QD-16): its goods arrive printed from the
 * producer, are received against a production order and put away, and are held for the order like any stock - so it
 * is released as soon as every carton is held. Only a legacy print line - a blank with a design snapshot, placed before
 * lines named the customer's SKU (4B-2) - is still refused ({@code ORDER_PRINT_GOODS_NOT_RECEIVED}): it names the
 * blank its design goes on, whose printed goods were never received into stock, and releasing it would allocate, pick
 * and ship plain blanks. Such a line is kept as history, read only (QD-16).</p>
 */
@Service
@Transactional
class OrderReleaseService implements OrderReleases {

    private static final Logger log = LoggerFactory.getLogger(OrderReleaseService.class);

    private final OrderRepository repository;
    private final WarehouseDirectory warehouses;
    private final OrderEventPublisher events;
    private final OrderService orders;
    private final Clock clock;
    private final com.stockflow.payment.api.PaymentService paymentService;
    private final OrderStockAllocation allocation;
    private final ShippingWarehouseService shippingWarehouses;
    private final DeliveryBatchService batches;
    private final com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords;
    private final com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures;
    private com.stockflow.order.internal.domain.ReleaseDestinations releaseDestinations;

    OrderReleaseService(OrderRepository repository, WarehouseDirectory warehouses,
                        OrderEventPublisher events, OrderService orders, Clock clock,
                        com.stockflow.payment.api.PaymentService paymentService,
                        OrderStockAllocation allocation,
                        ShippingWarehouseService shippingWarehouses, DeliveryBatchService batches,
                        com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords,
                        com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures) {
        this.deliveryFailures = deliveryFailures;
        this.batches = batches;
        this.batchRecords = batchRecords;
        this.shippingWarehouses = shippingWarehouses;
        this.allocation = allocation;
        this.repository = repository;
        this.warehouses = warehouses;
        this.events = events;
        this.orders = orders;
        this.clock = clock;
        this.paymentService = paymentService;
    }

    /** Declared here, not as an interface default: the class's {@code @Transactional} must cover it (a default
     *  method of the interface would run on the proxy without a transaction). */
    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "order", resourceId = "#orderId")
    public OrderSummary release(UUID orderId, UUID warehouseId, UUID releasedBy) {
        return release(orderId, warehouseId, null, releasedBy);
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "order", resourceId = "#orderId")
    public OrderSummary release(UUID orderId, UUID warehouseId, UUID deliveryBatchId, UUID releasedBy) {
        return release(orderId, warehouseId, deliveryBatchId, null, releasedBy);
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "order", resourceId = "#orderId")
    public OrderSummary release(UUID orderId, UUID warehouseId, UUID deliveryBatchId, boolean toStaging,
                                String stagingLocationCode, UUID releasedBy) {
        return release(orderId, warehouseId, deliveryBatchId, new Destination(toStaging, stagingLocationCode),
                releasedBy);
    }

    /** Where a person releasing chose to send the cartons; {@code toStaging} false: the dispatch area. */
    private record Destination(boolean toStaging, String stagingLocationCode) {
    }

    /**
     * @param chosen where the cartons go, as the release dialog chose it; null - a release the system makes on its own
     *               (a batch held in full after picking began, a redelivery at Sales' decision) - keeps the last choice
     */
    private OrderSummary release(UUID orderId, UUID warehouseId, UUID deliveryBatchId, Destination chosen,
                                 UUID releasedBy) {
        Order order = repository.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        String warehouseCode = warehouses.codeOf(warehouseId).orElseThrow(() ->
                new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No warehouse " + warehouseId));
        // Decided 2026-12-04: where the cartons go, chosen here - the allocation below walks from it, and the task
        // opened afterwards takes it as its default. Under the order's lock; rolled back with a refused release.
        if (chosen != null && releaseDestinations != null) {
            releaseDestinations.record(orderId, chosen.toStaging()
                    ? warehouses.stagingArea(warehouseId, chosen.stagingLocationCode()) : null, releasedBy,
                    clock.instant());
        }
        List<DeliveryFailureCase> cases = deliveryFailures.ofOrder(orderId);
        // Review M2 / S5 / S6 / m3 (owner decision 3): every release - a redelivery alone, one with the next batch, or a
        // batch - passes the same two guards first.
        requireNoRedeliveryInFlight(order, cases);
        requireNoMakeUpInFlight(order);
        // Redelivery spec G1: goods reported back for a reason Sales decide will wait for that decision once received.
        // Since the team decision of 2026-12-02 the DELIVERY_FAILED hold stands from the carrier's report too; this
        // guard still comes first so the refusal names the decision Sales owe, before and after the receipt, rather than
        // the hold - a later batch let go would leave before Sales decided whether the customer still wants the order.
        if (order.returnAwaitingDecision() || caseAwaitsSales(order, cases)) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_DECISION_PENDING, ("Order %s has goods that came back "
                    + "waiting for Sales' decision; nothing more of it is released until then")
                    .formatted(order.orderNumber()));
        }
        // WF-05 fix plan, section 2: goods of a shipment that came back, which Sales decided to deliver again, are
        // released before anything else of the order. A trip of its own goes first (spec A9: the next batch waits for
        // its handover); goods riding with the next batch are released with it - every case riding with it in one step
        // (review C1).
        List<DeliveryFailureCase> awaiting = awaitingRelease(cases);
        java.util.Optional<DeliveryFailureCase> trip = awaiting.stream()
                .filter(c -> c.redelivery() == null || c.ownTrip()).findFirst();
        if (trip.isPresent()) {
            return releaseRedelivery(order, trip.get(), warehouseId, warehouseCode, deliveryBatchId, releasedBy);
        }
        if (!awaiting.isEmpty()) {
            UUID partner = awaiting.getFirst().redelivery().travelsWithBatchId();
            return releaseWithNextBatch(order, awaiting.stream().filter(c -> c.ridesWith(partner)).toList(), partner,
                    warehouseId, warehouseCode, deliveryBatchId, releasedBy);
        }
        // P7c (17 §4.16 step 74): a make-up delivery held in full goes on its own, before the next batch - unless the
        // release names another batch. One not held yet never holds the next batch back (BR-40: a card blocks nothing).
        java.util.Optional<com.stockflow.order.internal.domain.ShortfallCard> makeUp = makeUpReadyAlone(order);
        if (makeUp.isPresent() && (deliveryBatchId == null
                || deliveryBatchId.equals(makeUp.get().deliveryBatchId()))) {
            return releaseMakeUp(order, makeUp.get(), warehouseId, warehouseCode, releasedBy);
        }
        if (order.hasPrintLines()) {
            // QD-16: a legacy line of a blank and a design snapshot only; the customer's own SKU is stock.
            throw new BusinessException(ErrorCode.ORDER_PRINT_GOODS_NOT_RECEIVED, ("Order %s has print lines; their "
                    + "goods are received from the producer before it is released").formatted(order.orderNumber()));
        }

        // WF4-OVERDUE-WARN (owner decision, 2026-11-15): an overdue customer no longer blocks the release - the person
        // releasing is warned when the dialog opens (releaseWarnings) and Sales are told by the daily overdue scan
        // (kltn-docs 15 §4.3 step 11), who may hold the order by hand.
        // 4B-8 (17 §4.5, BR-03, BR-29): an order with a signed delivery schedule is released batch by batch - the next
        // one, held in full at the shipping warehouse, once the batch before it was handed over.
        java.util.Optional<com.stockflow.order.internal.domain.DeliveryBatch> next = order.paidByContract()
                && batches.scheduled(order) ? batches.nextToRelease(order) : java.util.Optional.empty();
        if (order.paidByContract() && batches.scheduled(order)) {
            com.stockflow.order.internal.domain.DeliveryBatch batch = next.orElseThrow(() -> new BusinessException(
                    ErrorCode.DELIVERY_BATCH_ALL_RELEASED, "Every delivery batch of order %s is released already"
                            .formatted(order.orderNumber())));
            if (deliveryBatchId != null && !deliveryBatchId.equals(batch.id())) {
                throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s releases delivery batch %d "
                        + "next").formatted(order.orderNumber(), batch.seq()));
            }
            return releaseBatch(order, batch, warehouseId, warehouseCode, releasedBy);
        }
        if (order.paidByContract()) {
            // 4B-7 (17 §4.2 step 5): an order of a contract without a schedule is released once every carton of every
            // line is held at its shipping warehouse. Order#release checks the warehouse itself.
            shippingWarehouses.requireFullyHeld(order);
        }
        order.release(warehouseId, warehouseCode, releasedBy, clock.instant());
        // F-FUL step 02 (SCRUM-152): the SKU reservations taken at checkout become allocations on pickable bins of
        // this warehouse, FIFO - every line. All or nothing: a warehouse that cannot cover a line refuses the release,
        // and the order stays as it was.
        allocation.allocate(order, warehouseCode);
        repository.save(order);
        events.publishEventsOf(order);
        log.info("Released order {} from {}: {}", order.orderNumber(), warehouseCode, order.status());
        return orders.findById(orderId).orElseThrow();
    }

    /**
     * One delivery batch to the warehouse: its own holds only are allocated, the release is recorded, and payment makes
     * due what the batch waits for ({@code OrderReleased} names it). The first batch moves the order to
     * READY_TO_FULFILL; a later one leaves it PARTIALLY_FULFILLED (17 §4.5: no new order status).
     */
    private OrderSummary releaseBatch(Order order, com.stockflow.order.internal.domain.DeliveryBatch batch,
                                      UUID warehouseId, String warehouseCode, UUID releasedBy) {
        shippingWarehouses.requireBatchHeld(order, batch);
        applyBatchRelease(order, batch, warehouseId, warehouseCode, releasedBy, clock.instant());
        repository.save(order);
        events.publishEventsOf(order);
        log.info("Released delivery batch {} of order {} from {}: {}", batch.seq(), order.orderNumber(), warehouseCode,
                order.status());
        return orders.findById(order.id().value()).orElseThrow();
    }

    /**
     * The goods of a returned shipment to the warehouse again (WF-05 fix plan, section 2; 09 §4.3): every unit of the
     * case held there - what just became available is held first - its holds allocated on bins, the case released. The
     * order stays PARTIALLY_FULFILLED (17 §4.5: no new status); fulfillment opens a pick task for the redelivery, the
     * cartons are checked and labelled again, and the handover closes the case. No credit gate: these goods were
     * released once already, and nothing new is given on credit by delivering them.
     *
     * @throws BusinessException {@code CONFLICT} for another warehouse than the goods came back to;
     *         {@code DELIVERY_BATCH_NOT_NEXT} when another batch is named; {@code ORDER_INVALID_TRANSITION} while the
     *         order is on hold; {@code ORDER_STOCK_NOT_HELD} while goods are in quarantine or written off
     */
    private OrderSummary releaseRedelivery(Order order, com.stockflow.order.internal.domain.DeliveryFailureCase failure,
                                           UUID warehouseId, String warehouseCode, UUID deliveryBatchId,
                                           UUID releasedBy) {
        if (deliveryBatchId != null && !deliveryBatchId.equals(failure.deliveryBatchId())) {
            throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s releases the goods of return "
                    + "receipt %s next, to be delivered again").formatted(order.orderNumber(), failure.receiptNumber()));
        }
        // Review M1 / m3 (owner decision 2): a trip of its own is never loaded with a batch on its way out - it is
        // released once that batch is handed over in full. A case decided before PR 2 keeps the rule it had.
        if (failure.ownTrip()) {
            batches.onItsWayOut(order).ifPresent(batch -> {
                throw new BusinessException(ErrorCode.DELIVERY_FAILURE_BATCH_IN_FLIGHT, ("Order %s: delivery batch %d is "
                        + "on its way out; the goods of return receipt %s go on a trip of their own once it is handed "
                        + "over").formatted(order.orderNumber(), batch.seq(), failure.receiptNumber()));
            });
        }
        applyRedeliveryRelease(order, failure, warehouseId, warehouseCode, releasedBy, clock.instant());
        repository.save(order);
        events.publishEventsOf(order);
        log.info("Released the goods of return receipt {} of order {} from {} to be delivered again",
                failure.receiptNumber(), order.orderNumber(), warehouseCode);
        return orders.findById(order.id().value()).orElseThrow();
    }

    /**
     * Redelivery spec R2b (17 §4.15 step 64, D58 (3)(b)): goods that came back ride with the order's next batch - one
     * step releases both, or neither. The next batch must be held in full first ({@code ORDER_STOCK_NOT_HELD} names
     * it): the returned goods wait for their partner rather than leave alone, which would be a trip of their own. Each
     * stays booked to its own batch - the redelivery's pick and shipment to the case's batch, the next batch's to its
     * own - and the load must carry both: while the redelivery is released the batch in flight wants the returned
     * units and the next batch's together ({@code DeliveryBatchService.inFlight}, {@code Order.unitsDueTogether}), so
     * a handover or a load plan with one of them alone is a partial shipment, which Sales decide on the order.
     *
     * <p>Only the next batch's release is an {@code OrderReleased}: payment makes its own BEFORE_DELIVERY due; the
     * returned goods' batch was released once and its installments reached then ({@code Installment.reach} never
     * twice).</p>
     *
     * @throws BusinessException as {@link #releaseRedelivery} and {@link #releaseBatch}; {@code DELIVERY_BATCH_NOT_NEXT}
     *         when the batch to release next is no longer the one decided (the schedule moved) or another is named
     */
    private OrderSummary releaseWithNextBatch(Order order, List<DeliveryFailureCase> riders, UUID partnerId,
                                              UUID warehouseId, String warehouseCode, UUID deliveryBatchId,
                                              UUID releasedBy) {
        String receipts = riders.stream().map(DeliveryFailureCase::receiptNumber)
                .collect(java.util.stream.Collectors.joining(", "));
        if (deliveryBatchId != null && !deliveryBatchId.equals(partnerId)
                && riders.stream().noneMatch(c -> deliveryBatchId.equals(c.deliveryBatchId()))) {
            throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s releases the goods of return "
                    + "receipt(s) %s next, with the batch they ride with").formatted(order.orderNumber(), receipts));
        }
        com.stockflow.order.internal.domain.DeliveryBatch partner = batches.nextToRelease(order)
                .filter(next -> next.id().equals(partnerId))
                .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s: the goods of "
                        + "return receipt(s) %s ride with a batch that is no longer the next to release; Sales withdraw "
                        + "the decision and decide again").formatted(order.orderNumber(), receipts)));
        shippingWarehouses.requireBatchHeld(order, partner);
        // The batch first, then the goods riding with it, at one moment: check_delivery_failure_case wants a case
        // riding with a batch released in the same step as it (owner decision 1).
        java.time.Instant now = clock.instant();
        applyBatchRelease(order, partner, warehouseId, warehouseCode, releasedBy, now);
        for (DeliveryFailureCase failure : riders) {
            applyRedeliveryRelease(order, failure, warehouseId, warehouseCode, releasedBy, now);
        }
        repository.save(order);
        events.publishEventsOf(order);
        log.info("Released the goods of return receipt(s) {} of order {} from {} with delivery batch {}", receipts,
                order.orderNumber(), warehouseCode, partner.seq());
        return orders.findById(order.id().value()).orElseThrow();
    }

    /**
     * Review M2 / S6 / m3 / M4 (owner decision 3): goods delivered again and released are not handed over yet - on a
     * trip of their own (the next batch, and a second trip of its own, wait for its handover: the fee charged is for a
     * separate trip, ux_delivery_failure_case_own_trip_in_flight says it again), or riding with a batch (the batch after
     * waits for both to leave on one vehicle). A case decided before PR 2 (no mode) keeps the rule it had (review m1).
     * Since P7a a GT case stays REDELIVERY, released, until the new shipment's result (GT-30), so this holds the next
     * batch until that result - as 17 BR-42 / §5.5 say: the batch's "Giao thất bại - chờ xử lý" flag stands until every
     * failure case of it is closed (redelivered or terminated), later batches wait meanwhile, and only the batch a case
     * decided to ride with is released with it (P7c checked against the docs; kept).
     */
    private static void requireNoRedeliveryInFlight(Order order, List<DeliveryFailureCase> cases) {
        cases.stream().filter(DeliveryFailureCase::released).filter(c -> c.redelivery() != null).findFirst()
                .ifPresent(inFlight -> {
                    throw new BusinessException(ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT, ("Order %s: the goods "
                            + "of return receipt %s are being delivered again%s; nothing more of the order is released "
                            + "until their delivery result closes the case (BR-42)").formatted(order.orderNumber(),
                            inFlight.receiptNumber(),
                            inFlight.ownTrip() ? " on a trip of their own" : " with the next batch"));
                });
    }

    /**
     * Round 4 R4-3: a case OPEN with its goods back and owed - after a missed ride the order is not on hold (that would
     * have stopped the batch's other vehicles), so the release asks the case itself. Round 5 m5-6: this asks every
     * OPEN received case, so lifting an order's DELIVERY_FAILED hold by hand no longer lets a release through while
     * such a case waits - on purpose: the goods it owes are Sales' to decide (deliver again or terminate), and a batch
     * released past them would ship as if they were not owed. The hold is not the gate; the case is.
     */
    private static boolean caseAwaitsSales(Order order, List<DeliveryFailureCase> cases) {
        // P7a (17 §4.15, BR-42): a GT case not decided - OPEN, or waiting for the customer - holds every later batch
        // back, before or after its goods are back; the derived "Giao thất bại - chờ xử lý" flag of the batch.
        if (cases.stream().anyMatch(DeliveryFailureCase::undecided)) {
            return true;
        }
        return !order.heldForDeliveryFailure() && cases.stream()
                .anyMatch(c -> c.status() == DeliveryFailureCase.Status.OPEN && !c.awaitingReceipt()
                && order.shipments().stream().anyMatch(s -> s.id().equals(c.failedShipmentId()))
                && order.owesUnitsOf(c.failedShipmentId()));
    }

    /** The cases decided to be delivered again and not released, in the order they were decided. */
    private static List<DeliveryFailureCase> awaitingRelease(List<DeliveryFailureCase> cases) {
        return cases.stream().filter(DeliveryFailureCase::awaitingRelease)
                .sorted(java.util.Comparator.comparing(DeliveryFailureCase::decidedAt,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()))).toList();
    }

    /** One delivery batch's release on the locked order, not saved: its holds allocated, the release recorded. */
    private void applyBatchRelease(Order order, com.stockflow.order.internal.domain.DeliveryBatch batch,
                                   UUID warehouseId, String warehouseCode, UUID releasedBy, java.time.Instant now) {
        if (batch.seq() == 1 || order.releasedAt() == null) {
            order.release(warehouseId, warehouseCode, releasedBy, now, batch.id(), DeliveryBatchService.linesOf(batch));
        } else {
            order.releaseLaterBatch(warehouseId, warehouseCode, batch.id(), now);
        }
        allocation.allocate(order, warehouseCode, shippingWarehouses.heldFor(order, batch));
        batchRecords.recordRelease(order.id().value(), new com.stockflow.order.internal.domain.DeliveryBatchRecords
                .Release(batch.id(), batch.seq(), warehouseId, now, releasedBy));
        // P7c (17 §4.16 step 74, GT-12): the make-ups riding with this batch go in the same release when their stock is
        // held in full; one that is not goes on its own as soon as it is (the batch is never held back for it).
        for (com.stockflow.order.internal.domain.ShortfallCard card : ridersHeld(order, batch.id())) {
            applyMakeUpRelease(order, card, warehouseId, warehouseCode, releasedBy, now);
        }
    }

    // ---- P7c: make-up deliveries ---------------------------------------------------------------------------------

    /** The order's make-ups carried out and not released, oldest first. */
    private List<com.stockflow.order.internal.domain.ShortfallCard> makeUpsAwaiting(Order order) {
        return shortfallCards == null ? List.of() : shortfallCards.makeUpsOf(order.id().value()).stream()
                .filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpAwaitingRelease).toList();
    }

    /**
     * The make-up released now on its own, if any: one on its own, or riding with a batch released meanwhile without
     * it - its stock held in full, the order PARTIALLY_FULFILLED (it owes the cartons), and no batch on its way out (a
     * trip of its own never shares the load of a batch leaving, as a failure case's own trip - D58 review M1).
     */
    private java.util.Optional<com.stockflow.order.internal.domain.ShortfallCard> makeUpReadyAlone(Order order) {
        List<com.stockflow.order.internal.domain.ShortfallCard> awaiting = makeUpsAwaiting(order);
        if (awaiting.isEmpty() || order.status() != com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED
                || batches.onItsWayOut(order).isPresent()) {
            return java.util.Optional.empty();
        }
        java.util.Set<UUID> released = new java.util.HashSet<>();
        batchRecords.releasesOf(order.id().value()).forEach(r -> released.add(r.batchId()));
        return awaiting.stream()
                .filter(c -> c.makeUpTravelsWithBatchId() == null || released.contains(c.makeUpTravelsWithBatchId()))
                .filter(c -> shippingWarehouses.makeUpShortOf(order, c).isEmpty()).findFirst();
    }

    /** The make-ups riding with {@code batchId} whose stock is held in full. */
    private List<com.stockflow.order.internal.domain.ShortfallCard> ridersHeld(Order order, UUID batchId) {
        return makeUpsAwaiting(order).stream().filter(c -> c.makeUpRidesWith(batchId))
                .filter(c -> shippingWarehouses.makeUpShortOf(order, c).isEmpty()).toList();
    }

    /**
     * A make-up delivery on its own (17 §4.16 step 74, GT-20): released as soon as its stock is held, from the warehouse
     * the old batch shipped from. The order stays PARTIALLY_FULFILLED; fulfillment opens a pick of the old batch for it
     * ({@code redeliveryToPick}), the cartons are checked, planned and handed over as any.
     */
    private OrderSummary releaseMakeUp(Order order, com.stockflow.order.internal.domain.ShortfallCard card,
                                       UUID warehouseId, String warehouseCode, UUID releasedBy) {
        applyMakeUpRelease(order, card, warehouseId, warehouseCode, releasedBy, clock.instant());
        repository.save(order);
        events.publishEventsOf(order);
        log.info("Released the make-up delivery of shortfall card {} of order {} from {}", card.code(),
                order.orderNumber(), warehouseCode);
        return orders.findById(order.id().value()).orElseThrow();
    }

    /** A make-up's release on the locked order, not saved: its holds allocated, the card released. */
    private void applyMakeUpRelease(Order order, com.stockflow.order.internal.domain.ShortfallCard card,
                                    UUID warehouseId, String warehouseCode, UUID releasedBy, java.time.Instant now) {
        if (!card.makeUpWarehouseId().equals(warehouseId)) {
            throw new BusinessException(ErrorCode.CONFLICT, ("The make-up of shortfall card %s ships from the warehouse "
                    + "its batch left from; order %s releases it there").formatted(card.code(), order.orderNumber()));
        }
        allocation.allocate(order, warehouseCode, shippingWarehouses.heldForMakeUp(order, card));
        card.releaseMakeUp(releasedBy, now);
        shortfallCards.save(card);
    }

    /**
     * P7c: a make-up released and not handed over goes first - nothing more of the order is released meanwhile, as for
     * goods delivered again (review M2).
     */
    private void requireNoMakeUpInFlight(Order order) {
        if (shortfallCards == null) {
            return;
        }
        shortfallCards.makeUpsOf(order.id().value()).stream()
                .filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpReleased).findFirst()
                .ifPresent(card -> {
                    throw new BusinessException(ErrorCode.SHORTFALL_MAKE_UP_IN_FLIGHT, ("Order %s: the make-up "
                            + "delivery of shortfall card %s is released and not handed over yet; nothing more of the "
                            + "order is released until it is").formatted(order.orderNumber(), card.code()));
                });
    }

    private boolean makeUpInFlight(Order order) {
        return shortfallCards != null && shortfallCards.makeUpsOf(order.id().value()).stream()
                .anyMatch(com.stockflow.order.internal.domain.ShortfallCard::makeUpReleased);
    }

    /** A redelivery's release on the locked order, not saved: see {@link #releaseRedelivery}. */
    private void applyRedeliveryRelease(Order order, DeliveryFailureCase failure, UUID warehouseId,
                                        String warehouseCode, UUID releasedBy, java.time.Instant now) {
        if (!failure.warehouseId().equals(warehouseId)) {
            throw new BusinessException(ErrorCode.CONFLICT, ("The goods of return receipt %s came back to another "
                    + "warehouse; order %s delivers them again from there").formatted(failure.receiptNumber(),
                    order.orderNumber()));
        }
        if (order.status() != com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED) {
            throw new BusinessException(ErrorCode.ORDER_INVALID_TRANSITION, ("Order %s is %s: goods that came back are "
                    + "released to be delivered again once every delivery failure of the order is decided")
                    .formatted(order.orderNumber(), order.status()));
        }
        // WF-05 redelivery (2026-12-03): a trip of its own whose cartons all still wait in the dispatch area skips
        // picking - read before they are held, as a held carton no longer counts as waiting there.
        boolean straightToCheck = failure.ownTrip() && shippingWarehouses.allReturnedAtDispatch(order, failure);
        // WF-05 redelivery (2026-12-02): its own cartons waiting in the dispatch area first - held and allocated here,
        // in one transaction - then what is still missing from the bins.
        shippingWarehouses.holdOwnReturnsForRelease(order, failure);
        shippingWarehouses.holdReturnedGoods(order);
        allocation.allocate(order, warehouseCode, shippingWarehouses.heldForRedelivery(order, failure));
        failure.release(releasedBy, now);
        deliveryFailures.save(failure);
        if (straightToCheck) {
            // Fulfillment opens the task with every carton taken where it waits: the order is at the carton check.
            deliveryFailures.releasedStraightToCheck(failure.id());
            events.publish(new com.stockflow.contracts.RedeliveryReadyForCheck(
                    com.stockflow.common.id.Identifiers.newId(), order.id().value(), order.orderNumber().value(),
                    failure.id(), warehouseId, releasedBy, now));
        }
    }

    /**
     * WF-05 redelivery (team decision 2026-12-03): what Sales' decision to deliver {@code caseId} again on a trip of its
     * own releases at once - the warehouse and the deciding user - when the release would pass now and every carton
     * still waits in the dispatch area (straight to the carton check). Empty otherwise: the warehouse manager releases
     * it as before. Reads only.
     */
    @Transactional(readOnly = true)
    public java.util.Optional<AtDecision> releasableAtDecision(UUID orderId, UUID caseId) {
        Order order = repository.findById(new OrderId(orderId)).orElse(null);
        DeliveryFailureCase failure = deliveryFailures.find(caseId).orElse(null);
        if (order == null || failure == null || !failure.orderId().equals(orderId) || !failure.awaitingRelease()
                || !failure.ownTrip() || failure.decidedBy() == null) {
            return java.util.Optional.empty();
        }
        OrderReleases.ReleasePlan plan = plan(order);
        ReleaseReadiness readiness = readinessOf(order);
        if (!readiness.releasable() || !OrderReleases.ReleasePlan.REDELIVERY.equals(plan.kind())
                || !plan.redeliveryCaseIds().contains(caseId)
                || !shippingWarehouses.allReturnedAtDispatch(order, failure)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new AtDecision(failure.warehouseId(), failure.decidedBy()));
    }

    /** {@link #releasableAtDecision}: where the goods leave from and who decided. */
    public record AtDecision(UUID warehouseId, UUID decidedBy) {
    }

    @Override
    @Transactional(readOnly = true)
    public ReleaseWarnings releaseWarnings(UUID orderId) {
        Order order = repository.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        // 15 §4.3 step 9, 11: the customer has an installment past its due day and still owing - read the way the credit
        // check reads it, never a second definition of overdue.
        CreditWarning credit = paymentService.creditPosition(order.customerId()).hasOverdue()
                ? new CreditWarning(CreditWarning.OVERDUE) : null;
        return new ReleaseWarnings(credit, plan(order));
    }

    @Override
    @Transactional(readOnly = true)
    public ReleaseReadiness readiness(UUID orderId) {
        Order order = repository.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        return readinessOf(order);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, ReleaseReadiness> readinessOfCandidates(java.util.Collection<UUID> warehouseIds,
                                                                       int candidates) {
        java.util.Map<UUID, ReleaseReadiness> found = new java.util.LinkedHashMap<>();
        for (UUID id : repository.releaseCandidates(warehouseIds, candidates)) {
            repository.findById(new OrderId(id)).ifPresent(order -> found.put(id, readinessOf(order)));
        }
        return found;
    }

    /**
     * The checks {@link #release} makes, in its order, answered rather than thrown: the order's status, its shipping
     * warehouse, what the release would let go and what would refuse it ({@link #plan}), a legacy print line, and
     * whether the batch (or the whole order, without a schedule) is held in full - counted as the order's coverage
     * screen counts it, so the page and the button never disagree. Reads only; nothing a proxy could mark for rollback
     * is thrown here (the coverage is asked of an order of a signed contract only).
     */
    ReleaseReadiness readinessOf(Order order) {
        com.stockflow.order.api.OrderStatus status = order.status();
        switch (status) {
            case DRAFT, PENDING_CONTRACT, PENDING_PAYMENT -> {
                return ReleaseReadiness.blocked(ReleaseReadiness.NOT_CONFIRMED);
            }
            case ON_HOLD -> {
                // WF-05 redelivery (team decision 2026-12-02): a failed delivery holds the order at once. The release
                // refuses with its first two guards before the hold (redelivery in flight, decision pending), so this
                // answers them first too - the page and the button never disagree.
                String guard = plan(order).blockedBy();
                return ReleaseReadiness.blocked(ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT.name().equals(guard)
                        || ErrorCode.DELIVERY_FAILURE_DECISION_PENDING.name().equals(guard)
                        ? guard : ReleaseReadiness.ON_HOLD);
            }
            case CONFIRMED, AWAITING_STOCK, READY_TO_FULFILL, PICKING, PACKED, PARTIALLY_FULFILLED -> {
                // the release's own routing decides below
            }
            default -> {
                return ReleaseReadiness.blocked(ReleaseReadiness.STATUS_NOT_RELEASABLE);
            }
        }
        if (order.paidByContract() && order.shippingWarehouseId() == null) {
            return ReleaseReadiness.blocked(ReleaseReadiness.NO_SHIPPING_WAREHOUSE);
        }
        OrderReleases.ReleasePlan plan = plan(order);
        java.util.function.Function<String, ReleaseReadiness> refused = reason -> new ReleaseReadiness(false, reason,
                plan.kind(), plan.deliveryBatchId(), plan.batchSeq(), null, null, plan.warehouseId());
        if (plan.blockedBy() != null) {
            return refused.apply(plan.blockedBy());
        }
        boolean redelivery = OrderReleases.ReleasePlan.REDELIVERY.equals(plan.kind())
                || OrderReleases.ReleasePlan.REDELIVERY_WITH_NEXT_BATCH.equals(plan.kind())
                || OrderReleases.ReleasePlan.MAKE_UP.equals(plan.kind());
        if (!redelivery && order.hasPrintLines()) {
            return refused.apply(ErrorCode.ORDER_PRINT_GOODS_NOT_RECEIVED.name());
        }
        if (OrderReleases.ReleasePlan.ORDER.equals(plan.kind()) && order.releasedAt() != null) {
            // An order without a schedule goes to the warehouse once, whole: nothing is left to release.
            return refused.apply(ErrorCode.DELIVERY_BATCH_ALL_RELEASED.name());
        }
        if (!statusAllows(order, plan)) {
            return refused.apply(ErrorCode.ORDER_INVALID_TRANSITION.name());
        }
        if (OrderReleases.ReleasePlan.REDELIVERY.equals(plan.kind()) || OrderReleases.ReleasePlan.MAKE_UP.equals(plan.kind())
                || !order.paidByContract()) {
            // A redelivery holds its returned goods as it is released; an order placed before contracts reserved its
            // stock when it was placed.
            return new ReleaseReadiness(true, null, plan.kind(), plan.deliveryBatchId(), plan.batchSeq(), null, null,
                    plan.warehouseId());
        }
        ShippingWarehouseService.Coverage coverage = shippingWarehouses.coverage(order.id().value());
        int needed;
        int held;
        boolean full;
        if (plan.batchSeq() != null) {
            ShippingWarehouseService.BatchCoverage batch = coverage.batches().stream()
                    .filter(b -> b.seq() == plan.batchSeq()).findFirst().orElse(null);
            needed = batch == null ? 0 : batch.lines().stream()
                    .mapToInt(ShippingWarehouseService.LineCoverage::cartons).sum();
            held = batch == null ? 0 : batch.lines().stream()
                    .mapToInt(l -> Math.min(l.cartons(), l.heldCartons())).sum();
            full = batch != null && batch.fullyHeld();
        } else {
            needed = coverage.lines().stream().mapToInt(ShippingWarehouseService.LineCoverage::cartons).sum();
            held = coverage.lines().stream().mapToInt(l -> Math.min(l.cartons(), l.heldCartons())).sum();
            full = coverage.fullyHeld();
        }
        return new ReleaseReadiness(full, full ? null : ErrorCode.ORDER_STOCK_NOT_HELD.name(), plan.kind(),
                plan.deliveryBatchId(), plan.batchSeq(), needed, held, plan.warehouseId());
    }

    /**
     * The status the release asks for, by what it lets go ({@code Order.release}, {@code Order.releaseLaterBatch},
     * {@link #applyRedeliveryRelease}): a first release from CONFIRMED - AWAITING_STOCK for an order of a contract, or
     * PARTIALLY_FULFILLED for one picked before its release - a later batch or goods delivered again from
     * PARTIALLY_FULFILLED.
     */
    private static boolean statusAllows(Order order, OrderReleases.ReleasePlan plan) {
        com.stockflow.order.api.OrderStatus status = order.status();
        if (!OrderReleases.ReleasePlan.BATCH.equals(plan.kind()) && !OrderReleases.ReleasePlan.ORDER.equals(plan.kind())) {
            return status == com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED;
        }
        boolean first = order.releasedAt() == null || (plan.batchSeq() != null && plan.batchSeq() == 1);
        if (!first) {
            return status == com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED;
        }
        return status == com.stockflow.order.api.OrderStatus.CONFIRMED
                || (status == com.stockflow.order.api.OrderStatus.AWAITING_STOCK && order.paidByContract())
                || (status == com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED && order.prePicked()
                && order.paidByContract());
    }

    /**
     * Review A2: what {@link #release} would release now, and what would refuse it - the same routing, read without
     * throwing (a refusal thrown through the batch service's proxy would mark this read-only transaction for rollback).
     */
    private OrderReleases.ReleasePlan plan(Order order) {
        List<DeliveryFailureCase> cases = deliveryFailures.ofOrder(order.id().value());
        String blocked = cases.stream().anyMatch(c -> c.released() && c.redelivery() != null)
                ? ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT.name()
                : makeUpInFlight(order) ? ErrorCode.SHORTFALL_MAKE_UP_IN_FLIGHT.name()
                : order.returnAwaitingDecision() || caseAwaitsSales(order, cases)
                        ? ErrorCode.DELIVERY_FAILURE_DECISION_PENDING.name() : null;
        List<DeliveryFailureCase> awaiting = awaitingRelease(cases);
        java.util.Optional<DeliveryFailureCase> trip = awaiting.stream()
                .filter(c -> c.redelivery() == null || c.ownTrip()).findFirst();
        if (trip.isPresent()) {
            DeliveryFailureCase failure = trip.get();
            if (blocked == null && failure.ownTrip() && batches.onItsWayOut(order).isPresent()) {
                blocked = ErrorCode.DELIVERY_FAILURE_BATCH_IN_FLIGHT.name();
            }
            var own = batches.batch(order, failure.deliveryBatchId());
            return new OrderReleases.ReleasePlan(OrderReleases.ReleasePlan.REDELIVERY, failure.deliveryBatchId(),
                    own.map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null),
                    List.of(failure.id()), List.of(failure.receiptNumber()), blocked, failure.warehouseId());
        }
        if (!awaiting.isEmpty()) {
            UUID partnerId = awaiting.getFirst().redelivery().travelsWithBatchId();
            List<DeliveryFailureCase> riders = awaiting.stream().filter(c -> c.ridesWith(partnerId)).toList();
            var partner = batches.batch(order, partnerId);
            Integer seq = partner.map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null);
            if (blocked == null && (seq == null || batches.releasableNow(order).orElse(-1) != seq)) {
                blocked = ErrorCode.DELIVERY_BATCH_NOT_NEXT.name();
            }
            return new OrderReleases.ReleasePlan(OrderReleases.ReleasePlan.REDELIVERY_WITH_NEXT_BATCH, partnerId, seq,
                    riders.stream().map(DeliveryFailureCase::id).toList(),
                    riders.stream().map(DeliveryFailureCase::receiptNumber).toList(), blocked,
                    awaiting.getFirst().warehouseId())
                    .withMakeUps(ridersHeld(order, partnerId).stream()
                            .map(com.stockflow.order.internal.domain.ShortfallCard::id).toList());
        }
        java.util.Optional<com.stockflow.order.internal.domain.ShortfallCard> makeUp = makeUpReadyAlone(order);
        if (makeUp.isPresent()) {
            var own = batches.batch(order, makeUp.get().deliveryBatchId());
            return new OrderReleases.ReleasePlan(OrderReleases.ReleasePlan.MAKE_UP, makeUp.get().deliveryBatchId(),
                    own.map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null), List.of(), List.of(),
                    blocked, makeUp.get().makeUpWarehouseId(), List.of(makeUp.get().id()));
        }
        if (order.paidByContract() && batches.scheduled(order)) {
            var next = batches.nextUnreleased(order);
            if (blocked == null) {
                blocked = next.isEmpty() ? ErrorCode.DELIVERY_BATCH_ALL_RELEASED.name()
                        : batches.releasableNow(order).isEmpty() ? ErrorCode.DELIVERY_BATCH_NOT_NEXT.name() : null;
            }
            return new OrderReleases.ReleasePlan(OrderReleases.ReleasePlan.BATCH,
                    next.map(com.stockflow.order.internal.domain.DeliveryBatch::id).orElse(null),
                    next.map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null), List.of(), List.of(),
                    blocked, order.shippingWarehouseId(), next.map(batch -> ridersHeld(order, batch.id()).stream()
                            .map(com.stockflow.order.internal.domain.ShortfallCard::id).toList()).orElse(List.of()));
        }
        return new OrderReleases.ReleasePlan(OrderReleases.ReleasePlan.ORDER, null, null, List.of(), List.of(), blocked,
                order.shippingWarehouseId());
    }

    private com.stockflow.order.internal.domain.ShortfallCards shortfallCards;

    /** Injected by setter (P7c): the constructor is the one the module's tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void shortfallCards(com.stockflow.order.internal.domain.ShortfallCards shortfallCards) {
        this.shortfallCards = shortfallCards;
    }

    /** Injected by setter: the constructor is the one the module's tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void releaseDestinations(com.stockflow.order.internal.domain.ReleaseDestinations releaseDestinations) {
        this.releaseDestinations = releaseDestinations;
    }
}
