package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.RecordRetention;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.order.api.ConsentMessages;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.BatchInFlight;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.WindowChangeReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The delivery schedule of an order as it is worked (4B-8; kltn-docs 17 §4.5, §5.5, BR-28, BR-29): the signed
 * contract's batches with the window in force, what each has been released, handed over and delivered, and the state
 * worked out from those facts - never set by hand (§5.5). Sales moves a window here (BR-28); the release
 * ({@link OrderReleaseService}) and the handover ({@code OrderServiceImpl}) ask it which batch is next and which is on
 * its way.
 *
 * <p>The signed contract stays as it was signed (14 BR-14): a moved window is a row of
 * {@code ordering.delivery_batch_window_change}, and the latest one of a batch is its window in force.</p>
 */
@Service
@Transactional
public class DeliveryBatchService {

    private static final Logger log = LoggerFactory.getLogger(DeliveryBatchService.class);

    /** How many of the customer's latest messages the picker offers as consent. */
    static final int CONSENT_MESSAGES_LIMIT = 50;

    /** §5.5: the state of a batch, worked out. */
    public enum BatchState { AWAITING_STOCK, READY, IN_DELIVERY, DELIVERED, CLOSED }

    /** A line of a batch: its cartons, and how many are held for it (picked ones counted). */
    public record BatchLine(UUID orderLineId, String sku, int cartons, int heldCartons) {
    }

    /**
     * One window move (BR-28), as the history shows it. {@code changedByName} is who moved it, by name (17 §5.2: the
     * history names the person - the staff's view; the customer's carries none).
     */
    public record WindowChangeView(UUID id, LocalDate oldStart, LocalDate oldEnd, LocalDate newStart, LocalDate newEnd,
                                   WindowChangeReason reason, String note, String evidenceFileName,
                                   UUID evidenceMessageId, EvidenceMessage evidenceMessage, UUID changedBy,
                                   String changedByName, Instant changedAt) {
    }

    /**
     * The chat message a window move cites as the customer's consent, as it reads now (17 BR-28): so the history shows
     * what the customer said and when, not an id. {@code text} is null for files without a caption and for a message
     * taken back since ({@code deleted}: its text and files are no longer shown to anyone).
     */
    public record EvidenceMessage(String kind, String text, Instant sentAt, boolean deleted) {
    }

    /**
     * A message of the customer Sales may cite as consent for a window move (17 BR-28), newest first.
     *
     * @param kind    {@code TEXT} or {@code ATTACHMENT}
     * @param text    null for files without a caption
     * @param subject the subject of the conversation it is in, when it has one
     */
    public record ConsentMessageView(UUID messageId, String kind, String text, String subject, Instant sentAt) {
    }

    /**
     * A batch of the schedule.
     *
     * @param contractWindowStart the window the contract was signed with; {@code windowStart} is the one in force
     * @param late                DELIVERY_LATE (§4.12): its window ended and not every unit of it was handed over
     * @param deliveredAt         when it was delivered in full ({@link #deliveredBatches}): the moment an installment
     *                            after delivery tied to it counts from; null while it is not (HOP-DONG-API-2 §C6 BS1)
     * @param payment             what still holds its handover back (BS1); the back office's schedule only, null on
     *                            every other reading and for an order not paid by contract
     */
    public record BatchView(UUID batchId, int seq, LocalDate contractWindowStart, LocalDate contractWindowEnd,
                            LocalDate windowStart, LocalDate windowEnd, BatchState state, boolean late,
                            Instant releasedAt, List<BatchLine> lines, List<WindowChangeView> windowChanges,
                            Instant deliveredAt, BatchPayment payment) {
    }

    /**
     * HOP-DONG-API-2 §C6 BS1: what must be paid before a batch's goods leave (15 BR-08), as the handover checks it.
     *
     * @param dueBeforeHandover exactly {@code PaymentService.dueBeforeHandover} of the batch
     * @param blocksHandover    {@code dueBeforeHandover} above zero while the batch still has goods to hand over (not
     *                          DELIVERED nor CLOSED)
     * @param installments      the unpaid installments on signing, and before delivery of this batch or of none; null
     *                          for a caller who may not read installments (BE-2 review S2-4)
     * @param handoverGranted   a live handover grant lifts the batch's own installments before delivery:
     *                          {@code dueBeforeHandover} leaves them out while {@code installments} still lists them;
     *                          one on signing or one tied to no batch still blocks
     * @param handoverGrantId   that grant; null when none
     * @param handoverGrantable everything holding the batch back is its own money before delivery, so a grant would let
     *                          it leave - the only case to offer "Cho giao trước"; false once nothing holds it back
     */
    public record BatchPayment(java.math.BigDecimal dueBeforeHandover, String currency, boolean blocksHandover,
                               List<com.stockflow.payment.api.HandoverBlocks.BlockingInstallment> installments,
                               boolean handoverGranted, UUID handoverGrantId, boolean handoverGrantable) {
    }

    /**
     * The order's delivery schedule in force.
     *
     * @param releaseReadiness flow audit L2 / L7: whether the warehouse may release now, and which batch - the back
     *                         office's schedule only ({@code GET /orders/{orderId}/delivery-batches}); null elsewhere
     */
    public record Schedule(UUID orderId, String orderNumber, String contractNumber, List<BatchView> batches,
                           OrderReleases.ReleaseReadiness releaseReadiness) {

        /** Without the release readiness. */
        public Schedule(UUID orderId, String orderNumber, String contractNumber, List<BatchView> batches) {
            this(orderId, orderNumber, contractNumber, batches, null);
        }

        /** The same schedule with the release readiness. */
        public Schedule withReleaseReadiness(OrderReleases.ReleaseReadiness readiness) {
            return new Schedule(orderId, orderNumber, contractNumber, batches, readiness);
        }
    }

    /**
     * HOP-DONG-API-2 §C6 BS2: the schedule as the customer reads it - the windows, states and deliveries of their
     * batches, and what each carries; not the cartons held for it, which is the warehouse's affair
     * ({@code DeliverySchedules}), nor what holds its handover back, which is Sales' to collect.
     */
    public record CustomerSchedule(UUID orderId, String orderNumber, String contractNumber,
                                   List<CustomerBatchView> batches) {
    }

    /** A batch of the customer's schedule: {@link BatchView} without the cartons held and the payment. */
    public record CustomerBatchView(UUID batchId, int seq, LocalDate contractWindowStart, LocalDate contractWindowEnd,
                                    LocalDate windowStart, LocalDate windowEnd, BatchState state, boolean late,
                                    Instant deliveredAt, Instant releasedAt, List<CustomerBatchLine> lines,
                                    List<WindowChangeView> windowChanges) {
    }

    /** A line of a customer's batch: what it carries. */
    public record CustomerBatchLine(UUID orderLineId, String sku, int cartons) {
    }

    /** What Sales sends to move a window: exactly one of {@code evidenceUploadId} and {@code evidenceMessageId}. */
    public record WindowChange(LocalDate windowStart, LocalDate windowEnd, WindowChangeReason reason, String note,
                               UUID evidenceUploadId, UUID evidenceMessageId) {
    }

    private final OrderRepository orders;
    private final SalesContractRepository contracts;
    private final DeliveryBatchRecords records;
    private final com.stockflow.order.internal.domain.ProductionOrderRepository productionOrders;
    private final ConsentMessages consentMessages;
    private final com.stockflow.payment.api.HandoverBlocks handoverBlocks;
    private final com.stockflow.identity.api.IdentityService identities;
    private final ShippingWarehouseService shippingWarehouses;
    private final FileTransfers files;
    private final StagedUploads staged;
    private final TransactionTemplate tx;
    private final Clock clock;

    private final ProductionNeedBy needBy;

    DeliveryBatchService(OrderRepository orders, SalesContractRepository contracts, DeliveryBatchRecords records,
                         ShippingWarehouseService shippingWarehouses, FileTransfers files, StagedUploads staged,
                         TransactionTemplate tx, Clock clock,
                         com.stockflow.order.internal.domain.ProductionOrderRepository productionOrders,
                         ConsentMessages consentMessages,
                         com.stockflow.identity.api.IdentityService identities,
                         com.stockflow.payment.api.HandoverBlocks handoverBlocks, ProductionNeedBy needBy) {
        this.needBy = needBy;
        this.identities = identities;
        this.handoverBlocks = handoverBlocks;
        this.consentMessages = consentMessages;
        this.productionOrders = productionOrders;
        this.orders = orders;
        this.contracts = contracts;
        this.records = records;
        this.shippingWarehouses = shippingWarehouses;
        this.files = files;
        this.staged = staged;
        this.tx = tx;
        this.clock = clock;
    }

    // ---- reading --------------------------------------------------------------------------------------------------

    /** The schedule of an order as the back office sees it; the caller's data scope applies. */
    @Transactional(readOnly = true)
    public Schedule schedule(UUID orderId) {
        return schedule(orderId, true);
    }

    /**
     * {@link #schedule(UUID)}, with each batch's blocking installments ({@link BatchPayment#installments}) only when
     * {@code installmentFigures}: a caller who may read installments ({@code payment-installments:READ}). Anyone else -
     * the warehouse, the production coordinator - still sees what the handover checks ({@code dueBeforeHandover},
     * {@code blocksHandover}) but not the installments' ids, amounts and due days (BE-2 review S2-4: the order list
     * hides those figures the same way). Never a refusal.
     */
    @Transactional(readOnly = true)
    public Schedule schedule(UUID orderId, boolean installmentFigures) {
        return scheduleOf(orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId)), true,
                installmentFigures);
    }

    /** The schedule of one of the customer's own orders (17 BR-28: the customer sees the windows in force). */
    @Transactional(readOnly = true)
    public Schedule scheduleOfCustomer(UUID customerId, UUID orderId) {
        return scheduleOf(orders.findById(new OrderId(orderId)).filter(o -> customerId.equals(o.customerId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId)), false);
    }

    /**
     * HOP-DONG-API-2 §C6 BS2: {@link #scheduleOfCustomer} in the customer's own shape - no cartons held, no payment.
     * Another customer's order, or none, is not found.
     */
    @Transactional(readOnly = true)
    public CustomerSchedule customerSchedule(UUID customerId, UUID orderId) {
        Schedule schedule = scheduleOfCustomer(customerId, orderId);
        return new CustomerSchedule(schedule.orderId(), schedule.orderNumber(), schedule.contractNumber(),
                schedule.batches().stream().map(b -> new CustomerBatchView(b.batchId(), b.seq(),
                        b.contractWindowStart(), b.contractWindowEnd(), b.windowStart(), b.windowEnd(), b.state(),
                        b.late(), b.deliveredAt(), b.releasedAt(), b.lines().stream()
                        .map(l -> new CustomerBatchLine(l.orderLineId(), l.sku(), l.cartons())).toList(),
                        b.windowChanges())).toList());
    }

    /**
     * The schedules of several orders - the batches' windows in force, states and holds, as {@link #schedule} works
     * them out - in a fixed number of statements whatever their number (role screens G-1, review T-2): the orders,
     * their contracts, holds, releases and window moves are each read once for all, and every schedule is then worked
     * out by the same code as one order's, so a list and the order page never disagree on a batch. Window moves carry
     * the customer's view (no names, no consent), which a list does not show. An order that does not exist is absent;
     * one without a signed contract has no batch.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Schedule> schedules(java.util.Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        List<Order> found = orders.findAllForReading(orderIds);
        Map<UUID, SalesContract> signed = new HashMap<>();
        contracts.findLiveByOrderIds(orderIds).forEach((orderId, contract) -> {
            if (contract.signedAt() != null) {
                signed.put(orderId, contract);
            }
        });
        List<Order> scheduled = found.stream().filter(o -> signed.containsKey(o.id().value())).toList();
        Map<UUID, ShippingWarehouseService.Coverage> coverages = shippingWarehouses.coverages(scheduled, signed);
        Map<UUID, List<DeliveryBatchRecords.Release>> releases = records.releasesOfOrders(signed.keySet());
        Map<UUID, List<DeliveryBatchRecords.WindowChange>> changes = records.windowChangesOfOrders(signed.keySet());
        Map<UUID, Schedule> schedules = new HashMap<>();
        for (Order order : found) {
            UUID orderId = order.id().value();
            SalesContract contract = signed.get(orderId);
            schedules.put(orderId, contract == null
                    ? new Schedule(orderId, order.orderNumber().value(), null, List.of())
                    : scheduleOf(order, contract, coverages.get(orderId), releases.getOrDefault(orderId, List.of()),
                            changes.getOrDefault(orderId, List.of()), false));
        }
        return schedules;
    }

    /**
     * The batches already released to {@code warehouseIds} (any when null), the order changed last first, at most
     * {@code limit}: the rows "Tất cả" adds to the releasable batches (WF04).
     */
    @Transactional(readOnly = true)
    public List<DeliveryBatchRecords.ReleasedBatch> releasedBatches(java.util.Collection<UUID> warehouseIds, int limit) {
        return records.releasedBatches(warehouseIds, limit);
    }

    /** When each of these orders last changed, the key every list of orders is read by; an unknown order is absent. */
    @Transactional(readOnly = true)
    public Map<UUID, Instant> orderChangedAt(java.util.Collection<UUID> orderIds) {
        return records.orderChangedAt(orderIds);
    }

    /** @param staffNames name who moved each window (the back office's view); the customer's carries no name */
    private Schedule scheduleOf(Order order, boolean staffNames) {
        return scheduleOf(order, staffNames, staffNames);
    }

    /** @param installmentFigures the staff view's blocking installments too (null otherwise) */
    private Schedule scheduleOf(Order order, boolean staffNames, boolean installmentFigures) {
        SalesContract contract = signedContract(order).orElse(null);
        if (contract == null) {
            return new Schedule(order.id().value(), order.orderNumber().value(), null, List.of());
        }
        UUID orderId = order.id().value();
        return scheduleOf(order, contract, shippingWarehouses.coverage(orderId), records.releasesOf(orderId),
                records.windowChangesOf(orderId), staffNames, installmentFigures);
    }

    /**
     * The schedule worked out from what was read of the order; reads only the names a staff view shows, and - for that
     * view - what holds each batch's handover back, in one call for the schedule (HOP-DONG-API-2 §C6 BS1).
     */
    private Schedule scheduleOf(Order order, SalesContract contract, ShippingWarehouseService.Coverage coverage,
                                List<DeliveryBatchRecords.Release> releasesOfOrder,
                                List<DeliveryBatchRecords.WindowChange> changesOfOrder, boolean staffNames) {
        return scheduleOf(order, contract, coverage, releasesOfOrder, changesOfOrder, staffNames, staffNames);
    }

    private Schedule scheduleOf(Order order, SalesContract contract, ShippingWarehouseService.Coverage coverage,
                                List<DeliveryBatchRecords.Release> releasesOfOrder,
                                List<DeliveryBatchRecords.WindowChange> changesOfOrder, boolean staffNames,
                                boolean installmentFigures) {
        Map<Integer, ShippingWarehouseService.BatchCoverage> cover = new HashMap<>();
        coverage.batches().forEach(b -> cover.put(b.seq(), b));
        Map<UUID, DeliveryBatchRecords.Release> releases = new HashMap<>();
        releasesOfOrder.forEach(r -> releases.put(r.batchId(), r));
        Map<UUID, List<DeliveryBatchRecords.WindowChange>> changes = byBatch(changesOfOrder);
        Map<UUID, OrderLine> lines = linesById(order);
        Map<UUID, String> movers = staffNames ? identities.displayNames(changes.values().stream()
                .flatMap(List::stream).map(DeliveryBatchRecords.WindowChange::changedBy)
                .filter(java.util.Objects::nonNull).distinct().toList()) : Map.of();
        Map<UUID, ConsentMessages.Excerpt> cited = staffNames ? consentMessages.excerpts(changes.values().stream()
                .flatMap(List::stream).map(DeliveryBatchRecords.WindowChange::evidenceMessageId)
                .filter(java.util.Objects::nonNull).distinct().toList()) : Map.of();
        LocalDate today = BusinessCalendar.date(clock.instant());
        Map<UUID, Instant> deliveredAt = deliveredBatches(order, contract);
        Map<UUID, com.stockflow.payment.api.HandoverBlocks.HandoverBlock> blocks = staffNames
                ? handoverBlocks.ofOrder(order.id().value(), contract.schedule().stream().map(DeliveryBatch::id)
                        .toList())
                : Map.of();
        List<BatchView> batches = new ArrayList<>();
        for (DeliveryBatch batch : sorted(contract)) {
            List<DeliveryBatchRecords.WindowChange> moved = changes.getOrDefault(batch.id(), List.of());
            LocalDate start = moved.isEmpty() ? batch.windowStart() : moved.getLast().newStart();
            LocalDate end = moved.isEmpty() ? batch.windowEnd() : moved.getLast().newEnd();
            ShippingWarehouseService.BatchCoverage covered = cover.get(batch.seq());
            List<BatchLine> batchLines = batch.lines().stream().map(l -> new BatchLine(l.orderLineId(),
                    lines.containsKey(l.orderLineId()) ? lines.get(l.orderLineId()).sku().code() : null, l.cartons(),
                    covered == null ? 0 : covered.lines().stream().filter(c -> c.lineId().equals(l.orderLineId()))
                            .mapToInt(ShippingWarehouseService.LineCoverage::heldCartons).sum())).toList();
            int units = unitsOf(batch, lines);
            int handedOver = shippedUnits(order, batch.id(), false);
            int delivered = shippedUnits(order, batch.id(), true);
            BatchState state = stateOf(order, units, handedOver, delivered, covered != null && covered.fullyHeld(),
                    closedWithTheRest(order, contract, batch, handedOver, delivered));
            boolean late = end != null && today.isAfter(end) && handedOver < units
                    && state != BatchState.CLOSED;
            DeliveryBatchRecords.Release release = releases.get(batch.id());
            var block = blocks.get(batch.id());
            BatchPayment payment = block == null ? null : new BatchPayment(block.amountDue(), block.currency(),
                    block.amountDue().signum() > 0 && state != BatchState.DELIVERED && state != BatchState.CLOSED,
                    installmentFigures ? block.installments() : null, block.handoverGranted(),
                    block.handoverGrantId(), block.grantable() && !block.handoverGranted()
                            && state != BatchState.DELIVERED && state != BatchState.CLOSED);
            batches.add(new BatchView(batch.id(), batch.seq(), batch.windowStart(), batch.windowEnd(), start, end,
                    state, late, release == null ? null : release.releasedAt(), batchLines,
                    moved.stream().map(c -> staffNames ? view(c, movers, cited) : customerView(c)).toList(),
                    deliveredAt.get(batch.id()), payment));
        }
        return new Schedule(order.id().value(), order.orderNumber().value(), contract.contractNumber(), batches);
    }

    /**
     * @param closedWithTheRest {@link #closedWithTheRest}: the batch was closed by a closure of the rest of the order,
     *                          which leaves the order PARTIALLY_FULFILLED or DELIVERED, not closed
     */
    private static BatchState stateOf(Order order, int units, int handedOver, int delivered, boolean fullyHeld,
                                      boolean closedWithTheRest) {
        if (units > 0 && delivered >= units) {
            return BatchState.DELIVERED;
        }
        if (orderClosed(order) || closedWithTheRest) {
            return BatchState.CLOSED;
        }
        if (handedOver > 0) {
            return BatchState.IN_DELIVERY;
        }
        return fullyHeld ? BatchState.READY : BatchState.AWAITING_STOCK;
    }

    /** The order cancelled, closed or completed: none of its batches still to deliver will be. */
    private static boolean orderClosed(Order order) {
        return order.status() == OrderStatus.CANCELLED || order.status() == OrderStatus.CLOSED
                || order.status() == OrderStatus.COMPLETED;
    }

    /**
     * Whether a batch not delivered in full was closed by a closure of the rest of the order (17 §4.8 step 33, 4B-9;
     * HOP-DONG-API-2 §C6 round 1: "its rest closed"). The closure leaves the order PARTIALLY_FULFILLED or DELIVERED, so
     * the order's status does not say it (the run-through of wave 2, 4.5: such a batch read "Chờ hàng" for ever, and
     * an installment tied to it "chưa giao"). After the closure nothing more of the order is handed over except what
     * it kept - the units in labelled cartons waiting at dispatch ({@link Order#outstandingUnits}), which go with the
     * earliest batch not handed over in full ({@link #nextToHandOver}) - and what is on its way is still delivered. So
     * a batch is closed with the rest when the rest was closed, nothing of it is on its way, and it is not the batch
     * the kept units go with.
     */
    private static boolean closedWithTheRest(Order order, SalesContract contract, DeliveryBatch batch, int handedOver,
                                             int delivered) {
        if (order.remainderClosedAt() == null || handedOver > delivered) {
            return false;
        }
        return order.outstandingUnits() == 0 || nextToHandOver(order, contract)
                .filter(next -> next.id().equals(batch.id())).isEmpty();
    }

    // ---- what the release and the handover ask -----------------------------------------------------------------------

    /**
     * The batch to release next (17 BR-29): the earliest not released, once the one before it is handed over in full.
     * Empty for an order without a signed schedule (it is released whole) or one whose batches are all released.
     *
     * @throws BusinessException {@code DELIVERY_BATCH_NOT_NEXT} when the batch before it still has goods to hand over
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<DeliveryBatch> nextToRelease(Order order) {
        Optional<NextUnreleased> next = firstUnreleased(order);
        if (next.isPresent() && !next.get().previousHandedOver()) {
            DeliveryBatch batch = next.get().batch();
            throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Delivery batch %d of order %s is "
                    + "released once batch %d is handed over").formatted(batch.seq(), order.orderNumber(),
                    next.get().previousSeq()));
        }
        return next.map(NextUnreleased::batch);
    }

    /**
     * The seq of the batch {@link #nextToRelease} would release now, without its refusal: empty when it would refuse
     * (the batch before still has goods to hand over), when every batch is released, and for an order without a
     * signed schedule. Read only - for a reader asking what an order waits for ({@code OrderStockCoverage}), who must
     * not have a refusal thrown through a transactional proxy mark its transaction rollback-only.
     */
    @Transactional(readOnly = true)
    public java.util.OptionalInt releasableNow(Order order) {
        return firstUnreleased(order).filter(NextUnreleased::previousHandedOver)
                .map(next -> java.util.OptionalInt.of(next.batch().seq())).orElse(java.util.OptionalInt.empty());
    }

    /**
     * WF-05 redelivery spec R2b (17 §4.15 step 64, D58 (3)): the batch goods of {@code batchId} that came back may ride
     * with - the earliest batch of the order's signed schedule not released yet, after {@code batchId}. Batches are
     * released in order, so it is simply the earliest not released, when it comes after. Empty for an order without a
     * signed schedule, or whose later batches are all released: the goods then go on a trip of their own.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public Optional<DeliveryBatch> nextUnreleasedAfter(Order order, UUID batchId) {
        if (batchId == null) {
            return Optional.empty();
        }
        Optional<DeliveryBatch> own = batch(order, batchId);
        return own.flatMap(of -> firstUnreleased(order).map(NextUnreleased::batch).filter(b -> b.seq() > of.seq()));
    }

    /** The earliest batch of the order's signed schedule not released, whether or not it may be released now. */
    @Transactional(propagation = Propagation.SUPPORTS)
    public Optional<DeliveryBatch> nextUnreleased(Order order) {
        return firstUnreleased(order).map(NextUnreleased::batch);
    }

    /**
     * WF-05 redelivery review M1 / S2 (owner decision 2): the batch goods of {@code batchId} that came back to
     * {@code goodsWarehouseId} may ride with now - {@link #nextUnreleasedAfter}, only while it can be released at once
     * (the batch before it handed over in full: nothing of the order is on its way out to share a vehicle with) and only
     * when it ships from the warehouse holding the goods (one vehicle cannot load at two warehouses). Empty otherwise:
     * the goods then go on a trip of their own, or the rest is terminated.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public Optional<DeliveryBatch> rideableAfter(Order order, UUID batchId, UUID goodsWarehouseId) {
        if (goodsWarehouseId == null || !goodsWarehouseId.equals(order.shippingWarehouseId())) {
            return Optional.empty();
        }
        return nextUnreleasedAfter(order, batchId).filter(next -> firstUnreleased(order)
                .filter(NextUnreleased::previousHandedOver).map(n -> n.batch().id().equals(next.id())).orElse(false));
    }

    /**
     * WF-05 redelivery review M1 / m3 (owner decision 2): the latest batch released while it is not handed over in full
     * - goods on their way out, which a trip of its own must not be loaded with. Empty for an order without a released
     * batch, or whose latest released batch left in full.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public Optional<DeliveryBatch> onItsWayOut(Order order) {
        List<DeliveryBatchRecords.Release> releases = records.releasesOf(order.id().value());
        if (releases.isEmpty()) {
            return Optional.empty();
        }
        UUID lastId = releases.getLast().batchId();
        Map<UUID, OrderLine> lines = linesById(order);
        return batch(order, lastId).filter(last -> handedOverUnits(order, last.id()) < unitsOf(last, lines));
    }

    /** P7c: the batches of the order released so far. */
    @Transactional(propagation = Propagation.SUPPORTS)
    public List<UUID> releasedBatchIds(Order order) {
        return records.releasesOf(order.id().value()).stream().map(DeliveryBatchRecords.Release::batchId).toList();
    }

    /** A batch of the order's signed schedule, if it has that one. */
    @Transactional(propagation = Propagation.SUPPORTS)
    public Optional<DeliveryBatch> batch(Order order, UUID batchId) {
        return batchId == null ? Optional.empty() : signedContract(order).stream()
                .flatMap(c -> c.schedule().stream()).filter(b -> b.id().equals(batchId)).findFirst();
    }

    /** The earliest batch not released, and whether the one before it was handed over in full. */
    private record NextUnreleased(DeliveryBatch batch, int previousSeq, boolean previousHandedOver) {
    }

    private Optional<NextUnreleased> firstUnreleased(Order order) {
        SalesContract contract = signedContract(order).orElse(null);
        if (contract == null || contract.schedule().isEmpty()) {
            return Optional.empty();
        }
        Set<UUID> released = new java.util.HashSet<>();
        records.releasesOf(order.id().value()).forEach(r -> released.add(r.batchId()));
        Map<UUID, OrderLine> lines = linesById(order);
        DeliveryBatch previous = null;
        for (DeliveryBatch batch : sorted(contract)) {
            if (!released.contains(batch.id())) {
                // RTM-RETURNED: a shipment of the previous batch that came back counts - its units were closed.
                return Optional.of(new NextUnreleased(batch, previous == null ? 0 : previous.seq(), previous == null
                        || handedOverUnits(order, previous.id()) >= unitsOf(previous, lines)));
            }
            previous = batch;
        }
        return Optional.empty();
    }

    /**
     * 4B-8 (15 §4.1, 17 §4.5), WF-05 X-3 (BE-02; Q-3): the batches each unit of which was delivered or closed - its
     * shipment came back and its return receipt closed it (LOST / DAMAGED), or it was closed as lost; never units owed
     * again for Sales' decision (redelivery spec G6) - with at least one shipment
     * delivered; each with the later of the moment its last shipment was delivered and the moment its shipments that
     * did not arrive were closed: what an installment after delivery tied to the batch counts from. A batch whose goods
     * came back counted only its delivered units before, so it never was delivered and its installment never fell due.
     * A batch nothing of which was delivered is not here: nothing after delivery is due for it.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public Map<UUID, Instant> deliveredBatches(Order order) {
        return deliveredBatches(order, signedContract(order).orElse(null));
    }

    /**
     * The batches of the orders' signed contracts delivered in full ({@link #deliveredBatches}) or CLOSED as the
     * schedule shows them ({@link #stateOf}: the order cancelled, closed or completed, or its rest closed
     * ({@link #closedWithTheRest}), before the batch was delivered in full), each with how - for the installments tied to them (HOP-DONG-API-2 §C6 BS3; BE-2 review, business m3: a
     * batch closed with nothing delivered must not read "chưa giao"), for a page of installments: the orders and their
     * contracts each read once for all ({@link #schedules}' way), every order then worked out by the same rule. An order
     * without a signed contract has no batch delivered or closed.
     */
    @Transactional(readOnly = true)
    public Map<UUID, com.stockflow.payment.api.BatchDeliveries.BatchDelivery> batchDeliveriesOfOrders(
            java.util.Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, SalesContract> signed = new HashMap<>();
        contracts.findLiveByOrderIds(orderIds).forEach((orderId, contract) -> {
            if (contract.signedAt() != null) {
                signed.put(orderId, contract);
            }
        });
        Map<UUID, com.stockflow.payment.api.BatchDeliveries.BatchDelivery> found = new HashMap<>();
        for (Order order : signed.isEmpty() ? List.<Order>of() : orders.findAllForReading(signed.keySet())) {
            SalesContract contract = signed.get(order.id().value());
            Map<UUID, Instant> delivered = deliveredBatches(order, contract);
            Map<UUID, OrderLine> lines = linesById(order);
            for (DeliveryBatch batch : contract.schedule()) {
                int handedOver = shippedUnits(order, batch.id(), false);
                int deliveredUnits = shippedUnits(order, batch.id(), true);
                boolean closed = stateOf(order, unitsOf(batch, lines), handedOver, deliveredUnits, false,
                        closedWithTheRest(order, contract, batch, handedOver, deliveredUnits)) == BatchState.CLOSED;
                Instant at = delivered.get(batch.id());
                if (at != null || closed) {
                    found.put(batch.id(), new com.stockflow.payment.api.BatchDeliveries.BatchDelivery(at, closed));
                }
            }
        }
        return found;
    }

    /** {@link #deliveredBatches(Order)} against a contract already read; package-private for its tests. */
    static Map<UUID, Instant> deliveredBatches(Order order, SalesContract contract) {
        Map<UUID, Instant> delivered = new HashMap<>();
        if (contract == null) {
            return delivered;
        }
        Map<UUID, OrderLine> lines = linesById(order);
        for (DeliveryBatch batch : contract.schedule()) {
            int units = unitsOf(batch, lines);
            List<com.stockflow.order.internal.domain.OrderShipment> ofBatch = order.shipments().stream()
                    .filter(s -> batch.id().equals(s.deliveryBatchId())).toList();
            // A shipment whose units left it (a carrier-path receipt, a lost shipment, a row backfilled before
            // RTM-RETURNED - as on develop, D58 (9)) is done with: nothing more of it comes. One whose units wait for
            // Sales' decision (redelivery spec R1, G6) is not - counting it would make the batch "delivered in full" at
            // the receipt, its AFTER_DELIVERY installment due while nothing was decided. Once a decision ended the wait
            // (a termination closed them, or a redelivery carried them) it is done again, as of that decision (review M3:
            // a batch delivered in part and terminated keeps its delivery date). Review M3 / S4 (17 §4.15 step 65: "đợt
            // chỉ Đã giao khi chuyến chở hàng hoàn giao thành công"): units carried again by a redelivery count through
            // that shipment, which carries the same batch - when it is delivered, never at its handover, and not while
            // it comes back again.
            // P7c (BR-40): a delivery with exceptions counts its cartons received and reduced; those a make-up carries
            // again count through the make-up shipment (of this batch) once it is delivered.
            int done = ofBatch.stream().filter(s -> s.redeliveredAt() == null)
                    .mapToInt(s -> s.status() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS ? s.deliveredUnits()
                            : s.status() == OrderShipmentStatus.DELIVERED || !s.holdsUnits() && !s.awaitsDecision()
                            ? s.quantities().values().stream().mapToInt(Integer::intValue).sum() : 0).sum();
            Optional<Instant> lastDelivery = ofBatch.stream()
                    .filter(s -> s.deliveredSettled() && s.outcomeAt() != null)
                    // P7c (owner 12/12/2026): a shortfall settled later delivers the batch as of its settlement.
                    .map(s -> s.shortfallSettledAt() != null && s.shortfallSettledAt().isAfter(s.outcomeAt())
                            ? s.shortfallSettledAt() : s.outcomeAt()).max(Comparator.naturalOrder());
            if (units > 0 && done >= units && lastDelivery.isPresent()) {
                Instant at = lastDelivery.get();
                for (var shipment : ofBatch) {
                    if (shipment.redeliveredAt() != null) {
                        continue;
                    }
                    Instant ended = shipment.owedAgainEndedAt() != null ? shipment.owedAgainEndedAt()
                            : shipment.unitsClosedAt();
                    if (shipment.status() != OrderShipmentStatus.DELIVERED && ended != null && ended.isAfter(at)) {
                        at = ended;
                    }
                }
                delivered.put(batch.id(), at);
            }
        }
        return delivered;
    }

    /** Whether the order works its schedule batch by batch: it has a signed contract with a delivery schedule. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean scheduled(Order order) {
        return signedContract(order).map(contract -> !contract.schedule().isEmpty()).orElse(false);
    }

    /** {@code batchId}'s lines - those of the order it carries. */
    public static Set<UUID> linesOf(DeliveryBatch batch) {
        Set<UUID> ids = new java.util.LinkedHashSet<>();
        batch.lines().forEach(l -> ids.add(l.orderLineId()));
        return ids;
    }

    /**
     * The batch on its way out (17 §4.5): the latest released, with its window in force and the units of the batches
     * after it - or, for an order picked before its release (07 §4.1 step 2), its first batch. Empty for an order
     * without released batches otherwise - it hands over as a whole, as before.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<BatchInFlight> inFlight(Order order) {
        return inFlight(order, null);
    }

    /**
     * The same, while goods of {@code redeliveredBatchId} that came back are with the warehouse to be handed over again
     * (WF-05 fix plan, section 2): that batch is the one on its way - its shipment carries it, and what must be paid
     * before it leaves is what the batch waited for. Its window has passed, so none holds the redelivery back. The
     * units not left behind are still those of the batches after the latest released: a batch released meanwhile is
     * with the warehouse too and leaves with the redelivery, or Sales allow a partial shipment. Null: no redelivery.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<BatchInFlight> inFlight(Order order, UUID redeliveredBatchId) {
        List<DeliveryBatchRecords.Release> releases = records.releasesOf(order.id().value());
        // 07 §4.1 step 2, 17 §4.4 step 15: an order picked before its release has its first batch on the way out - its
        // part held may be handed over first (17 §4.5 step 18), and never before that batch's window (BR-29).
        if (releases.isEmpty() && !order.prePicked()) {
            return Optional.empty();
        }
        SalesContract contract = signedContract(order).orElse(null);
        if (contract == null || contract.schedule().isEmpty()) {
            return Optional.empty();
        }
        UUID lastId = releases.isEmpty() ? sorted(contract).getFirst().id() : releases.getLast().batchId();
        DeliveryBatch batch = contract.schedule().stream().filter(b -> b.id().equals(lastId)).findFirst()
                .orElse(null);
        if (batch == null) {
            return Optional.empty();
        }
        Map<UUID, OrderLine> lines = linesById(order);
        int later = contract.schedule().stream().filter(b -> b.seq() > batch.seq()).mapToInt(b -> unitsOf(b, lines))
                .sum();
        DeliveryBatch redelivered = redeliveredBatchId == null ? null : contract.schedule().stream()
                .filter(b -> b.id().equals(redeliveredBatchId)).findFirst().orElse(null);
        if (redelivered != null) {
            return Optional.of(new BatchInFlight(redelivered.id(), redelivered.seq(), null, later));
        }
        List<DeliveryBatchRecords.WindowChange> moved = changesByBatch(order).getOrDefault(batch.id(), List.of());
        LocalDate start = moved.isEmpty() ? batch.windowStart() : moved.getLast().newStart();
        return Optional.of(new BatchInFlight(batch.id(), batch.seq(), start, later));
    }

    // ---- moving a window (BR-28) ----------------------------------------------------------------------------------

    /**
     * Where the browser uploads the customer's consent (an e-mail, a signed note) before the window is moved. A read:
     * the order as the caller's data scope sees it, without the row lock ({@code findByIdInScopeForReading}) - a slot
     * changes nothing, so it neither needs the lock nor should queue behind a change holding it, and Postgres refuses
     * {@code SELECT ... FOR UPDATE} in a read-only transaction. Moving the window takes the lock and checks again.
     */
    @Transactional(readOnly = true)
    public UploadSlot beginEvidenceUpload(CurrentUser user, UUID orderId, UUID batchId, UploadSlotRequest request) {
        Order order = orders.findByIdInScopeForReading(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        batchOf(order, batchId);
        return staged.begin(FileCategory.DOCUMENT, user.userId(), request);
    }

    /**
     * The messages the order's customer sent that Sales may cite as consent to move {@code batchId}'s window (17 BR-28):
     * in any of the customer's own conversations, newest first, at most
     * {@link #CONSENT_MESSAGES_LIMIT}. The same reach as {@link #changeWindow} accepts. A read, as
     * {@link #beginEvidenceUpload}: the order as the caller's data scope sees it; and the messages only of conversations
     * {@code user} may read on the staff chat screen ({@link ConsentMessages#customerMessages}) - a salesperson who may
     * move the window but does not look after the customer is offered none, and cites an uploaded file instead (BE-2
     * review S2-2).
     */
    @Transactional(readOnly = true)
    public List<ConsentMessageView> consentMessages(CurrentUser user, UUID orderId, UUID batchId) {
        Order order = orders.findByIdInScopeForReading(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        batchOf(order, batchId);
        return consentMessages.customerMessages(order.customerId(), CONSENT_MESSAGES_LIMIT, user)
                .stream()
                .map(m -> new ConsentMessageView(m.messageId(), m.kind(), m.text(), m.subject(), m.sentAt())).toList();
    }

    /**
     * Sales moves a batch's window (17 BR-28): only Sales, only while no carton of it was handed over, not into the
     * past, keeping the schedule's order, with a reason, a note and the customer's consent - a file or a chat message.
     * SKUs, cartons and the number of batches do not change. Not transactional itself: an evidence file is checked and
     * kept first, then the change is recorded under the order's lock.
     *
     * @throws BusinessException {@code DELIVERY_BATCH_NOT_FOUND}, {@code DELIVERY_BATCH_WINDOW_LOCKED},
     *         {@code VALIDATION_FAILED}; {@code CONFLICT} for a closed order or a batch closed with its rest
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Auditable(action = AuditAction.UPDATE, resourceType = "delivery-batch", resourceId = "#batchId",
            details = "{orderId: #orderId}")
    public Schedule changeWindow(CurrentUser user, UUID orderId, UUID batchId, WindowChange change) {
        requireWellFormed(change);
        tx.executeWithoutResult(status -> check(lockedInScope(orderId), batchId, change));
        if (change.evidenceMessageId() != null) {
            return tx.execute(status -> record(user, orderId, batchId, change, null));
        }
        try (PreparedFiles prepared = IncomingFiles.uploaded(user.userId(), List.of(change.evidenceUploadId()))
                .prepare(FileCategory.DOCUMENT, files, staged)) {
            StoredFile stored = prepared.single().file();
            return tx.execute(status -> {
                Schedule schedule = record(user, orderId, batchId, change, stored);
                prepared.adopt();
                files.retainAfterCommit(stored.key(), RecordRetention.SALES_CONTRACT);
                return schedule;
            });
        }
    }

    private Schedule record(CurrentUser user, UUID orderId, UUID batchId, WindowChange change, StoredFile evidence) {
        Order order = lockedInScope(orderId);
        DeliveryBatch batch = check(order, batchId, change);
        List<DeliveryBatchRecords.WindowChange> moved = changesByBatch(order).getOrDefault(batch.id(), List.of());
        LocalDate oldStart = moved.isEmpty() ? batch.windowStart() : moved.getLast().newStart();
        LocalDate oldEnd = moved.isEmpty() ? batch.windowEnd() : moved.getLast().newEnd();
        records.recordWindowChange(order.id().value(), new DeliveryBatchRecords.WindowChange(Identifiers.newId(),
                batch.id(), oldStart, oldEnd, change.windowStart(), change.windowEnd(), change.reason(),
                change.note().strip(), evidence == null ? null : evidence.key(),
                evidence == null ? null : evidence.originalName(), change.evidenceMessageId(), user.userId(),
                clock.instant()));
        log.info("Order {}: delivery batch {} moved from {}..{} to {}..{} ({})", order.orderNumber(), batch.seq(),
                oldStart, oldEnd, change.windowStart(), change.windowEnd(), change.reason());
        // 17 §4.5: a draft production order of the batch takes the new default needed-by date (BR-26: some days before
        // the new window, plan 2 of 2026-12-04, section B); one already sent keeps its date - the production
        // coordinator tells the producer.
        java.time.LocalDate neededBy = needBy.of(change.windowStart());
        for (com.stockflow.order.internal.domain.ProductionOrder draft : productionOrders.ofSalesOrder(orderId)) {
            if (batch.id().equals(draft.deliveryBatchId()) && draft.followWindow(neededBy)) {
                productionOrders.save(draft);
                log.info("Production order {} of order {} is needed by {} now", draft.code(), order.orderNumber(),
                        neededBy);
            }
        }
        return scheduleOf(order, true);
    }

    private static void requireWellFormed(WindowChange change) {
        if (change == null || change.windowStart() == null || change.windowEnd() == null || change.reason() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The new window and a reason are required");
        }
        if (change.windowStart().isAfter(change.windowEnd())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The window starts no later than it ends");
        }
        if (change.note() == null || change.note().isBlank() || change.note().strip().length() > 1000) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A note of at most 1000 characters is required");
        }
        if ((change.evidenceUploadId() == null) == (change.evidenceMessageId() == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("The customer's consent is either an uploaded "
                    + "file or a chat message, exactly one of them (17 BR-28)"));
        }
    }

    /** The rules of BR-28 against the order as it stands; the database checks them again. */
    private DeliveryBatch check(Order order, UUID batchId, WindowChange change) {
        if (orderClosed(order)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Order %s is %s: its schedule no longer moves"
                    .formatted(order.orderNumber(), order.status()));
        }
        DeliveryBatch batch = batchOf(order, batchId);
        // Run-through of wave 2, O1: a batch closed with the rest of the order no longer moves either, though the
        // order is not closed - the same refusal as for a closed order.
        SalesContract contract = signedContract(order).orElse(null);
        if (contract != null && closedWithTheRest(order, contract, batch, shippedUnits(order, batch.id(), false),
                shippedUnits(order, batch.id(), true))) {
            throw new BusinessException(ErrorCode.CONFLICT, ("Delivery batch %d of order %s was closed with the rest of "
                    + "the order: its window no longer moves").formatted(batch.seq(), order.orderNumber()));
        }
        if (order.shipments().stream().anyMatch(s -> batch.id().equals(s.deliveryBatchId()))) {
            throw new BusinessException(ErrorCode.DELIVERY_BATCH_WINDOW_LOCKED, ("Delivery batch %d of order %s has goods "
                    + "handed over; its window no longer moves").formatted(batch.seq(), order.orderNumber()));
        }
        if (change.evidenceMessageId() != null) {
            // BR-28: the customer's consent - a message the order's customer sent, not taken back, in any of their own
            // conversations (ConsentMessages.Message#isConsentOf). The database checks the same
            // (ordering.check_delivery_batch_of_order).
            boolean theirs = consentMessages.find(change.evidenceMessageId())
                    .filter(m -> m.isConsentOf(order.customerId()))
                    .isPresent();
            if (!theirs) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("The consent is a chat message the customer "
                        + "of order %s sent in their own conversation").formatted(order.orderNumber()));
            }
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        if (change.windowStart().isBefore(today)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The new window does not start in the past");
        }
        Map<UUID, List<DeliveryBatchRecords.WindowChange>> changes = changesByBatch(order);
        LocalDate before = null;
        for (DeliveryBatch b : sorted(signedContract(order).orElseThrow())) {
            List<DeliveryBatchRecords.WindowChange> moved = changes.getOrDefault(b.id(), List.of());
            LocalDate start = b.id().equals(batch.id()) ? change.windowStart()
                    : moved.isEmpty() ? b.windowStart() : moved.getLast().newStart();
            if (before != null && start != null && start.isBefore(before)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Batch %d would start before the batch "
                        + "before it; move the later batches too (17 BR-28)").formatted(b.seq()));
            }
            before = start == null ? before : start;
        }
        return batch;
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private Order lockedInScope(UUID orderId) {
        return orders.findByIdInScope(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
    }

    private DeliveryBatch batchOf(Order order, UUID batchId) {
        return signedContract(order).stream().flatMap(c -> c.schedule().stream())
                .filter(b -> b.id().equals(batchId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_FOUND,
                        "Order %s has no delivery batch %s".formatted(order.orderNumber(), batchId)));
    }

    private Optional<SalesContract> signedContract(Order order) {
        return contracts.findLiveByOrderId(order.id().value()).filter(c -> c.signedAt() != null);
    }

    private Map<UUID, List<DeliveryBatchRecords.WindowChange>> changesByBatch(Order order) {
        return byBatch(records.windowChangesOf(order.id().value()));
    }

    private static Map<UUID, List<DeliveryBatchRecords.WindowChange>> byBatch(
            List<DeliveryBatchRecords.WindowChange> changesOfOrder) {
        Map<UUID, List<DeliveryBatchRecords.WindowChange>> byBatch = new HashMap<>();
        changesOfOrder.forEach(c -> byBatch.computeIfAbsent(c.batchId(), k -> new ArrayList<>()).add(c));
        return byBatch;
    }

    private static List<DeliveryBatch> sorted(SalesContract contract) {
        return contract.schedule().stream().sorted(Comparator.comparingInt(DeliveryBatch::seq)).toList();
    }

    private static Map<UUID, OrderLine> linesById(Order order) {
        Map<UUID, OrderLine> lines = new HashMap<>();
        order.lines().forEach(line -> lines.put(line.id(), line));
        return lines;
    }

    /**
     * The units a batch carries: its cartons of each line, in pieces - a line without a carton count as one piece per
     * carton, as {@code OrderService.batchUnits} and the release trigger count it.
     */
    private static int unitsOf(DeliveryBatch batch, Map<UUID, OrderLine> lines) {
        return batch.lines().stream().mapToInt(l -> {
            OrderLine line = lines.get(l.orderLineId());
            return line == null ? 0 : l.cartons() * (line.unitsPerCarton() == null ? 1 : line.unitsPerCarton());
        }).sum();
    }

    /**
     * The earliest batch of the order's schedule that still has goods to hand over (units handed over, not returned,
     * below the units it carries) - the delivery the customer waits for next, whatever its state (WF4-COUNT-WHO).
     * Empty when every batch is handed over in full, or the schedule has none.
     */
    static Optional<DeliveryBatch> nextToHandOver(Order order, SalesContract contract) {
        Map<UUID, OrderLine> lines = linesById(order);
        return sorted(contract).stream()
                .filter(batch -> shippedUnits(order, batch.id(), false) < unitsOf(batch, lines)).findFirst();
    }

    /** Units of the batch's shipments: handed over (not returned), or delivered only. */
    /** The units of the batch's shipments, those that came back included (their units are closed, RTM-RETURNED). */
    private static int handedOverUnits(Order order, UUID batchId) {
        return order.shipments().stream().filter(s -> batchId.equals(s.deliveryBatchId()))
                .mapToInt(s -> s.quantities().values().stream().mapToInt(Integer::intValue).sum()).sum();
    }

    private static int shippedUnits(Order order, UUID batchId, boolean deliveredOnly) {
        // P7c (§5.5, BR-40): delivered means received, or reduced off the order - a delivery with exceptions counts
        // those; a make-up shipment of the batch counts what it delivered.
        return order.shipments().stream().filter(s -> batchId.equals(s.deliveryBatchId()))
                .filter(s -> deliveredOnly || s.status() != OrderShipmentStatus.RETURNED)
                .mapToInt(s -> deliveredOnly ? s.deliveredUnits()
                        : s.quantities().values().stream().mapToInt(Integer::intValue).sum()).sum();
    }

    /** The staff's view: who moved it, why in their words, and the consent (file name, or the message's text and time). */
    private static WindowChangeView view(DeliveryBatchRecords.WindowChange c, Map<UUID, String> movers,
                                         Map<UUID, ConsentMessages.Excerpt> cited) {
        ConsentMessages.Excerpt message = c.evidenceMessageId() == null ? null : cited.get(c.evidenceMessageId());
        return new WindowChangeView(c.id(), c.oldStart(), c.oldEnd(), c.newStart(), c.newEnd(), c.reason(), c.note(),
                c.evidenceFileName(), c.evidenceMessageId(),
                message == null ? null : new EvidenceMessage(message.kind(), message.text(), message.sentAt(), message.deleted()),
                c.changedBy(), c.changedBy() == null ? null : movers.get(c.changedBy()), c.changedAt());
    }

    /**
     * The customer's view (17 §5.2): that the window moved, from which window to which, why (the reason code) and when -
     * not the Sale's note, the consent behind it, or who moved it, which are internal.
     */
    private static WindowChangeView customerView(DeliveryBatchRecords.WindowChange c) {
        return new WindowChangeView(c.id(), c.oldStart(), c.oldEnd(), c.newStart(), c.newEnd(), c.reason(), null, null,
                null, null, null, null, c.changedAt());
    }
}
