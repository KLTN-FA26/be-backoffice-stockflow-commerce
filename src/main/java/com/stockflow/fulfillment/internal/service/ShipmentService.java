package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DeliveryFailureReason;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentEventJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentEventJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * See {@link Shipments}. An outcome locks the shipment's row, then (through {@code OrderService}) the order's: the same
 * order as the handover's shipments-then-order, so the two never deadlock.
 */
@Service
@Transactional
class ShipmentService implements Shipments, com.stockflow.fulfillment.api.ShipmentReturns {

    private static final Logger log = LoggerFactory.getLogger(ShipmentService.class);

    private final ShipmentJpaRepository shipments;
    private final com.stockflow.fulfillment.internal.repository.ShipmentLocks locks;
    private final ShipmentEventJpaRepository events;
    private final PackageJpaRepository packages;
    private final PickJpaRepository picks;
    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadShipmentJpaRepository members;
    private final ShipmentTimeline timeline;
    private final ShipmentContext context;
    private final OrderService orders;
    private final IdentityService identities;
    private final com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionJpaRepository corrections;
    private final com.stockflow.fulfillment.internal.repository.FailureReasonCorrectionJpaRepository reasonCorrections;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    ShipmentService(ShipmentJpaRepository shipments, com.stockflow.fulfillment.internal.repository.ShipmentLocks locks,
                    ShipmentEventJpaRepository events, PackageJpaRepository packages,
                    PickJpaRepository picks, DispatchLoadJpaRepository loads,
                    DispatchLoadShipmentJpaRepository members, ShipmentTimeline timeline, ShipmentContext context,
                    OrderService orders,
                    IdentityService identities,
                    com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionJpaRepository corrections,
                    com.stockflow.fulfillment.internal.repository.FailureReasonCorrectionJpaRepository reasonCorrections,
                    Clock clock) {
        this.shipments = shipments;
        this.locks = locks;
        this.events = events;
        this.packages = packages;
        this.picks = picks;
        this.loads = loads;
        this.members = members;
        this.timeline = timeline;
        this.context = context;
        this.orders = orders;
        this.identities = identities;
        this.corrections = corrections;
        this.reasonCorrections = reasonCorrections;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<ShipmentRow> list(UUID warehouseId, String status, UUID orderId,
                                          String search, int page, int size) {
        // Inside this method's transaction: the call below reaches this object directly, past its proxy.
        return list(warehouseId, status, orderId, search, page, size, false);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<ShipmentRow> list(UUID warehouseId, String status, UUID orderId,
                                          String search, int page, int size, boolean oldestFirst) {
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
        }
        List<Specification<ShipmentJpaEntity>> filters = new ArrayList<>();
        filters.add(WarehouseScope.warehousesIn("warehouseId"));
        if (warehouseId != null) {
            filters.add(Specs.eq("warehouseId", warehouseId));
        }
        if (status != null && !status.isBlank()) {
            filters.add(Specs.eq("status", status(status)));
        }
        if (orderId != null) {
            filters.add(Specs.eq("orderId", orderId));
        }
        if (search != null && !search.isBlank()) {
            filters.add(Specs.contains("code", search.trim()));
        }
        var found = shipments.findAll(Specification.allOf(filters), Pages.of(page, size,
                oldestFirst ? Sort.by(Sort.Direction.ASC, "readyAt", "id")
                        : com.stockflow.common.persistence.SortWhitelist.updatedFirst()));
        Map<UUID, ShipmentRow> rows = rows(found.getContent()).stream()
                .collect(Collectors.toMap(ShipmentRow::shipmentId, Function.identity()));
        return Pages.toResponse(found, row -> rows.get(row.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public ShipmentDetail get(UUID shipmentId) {
        ShipmentJpaEntity row = shipments.findById(shipmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        return detail(row);
    }

    /**
     * Every outcome a person records takes {@code fulfillment-delivery-outcomes:APPROVE} (09 BR-02, 17 BR-27; WF-05
     * Q-7, BE-14) - RETURNED too. RETURNED used to need UPDATE only, from when it merely held the order for Sales; it
     * now closes the shipment's units, starts the return receipt the money is settled at, and has no correction back,
     * so it is the warehouse manager's to record. Checked here, where every caller passes, rather than in the
     * controller alone.
     */
    @Override
    public ShipmentDetail recordOutcome(UUID shipmentId, Outcome outcome, CurrentUser actor) {
        actor.require(FulfillmentPermissions.DELIVERY_OUTCOMES, com.stockflow.common.security.Action.APPROVE);
        ShipmentJpaEntity row = lock(shipmentId);
        Shipment shipment = row.toDomain();
        ShipmentStatus before = shipment.status();
        ShipmentStatus target = outcome(outcome.outcome());
        Instant now = clock.instant();
        // A delivery is dated by the time the carrier gave (09 §4.3 step 2); everything else happens now.
        Instant at = target == ShipmentStatus.DELIVERED && outcome.deliveredAt() != null ? outcome.deliveredAt() : now;
        if (target != ShipmentStatus.DELIVERED && outcome.deliveredAt() != null) {
            throw deliveryTimeOnlyWithDelivery();
        }
        UUID by = actor.userId();
        String note = outcome.note() == null || outcome.note().isBlank() ? null : outcome.note().trim();
        DeliveryFailureReason reason = null;
        boolean changed = switch (target) {
            case DELIVERED -> shipment.recordDelivered(by, at, now);
            case DELIVERY_FAILED -> {
                reason = reason(outcome.failureReason());
                yield shipment.recordFailed(reason, note, by, at);
            }
            case RETURNED -> shipment.recordReturned(by, at);
            default -> throw new IllegalStateException(target.name());
        };
        if (!changed) {
            return detail(row);
        }
        OrderSummary order = tellOrder(row, target, reason, note, by, at);
        row.apply(shipment);
        shipments.saveAndFlush(row);
        String loadCode = row.getLoadId() == null ? null
                : loads.findById(row.getLoadId()).map(DispatchLoadJpaEntity::getCode).orElse(null);
        timeline.record(shipment, before, order, null, loadCode);
        log.info("Shipment {}: {} -> {} (order now {})", row.getCode(), before, target,
                order == null ? "?" : order.status());
        return detail(row);
    }

    /**
     * P7a (03 §4.2 step 12): the return receipt took the failed shipment's goods back - DELIVERY_FAILED → RETURNED, the
     * order told in this transaction, as the hand-entered "RETURNED" did before (removed with Part 7). No delivery-outcome
     * permission: the receipt's confirmer receives goods, and the receiving module checked the shipment first.
     */
    @Override
    public void returnedToWarehouse(UUID shipmentId, UUID by, Instant at) {
        ShipmentJpaEntity row = lock(shipmentId);
        Shipment shipment = row.toDomain();
        ShipmentStatus before = shipment.status();
        if (before == ShipmentStatus.RETURNED) {
            return;
        }
        if (before != ShipmentStatus.DELIVERY_FAILED) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s is %s: only a failed shipment "
                    + "is received back").formatted(row.getCode(), before));
        }
        if (!shipment.recordReturned(by, at)) {
            return;
        }
        OrderSummary order = tellOrder(row, ShipmentStatus.RETURNED, null, null, by, at);
        row.apply(shipment);
        shipments.saveAndFlush(row);
        String loadCode = row.getLoadId() == null ? null
                : loads.findById(row.getLoadId()).map(DispatchLoadJpaEntity::getCode).orElse(null);
        timeline.record(shipment, before, order, null, loadCode);
        log.info("Shipment {}: {} -> RETURNED at its return receipt (order now {})", row.getCode(), before,
                order == null ? "?" : order.status());
    }

    @Override
    public ShipmentDetail correctOutcome(UUID shipmentId, Correction correction, CurrentUser actor) {
        String why = correction.reason() == null || correction.reason().isBlank() ? null : correction.reason().strip();
        if (why == null || why.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A correction says why the carrier was wrong",
                    List.of(FieldError.of("reason", "required, at most 500 characters")));
        }
        ShipmentStatus target = switch (correction.outcome() == null ? "" : correction.outcome().strip()
                .toUpperCase(Locale.ROOT)) {
            case "DELIVERED" -> ShipmentStatus.DELIVERED;
            case "DELIVERY_FAILED" -> ShipmentStatus.DELIVERY_FAILED;
            default -> throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unknown corrected outcome",
                    List.of(FieldError.of("outcome", "DELIVERED or DELIVERY_FAILED")));
        };
        DeliveryFailureReason reason = target == ShipmentStatus.DELIVERY_FAILED ? reason(correction.failureReason())
                : null;
        String note = target == ShipmentStatus.DELIVERY_FAILED && correction.note() != null
                && !correction.note().isBlank() ? correction.note().strip() : null;
        ShipmentJpaEntity row = lock(shipmentId);
        Shipment shipment = row.toDomain();
        ShipmentStatus before = shipment.status();
        Instant now = clock.instant();
        if (target == ShipmentStatus.DELIVERY_FAILED && correction.deliveredAt() != null) {
            throw deliveryTimeOnlyWithDelivery();
        }
        // Corrected to a delivery: dated by the time it was delivered; the correction itself is dated now. With no time
        // given, a failure that was itself the correction of a delivery is taken back to that delivery (audit r3
        // EINV-1): the carrier was right after all, and the delivery is the one that happened then. Dated now instead,
        // a correction made on a later day read as a new delivery on that day - the issued invoice stayed reduced to
        // nothing and a second original was drawn up dated a day the goods did not change hands (NĐ 254/2026 Điều 9
        // khoản 1), with the payment and return windows moved to it.
        Instant at = target == ShipmentStatus.DELIVERED
                ? correction.deliveredAt() != null ? correction.deliveredAt()
                        : (before == ShipmentStatus.DELIVERY_FAILED ? undoneDelivery(row.getId()) : null)
                : null;
        if (at == null) {
            at = now;
        }
        // A delivery corrected to a failure keeps the time it undid on the correction's row, for the correction back.
        Instant undone = target == ShipmentStatus.DELIVERY_FAILED && before == ShipmentStatus.DELIVERED
                ? shipment.snapshot().outcomeAt() : null;
        UUID by = actor.userId();
        if (target == ShipmentStatus.DELIVERY_FAILED && before == ShipmentStatus.DELIVERED && !knownToOrder(row)) {
            // Left as the whole order before shipments were recorded: its delivery is the order's own, not a shipment's.
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s left as the whole order before "
                    + "shipments were recorded: its delivery cannot be corrected here").formatted(row.getCode()));
        }
        if (!shipment.correctOutcome(target, reason, note, by, at, now)) {
            return detail(row);
        }
        // The order follows in this transaction: a delivery taken back, or a failure that was a delivery after all.
        OrderSummary order = target == ShipmentStatus.DELIVERY_FAILED
                ? orders.correctShipmentToFailed(row.getOrderId(), row.getId(), orderReason(reason), note, now, by)
                : tellOrder(row, ShipmentStatus.DELIVERED, null, null, by, at);
        corrections.save(new com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionJpaEntity(
                correction.correctionId() != null ? correction.correctionId()
                        : com.stockflow.common.id.Identifiers.newId(), row.getId(), before.name(), target.name(),
                reason == null ? null : reason.name(), note, why, by, now, undone, false,
                before == ShipmentStatus.DELIVERED ? row.getPackageCount() : 0,
                target == ShipmentStatus.DELIVERED ? row.getPackageCount() : 0));
        row.apply(shipment);
        shipments.saveAndFlush(row);
        String loadCode = row.getLoadId() == null ? null
                : loads.findById(row.getLoadId()).map(DispatchLoadJpaEntity::getCode).orElse(null);
        timeline.record(shipment, before, order, null, loadCode);
        log.info("Shipment {}: {} corrected to {} by hand ({})", row.getCode(), before, target, why);
        return detail(row);
    }

    /**
     * The delivery a correction back to delivered restores (audit r3 EINV-1): the time the shipment's latest correction
     * - a delivery corrected to a failure - undid; null when its failure is not such a correction (the carrier's, or
     * one a person recorded), or the correction is older than the record of it.
     */
    private Instant undoneDelivery(UUID shipmentId) {
        return corrections.findFirstByShipmentIdOrderByCorrectedAtDescIdDesc(shipmentId)
                .filter(c -> ShipmentStatus.DELIVERED.name().equals(c.getFromStatus())
                        && ShipmentStatus.DELIVERY_FAILED.name().equals(c.getToStatus()))
                .map(com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionJpaEntity::getUndoneDeliveredAt)
                .orElse(null);
    }

    @Override
    public ShipmentDetail correctFailureReason(UUID shipmentId, ReasonCorrectionRequest correction,
                                               CurrentUser actor) {
        String why = correction.reason() == null || correction.reason().isBlank() ? null : correction.reason().strip();
        if (why == null || why.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A corrected failure reason says why",
                    List.of(FieldError.of("reason", "required, at most 500 characters")));
        }
        DeliveryFailureReason reason = reason(correction.failureReason());
        String note = correction.note() == null || correction.note().isBlank() ? null : correction.note().strip();
        if (note != null && note.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The note is too long",
                    List.of(FieldError.of("note", "at most 500 characters")));
        }
        ShipmentJpaEntity row = lock(shipmentId);
        Shipment shipment = row.toDomain();
        DeliveryFailureReason fromReason = shipment.failureReason();
        String fromNote = shipment.failureNote();
        UUID by = actor.userId();
        if (!shipment.correctFailureReason(reason, note, by)) {
            return detail(row);
        }
        if (!knownToOrder(row)) {
            // Left as the whole order before shipments were recorded: its failure is the order's own, not a shipment's.
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s left as the whole order before "
                    + "shipments were recorded: its failure reason cannot be corrected here").formatted(row.getCode()));
        }
        // The order's shipment follows in this transaction: the case its returned goods open is born with its reason.
        orders.correctShipmentFailureReason(row.getOrderId(), row.getId(), orderReason(reason), note, by);
        Instant now = clock.instant();
        reasonCorrections.save(new com.stockflow.fulfillment.internal.entity.FailureReasonCorrectionJpaEntity(
                com.stockflow.common.id.Identifiers.newId(), row.getId(), fromReason.name(), fromNote, reason.name(),
                note, why, by, now));
        row.apply(shipment);
        shipments.saveAndFlush(row);
        log.info("Shipment {}: failure reason {} corrected to {} by hand ({})", row.getCode(), fromReason, reason, why);
        return detail(row);
    }

    private static BusinessException deliveryTimeOnlyWithDelivery() {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, "A delivery time goes with a delivery only",
                List.of(FieldError.of("deliveredAt", "only with DELIVERED")));
    }

    /** Whether the order records this shipment (one handed over as the whole order, before loads, does not). */
    private boolean knownToOrder(ShipmentJpaEntity row) {
        return !row.isWholeOrderHandover() && orders.findById(row.getOrderId())
                .map(o -> o.lifecycle() != null && o.lifecycle().shipments().stream()
                        .anyMatch(s -> s.shipmentId().equals(row.getId())))
                .orElse(false);
    }

    /**
     * The order follows in this transaction (A1). A shipment the order does not know while it records no shipment at
     * all left as the whole order (before loads existed, or packed before parcels recorded their contents): its outcome
     * is the order's own, as long as it is the order's only shipment not cancelled.
     *
     * @param at when it happened: now for an outcome a person records (a delivery: the time they enter)
     */
    private OrderSummary tellOrder(ShipmentJpaEntity row, ShipmentStatus target, DeliveryFailureReason reason,
                                   String note, UUID by, Instant at) {
        OrderSummary order = orders.findById(row.getOrderId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + row.getOrderId()));
        boolean known = order.lifecycle() != null && order.lifecycle().shipments().stream()
                .anyMatch(s -> s.shipmentId().equals(row.getId()));
        boolean orderHasNone = order.lifecycle() == null || order.lifecycle().shipments().isEmpty();
        // The whole-order path, for one rule only: the order does not know this shipment and records none - a shipment
        // handed over as the whole order (wholeOrderHandover), however it got there. Historical data only (WF-05 review
        // F13): DispatchService hands a shipment over whole only when its parcels record no contents, which nothing
        // packed since #136 does. A RETURNED outcome here returns the whole order and opens no delivery failure case -
        // the WF-05 flow needs the order to know the shipment - which is accepted for those old rows.
        if (!known && (row.isWholeOrderHandover() || orderHasNone)) {
            long others = shipments.findByOrderIdOrderByReadyAtAscIdAsc(row.getOrderId()).stream()
                    .filter(s -> !s.getId().equals(row.getId()) && s.getStatus() != ShipmentStatus.CANCELLED)
                    .count();
            if (others > 0 || !orderHasNone) {
                throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, "Shipment %s left before shipments "
                        .formatted(row.getCode()) + "were recorded on the order, beside other shipments: record "
                        + "this order's outcome by hand");
            }
            return switch (target) {
                case DELIVERED -> orders.recordDelivery(row.getOrderId(), at, by);
                case DELIVERY_FAILED -> orders.recordDeliveryFailure(row.getOrderId(), orderReason(reason), note, at,
                        by);
                case RETURNED -> orders.recordReturnedToOrigin(row.getOrderId(), at, by);
                default -> throw new IllegalStateException(target.name());
            };
        }
        return switch (target) {
            case DELIVERED -> orders.recordShipmentDelivered(row.getOrderId(), row.getId(), at, by);
            case DELIVERY_FAILED -> orders.recordShipmentDeliveryFailed(row.getOrderId(), row.getId(),
                    orderReason(reason), note, at, by);
            case RETURNED -> orders.recordShipmentReturned(row.getOrderId(), row.getId(), at, by);
            default -> throw new IllegalStateException(target.name());
        };
    }

    private static com.stockflow.order.api.DeliveryFailureReason orderReason(DeliveryFailureReason reason) {
        return com.stockflow.order.api.DeliveryFailureReason.valueOf(reason.name());
    }

    private ShipmentJpaEntity lock(UUID shipmentId) {
        ShipmentJpaEntity row = locks.lock(Set.of(shipmentId)).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        return row;
    }

    private ShipmentDetail detail(ShipmentJpaEntity row) {
        ShipmentRow view = rows(List.of(row)).getFirst();
        List<Parcel> parcels = packages.findByShipmentIdOrderByPackageNoAsc(row.getId()).stream()
                .map(p -> new Parcel(p.getId(), p.getLabelCode(), p.getStatus().name(), p.getWeightKg(),
                        p.getLengthCm(), p.getWidthCm(), p.getHeightCm())).toList();
        List<ShipmentEventJpaEntity> steps = events.findByShipmentIdOrderByOccurredAtAscIdAsc(row.getId());
        var edits = reasonCorrections.findByShipmentIdOrderByCorrectedAtAscIdAsc(row.getId());
        Map<UUID, String> names = new java.util.HashMap<>(identities.displayNames(java.util.stream.Stream.concat(
                steps.stream().map(ShipmentEventJpaEntity::getRecordedBy),
                edits.stream().map(com.stockflow.fulfillment.internal.entity.FailureReasonCorrectionJpaEntity::getCorrectedBy))
                .filter(Objects::nonNull).distinct().toList()));
        return new ShipmentDetail(view, row.getPartialNote(), row.getFailureNote(), row.getCancelledAt(), parcels,
                steps.stream().map(e -> new Step(e.getStatus(), e.getOccurredAt(), e.getRecordedBy(),
                        names.get(e.getRecordedBy()), e.getNote(), e.getSource())).toList(),
                edits.stream().map(c -> new ReasonCorrection(c.getFromReason(), c.getFromNote(), c.getToReason(),
                        c.getToNote(), c.getReason(), c.getCorrectedBy(), names.get(c.getCorrectedBy()),
                        c.getCorrectedAt())).toList(),
                row.getStatus() == ShipmentStatus.DELIVERY_FAILED ? undoneDelivery(row.getId()) : null);
    }

    /** Rows with their order numbers and loads, read in one query each. */
    private List<ShipmentRow> rows(Collection<ShipmentJpaEntity> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Set<UUID> ids = found.stream().map(ShipmentJpaEntity::getId).collect(Collectors.toSet());
        Map<UUID, String> numbers = picks.findByOrderIdIn(found.stream().map(ShipmentJpaEntity::getOrderId)
                .collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(PickJpaEntity::getOrderId, PickJpaEntity::getOrderNumber, (a, b) -> a,
                        java.util.HashMap::new));
        // The load each one is on now (open or dispatched), or the one it left on.
        Map<UUID, UUID> loadOf = new java.util.HashMap<>();
        members.findByShipmentIdInAndActiveTrue(ids).forEach(m -> loadOf.put(m.getShipmentId(), m.getLoadId()));
        found.stream().filter(s -> s.getLoadId() != null).forEach(s -> loadOf.put(s.getId(), s.getLoadId()));
        Map<UUID, DispatchLoadJpaEntity> loadRows = new java.util.HashMap<>();
        if (!loadOf.isEmpty()) {
            loads.findByIdIn(Set.copyOf(loadOf.values())).forEach(l -> loadRows.put(l.getId(), l));
        }
        Map<UUID, String> loadCodes = new java.util.HashMap<>();
        loadRows.values().forEach(l -> loadCodes.put(l.getId(), l.getCode()));
        Map<UUID, UUID> tasks = context.tasks(found);
        Map<UUID, ShipmentContext.PlanRef> planOf = context.loadPlans(found);
        // The delivery batch of each shipment: the one its pick was made for
        Map<UUID, UUID> batchOfTask = new java.util.HashMap<>();
        picks.findAllById(tasks.values().stream().filter(Objects::nonNull).collect(Collectors.toSet()))
                .forEach(pick -> batchOfTask.put(pick.getId(), pick.getDeliveryBatchId()));
        return found.stream().map(s -> new ShipmentRow(s.getId(), s.getCode(), s.getOrderId(),
                numbers.get(s.getOrderId()), tasks.get(s.getId()), s.getWarehouseId(), s.getStatus().name(),
                s.getPackageCount(), loadOf.get(s.getId()), loadCodes.get(loadOf.get(s.getId())), s.isPartial(), s.getReadyAt(),
                s.getHandedOverAt(), s.getOutcomeAt(), s.getFailureReason() == null ? null : s.getFailureReason().name(),
                s.isWholeOrderHandover(), s.getVersion(),
                planOf.containsKey(s.getId()) ? planOf.get(s.getId()).planId() : null,
                planOf.containsKey(s.getId()) ? planOf.get(s.getId()).planCode() : null,
                tasks.get(s.getId()) == null ? null : batchOfTask.get(tasks.get(s.getId())))).toList();
    }

    private static ShipmentStatus status(String raw) {
        try {
            return ShipmentStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "Unknown shipment status",
                    List.of(FieldError.of("status", "must be one of " + java.util.Arrays.toString(
                            ShipmentStatus.values()))));
        }
    }

    private static ShipmentStatus outcome(String raw) {
        ShipmentStatus status = raw == null ? null : switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "DELIVERED" -> ShipmentStatus.DELIVERED;
            case "DELIVERY_FAILED" -> ShipmentStatus.DELIVERY_FAILED;
            case "RETURNED" -> ShipmentStatus.RETURNED;
            default -> null;
        };
        if (status == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unknown outcome",
                    List.of(FieldError.of("outcome", "DELIVERED, DELIVERY_FAILED or RETURNED")));
        }
        return status;
    }

    private static DeliveryFailureReason reason(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A failed delivery says why",
                    List.of(FieldError.of("failureReason", "required with DELIVERY_FAILED")));
        }
        try {
            return DeliveryFailureReason.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unknown failure reason",
                    List.of(FieldError.of("failureReason", "one of " + java.util.Arrays.toString(
                            DeliveryFailureReason.values()))));
        }
    }
}
