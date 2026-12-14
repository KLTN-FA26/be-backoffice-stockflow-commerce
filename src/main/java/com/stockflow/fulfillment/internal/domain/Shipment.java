package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * <b>A shipment</b>: the sealed parcels of one order that leave together (kltn-docs 09 §4.1 step 1, 08 step 9). One
 * order may have several (split shipments, G4-Q3; a mixed order's ready stock lines first, decision 2026-10-21), but a
 * parcel belongs to one order only (08 BR-04).
 *
 * <p>Born READY_TO_DISPATCH when packing completes (G4-5); the handover on a signed manifest (a {@link DispatchLoad}:
 * a load plan's vehicle, booked outside the system) and the outcomes staff record (09 §4.3, BR-02) move it on through
 * {@link ShipmentStatus}. Every order ships as a full truckload and nothing is collected on delivery (09 BR-08,
 * 2026-11-05): it is handed over with its load, and carries no amount.
 * {@code wholeOrderHandover}: the order knows the shipment only as the whole order - handed over before loads existed,
 * or packed before parcels recorded their contents - so its outcomes are the order's own.
 * Every step names who took it and when, and is
 * kept as a timeline row ({@link #pullRecorded}); a step to the status the shipment already has changes nothing, so a
 * retried call is harmless.</p>
 *
 * <p>Pure Java: no Spring, no JPA ({@code ArchitectureTest.domainDoesNotDependOnFrameworks}).</p>
 */
public final class Shipment {

    /** One step of the timeline, as {@code fulfillment.shipment_event} keeps it. */
    public record Step(ShipmentStatus status, Instant at, UUID by, String note) { }

    /** Everything a shipment row holds; how the aggregate is read back. */
    public record Snapshot(UUID id, String code, UUID orderId, UUID packId, UUID warehouseId, UUID requestId,
                           int packageCount, boolean partial, String partialNote, ShipmentStatus status,
                           Instant readyAt, UUID readyBy, Instant handedOverAt, UUID handedOverBy, Instant outcomeAt,
                           UUID outcomeBy, DeliveryFailureReason failureReason, String failureNote,
                           Instant cancelledAt, String cancelReason, UUID loadId,
                           boolean wholeOrderHandover, LocalDate deliveredOn) {

        /** Without a delivery day (a shipment not delivered, or read before P5). */
        public Snapshot(UUID id, String code, UUID orderId, UUID packId, UUID warehouseId, UUID requestId,
                        int packageCount, boolean partial, String partialNote, ShipmentStatus status,
                        Instant readyAt, UUID readyBy, Instant handedOverAt, UUID handedOverBy, Instant outcomeAt,
                        UUID outcomeBy, DeliveryFailureReason failureReason, String failureNote,
                        Instant cancelledAt, String cancelReason, UUID loadId, boolean wholeOrderHandover) {
            this(id, code, orderId, packId, warehouseId, requestId, packageCount, partial, partialNote, status,
                    readyAt, readyBy, handedOverAt, handedOverBy, outcomeAt, outcomeBy, failureReason, failureNote,
                    cancelledAt, cancelReason, loadId, wholeOrderHandover, null);
        }

        /** Without a load (shipments as G4-5 made them). */
        public Snapshot(UUID id, String code, UUID orderId, UUID packId, UUID warehouseId, UUID requestId,
                        int packageCount, boolean partial, String partialNote, ShipmentStatus status,
                        Instant readyAt, UUID readyBy, Instant handedOverAt, UUID handedOverBy, Instant outcomeAt,
                        UUID outcomeBy, DeliveryFailureReason failureReason, String failureNote,
                        Instant cancelledAt, String cancelReason) {
            this(id, code, orderId, packId, warehouseId, requestId, packageCount, partial, partialNote, status,
                    readyAt, readyBy, handedOverAt, handedOverBy, outcomeAt, outcomeBy, failureReason, failureNote,
                    cancelledAt, cancelReason, null, false, null);
        }
    }

    private final UUID id;
    private final String code;
    private final UUID orderId;
    private final UUID packId;
    private final UUID warehouseId;
    private final UUID requestId;
    private int packageCount;
    private final boolean partial;
    private final String partialNote;
    private ShipmentStatus status;
    private final Instant readyAt;
    private final UUID readyBy;
    private Instant handedOverAt;
    private UUID handedOverBy;
    private Instant outcomeAt;
    private UUID outcomeBy;
    private DeliveryFailureReason failureReason;
    private String failureNote;
    private Instant cancelledAt;
    private String cancelReason;
    private UUID loadId;
    private boolean wholeOrderHandover;
    private LocalDate deliveredOn;
    private final List<Step> recorded = new ArrayList<>();

    private Shipment(Snapshot s) {
        this.id = Objects.requireNonNull(s.id(), "id");
        this.code = Objects.requireNonNull(s.code(), "code");
        this.orderId = Objects.requireNonNull(s.orderId(), "orderId");
        this.packId = s.packId();
        this.warehouseId = Objects.requireNonNull(s.warehouseId(), "warehouseId");
        this.requestId = s.requestId();
        this.packageCount = s.packageCount();
        this.partial = s.partial();
        this.partialNote = s.partialNote();
        this.status = Objects.requireNonNull(s.status(), "status");
        this.readyAt = Objects.requireNonNull(s.readyAt(), "readyAt");
        this.readyBy = s.readyBy();
        this.handedOverAt = s.handedOverAt();
        this.handedOverBy = s.handedOverBy();
        this.outcomeAt = s.outcomeAt();
        this.outcomeBy = s.outcomeBy();
        this.failureReason = s.failureReason();
        this.failureNote = s.failureNote();
        this.cancelledAt = s.cancelledAt();
        this.cancelReason = s.cancelReason();
        this.loadId = s.loadId();
        this.wholeOrderHandover = s.wholeOrderHandover();
        this.deliveredOn = s.deliveredOn();
    }

    /**
     * Packing completed (08 step 7-9): the sealed parcels wait at dispatch, READY_TO_DISPATCH (09 §4.1 step 1), for
     * a load plan.
     *
     * @param partialNote why only part of the order goes; null when it carries everything still to ship
     */
    public static Shipment ready(UUID id, String code, UUID orderId, UUID packId, UUID warehouseId, UUID requestId,
                                 int packageCount, String partialNote, UUID by, Instant at) {
        if (packageCount < 1) {
            throw new IllegalArgumentException("A shipment carries at least one package");
        }
        Objects.requireNonNull(by, "by");
        Shipment shipment = new Shipment(new Snapshot(id, code, orderId, packId, warehouseId, requestId, packageCount,
                partialNote != null, partialNote, ShipmentStatus.READY_TO_DISPATCH, at, by, null, null, null, null,
                null, null, null, null));
        shipment.recorded.add(new Step(ShipmentStatus.READY_TO_DISPATCH, at, by, partialNote));
        return shipment;
    }

    public static Shipment restore(Snapshot snapshot) {
        return new Shipment(snapshot);
    }

    /**
     * Handed over on the signed manifest of {@code loadId}, the vehicle it was booked on (09 §4.2 step 5).
     * Again: nothing changes.
     *
     * @param wholeOrder the order took it as the whole order (it records no shipment of it)
     */
    public boolean handOver(UUID loadId, boolean wholeOrder, UUID by, Instant at) {
        Objects.requireNonNull(loadId, "the manifest it leaves on");
        if (status == ShipmentStatus.HANDED_OVER && loadId.equals(this.loadId)) {
            return false;
        }
        recorder(by);
        if (!move(ShipmentStatus.HANDED_OVER)) {
            return false;
        }
        this.wholeOrderHandover = this.wholeOrderHandover || wholeOrder;
        this.loadId = loadId;
        handedOverAt = at;
        handedOverBy = by;
        recorded.add(new Step(status, at, by, null));
        return true;
    }

    /**
     * Some of its parcels stay behind when its load plan is confirmed (kltn-docs 09 §4.2 step 3 and edge "kiện không xếp
     * được ... để lại khu DISPATCH cho chuyến sau, giao lệch chuyến", SCRUM-392): they become a new shipment waiting for
     * dispatch, born now, and this one keeps the rest. Only a shipment waiting for dispatch is split; the caller moves
     * the parcels.
     *
     * @param parcels how many parcels go to the new shipment (at least one)
     * @param staying how many stay with this one (at least one)
     * @return the new shipment, READY_TO_DISPATCH, partial with {@code note}
     */
    public Shipment splitOff(UUID newId, String newCode, UUID newRequestId, int parcels, int staying, String note,
                             UUID by, Instant at) {
        if (status != ShipmentStatus.READY_TO_DISPATCH) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT,
                    "Shipment %s is %s; only a shipment waiting for dispatch is split".formatted(code, status));
        }
        if (parcels < 1 || staying < 1) {
            throw new IllegalArgumentException("A split moves at least one parcel and leaves at least one");
        }
        packageCount = staying;
        return ready(newId, newCode, orderId, packId, warehouseId, newRequestId, parcels, note, by, at);
    }

    /** The carrier reported it delivered, on the first try or a retry (09 §4.3 step 1-2); recorded by a person. */
    public boolean recordDelivered(UUID by, Instant at) {
        return recordDelivered(by, at, at);
    }

    /**
     * As {@link #recordDelivered(UUID, Instant)} where a person gives the delivery time ({@code at}, the carrier's time):
     * never after {@code now}, never before the handover and, for a retry, never before the failure it follows
     * (09 §4.3 step 2-3). The same outcome again changes nothing.
     */
    public boolean recordDelivered(UUID by, Instant at, Instant now) {
        recorder(by);
        if (status != ShipmentStatus.DELIVERED && status.canTransitionTo(ShipmentStatus.DELIVERED)) {
            requireDeliveryTime(at, now, status == ShipmentStatus.DELIVERY_FAILED);
        }
        return delivered(by, at);
    }

    /**
     * A delivery time a person enters (09 §4.3 step 2): not in the future, not before the shipment was handed over, and
     * a retry after a recorded failure not before that failure.
     */
    private void requireDeliveryTime(Instant at, Instant now, boolean afterFailure) {
        if (at.isAfter(now)) {
            throw new BusinessException(ErrorCode.SHIPMENT_DELIVERY_TIME_IN_FUTURE,
                    "Delivery time %s is after now (%s)".formatted(at, now),
                    List.of(FieldError.of("deliveredAt", "must not be in the future")));
        }
        if (handedOverAt != null && at.isBefore(handedOverAt)) {
            throw new BusinessException(ErrorCode.SHIPMENT_DELIVERY_TIME_BEFORE_HANDOVER,
                    "Delivery time %s is before shipment %s was handed over (%s)".formatted(at, code, handedOverAt),
                    List.of(FieldError.of("deliveredAt", "must not be before the handover")));
        }
        if (afterFailure && outcomeAt != null && at.isBefore(outcomeAt)) {
            throw new BusinessException(ErrorCode.SHIPMENT_DELIVERY_TIME_BEFORE_FAILURE,
                    "Delivery time %s is before the failed delivery of shipment %s (%s)".formatted(at, code, outcomeAt),
                    List.of(FieldError.of("deliveredAt", "must not be before the failed delivery")));
        }
    }

    /** The carrier could not deliver it (09 §4.3 step 2); OTHER needs a note. Recorded by a person. */
    public boolean recordFailed(DeliveryFailureReason reason, String note, UUID by, Instant at) {
        return failed(reason, note, recorder(by), at);
    }

    /** The parcels came back to the warehouse (09 §4.3 step 3, BR-06); recorded by a person. */
    public boolean recordReturned(UUID by, Instant at) {
        return returned(recorder(by), at);
    }

    /**
     * The warehouse manager corrects an outcome the carrier reported wrongly (09 §4.3 step 5, E17): DELIVERED →
     * DELIVERY_FAILED (with the reason it failed) or DELIVERY_FAILED → DELIVERED, recorded by them, the reason being
     * the correction's. Nothing else is a correction.
     *
     * @return whether it changed anything (false: the shipment already has that outcome)
     * @throws BusinessException {@code SHIPMENT_STATE_CONFLICT} for a shipment with neither outcome
     */
    public boolean correctOutcome(ShipmentStatus target, DeliveryFailureReason reason, String note, UUID by,
                                  Instant at, Instant now) {
        recorder(by);
        if (status == target) {
            return false;
        }
        if (target == ShipmentStatus.DELIVERED && status == ShipmentStatus.DELIVERY_FAILED) {
            // The failure was the carrier's mistake: the delivery may predate it, but not the handover.
            requireDeliveryTime(at, now, false);
            return delivered(by, at);
        }
        if (target != ShipmentStatus.DELIVERY_FAILED || status != ShipmentStatus.DELIVERED) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s is %s: only a delivery or a "
                    + "failed delivery is corrected").formatted(code, status));
        }
        Objects.requireNonNull(reason, "reason");
        if (reason == DeliveryFailureReason.OTHER && (note == null || note.isBlank())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A failure for another reason says what it was");
        }
        status = ShipmentStatus.DELIVERY_FAILED;
        outcomeAt = at;
        outcomeBy = by;
        failureReason = reason;
        failureNote = note;
        deliveredOn = null;
        recorded.add(new Step(status, at, by, note));
        return true;
    }

    /**
     * The warehouse manager corrects a delivery result (09 §4.3 step 10, §5.1; P6; {@link OutcomeCorrection} checked
     * it): to DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED from another of the three, or the cartons of a
     * delivery with exceptions (the status stays). A delivery corrected to another delivery is the same delivery: its
     * time and day stay. A failure corrected to a delivery is dated {@code at}, the delivery it stands for; a delivery
     * corrected to a failure is dated {@code at}, the correction. The driver's record is not touched (BR-50): the
     * correction is a row of its own.
     *
     * @return whether the status changed (false for a delivery with exceptions whose cartons alone change)
     * @throws BusinessException {@code DELIVERY_CORRECTION_NOT_ALLOWED} for a shipment with no result, or RETURNED
     */
    public boolean correctResult(ShipmentStatus target, DeliveryFailureReason reason, String note, UUID by,
                                 Instant at) {
        recorder(by);
        if (!status.correctableTo(target)) {
            throw new BusinessException(ErrorCode.DELIVERY_CORRECTION_NOT_ALLOWED, ("Shipment %s is %s: only a delivery "
                    + "result is corrected, to another").formatted(code, status));
        }
        if (status == target) {
            return false;
        }
        switch (target) {
            case DELIVERY_FAILED -> {
                Objects.requireNonNull(reason, "reason");
                if (reason == DeliveryFailureReason.OTHER && (note == null || note.isBlank())) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                            "A failure for another reason says what it was");
                }
                failureReason = reason;
                failureNote = note;
                deliveredOn = null;
                outcomeAt = Objects.requireNonNull(at, "at");
            }
            case DELIVERED, DELIVERED_WITH_EXCEPTIONS -> {
                if (status == ShipmentStatus.DELIVERY_FAILED) {
                    outcomeAt = Objects.requireNonNull(at, "at");
                    deliveredOn = com.stockflow.common.domain.BusinessCalendar.date(at);
                    failureReason = null;
                    failureNote = null;
                } else if (deliveredOn == null && outcomeAt != null) {
                    deliveredOn = com.stockflow.common.domain.BusinessCalendar.date(outcomeAt);
                }
            }
            default -> throw new IllegalStateException(target.name());
        }
        status = target;
        outcomeBy = by;
        recorded.add(new Step(status, outcomeAt, by, note));
        return true;
    }

    /**
     * The warehouse manager learnt the real reason the delivery failed (09 edge "hoàn hàng khi còn Handed Over ... Quản
     * lý kho sửa lý do thất bại nếu biết lý do thật"; E21: a return the carrier reported first is recorded OTHER): the
     * reason and note of a failed or returned shipment change, its status and timeline do not. OTHER needs a note.
     *
     * @return whether it changed anything (false: that reason and note are the ones recorded)
     * @throws BusinessException {@code SHIPMENT_STATE_CONFLICT} for a shipment neither failed nor returned
     */
    public boolean correctFailureReason(DeliveryFailureReason reason, String note, UUID by) {
        recorder(by);
        Objects.requireNonNull(reason, "reason");
        if ((status != ShipmentStatus.DELIVERY_FAILED && status != ShipmentStatus.RETURNED) || failureReason == null) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s is %s: only a failed or "
                    + "returned delivery has a failure reason to correct").formatted(code, status));
        }
        if (reason == DeliveryFailureReason.OTHER && (note == null || note.isBlank())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A failure for another reason says what it was");
        }
        if (reason == failureReason && Objects.equals(note, failureNote)) {
            return false;
        }
        failureReason = reason;
        failureNote = note;
        return true;
    }

    /**
     * The driver's delivery record (09 §4.3 steps 3-5, BR-50; {@link DeliveryRecording} checked it): the shipment
     * leaves HANDED_OVER once, for DELIVERED, DELIVERED_WITH_EXCEPTIONS (dated {@code deliveredOn}, the Vietnam day it
     * was recorded) or DELIVERY_FAILED with its reason. Not a retry, not a correction: from HANDED_OVER only.
     *
     * @throws BusinessException {@code SHIPMENT_ALREADY_SETTLED} for a shipment that has its outcome;
     *         {@code SHIPMENT_STATE_CONFLICT} for one not handed over; {@code DELIVERY_REASON_RETIRED}
     */
    public void recordDelivery(DeliveryRecording.Result result, DeliveryFailureReason reason, String note,
                               UUID by, Instant at) {
        recorder(by);
        Objects.requireNonNull(result, "result");
        if (status != ShipmentStatus.HANDED_OVER) {
            throw new BusinessException(Journey.awaitsOutcome(status) ? ErrorCode.SHIPMENT_STATE_CONFLICT
                    : ErrorCode.SHIPMENT_ALREADY_SETTLED, "Shipment %s is %s: its delivery is recorded once, while it "
                    .formatted(code, status) + "is with the driver (09 BR-50)");
        }
        switch (result) {
            case DELIVERED -> delivered(by, at);
            case DELIVERED_WITH_EXCEPTIONS -> {
                move(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS);
                outcomeAt = at;
                outcomeBy = by;
                deliveredOn = com.stockflow.common.domain.BusinessCalendar.date(at);
                recorded.add(new Step(status, at, by, null));
            }
            case FAILED -> {
                Objects.requireNonNull(reason, "reason");
                if (reason.retired()) {
                    throw new BusinessException(ErrorCode.DELIVERY_REASON_RETIRED, ("%s is a reason of before (09 §4.3 "
                            + "step 5): record the cartons and a transport incident").formatted(reason));
                }
                failed(reason, note, by, at);
            }
        }
    }

    public String failureNote() { return failureNote; }
    /** The Vietnam day it was delivered (whole or with exceptions); null otherwise. */
    public LocalDate deliveredOn() { return deliveredOn; }

    private boolean delivered(UUID by, Instant at) {
        if (!move(ShipmentStatus.DELIVERED)) {
            return false;
        }
        outcomeAt = at;
        outcomeBy = by;
        deliveredOn = com.stockflow.common.domain.BusinessCalendar.date(at);
        recorded.add(new Step(status, at, by, null));
        return true;
    }

    private boolean failed(DeliveryFailureReason reason, String note, UUID by, Instant at) {
        Objects.requireNonNull(reason, "reason");
        if (reason == DeliveryFailureReason.OTHER && (note == null || note.isBlank())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A failure for another reason says what it was");
        }
        if (!move(ShipmentStatus.DELIVERY_FAILED)) {
            return false;
        }
        outcomeAt = at;
        outcomeBy = by;
        failureReason = reason;
        failureNote = note;
        recorded.add(new Step(status, at, by, note));
        return true;
    }

    private boolean returned(UUID by, Instant at) {
        if (!move(ShipmentStatus.RETURNED)) {
            return false;
        }
        outcomeAt = at;
        outcomeBy = by;
        recorded.add(new Step(status, at, by, null));
        return true;
    }

    /** A person recording an outcome is always named (09 BR-02). */
    private static UUID recorder(UUID by) {
        return Objects.requireNonNull(by, "who recorded it (09 BR-02)");
    }

    /** Before the handover only: the order was cancelled or the parcels are taken apart again (08 BR-05, BR-06). */
    public boolean cancel(String reason, UUID by, Instant at) {
        if (status == ShipmentStatus.CANCELLED) {
            return false;
        }
        if (!status.canTransitionTo(ShipmentStatus.CANCELLED)) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT,
                    "Shipment %s is %s; only one waiting for dispatch is cancelled".formatted(code, status));
        }
        status = ShipmentStatus.CANCELLED;
        cancelledAt = at;
        cancelReason = reason;
        recorded.add(new Step(status, at, by, reason));
        return true;
    }

    private boolean move(ShipmentStatus target) {
        if (status == target) {
            return false;
        }
        if (!status.canTransitionTo(target)) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT,
                    "Shipment %s is %s; it cannot become %s".formatted(code, status, target));
        }
        status = target;
        return true;
    }

    /** The timeline steps taken since it was read, oldest first; cleared by the call. */
    public List<Step> pullRecorded() {
        List<Step> copy = List.copyOf(recorded);
        recorded.clear();
        return copy;
    }

    public Snapshot snapshot() {
        return new Snapshot(id, code, orderId, packId, warehouseId, requestId, packageCount, partial, partialNote,
                status, readyAt, readyBy, handedOverAt, handedOverBy, outcomeAt, outcomeBy, failureReason, failureNote,
                cancelledAt, cancelReason, loadId, wholeOrderHandover, deliveredOn);
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public UUID orderId() { return orderId; }
    public ShipmentStatus status() { return status; }
    public int packageCount() { return packageCount; }
    public boolean partial() { return partial; }
    public UUID warehouseId() { return warehouseId; }
    public Instant readyAt() { return readyAt; }
    public UUID loadId() { return loadId; }
    public boolean wholeOrderHandover() { return wholeOrderHandover; }
    public DeliveryFailureReason failureReason() { return failureReason; }
}
