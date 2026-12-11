package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * <b>A load</b>, the trip: one vehicle of a confirmed load plan, given one of the company's vehicles and drivers and
 * handed over to that driver, and the manifest both sides sign for it (kltn-docs 09 §4.2 steps 5-8, §5.2, BR-08,
 * BR-15). Every order ships as a full truckload (09 BR-08, 2026-11-05): there is no parcel load any more. It is created
 * PLANNED from the plan's vehicle, with the shipments whose parcels are placed on that vehicle - each on that vehicle
 * only since BR-56 (11/12/2026: the plan's confirmation splits a shipment per vehicle); a plan confirmed before may
 * still spread one over several of its vehicles (legacy LP-3). The dispatcher assigns a vehicle and a driver of the warehouse ({@link #assign},
 * ASSIGNED, XR-2; unassigned back to PLANNED with a reason until the handover), prints its document pack and confirms
 * the handover (DISPATCHED): the shipments are handed over, each with all its parcels (BR-03 at the shipment's level) -
 * the parcels the plan placed on the vehicle; nobody scans them (decision 04/12/2026, XUAT4-XEP). Shipments may be
 * taken off an assigned vehicle before that ({@link #withdrawShipment}, "Gỡ lô khỏi xe") and an order cancelled
 * meanwhile leaves the manifest the same way.
 *
 * <p>The plate, the driver's name and phone are copied onto the trip when it is assigned (owner decision q2, P2): every
 * paper, notification and screen reads them from here, a trip that left keeps what it left with, and the document
 * pack's content changes with a new assignment (BR-37). The vehicle, the driver, who assigned and when are the
 * {@link Assignment}; every assignment and unassignment is handed to the store as an {@link AssignmentChange}.</p>
 *
 * <p>History: VEHICLE_BOOKED (a vehicle booked outside the system, with a waybill number, before XR-2) and LOADING (a
 * vehicle being scanned before 04/12/2026). Nothing moves into them any more; their booking columns are read-only.
 * {@link #startLoading}, {@link #scan}, {@link #unscan}, the loaded parcels and the pending unloads are what a LOADING
 * vehicle still carries; it is handed over by the same documents. Loads of the parcel shipping that was removed
 * (V20261108000400) are read back as history: dispatched or cancelled, with no plan vehicle.</p>
 *
 * <p>Every step on an open load is idempotent: a shipment already on it, a parcel already loaded, a parcel not loaded,
 * the same vehicle and driver again, a load already dispatched - nothing changes and nothing is refused. What another
 * load holds is refused, naming that load (09 edge "quét nhầm kiện của xe / chuyến khác → chặn, báo kiện thuộc xe /
 * kế hoạch nào").</p>
 *
 * <p>Pure Java: no Spring, no JPA. What it must know of shipments, parcels, vehicles and drivers it does not own is
 * passed in ({@link ShipmentFacts}, {@link ParcelFacts}); the service reads and checks those under the load's lock.</p>
 */
public final class DispatchLoad {

    /** What the load needs to know of a shipment to take it on its manifest. */
    public record ShipmentFacts(UUID shipmentId, String code, UUID warehouseId, ShipmentStatus status,
                                String otherLoadCode) { }

    /**
     * What the load needs to know of a scanned parcel.
     *
     * @param shipment      its shipment; null for a parcel in none (still at the packing table)
     * @param otherLoadCode the open load it is loaded on, when not this one
     * @param placement     where the load plan placed it; null when no plan holds it
     * @param labelVersion  the version of its shipping label now; 0 for a parcel that has none
     * @param scannedLabelVersion the version of the label the loader scanned; null when it scanned no versioned label
     */
    public record ParcelFacts(UUID packageId, String labelCode, PackageStatus status, ShipmentFacts shipment,
                              String otherLoadCode, Placement placement, int labelVersion, Integer scannedLabelVersion) {

        /** A parcel with no label version to record (a repack parcel, or a test of the loading rules). */
        public ParcelFacts(UUID packageId, String labelCode, PackageStatus status, ShipmentFacts shipment,
                           String otherLoadCode, Placement placement) {
            this(packageId, labelCode, status, shipment, otherLoadCode, placement, 0, null);
        }
    }

    /**
     * Where the load plan placed a scanned parcel (09 edge "quét nhầm kiện của xe / chuyến khác → chặn, báo kiện thuộc xe
     * / kế hoạch nào").
     *
     * @param here       placed on this load's vehicle
     * @param planCode   the plan it is placed in; null when no plan of this vehicle's holds it
     * @param vehicleSeq the vehicle it is placed on; null when not placed
     * @param loadCode   that vehicle's live load; null when not placed or none is live
     */
    public record Placement(boolean here, String planCode, Integer vehicleSeq, String loadCode) { }

    /**
     * A parcel to take off the vehicle again: its order was cancelled while it was on board (09 edge "đã xếp lên xe →
     * dỡ kiện"). Pending while {@code unloadedAt} is null.
     */
    public record Unload(UUID packageId, UUID shipmentId, String reason, Instant requestedAt, Instant unloadedAt,
                         UUID unloadedBy, UnloadReasonCode reasonCode, boolean overridden, String overrideNote) {

        /** A parcel of a cancelled order (no reason code, scanned off normally until it says otherwise). */
        public Unload(UUID packageId, UUID shipmentId, String reason, Instant requestedAt, Instant unloadedAt,
                      UUID unloadedBy) {
            this(packageId, shipmentId, reason, requestedAt, unloadedAt, unloadedBy, null, false, null);
        }

        public boolean pending() {
            return unloadedAt == null;
        }

        Unload scannedOff(Instant at, UUID by) {
            return new Unload(packageId, shipmentId, reason, requestedAt, at, by, reasonCode, false, null);
        }

        Unload confirmedWithoutScan(Instant at, UUID by, String note) {
            return new Unload(packageId, shipmentId, reason, requestedAt, at, by, reasonCode, true, note);
        }
    }

    /** A shipment on the manifest; {@code active} false once taken off before the handover. */
    public record Member(UUID shipmentId, boolean active, Instant addedAt, UUID addedBy, Instant removedAt,
                         UUID removedBy) { }

    /** A parcel on the vehicle; {@code scanId} is the last scan that put it there. */
    public record Loaded(UUID packageId, UUID shipmentId, UUID scanId, Instant loadedAt, UUID loadedBy, boolean active,
                         Instant removedAt, UUID removedBy, Integer scannedLabelVersion) {

        /** A parcel on the vehicle with no label version recorded (loaded before labels had a code). */
        public Loaded(UUID packageId, UUID shipmentId, UUID scanId, Instant loadedAt, UUID loadedBy, boolean active,
                      Instant removedAt, UUID removedBy) {
            this(packageId, shipmentId, scanId, loadedAt, loadedBy, active, removedAt, removedBy, null);
        }
    }

    /**
     * The handover of a vehicle (09 §4.2 step 8, decision XUAT4-TICK 04/12/2026): the warehouse printed the document
     * pack, ticked every document and confirms. The signatures are on the paper, so the system records no signer, no
     * signature reference and no "signed" flag; the plate and the driver's phone are the load's own.
     */
    public record Handover(String note) { }

    public record Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                           UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                           LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                           UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                           Instant cancelledAt, UUID cancelledBy, String cancelReason,
                           long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                           Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                           List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo,
                           BookedPrice bookedPrice, Integer parcelCount, String bookingNote, Assignment assignment,
                           Completion completion) {

        /** Not back at the warehouse ({@link #complete} not called): every trip but a COMPLETED one. */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo,
                        BookedPrice bookedPrice, Integer parcelCount, String bookingNote, Assignment assignment) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, waybillNo, bookedPrice,
                    parcelCount, bookingNote, assignment, null);
        }

        /** Without an assignment: a trip not assigned yet, or of before XR-2. */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo,
                        BookedPrice bookedPrice, Integer parcelCount, String bookingNote) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, waybillNo, bookedPrice,
                    parcelCount, bookingNote, null);
        }

        /**
         * Without the parcel count: a load that was not handed over by documents. {@code parcelCount} is the parcels
         * the plan placed on the vehicle, kept from the handover on ({@code package_count}); null before it, while
         * the column follows what is scanned onto the vehicle (a load that was scanned before the change).
         */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo,
                        BookedPrice bookedPrice) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, waybillNo, bookedPrice, null, null);
        }

        /** Without the booked price (VC-11): a load not booked, or booked before the price was recorded. */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, waybillNo, null);
        }

        /** Without the waybill number (callers written before 3-2). */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, null);
        }

        /** Without the code of a controlled cancel (every load but one called off after loading started). */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, null, null);
        }

        /** Without booking and unloads (callers written before SCRUM-392). */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded) {
            this(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy, cancelReason,
                    version, members, loaded, null, null, null, null, null, List.of(), null, null);
        }
    }

    private final UUID id;
    private final String code;
    private final UUID requestId;
    private final UUID warehouseId;
    private final UUID loadPlanVehicleId;
    private String vehiclePlate;
    private String driverName;
    private String driverPhone;
    private LoadStatus status;
    private Instant bookedAt;
    private UUID bookedBy;
    private Instant bookingCancelledAt;
    private UUID bookingCancelledBy;
    private String bookingCancelReason;
    private Instant loadingStartedAt;
    private UUID loadingStartedBy;
    private Instant dispatchedAt;
    private UUID dispatchedBy;
    private String carrierRepresentative;
    private String signatureRef;
    private String handoverNote;
    private Instant cancelledAt;
    private UUID cancelledBy;
    private String cancelReason;
    private UnloadReasonCode cancelReasonCode;
    /** History (XR-2): the waybill number of a vehicle booked before; read-only, nothing here sets it any more. */
    private String waybillNo;
    /** VC-11, history: what the booking of before cost; read-only. */
    private BookedPrice bookedPrice;
    /** The vehicle and driver of the company on the trip (XR-2); null while not assigned and on trips of before. */
    private Assignment assignment;
    /** The assignments and unassignments since this trip was read, until the store writes them. */
    private final List<AssignmentChange> assignmentChanges = new ArrayList<>();
    /** "Về kho" (BR-55): when the trip came back, by whom, on the driver's behalf or not; null until then. */
    private Completion completion;
    /** The parcels the plan placed on the vehicle, set by the handover; null before it (see {@link #handOver}). */
    private Integer parcelCount;
    /** History: what the warehouse noted with the booking of before; read-only. */
    private String bookingNote;
    private final long version;
    private final Map<UUID, Member> members = new LinkedHashMap<>();
    private final Map<UUID, Loaded> loaded = new LinkedHashMap<>();
    private final Map<UUID, Unload> unloads = new LinkedHashMap<>();


    /**
     * The vehicle and driver of the company on the trip (09 BR-42, BR-49, XR-2): the vehicle, the driver's account,
     * when and by whom they were assigned, and the optional note. Their plate, name and phone are copied onto the trip
     * itself (owner decision q2). Stated again as {@code ck_dispatch_load_assignment_whole}.
     */
    public record Assignment(UUID vehicleId, UUID driverUserId, Instant assignedAt, UUID assignedBy, String note) {

        public Assignment {
            Objects.requireNonNull(vehicleId, "vehicleId");
            Objects.requireNonNull(driverUserId, "driverUserId");
            Objects.requireNonNull(assignedAt, "assignedAt");
            Objects.requireNonNull(assignedBy, "assignedBy");
        }
    }

    /**
     * What the dispatcher picked, as the catalogue has it now: the vehicle with its plate, the driver's account with
     * its name and the profile's phone. The service checks it is eligible before handing it over.
     */
    public record Crew(UUID vehicleId, String vehiclePlate, UUID driverUserId, String driverName, String driverPhone) {

        public Crew {
            Objects.requireNonNull(vehicleId, "vehicleId");
            Objects.requireNonNull(driverUserId, "driverUserId");
        }
    }

    /**
     * The trip back at its warehouse (09 BR-55, "Về kho"): when, by whom - the driver, or the warehouse manager on the
     * driver's behalf ({@code onBehalf}, GT-16). Stated again as {@code ck_dispatch_load_completed}.
     */
    public record Completion(Instant at, UUID by, boolean onBehalf) {

        public Completion {
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(by, "by");
        }
    }

    /** ASSIGN or UNASSIGN, as {@code load_assignment.action} has it. */
    public enum AssignmentAction { ASSIGN, UNASSIGN }

    /**
     * One line of the trip's assignment history (09 BR-49 "mọi lần phân / bỏ phân lưu người, thời điểm, lý do"): an
     * assignment with its vehicle, driver and note, or an unassignment with the vehicle and driver it let go and why.
     */
    public record AssignmentChange(AssignmentAction action, UUID vehicleId, UUID driverUserId, String vehiclePlate,
                                   String driverName, String driverPhone, String note, String reason, UUID actedBy,
                                   Instant actedAt) { }

    /**
     * <b>What a booking cost</b> (VC-11; decision 2026-12-02): the price the warehouse agreed with whoever drives the vehicle, typed
     * when it records the booking, excluding VAT. It is the booking's: a booking taken off takes it along into its
     * history, and a booking made again replaces it. A cost, never shown to the customer. Stated again as
     * {@code ck_dispatch_load_booked_price}.
     *
     * @param price excluding VAT, whole VND, not negative
     * @param at    when it was recorded
     */
    public record BookedPrice(java.math.BigDecimal price, Instant at) {

        public BookedPrice {
            Objects.requireNonNull(price, "price");
            Objects.requireNonNull(at, "at");
            if (price.signum() < 0) {
                throw new IllegalArgumentException("a price is not negative");
            }
        }
    }

    private DispatchLoad(Snapshot s) {
        this.id = Objects.requireNonNull(s.id(), "id");
        this.code = Objects.requireNonNull(s.code(), "code");
        this.requestId = Objects.requireNonNull(s.requestId(), "requestId");
        this.warehouseId = Objects.requireNonNull(s.warehouseId(), "warehouseId");
        this.loadPlanVehicleId = s.loadPlanVehicleId();
        this.vehiclePlate = s.vehiclePlate();
        this.driverName = s.driverName();
        this.driverPhone = s.driverPhone();
        this.status = Objects.requireNonNull(s.status(), "status");
        this.bookedAt = s.bookedAt();
        this.bookedBy = s.bookedBy();
        this.bookingCancelledAt = s.bookingCancelledAt();
        this.bookingCancelledBy = s.bookingCancelledBy();
        this.bookingCancelReason = s.bookingCancelReason();
        this.loadingStartedAt = s.loadingStartedAt();
        this.loadingStartedBy = s.loadingStartedBy();
        this.dispatchedAt = s.dispatchedAt();
        this.dispatchedBy = s.dispatchedBy();
        this.carrierRepresentative = s.carrierRepresentative();
        this.signatureRef = s.signatureRef();
        this.handoverNote = s.handoverNote();
        this.cancelledAt = s.cancelledAt();
        this.cancelledBy = s.cancelledBy();
        this.cancelReason = s.cancelReason();
        this.cancelReasonCode = s.cancelReasonCode();
        this.waybillNo = s.waybillNo();
        this.bookedPrice = s.bookedPrice();
        this.parcelCount = s.parcelCount();
        this.bookingNote = s.bookingNote();
        this.assignment = s.assignment();
        this.completion = s.completion();
        this.version = s.version();
        if (s.members() != null) {
            s.members().forEach(m -> members.put(m.shipmentId(), m));
        }
        if (s.loaded() != null) {
            s.loaded().forEach(l -> loaded.put(l.packageId(), l));
        }
        if (s.unloads() != null) {
            s.unloads().forEach(u -> unloads.put(u.packageId(), u));
        }
    }

    /**
     * A vehicle of a confirmed load plan (09 §4.2 step 4-5, SCRUM-287 PR D): PLANNED - no vehicle booked yet. The plan's confirmation puts its shipments on the manifest ({@link #addShipment}); booking,
     * loading and the signature follow (SCRUM-392).
     */
    public static DispatchLoad planFullTruckload(UUID id, String code, UUID requestId, UUID warehouseId,
                                                 UUID loadPlanVehicleId) {
        Objects.requireNonNull(loadPlanVehicleId, "a full-truckload load is a vehicle of a load plan");
        return new DispatchLoad(new Snapshot(id, code, requestId, warehouseId, loadPlanVehicleId, null, null,
                null, LoadStatus.PLANNED, null, null, null, null, null, null, null, null, null, null, 0, List.of(),
                List.of()));
    }

    public static DispatchLoad restore(Snapshot snapshot) {
        return new DispatchLoad(snapshot);
    }

    // ---- the manifest's list -------------------------------------------------------------------------------------

    /**
     * Puts a shipment on the manifest (09 §4.2 step 4): waiting for dispatch, of this warehouse, on no load of another
     * plan. Already on it: nothing changes.
     *
     * @return whether it changed the load
     */
    public boolean addShipment(ShipmentFacts shipment, UUID by, Instant at) {
        requireOpen("put shipments on it");
        Member member = members.get(shipment.shipmentId());
        if (member != null && member.active()) {
            return false;
        }
        if (shipment.status() != ShipmentStatus.READY_TO_DISPATCH) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT,
                    "Shipment %s is %s; only one waiting for dispatch goes on a manifest".formatted(shipment.code(),
                            shipment.status()));
        }
        if (!warehouseId.equals(shipment.warehouseId())) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_FOR_LOAD,
                    "Shipment %s leaves from another warehouse than load %s".formatted(shipment.code(), code));
        }
        // One shipment per vehicle (BR-56): the caller names any other live trip carrying it - only a legacy LP-3 plan's
        // own vehicles are left out - and the database refuses it too (tg_dispatch_load_shipment_check).
        if (shipment.otherLoadCode() != null) {
            throw new BusinessException(ErrorCode.SHIPMENT_ON_ANOTHER_LOAD,
                    "Shipment %s is on load %s; take it off there first".formatted(shipment.code(),
                            shipment.otherLoadCode()));
        }
        members.put(shipment.shipmentId(), new Member(shipment.shipmentId(), true, at, Objects.requireNonNull(by),
                null, null));
        return true;
    }

    /**
     * The shipment leaves the manifest before the handover: its order was cancelled (08 BR-05, 09 edge "đơn bị huỷ khi
     * kiện đã nằm trong kế hoạch chuyến xe") or the warehouse took it off the assigned vehicle ("Gỡ lô khỏi xe", 09 BR-40).
     * An assigned vehicle has nothing on board - nobody scans - so there is nothing to unload and no unload row is written
     * (decision XUAT4-HUY-XEP 04/12/2026: no "chờ dỡ"). Only a vehicle that was LOADING before the change, whose parcels
     * were scanned on board, has them unloaded ({@link #confirmUnload}) before it may leave. Not on it, or the load is
     * no longer open: nothing changes.
     *
     * @return whether it changed the load
     */
    public boolean withdrawShipment(UUID shipmentId, String reason, Instant at) {
        Member member = members.get(shipmentId);
        if (!status.isOpen() || member == null || !member.active()) {
            return false;
        }
        members.put(shipmentId, new Member(shipmentId, false, member.addedAt(), member.addedBy(), at, null));
        boolean onBoard = status == LoadStatus.LOADING;
        for (Loaded parcel : List.copyOf(loaded.values())) {
            if (parcel.active() && parcel.shipmentId().equals(shipmentId)) {
                loaded.put(parcel.packageId(), unloaded(parcel, null, at));
                if (onBoard && !unloads.containsKey(parcel.packageId())) {
                    unloads.put(parcel.packageId(), new Unload(parcel.packageId(), shipmentId,
                            Objects.requireNonNullElse(trimmed(reason), "The order was cancelled"), at, null, null));
                }
            }
        }
        return true;
    }

    /**
     * A parcel to unload was taken off the vehicle (scanned off). Already unloaded: nothing changes.
     *
     * @throws BusinessException {@code PACKAGE_NOT_IN_LOAD} when the parcel is not to be unloaded from this vehicle
     */
    public boolean confirmUnload(UUID packageId, String labelCode, UUID by, Instant at) {
        Unload unload = unloads.get(packageId);
        if (unload == null) {
            throw new BusinessException(ErrorCode.PACKAGE_NOT_IN_LOAD,
                    "Package %s is not to be unloaded from load %s".formatted(labelCode, code));
        }
        if (!unload.pending()) {
            return false;
        }
        unloads.put(packageId, unload.scannedOff(at, Objects.requireNonNull(by)));
        return true;
    }

    /**
     * A parcel to unload is confirmed off the vehicle <b>without a scan</b>, because its label is damaged (UNLOAD-DESIGN
     * point 5). The caller has checked the permission; who, when and why (the note, optional) stay on the record, flagged
     * {@code overridden}. Already unloaded: nothing changes.
     *
     * @throws BusinessException {@code PACKAGE_NOT_IN_LOAD} when the parcel is not to be unloaded from this vehicle
     */
    public boolean confirmUnloadWithoutScan(UUID packageId, String labelCode, String note, UUID by, Instant at) {
        Unload unload = unloads.get(packageId);
        if (unload == null) {
            throw new BusinessException(ErrorCode.PACKAGE_NOT_IN_LOAD,
                    "Package %s is not to be unloaded from load %s".formatted(labelCode, code));
        }
        if (!unload.pending()) {
            return false;
        }
        unloads.put(packageId, unload.confirmedWithoutScan(at, Objects.requireNonNull(by), trimmed(note)));
        return true;
    }

    // ---- the vehicle and driver of the company (09 §4.2 step 6, BR-42, BR-49; XR-2) --------------------------------

    /**
     * The dispatcher gives the trip a vehicle and a driver of the warehouse (09 §4.2 step 6): PLANNED → ASSIGNED, the
     * plate and the driver's name and phone copied onto the trip (q2). An ASSIGNED trip given another vehicle or driver
     * is assigned again (the contract's "phân lại"): the new crew replaces the old one and the document pack becomes
     * outdated. The same vehicle, driver and note again change nothing. The service has checked the crew is eligible
     * (warehouse, type, status, account) and not on another trip; {@code tg_dispatch_load_assignment} and
     * {@code uk_dispatch_load_*_on_trip} say it again.
     *
     * @param note optional, kept with the assignment
     * @return whether it changed the trip
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} for any status but PLANNED or ASSIGNED;
     *         {@code LOAD_UNLOAD_PENDING}
     */
    public boolean assign(Crew crew, String note, UUID by, Instant at) {
        Objects.requireNonNull(crew, "crew");
        if (status != LoadStatus.PLANNED && status != LoadStatus.ASSIGNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: a vehicle and a driver are "
                    + "assigned to a trip that is planned or assigned, before its handover").formatted(code, status));
        }
        requireNothingToUnload("be assigned");
        String why = trimmed(note);
        if (status == LoadStatus.ASSIGNED && assignment != null && assignment.vehicleId().equals(crew.vehicleId())
                && assignment.driverUserId().equals(crew.driverUserId()) && Objects.equals(assignment.note(), why)
                && Objects.equals(trimmed(crew.vehiclePlate()), vehiclePlate)
                && Objects.equals(trimmed(crew.driverName()), driverName)
                && Objects.equals(trimmed(crew.driverPhone()), driverPhone)) {
            return false;
        }
        String plate = trimmed(crew.vehiclePlate());
        String driver = trimmed(crew.driverName());
        if (plate == null || driver == null) {
            throw new IllegalArgumentException("an assigned trip names the vehicle's plate and the driver's name");
        }
        assignment = new Assignment(crew.vehicleId(), crew.driverUserId(), Objects.requireNonNull(at),
                Objects.requireNonNull(by), why);
        vehiclePlate = plate;
        driverName = driver;
        driverPhone = trimmed(crew.driverPhone());
        status = LoadStatus.ASSIGNED;
        assignmentChanges.add(new AssignmentChange(AssignmentAction.ASSIGN, crew.vehicleId(), crew.driverUserId(),
                vehiclePlate, driverName, driverPhone, why, null, by, at));
        return true;
    }

    /**
     * The vehicle or the driver cannot go (09 §4.2 step 6, BR-49): ASSIGNED → PLANNED, with a reason, before the
     * handover. The vehicle and the driver are free again; the trip keeps its code; the copied plate and names leave
     * with the assignment, into its history. PLANNED already: nothing changes.
     *
     * @return whether it changed the trip
     * @throws BusinessException {@code VALIDATION_FAILED} without a reason; {@code INVALID_LOAD_TRANSITION} for a trip
     *         that is not ASSIGNED (it left, or was cancelled)
     */
    public boolean unassign(String reason, UUID by, Instant at) {
        String why = trimmed(reason);
        if (why == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unassigning a vehicle says why",
                    List.of(com.stockflow.common.api.FieldError.of("reason", "must not be blank")));
        }
        if (status == LoadStatus.PLANNED) {
            return false;
        }
        if (status != LoadStatus.ASSIGNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: only an assigned trip is "
                    + "unassigned, before its handover").formatted(code, status));
        }
        assignmentChanges.add(new AssignmentChange(AssignmentAction.UNASSIGN, assignment.vehicleId(),
                assignment.driverUserId(), vehiclePlate, driverName, driverPhone, null, why, Objects.requireNonNull(by),
                Objects.requireNonNull(at)));
        assignment = null;
        vehiclePlate = null;
        driverName = null;
        driverPhone = null;
        status = LoadStatus.PLANNED;
        return true;
    }

    /**
     * The assignments and unassignments made since this trip was read, handed over once: the store writes each into
     * {@code load_assignment} as it saves the trip.
     */
    public List<AssignmentChange> takeAssignmentChanges() {
        List<AssignmentChange> out = List.copyOf(assignmentChanges);
        assignmentChanges.clear();
        return out;
    }

    /**
     * Parcels still to come off the vehicle (a cancelled order's, a vehicle called off under control) are scanned off
     * back to the dispatch area first ({@code LOAD_UNLOAD_PENDING}).
     */
    private void requireNothingToUnload(String what) {
        if (status.isOpen() && !pendingUnloads().isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_UNLOAD_PENDING, ("Load %s still has %d parcel(s) to scan off "
                    + "the vehicle before it can %s").formatted(code, pendingUnloads().size(), what));
        }
    }

    /**
     * The booked vehicle arrived and loading starts (BR-14: its plan is locked from now on). LOADING already: no-op.
     * History: no trip is booked any more (XR-2) and none moves into LOADING ({@code tg_dispatch_load_assignment});
     * this stays for the legacy endpoint until it is removed.
     */
    public boolean startLoading(UUID by, Instant at) {
        if (status == LoadStatus.LOADING) {
            return false;
        }
        if (status != LoadStatus.VEHICLE_BOOKED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, (status == LoadStatus.PLANNED
                    ? "Load %s has no vehicle booked yet: book it first" : "Load %s is %s and cannot start loading")
                    .formatted(code, status));
        }
        status = LoadStatus.LOADING;
        loadingStartedAt = at;
        loadingStartedBy = Objects.requireNonNull(by);
        return true;
    }

    // ---- the vehicle -----------------------------------------------------------------------------------------------

    /**
     * One parcel scanned onto the vehicle (09 §4.2 step 5), checked against the manifest and the plan. Already loaded
     * here: nothing changes (a second scan of the same label, with another scan id). Refused, writing nothing: a parcel
     * not sealed or whose shipment no longer waits for dispatch ({@code PACKAGE_NOT_READY}); one on another open load
     * ({@code PACKAGE_ALREADY_LOADED}, naming it); of another warehouse, not placed on this vehicle or of a shipment not
     * on this manifest ({@code PACKAGE_NOT_IN_LOAD}).
     *
     * @return whether it changed the load
     */
    public boolean scan(UUID scanId, ParcelFacts parcel, UUID by, Instant at) {
        Objects.requireNonNull(scanId, "scanId");
        requireLoading("scan parcels onto it");
        Loaded here = loaded.get(parcel.packageId());
        if (here != null && here.active()) {
            // LC-REPRINT-XE: the label was printed again after the carton was loaded; the new one scanned says so.
            Integer seen = parcel.scannedLabelVersion();
            if (seen != null && (here.scannedLabelVersion() == null || seen > here.scannedLabelVersion())) {
                loaded.put(parcel.packageId(), new Loaded(here.packageId(), here.shipmentId(), here.scanId(),
                        here.loadedAt(), here.loadedBy(), true, null, null, seen));
                return true;
            }
            return false;
        }
        ShipmentFacts shipment = parcel.shipment();
        if (!parcel.status().ships() || shipment == null) {
            throw new BusinessException(ErrorCode.PACKAGE_NOT_READY, "Package %s is %s%s; it is not ready to hand over"
                    .formatted(parcel.labelCode(), parcel.status(), shipment == null ? " and in no shipment" : ""),
                    List.of(), scanDetails(parcel));
        }
        if (shipment.status() != ShipmentStatus.READY_TO_DISPATCH) {
            throw new BusinessException(ErrorCode.PACKAGE_NOT_READY, "Package %s belongs to shipment %s, which is %s"
                    .formatted(parcel.labelCode(), shipment.code(), shipment.status()), List.of(), scanDetails(parcel));
        }
        if (parcel.otherLoadCode() != null) {
            throw new BusinessException(ErrorCode.PACKAGE_ALREADY_LOADED, "Package %s is already on load %s"
                    .formatted(parcel.labelCode(), parcel.otherLoadCode()), List.of(), scanDetails(parcel));
        }
        if (!warehouseId.equals(shipment.warehouseId())) {
            throw new BusinessException(ErrorCode.PACKAGE_NOT_IN_LOAD, "Package %s leaves from another warehouse"
                    .formatted(parcel.labelCode()), List.of(), scanDetails(parcel));
        }
        requirePlacedHere(parcel);
        Member member = members.get(shipment.shipmentId());
        if (member == null || !member.active()) {
            throw new BusinessException(ErrorCode.PACKAGE_NOT_IN_LOAD, (shipment.otherLoadCode() != null
                    ? "Package %s belongs to shipment %s, which is on load %s".formatted(parcel.labelCode(),
                    shipment.code(), shipment.otherLoadCode())
                    : "Package %s belongs to shipment %s, which is not on this manifest: put the shipment on it first"
                    .formatted(parcel.labelCode(), shipment.code())), List.of(), scanDetails(parcel));
        }
        loaded.put(parcel.packageId(), new Loaded(parcel.packageId(), shipment.shipmentId(), scanId, at,
                Objects.requireNonNull(by), true, null, null, parcel.scannedLabelVersion()));
        return true;
    }

    /**
     * 09 §4.2 step 5 ("hệ thống chặn kiện không thuộc xe này"): a vehicle takes only the parcels its plan placed on it;
     * another is refused naming the vehicle and load it belongs on ({@code PACKAGE_NOT_IN_LOAD}).
     */
    private void requirePlacedHere(ParcelFacts parcel) {
        Placement placed = parcel.placement();
        if (placed != null && placed.here()) {
            return;
        }
        List<com.stockflow.common.api.FieldError> where = new ArrayList<>();
        String message;
        if (placed == null || placed.vehicleSeq() == null) {
            message = placed == null || placed.planCode() == null
                    ? "Package %s is in no load plan; it does not go on load %s".formatted(parcel.labelCode(), code)
                    : "Package %s is in load plan %s but has no place on this vehicle (load %s)".formatted(
                    parcel.labelCode(), placed.planCode(), code);
        } else {
            message = "Package %s is placed on vehicle %d%s of plan %s, not on load %s".formatted(parcel.labelCode(),
                    placed.vehicleSeq(), placed.loadCode() == null ? "" : " (load " + placed.loadCode() + ")",
                    placed.planCode(), code);
            where.add(com.stockflow.common.api.FieldError.of("vehicleSeq", String.valueOf(placed.vehicleSeq())));
            if (placed.loadCode() != null) {
                where.add(com.stockflow.common.api.FieldError.of("loadCode", placed.loadCode()));
            }
        }
        throw new BusinessException(ErrorCode.PACKAGE_NOT_IN_LOAD, message, where, scanDetails(parcel));
    }

    private static Map<String, Object> scanDetails(ParcelFacts parcel) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("packageStatus", parcel.status().name());
        if (parcel.shipment() != null) {
            details.put("shipmentCode", parcel.shipment().code());
            details.put("shipmentStatus", parcel.shipment().status().name());
        }
        if (parcel.placement() != null) {
            Placement placed = parcel.placement();
            if (placed.planCode() != null) details.put("planCode", placed.planCode());
            if (placed.vehicleSeq() != null) details.put("vehicleSeq", placed.vehicleSeq());
            if (placed.loadCode() != null) details.put("loadCode", placed.loadCode());
        }
        if (parcel.otherLoadCode() != null) {
            details.put("loadCode", parcel.otherLoadCode());
        } else if (parcel.shipment() != null && parcel.shipment().otherLoadCode() != null) {
            details.put("loadCode", parcel.shipment().otherLoadCode());
        }
        return details;
    }

    /** Takes a scanned parcel off the vehicle again before the handover. Not loaded here: nothing changes. */
    public boolean unscan(UUID packageId, UUID by, Instant at) {
        requireLoading("take parcels off it");
        Loaded parcel = loaded.get(packageId);
        if (parcel == null || !parcel.active()) {
            return false;
        }
        loaded.put(packageId, unloaded(parcel, by, at));
        return true;
    }

    /**
     * The facts a vehicle needs before its documents are printed and before it leaves (09 §4.2 step 8, BR-23, BR-18): a
     * vehicle and a driver of the company assigned ({@code LOAD_NOT_ASSIGNED}, XR-2) and something on the manifest
     * ({@code LOAD_EMPTY}). A LOADING trip of before has no assignment: it needs, as it did, its waybill number
     * ({@code LOAD_WAYBILL_MISSING}), the driver's name ({@code LOAD_DRIVER_MISSING}) and the plate
     * ({@code LOAD_PLATE_MISSING}) - the paper the driver signs prints them.
     */
    public void requireHandoverFacts() {
        if (status == LoadStatus.LOADING) {
            if (waybillNo == null) {
                throw new BusinessException(ErrorCode.LOAD_WAYBILL_MISSING, ("Load %s has no waybill number: it was "
                        + "loaded before vehicles were assigned and cannot leave without one").formatted(code));
            }
            if (driverName == null) {
                throw new BusinessException(ErrorCode.LOAD_DRIVER_MISSING, ("Load %s has no driver name").formatted(code));
            }
            if (vehiclePlate == null) {
                throw new BusinessException(ErrorCode.LOAD_PLATE_MISSING, ("Load %s has no vehicle plate")
                        .formatted(code));
            }
        } else if (status != LoadStatus.ASSIGNED || assignment == null) {
            throw new BusinessException(ErrorCode.LOAD_NOT_ASSIGNED, ("Load %s is %s: assign a vehicle and a driver of "
                    + "the warehouse before its documents are printed and it is handed over").formatted(code, status));
        }
        if (members.values().stream().noneMatch(Member::active)) {
            throw new BusinessException(ErrorCode.LOAD_EMPTY, "Load %s has no shipment on its manifest".formatted(code));
        }
    }

    /**
     * What the handover asks of the vehicle before anything else (09 §4.2 step 8): no parcel of a vehicle that was
     * scanned before 04/12/2026 still to scan off ({@code LOAD_UNLOAD_PENDING}), then {@link #requireHandoverFacts}.
     */
    public void requireReadyToHandOver() {
        List<Unload> pending = pendingUnloads();
        if (!pending.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_UNLOAD_PENDING, ("Load %s still carries %d parcel(s) of a "
                    + "cancelled order: unload them first").formatted(code, pending.size()),
                    pending.stream().map(u -> com.stockflow.common.api.FieldError.of("packageId",
                            u.packageId().toString())).toList());
        }
        requireHandoverFacts();
    }

    /**
     * The vehicle leaves (09 §4.2 step 8, decision XUAT4-TICK 04/12/2026): the warehouse printed the document pack,
     * ticked every document and confirms - nobody scanned a parcel onto the vehicle, so the parcels it carries are the
     * ones its plan placed on it ({@code parcelsByShipment}: the sealed parcels placed on this vehicle for each
     * shipment). A shipment with none is refused ({@code PACKAGE_NOT_READY}). An ASSIGNED trip; a LOADING trip of before
     * is handed over the same way. Already dispatched (or back, COMPLETED): nothing changes.
     *
     * <p>An ASSIGNED trip gets its {@code loading_started_at} here (the plan stays locked from this first handover
     * on, BR-14). The caller has checked the printed documents and the ticks, the driver still eligible, and the
     * refusals that need other modules. Refused here, writing nothing: a parcel to scan off still pending
     * ({@code LOAD_UNLOAD_PENDING}, a load of before the change only) and the facts of {@link #requireHandoverFacts}.
     * {@code package_count} becomes the parcels placed on the vehicle, never the scans.</p>
     *
     * @return the shipments to hand over, in the order they were put on; empty when it was dispatched before
     */
    public List<UUID> handOver(Handover handover, Map<UUID, Set<UUID>> parcelsByShipment, UUID by, Instant at) {
        if (status.hasLeft()) {
            return List.of();
        }
        if (status != LoadStatus.ASSIGNED && status != LoadStatus.LOADING) {
            throw new BusinessException(status == LoadStatus.PLANNED ? ErrorCode.LOAD_NOT_ASSIGNED
                    : ErrorCode.INVALID_LOAD_TRANSITION, "Load %s is %s and cannot be handed over".formatted(code,
                    status));
        }
        requireReadyToHandOver();
        List<UUID> leaving = members.values().stream().filter(Member::active).map(Member::shipmentId).toList();
        int parcels = 0;
        for (UUID shipmentId : leaving) {
            int placed = parcelsByShipment.getOrDefault(shipmentId, Set.of()).size();
            if (placed == 0) {
                throw new BusinessException(ErrorCode.PACKAGE_NOT_READY,
                        "A shipment on load %s has no sealed parcel placed on its vehicle".formatted(code));
            }
            parcels += placed;
        }
        if (loadingStartedAt == null) {
            // An assigned trip is not loaded by scanning: the handover marks the plan locked from now (BR-14), as the
            // start of loading did.
            loadingStartedAt = at;
            loadingStartedBy = Objects.requireNonNull(by);
        }
        status = LoadStatus.DISPATCHED;
        handoverNote = trimmed(handover.note());
        dispatchedAt = at;
        dispatchedBy = Objects.requireNonNull(by);
        parcelCount = parcels;
        return leaving;
    }

    /**
     * Called off before it left - its plan reopened or cancelled, nothing left on it, or dropped from its plan
     * ({@link #dropFromPlan}): every shipment and parcel goes back to the dispatch area, untouched. Already cancelled:
     * nothing changes.
     */
    public boolean cancel(String reason, UUID by, Instant at) {
        if (status == LoadStatus.CANCELLED) {
            return false;
        }
        if (!status.isOpen()) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION,
                    "Load %s is %s; a load that left is not cancelled".formatted(code, status));
        }
        String why = trimmed(reason);
        if (why == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Cancelling a load says why");
        }
        for (Member member : List.copyOf(members.values())) {
            if (member.active()) {
                members.put(member.shipmentId(), new Member(member.shipmentId(), false, member.addedAt(),
                        member.addedBy(), at, by));
            }
        }
        for (Loaded parcel : List.copyOf(loaded.values())) {
            if (parcel.active()) {
                loaded.put(parcel.packageId(), unloaded(parcel, by, at));
            }
        }
        status = LoadStatus.CANCELLED;
        cancelledAt = at;
        cancelledBy = by;
        cancelReason = why;
        return true;
    }

    /**
     * <b>Controlled cancel</b> of a vehicle being loaded (SCRUM-474 UNLOAD-DESIGN points 2, 4, 7; kltn-docs 09 BR-14):
     * LOADING &rarr; CANCELLED at once, with a code and a note. Unlike {@link #cancel}, the parcels already on the
     * vehicle are not simply "back at dispatch": each one is left <b>locked</b> - a pending unload with the reason - until
     * it is scanned off ({@link #confirmUnload}) or confirmed off by a warehouse manager
     * ({@link #confirmUnloadWithoutScan}). The shipments leave the manifest; the plan's service opens a PLANNED load
     * in its place when only this vehicle is called off. Cancelled already: nothing changes.
     *
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} for any status but LOADING;
     *         {@code VALIDATION_FAILED} without a code or a note
     * @return whether it changed the load
     */
    public boolean cancelControlled(UnloadReasonCode reasonCode, String note, UUID by, Instant at) {
        if (status == LoadStatus.CANCELLED) {
            return false;
        }
        if (status != LoadStatus.LOADING) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s; only a vehicle being loaded "
                    + "is cancelled under control (an assigned trip: unassign it, or reopen or cancel the "
                    + "plan)").formatted(code, status));
        }
        String why = trimmed(note);
        if (reasonCode == null || why == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A controlled cancel names a reason code and a note");
        }
        for (Member member : List.copyOf(members.values())) {
            if (member.active()) {
                members.put(member.shipmentId(), new Member(member.shipmentId(), false, member.addedAt(),
                        member.addedBy(), at, by));
            }
        }
        for (Loaded parcel : List.copyOf(loaded.values())) {
            if (parcel.active()) {
                loaded.put(parcel.packageId(), unloaded(parcel, by, at));
                unloads.putIfAbsent(parcel.packageId(), new Unload(parcel.packageId(), parcel.shipmentId(), why, at,
                        null, null, reasonCode, false, null));
            }
        }
        status = LoadStatus.CANCELLED;
        cancelledAt = at;
        cancelledBy = by;
        cancelReason = why;
        cancelReasonCode = reasonCode;
        return true;
    }

    /**
     * <b>Drops a vehicle that has not loaded from its plan</b> (SCRUM-474 UNLOAD-DROP; kltn-docs 09 BR-14, BR-15): the
     * plan's other vehicles already left and no truck is coming for this one. PLANNED &rarr; CANCELLED with a reason code
     * and a note (required, as at every controlled cancel); its shipments leave the manifest and its parcels were never
     * scanned, so nothing is locked - they wait for a new plan. The plan's service retires the vehicle with it.
     * Cancelled this way already: nothing changes.
     *
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} for any status but PLANNED (an assigned
     *         vehicle is unassigned first; one loading is called off under control);
     *         {@code VALIDATION_FAILED} without a code or a note
     * @return whether it changed the load
     */
    public boolean dropFromPlan(UnloadReasonCode reasonCode, String note, UUID by, Instant at) {
        if (status == LoadStatus.CANCELLED && cancelReasonCode != null) {
            return false;
        }
        if (status != LoadStatus.PLANNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s; only a vehicle still "
                    + "PLANNED is dropped from its plan (an assigned vehicle: unassign it first; one being loaded: "
                    + "cancel it under control)").formatted(code, status));
        }
        String why = trimmed(note);
        if (reasonCode == null || why == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Dropping a vehicle from its plan names a reason code and a note");
        }
        cancel(why, by, at);
        cancelReasonCode = reasonCode;
        return true;
    }

    /**
     * <b>"Về kho"</b> (09 §4.3 step 7, §5.2, BR-55): the vehicle is back at its warehouse - DISPATCHED → COMPLETED, final;
     * its vehicle and driver are free again (BR-49). The caller has recorded the RETURNED milestone in the same
     * transaction and checked, through {@link Journey}, that it departed and that no shipment on it waits for its outcome
     * ({@code tg_dispatch_load_completed} and {@code tg_tracking_milestone_journey} say it again). A trip that has no
     * driver on the app - one that left before vehicles were assigned - comes back only on the driver's behalf, by the
     * warehouse manager (q3 of P4, GT-16; {@code ck_dispatch_load_completed}). COMPLETED already: nothing changes.
     *
     * @param onBehalf the warehouse manager tapped it for the driver
     * @return whether it changed the trip
     * @throws BusinessException {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED} for a trip that is not out;
     *         {@code VALIDATION_FAILED} for a trip with no driver completed by someone else than on its behalf
     */
    public boolean complete(UUID by, boolean onBehalf, Instant at) {
        Objects.requireNonNull(by, "by");
        Objects.requireNonNull(at, "at");
        if (status == LoadStatus.COMPLETED) {
            return false;
        }
        if (status != LoadStatus.DISPATCHED) {
            throw new BusinessException(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, ("Load %s is %s: it comes back "
                    + "to its warehouse once it left (DISPATCHED)").formatted(code, status));
        }
        if (assignment == null && !onBehalf) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Load %s left before vehicles were assigned and "
                    + "has no driver on the app: the warehouse manager brings it back on the driver's behalf")
                    .formatted(code));
        }
        if (dispatchedAt != null && at.isBefore(dispatchedAt)) {
            throw new IllegalArgumentException("a trip comes back after it left");
        }
        completion = new Completion(at, by, onBehalf);
        status = LoadStatus.COMPLETED;
        return true;
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    public List<UUID> activeShipments() {
        return members.values().stream().filter(Member::active).map(Member::shipmentId).toList();
    }

    public List<Loaded> activeParcels() {
        return loaded.values().stream().filter(Loaded::active).toList();
    }

    public Collection<Member> members() {
        return List.copyOf(members.values());
    }

    public List<Unload> unloads() {
        return List.copyOf(unloads.values());
    }

    public List<Unload> pendingUnloads() {
        return unloads.values().stream().filter(Unload::pending).toList();
    }

    public Collection<Loaded> loaded() {
        return List.copyOf(loaded.values());
    }

    /** The parcel loaded with {@code scanId}, if this load recorded it. */
    public java.util.Optional<Loaded> scanned(UUID scanId) {
        return loaded.values().stream().filter(l -> scanId.equals(l.scanId())).findFirst();
    }

    public Snapshot snapshot() {
        return new Snapshot(id, code, requestId, warehouseId, loadPlanVehicleId, vehiclePlate,
                driverName, driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy, cancelReason,
                version, List.copyOf(members.values()), List.copyOf(loaded.values()), bookedAt, bookedBy,
                bookingCancelledAt, bookingCancelledBy, bookingCancelReason, List.copyOf(unloads.values()),
                cancelReasonCode, waybillNo, bookedPrice, parcelCount, bookingNote, assignment, completion);
    }

    private void requireOpen(String what) {
        if (!status.isOpen()) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION,
                    "Load %s is %s and cannot %s".formatted(code, status, what));
        }
    }

    private void requireLoading(String what) {
        if (status != LoadStatus.LOADING) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION,
                    "Load %s is %s and cannot %s".formatted(code, status, what));
        }
    }

    private static Loaded unloaded(Loaded parcel, UUID by, Instant at) {
        return new Loaded(parcel.packageId(), parcel.shipmentId(), parcel.scanId(), parcel.loadedAt(),
                parcel.loadedBy(), false, at, by);
    }

    private static String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public UUID requestId() { return requestId; }
    public UUID warehouseId() { return warehouseId; }
    public String bookingNote() { return bookingNote; }
    /** History: the waybill number of a vehicle booked before XR-2; null on every trip assigned. */
    public String waybillNo() { return waybillNo; }
    /** The vehicle and driver of the company on the trip, or null (not assigned, or a trip of before). */
    public Assignment assignment() { return assignment; }
    /** "Về kho" (BR-55): null until the trip is COMPLETED. */
    public Completion completion() { return completion; }
    public String vehiclePlate() { return vehiclePlate; }
    public String driverName() { return driverName; }
    public String driverPhone() { return driverPhone; }
    public Instant bookedAt() { return bookedAt; }
    /** VC-11, history: what the booking of before cost, or null. */
    public BookedPrice bookedPrice() { return bookedPrice; }
    /** The load-plan vehicle this load is (SCRUM-287 PR D); null only for a load of the parcel shipping removed. */
    public UUID loadPlanVehicleId() { return loadPlanVehicleId; }
    public LoadStatus status() { return status; }
    public long version() { return version; }
    public UnloadReasonCode cancelReasonCode() { return cancelReasonCode; }
    public Instant dispatchedAt() { return dispatchedAt; }
    public UUID dispatchedBy() { return dispatchedBy; }
}
