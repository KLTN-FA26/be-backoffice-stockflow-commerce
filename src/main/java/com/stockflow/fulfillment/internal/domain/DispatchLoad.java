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
 * <b>A load</b>: one vehicle of a confirmed load plan, handed over to the carrier it was booked with, and the manifest
 * both sides sign for it (kltn-docs 09 §4.2 step 4-5, BR-08, BR-15). Every order ships as a full truckload (09 BR-08,
 * 2026-11-05): there is no parcel load any more. It is created PLANNED from the plan's vehicle, with the shipments
 * whose parcels are placed on that vehicle - one shipment may span several vehicles of the plan (LP-3). The dispatcher
 * books the vehicle (VEHICLE_BOOKED; a booking is cancelled back to PLANNED until loading starts), starts loading when
 * it arrives (LOADING), scans only the parcels placed on it (others are refused naming their vehicle; "đối chiếu danh
 * sách") and both sides sign: DISPATCHED, and the shipments are handed over, each with all its parcels (BR-03 at the
 * shipment's level). A parcel of an order cancelled while it is on board is to be unloaded first
 * ({@link #withdrawShipment}): the vehicle is not handed over while one is pending ({@code LOAD_UNLOAD_PENDING}).
 * Loads of the parcel shipping that was removed (V20261108000400) are read back as history: dispatched or cancelled,
 * with no plan vehicle.
 *
 * <p>Every step on an open load is idempotent: a shipment already on it, a parcel already loaded, a parcel not loaded,
 * a load already dispatched - nothing changes and nothing is refused. What another load holds is refused, naming that
 * load (09 edge "quét nhầm kiện của xe / chuyến khác → chặn, báo kiện thuộc xe / kế hoạch nào").</p>
 *
 * <p>The waybill number (3-2; 09 §4.4, BR-23, BR-24) is the carrier's number for this vehicle: it is recorded once a
 * carrier is booked, is required before the signature ({@code LOAD_WAYBILL_MISSING}), goes with the booking when the
 * booking falls through, and after the vehicle left is changed only as a correction with a reason. That it is unique
 * within its carrier is the service's to check against the other loads (and {@code uk_dispatch_load_waybill}'s).</p>
 *
 * <p>Pure Java: no Spring, no JPA. What it must know of shipments and parcels it does not own is passed in
 * ({@link ShipmentFacts}, {@link ParcelFacts}); the service reads those under the load's lock.</p>
 */
public final class DispatchLoad {

    /** A carrier's waybill number: printable, no spaces, at most 64 characters (09 §4.4). */
    public static final java.util.regex.Pattern WAYBILL = java.util.regex.Pattern.compile("^[!-~]{1,64}$");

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

    /** Both sides sign the manifest (§4.1 step 3). */
    public record Handover(String carrierRepresentative, String vehiclePlate, String driverPhone, String signatureRef,
                           boolean signed, String note) { }

    public record Snapshot(UUID id, String code, UUID requestId, UUID warehouseId, UUID carrierId,
                           UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                           LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                           UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                           Instant cancelledAt, UUID cancelledBy, String cancelReason,
                           long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                           Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                           List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo,
                           BookedPrice bookedPrice) {

        /** Without the booked price (VC-11): a load not booked, or booked before the price was recorded. */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId, UUID carrierId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode, String waybillNo) {
            this(id, code, requestId, warehouseId, carrierId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, waybillNo, null);
        }

        /** Without the waybill number (callers written before 3-2). */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId, UUID carrierId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads, UnloadReasonCode cancelReasonCode) {
            this(id, code, requestId, warehouseId, carrierId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, cancelReasonCode, null);
        }

        /** Without the code of a controlled cancel (every load but one called off after loading started). */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId, UUID carrierId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded, Instant bookedAt, UUID bookedBy,
                        Instant bookingCancelledAt, UUID bookingCancelledBy, String bookingCancelReason,
                        List<Unload> unloads) {
            this(id, code, requestId, warehouseId, carrierId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy,
                    cancelReason, version, members, loaded, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelledBy, bookingCancelReason, unloads, null, null);
        }

        /** Without booking and unloads (callers written before SCRUM-392). */
        public Snapshot(UUID id, String code, UUID requestId, UUID warehouseId, UUID carrierId,
                        UUID loadPlanVehicleId, String vehiclePlate, String driverName, String driverPhone,
                        LoadStatus status, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                        UUID dispatchedBy, String carrierRepresentative, String signatureRef, String handoverNote,
                        Instant cancelledAt, UUID cancelledBy, String cancelReason,
                        long version, List<Member> members, List<Loaded> loaded) {
            this(id, code, requestId, warehouseId, carrierId, loadPlanVehicleId, vehiclePlate, driverName,
                    driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy, cancelReason,
                    version, members, loaded, null, null, null, null, null, List.of(), null, null);
        }
    }

    private final UUID id;
    private final String code;
    private final UUID requestId;
    private final UUID warehouseId;
    private UUID carrierId;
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
    private String waybillNo;
    /** VC-11: what the booking cost and what it was checked against; null while not booked (or booked before). */
    private BookedPrice bookedPrice;
    private final long version;
    private final Map<UUID, Member> members = new LinkedHashMap<>();
    private final Map<UUID, Loaded> loaded = new LinkedHashMap<>();
    private final Map<UUID, Unload> unloads = new LinkedHashMap<>();
    /** The bookings {@link #cancelBooking} took off since this load was read, until the store writes them. */
    private final List<CancelledBooking> cancelledBookings = new ArrayList<>();

    /**
     * A booking taken off the load, as it stood (09 §4.2 step 6: the carrier, waybill number, plate and driver leave the
     * load but stay in its history; RTM 09A-125). {@code cancelledBy} is null when the system cancelled it.
     */
    public record CancelledBooking(UUID carrierId, String waybillNo, String vehiclePlate, String driverName,
                                   String driverPhone, Instant bookedAt, UUID bookedBy, Instant cancelledAt,
                                   UUID cancelledBy, String reason, BookedPrice bookedPrice) {

        /** A booking that had no recorded price. */
        public CancelledBooking(UUID carrierId, String waybillNo, String vehiclePlate, String driverName,
                                String driverPhone, Instant bookedAt, UUID bookedBy, Instant cancelledAt,
                                UUID cancelledBy, String reason) {
            this(carrierId, waybillNo, vehiclePlate, driverName, driverPhone, bookedAt, bookedBy, cancelledAt,
                    cancelledBy, reason, null);
        }
    }

    /**
     * <b>What a booking cost</b> (VC-11, VC-12; HOP-DONG-API §1.9-§1.10): before this the price a vehicle was booked at
     * was recorded nowhere, so a trip could not be set against its budget or the shipping fee. The price is excluding
     * VAT - an API carrier's estimate of the planned vehicle at booking time less its VAT ({@code vat}), or the price
     * the dispatcher agreed with a carrier booked by hand (O-8, no VAT recorded) - with the trip's budget, whether every
     * carton had one, the threshold read and the approved review that let a price at or above it through. It is the
     * booking's: a booking taken off takes it along into its history, and a booking made again replaces it. The
     * estimate of a quote is never a customer price; this is a cost, never shown to the customer.
     *
     * <p>A trip that is not checked (budget NONE or PARTIAL) booked through an API carrier that gave no price records
     * {@code source} UNAVAILABLE with no price (review fix 2026-12-01): the P&L tells it from a booking of before the
     * change, which has no record at all.</p>
     *
     * <p>Stated again as {@code ck_dispatch_load_booked_price} (V20270204000420, V20270204000430).</p>
     *
     * @param price           excluding VAT; null exactly when {@code source} is UNAVAILABLE
     * @param freightBudget   {@code B_L}; null exactly when {@code budgetStatus} is NONE
     * @param overrunReviewId the approved review covering a price at or above the threshold; null otherwise
     */
    public record BookedPrice(java.math.BigDecimal price, java.math.BigDecimal vat,
                              FreightOverrunRule.PriceSource source, Instant at, java.math.BigDecimal freightBudget,
                              LoadFreightBudget.Status budgetStatus, java.math.BigDecimal thresholdPercent,
                              UUID overrunReviewId) {

        public BookedPrice {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(budgetStatus, "budgetStatus");
            Objects.requireNonNull(thresholdPercent, "thresholdPercent");
            if ((price == null) != (source == FreightOverrunRule.PriceSource.UNAVAILABLE)) {
                throw new IllegalArgumentException("a price exactly when its source is not UNAVAILABLE");
            }
            if (price == null && (vat != null || overrunReviewId != null
                    || budgetStatus == LoadFreightBudget.Status.FULL)) {
                throw new IllegalArgumentException("no price only for an unchecked trip, with no VAT and no approval");
            }
            if (price != null && price.signum() < 0 || vat != null && vat.signum() < 0) {
                throw new IllegalArgumentException("a price and its VAT are not negative");
            }
            if (vat != null && source != FreightOverrunRule.PriceSource.CARRIER_ESTIMATE) {
                throw new IllegalArgumentException("only a carrier's estimate carries VAT: a typed price is without");
            }
            if ((budgetStatus == LoadFreightBudget.Status.NONE) != (freightBudget == null)) {
                throw new IllegalArgumentException("a trip budget exactly when the status is not NONE");
            }
        }
    }

    private DispatchLoad(Snapshot s) {
        this.id = Objects.requireNonNull(s.id(), "id");
        this.code = Objects.requireNonNull(s.code(), "code");
        this.requestId = Objects.requireNonNull(s.requestId(), "requestId");
        this.warehouseId = Objects.requireNonNull(s.warehouseId(), "warehouseId");
        this.carrierId = s.carrierId();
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
     * A vehicle of a confirmed load plan (09 §4.2 step 4-5, SCRUM-287 PR D): PLANNED - no carrier or vehicle yet. The plan's confirmation puts its shipments on the manifest ({@link #addShipment}); booking,
     * loading and the signature follow (SCRUM-392).
     */
    public static DispatchLoad planFullTruckload(UUID id, String code, UUID requestId, UUID warehouseId,
                                                 UUID loadPlanVehicleId) {
        Objects.requireNonNull(loadPlanVehicleId, "a full-truckload load is a vehicle of a load plan");
        return new DispatchLoad(new Snapshot(id, code, requestId, warehouseId, null, loadPlanVehicleId, null, null,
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
        // A shipment may span the vehicles of its plan (LP-3): the caller leaves those out of otherLoadCode, so what
        // is left is a load of another plan.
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
     * The shipment's order was cancelled before the handover (08 BR-05, 09 edge "đơn bị huỷ khi kiện đã nằm trong kế
     * hoạch chuyến xe"): off the manifest. On a vehicle being loaded, its parcels already scanned on board are to be
     * unloaded ({@link #confirmUnload}) before the vehicle may leave; before loading there are none. Not on it, or the
     * load is no longer open: nothing changes.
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

    // ---- the booking (09 §4.2 step 5) ------------------------------------------------------------------------------

    /**
     * The vehicle was booked with a carrier outside the system and is recorded here (09 §4.2 step 5 assumption: plate
     * and driver may be known now or at the signature): PLANNED → VEHICLE_BOOKED. Booked again before loading, with the
     * same carrier (BR-16): the booking's details are replaced; the same details again change nothing.
     *
     * @return whether it changed the load
     */
    public boolean book(UUID carrier, String plate, String driver, String phone, UUID by, Instant at) {
        return book(carrier, plate, driver, phone, null, by, at);
    }

    /**
     * {@link #book(UUID, String, String, String, UUID, Instant)}, with the waybill number when the carrier gave it at
     * booking (09 §4.2 step 6: "nhập biển số / tài xế / mã vận đơn nếu đã có"). Left null, the number the load has is
     * kept. Booked again, it is with the same carrier: BR-16 changes the carrier only through a cancelled booking.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a malformed number; {@code LOAD_CARRIER_CHANGE_NEEDS_CANCEL}
     *         for another carrier while one is booked
     */
    public boolean book(UUID carrier, String plate, String driver, String phone, String waybill, UUID by,
                        Instant at) {
        return book(carrier, plate, driver, phone, waybill, by, at, null);
    }

    /**
     * {@link #book(UUID, String, String, String, String, UUID, Instant)} with what the booking cost (VC-11): booked again
     * before loading, the price and the budget it was checked against are replaced with the new booking's - a booking
     * with the same details at another price is a change. Null records no price (a trip with no budget whose carrier
     * gave no estimate).
     */
    public boolean book(UUID carrier, String plate, String driver, String phone, String waybill, UUID by,
                        Instant at, BookedPrice price) {
        requireBookable(carrier);
        String number = waybill == null ? (carrier.equals(carrierId) ? waybillNo : null) : waybill(waybill);
        if (status == LoadStatus.VEHICLE_BOOKED && carrier.equals(carrierId)
                && Objects.equals(trimmed(plate), vehiclePlate) && Objects.equals(trimmed(driver), driverName)
                && Objects.equals(trimmed(phone), driverPhone) && Objects.equals(number, waybillNo)
                && samePrice(price, bookedPrice)) {
            return false;
        }
        carrierId = carrier;
        bookedPrice = price;
        vehiclePlate = trimmed(plate);
        driverName = trimmed(driver);
        driverPhone = trimmed(phone);
        waybillNo = number;
        bookedAt = at;
        bookedBy = Objects.requireNonNull(by);
        status = LoadStatus.VEHICLE_BOOKED;
        return true;
    }

    /**
     * The carrier's waybill number for this vehicle, with the vehicle's plate and driver when known (09 §4.4: typed, or
     * imported from the system's file template). Recorded once a carrier is booked; before the vehicle leaves, the
     * dispatcher may change it, with the plate and driver; after it left it is a correction of the number alone, and
     * says why (BR-24 - who may make it is the service's check): the plate and driver are on the signed manifest. A
     * plate, driver or phone left null keeps the one recorded. The same values again change nothing.
     *
     * @return whether it changed the load
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} when no carrier is booked (PLANNED) or the load is
     *         CANCELLED; {@code VALIDATION_FAILED} for a malformed number, a correction without a reason, or one that
     *         changes the plate or driver
     */
    public boolean recordWaybill(String waybill, String plate, String driver, String phone, String reason) {
        requireWaybillRecordable();
        String number = waybill(waybill);
        String newPlate = plate == null ? vehiclePlate : trimmed(plate);
        String newDriver = driver == null ? driverName : trimmed(driver);
        String newPhone = phone == null ? driverPhone : trimmed(phone);
        if (number.equals(waybillNo) && Objects.equals(newPlate, vehiclePlate)
                && Objects.equals(newDriver, driverName) && Objects.equals(newPhone, driverPhone)) {
            return false;
        }
        if (status == LoadStatus.DISPATCHED && trimmed(reason) == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Load %s has left the warehouse: correcting its "
                    + "waybill says why").formatted(code));
        }
        // The plate and driver are on the manifest both sides signed: a correction changes the carrier's number only.
        if (status == LoadStatus.DISPATCHED && (!Objects.equals(newPlate, vehiclePlate)
                || !Objects.equals(newDriver, driverName) || !Objects.equals(newPhone, driverPhone))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Load %s left with the vehicle on its signed "
                    + "manifest: a correction changes the waybill number only").formatted(code));
        }
        waybillNo = number;
        vehiclePlate = newPlate;
        driverName = newDriver;
        driverPhone = newPhone;
        return true;
    }

    /**
     * A driver took the carrier's order (an API carrier's webhook, kltn-docs 09 §4.5 "tài xế nhận đơn"): the driver's
     * name and phone go on the load while its vehicle is booked or loading. Only what the carrier sends is written: a
     * name or phone it leaves out keeps the one recorded (a name typed by the dispatcher survives a phone-only event;
     * a driver given back comes off through {@link #carrierReleasedDriver}). The plate is not touched: the carrier
     * sends none, and it is given at the handover.
     *
     * @return whether it changed anything
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} with no vehicle booked, or once the vehicle left with
     *         another driver on its signed manifest
     */
    public boolean carrierAssignedDriver(String driver, String phone) {
        String name = trimmed(driver) != null ? trimmed(driver) : driverName;
        String number = trimmed(phone) != null ? trimmed(phone) : driverPhone;
        if (status == LoadStatus.DISPATCHED && Objects.equals(name, driverName) && Objects.equals(number, driverPhone)) {
            return false;
        }
        requireVehicleExpected("a driver taking the order");
        if (Objects.equals(name, driverName) && Objects.equals(number, driverPhone)) {
            return false;
        }
        driverName = name;
        driverPhone = number;
        return true;
    }

    /**
     * The driver gave the carrier's order back and the carrier looks for another (09 §4.5 "tài xế huỷ sau khi nhận"):
     * the driver comes off the load, the event log keeping who it was.
     *
     * @return whether there was a driver to take off
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} once the vehicle left, or with no vehicle booked
     */
    public boolean carrierReleasedDriver() {
        requireVehicleExpected("a driver giving the order back");
        if (driverName == null && driverPhone == null) {
            return false;
        }
        driverName = null;
        driverPhone = null;
        return true;
    }

    /**
     * The driver's name (and phone) typed on a booked or loading vehicle: for a load whose carrier does not send the
     * driver - or has not yet, as an API carrier's webhook does when a driver takes the order (09 §4.5) - and the
     * handover is refused without one ({@code LOAD_DRIVER_MISSING}). It is the driver alone: the waybill number, which an
     * API carrier's booking gives, is not touched. A phone left null keeps the one recorded; the carrier's webhook
     * may replace what is typed. The same values again change nothing.
     *
     * @return whether it changed the load
     * @throws BusinessException {@code VALIDATION_FAILED} for a blank name; {@code INVALID_LOAD_TRANSITION} with no
     *         vehicle booked, or once the vehicle left (the driver is on its signed manifest)
     */
    public boolean recordDriver(String driver, String phone) {
        String name = trimmed(driver);
        if (name == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The driver's name is required",
                    List.of(com.stockflow.common.api.FieldError.of("driverName", "must not be blank")));
        }
        requireVehicleExpected("a driver being recorded");
        String number = trimmed(phone) != null ? trimmed(phone) : driverPhone;
        if (name.equals(driverName) && Objects.equals(number, driverPhone)) {
            return false;
        }
        driverName = name;
        driverPhone = number;
        return true;
    }

    private void requireVehicleExpected(String what) {
        if (status != LoadStatus.VEHICLE_BOOKED && status != LoadStatus.LOADING) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, "Load %s is %s: %s is not expected now"
                    .formatted(code, status, what));
        }
    }

    /**
     * A waybill number can be recorded on this load at all: a carrier is booked and the load is live or left.
     *
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} when no carrier is booked (PLANNED) or it is CANCELLED
     */
    public void requireWaybillRecordable() {
        if (status == LoadStatus.PLANNED || status == LoadStatus.CANCELLED || carrierId == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, (status == LoadStatus.CANCELLED
                    ? "Load %s is cancelled: a waybill number is recorded on a live load"
                    : "Load %s has no carrier booked yet: book the vehicle first").formatted(code));
        }
    }

    /**
     * The load can be booked with {@code carrier} now: before loading, nothing left to scan off, and the same carrier as
     * a booking it holds (BR-16). What {@link #book} refuses first - the service asks it before it checks the price
     * (VC-12), so a load that cannot be booked at all says so rather than talking of its budget.
     *
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION}, {@code LOAD_UNLOAD_PENDING},
     *         {@code LOAD_CARRIER_CHANGE_NEEDS_CANCEL}
     */
    public void requireBookable(UUID carrier) {
        Objects.requireNonNull(carrier, "the carrier the vehicle is booked with");
        if (status != LoadStatus.PLANNED && status != LoadStatus.VEHICLE_BOOKED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION,
                    "Load %s is %s; a vehicle is booked before loading starts".formatted(code, status));
        }
        requireNothingToUnload("be booked again");
        if (status == LoadStatus.VEHICLE_BOOKED && !carrier.equals(carrierId)) {
            // BR-16: the carrier is changed only by cancelling the booking, with its reason, and booking again.
            throw new BusinessException(ErrorCode.LOAD_CARRIER_CHANGE_NEEDS_CANCEL, ("Load %s is booked with another "
                    + "carrier: cancel that booking, saying why, then book the new one (09 BR-16)").formatted(code));
        }
    }

    /**
     * The same price, budget and approval - the time it was recorded aside, which a booking made again moves. Amounts
     * by value, never by {@code equals}: a price read back from NUMERIC(19,4) has four decimals, the one just worked
     * out none, and {@code equals} would call the same booking a change (review fix 2026-12-01).
     */
    static boolean samePrice(BookedPrice a, BookedPrice b) {
        if (a == null || b == null) {
            return a == b;
        }
        return sameAmount(a.price(), b.price()) && sameAmount(a.vat(), b.vat()) && a.source() == b.source()
                && sameAmount(a.freightBudget(), b.freightBudget()) && a.budgetStatus() == b.budgetStatus()
                && sameAmount(a.thresholdPercent(), b.thresholdPercent())
                && Objects.equals(a.overrunReviewId(), b.overrunReviewId());
    }

    private static boolean sameAmount(java.math.BigDecimal a, java.math.BigDecimal b) {
        return a == null || b == null ? a == b : a.compareTo(b) == 0;
    }

    /** {@code raw}, trimmed, when it is a waybill number; otherwise {@code VALIDATION_FAILED}. */
    private static String waybill(String raw) {
        String number = trimmed(raw);
        if (number == null || !WAYBILL.matcher(number).matches()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A waybill number is 1-64 printable characters, "
                    + "no spaces", List.of(com.stockflow.common.api.FieldError.of("waybillNo",
                    "1-64 printable characters, no spaces")));
        }
        return number;
    }

    /**
     * The booking fell through before loading started (the carrier cancelled, another vehicle is booked instead):
     * VEHICLE_BOOKED → PLANNED, the carrier, vehicle and waybill number cleared - kept as a {@link CancelledBooking}
     * for the store to write into the load's booking history (09 §4.2 step 6) - the reason kept. PLANNED already:
     * nothing changes.
     *
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} once loading started; {@code VALIDATION_FAILED} without a
     *         reason
     */
    public boolean cancelBooking(String reason, UUID by, Instant at) {
        if (status == LoadStatus.PLANNED) {
            return false;
        }
        if (status != LoadStatus.VEHICLE_BOOKED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s; a booking is cancelled "
                    + "only before loading starts").formatted(code, status));
        }
        String why = trimmed(reason);
        if (why == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Cancelling a booking says why");
        }
        cancelledBookings.add(new CancelledBooking(carrierId, waybillNo, vehiclePlate, driverName, driverPhone,
                bookedAt, bookedBy, at, by, why, bookedPrice));
        // VC-11: the price is the booking's and leaves with it (ck_dispatch_load_price_planned: none while PLANNED).
        bookedPrice = null;
        carrierId = null;
        vehiclePlate = null;
        driverName = null;
        driverPhone = null;
        waybillNo = null;
        bookedAt = null;
        bookedBy = null;
        bookingCancelledAt = at;
        bookingCancelledBy = by;
        bookingCancelReason = why;
        status = LoadStatus.PLANNED;
        return true;
    }

    /**
     * The carrier cancelled its order before the pickup (09 §4.5 table "Đơn bị huỷ (trước khi lấy hàng)": a load not
     * signed for goes back to PLANNED, its booking cleared, the history kept by the caller; RTM-LOADCANCEL 18/11). From
     * VEHICLE_BOOKED, or from LOADING (RTM-LOADCANCEL2, 19/11): the load keeps its manifest and its plan's layout, the
     * parcels scanned on are taken off the count (none loaded any more) and are to be scanned off back to the dispatch
     * area ({@link #confirmUnload}) before the vehicle is booked again.
     *
     * @return whether it changed the load
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} in any other status
     */
    public boolean carrierCancelledBooking(String reason, Instant at) {
        if (status == LoadStatus.LOADING) {
            String why = Objects.requireNonNullElse(trimmed(reason), "The carrier cancelled the order");
            for (Loaded parcel : List.copyOf(loaded.values())) {
                if (parcel.active()) {
                    loaded.put(parcel.packageId(), unloaded(parcel, null, at));
                    Unload earlier = unloads.get(parcel.packageId());
                    if (earlier == null || !earlier.pending()) {
                        unloads.put(parcel.packageId(), new Unload(parcel.packageId(), parcel.shipmentId(), why, at,
                                null, null));
                    }
                }
            }
            status = LoadStatus.VEHICLE_BOOKED;
            loadingStartedAt = null;
            loadingStartedBy = null;
        }
        return cancelBooking(reason, null, at);
    }

    /**
     * RTM-LOADCANCEL2: parcels left on a truck whose order the carrier cancelled are scanned off back to the dispatch
     * area first ({@code LOAD_UNLOAD_PENDING}).
     */
    private void requireNothingToUnload(String what) {
        if (status.isOpen() && !pendingUnloads().isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_UNLOAD_PENDING, ("Load %s still has %d parcel(s) to scan off "
                    + "the vehicle before it can %s").formatted(code, pendingUnloads().size(), what));
        }
    }

    /**
     * The bookings cancelled since this load was read, handed over once: the store writes each into the load's booking
     * history as it saves the load.
     */
    public List<CancelledBooking> takeCancelledBookings() {
        List<CancelledBooking> out = List.copyOf(cancelledBookings);
        cancelledBookings.clear();
        return out;
    }

    /** The booked vehicle arrived and loading starts (BR-14: its plan is locked from now on). LOADING already: no-op. */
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
     * Both sides sign the manifest (09 §4.2 step 5): DISPATCHED. Every shipment on it leaves with all its parcels
     * ({@code parcelsByShipment}: the sealed parcels each one has) - one with a parcel not scanned is refused,
     * naming the parcels ({@code LOAD_NOT_FULLY_LOADED}): the plan placed them on this vehicle. The driver's name and
     * the vehicle plate are on the manifest, and the carrier's waybill number is required ({@code LOAD_WAYBILL_MISSING};
     * 09 BR-23). So is the driver's name ({@code LOAD_DRIVER_MISSING}, owner decision WF4-DRIVER 12/11): it is on the
     * load before the signature - booked, typed, sent by the carrier's webhook or recorded by
     * {@link #recordDriver} - and the carrier's representative who signs is never taken for the driver. Already
     * dispatched: nothing changes.
     *
     * @return the shipments to hand over, in the order they were put on; empty when it was dispatched before
     */
    public List<UUID> handOver(Handover handover, Map<UUID, Set<UUID>> parcelsByShipment,
                               Map<UUID, String> labels, UUID by, Instant at) {
        return handOver(handover, parcelsByShipment, labels, Map.of(), by, at);
    }

    /**
     * As {@link #handOver(Handover, Map, Map, UUID, Instant)}, with the version each carton's shipping label has now
     * ({@code labelVersions}, by package; absent or 0 for a parcel with no label): every carton on the vehicle must have been
     * scanned at that version, else {@code HANDOVER_LABEL_RESCAN_NEEDED} names the label codes still to scan (09 BR-18,
     * LC-REPRINT-XE).
     */
    public List<UUID> handOver(Handover handover, Map<UUID, Set<UUID>> parcelsByShipment,
                               Map<UUID, String> labels, Map<UUID, Integer> labelVersions, UUID by, Instant at) {
        if (status == LoadStatus.DISPATCHED) {
            return List.of();
        }
        requireLoading("be handed over");
        List<Unload> pending = pendingUnloads();
        if (!pending.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_UNLOAD_PENDING, ("Load %s still carries %d parcel(s) of a "
                    + "cancelled order: unload them first").formatted(code, pending.size()),
                    pending.stream().map(u -> com.stockflow.common.api.FieldError.of("packageId",
                            u.packageId().toString())).toList());
        }
        if (!handover.signed()) {
            throw new BusinessException(ErrorCode.HANDOVER_NOT_SIGNED,
                    "Both sides sign the manifest of load %s before it leaves".formatted(code));
        }
        if (waybillNo == null) {
            throw new BusinessException(ErrorCode.LOAD_WAYBILL_MISSING, ("Load %s has no waybill number: record the "
                    + "carrier's number before the driver signs").formatted(code));
        }
        if (driverName == null) {
            throw new BusinessException(ErrorCode.LOAD_DRIVER_MISSING, ("Load %s has no driver name: record the "
                    + "driver before the driver signs").formatted(code));
        }
        String representative = trimmed(handover.carrierRepresentative());
        String plate = trimmed(handover.vehiclePlate()) != null ? trimmed(handover.vehiclePlate()) : vehiclePlate;
        if (representative == null || plate == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "The manifest names who signed for the carrier and the vehicle plate");
        }
        List<UUID> leaving = members.values().stream().filter(Member::active).map(Member::shipmentId).toList();
        if (leaving.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_EMPTY, "Load %s has no shipment on its manifest".formatted(code));
        }
        List<String> missing = new ArrayList<>();
        for (UUID shipmentId : leaving) {
            for (UUID packageId : parcelsByShipment.getOrDefault(shipmentId, Set.of())) {
                Loaded parcel = loaded.get(packageId);
                if (parcel == null || !parcel.active()) {
                    missing.add(labels.getOrDefault(packageId, packageId.toString()));
                }
            }
            if (parcelsByShipment.getOrDefault(shipmentId, Set.of()).isEmpty()) {
                throw new BusinessException(ErrorCode.PACKAGE_NOT_READY,
                        "A shipment on load %s has no sealed parcel".formatted(code));
            }
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_NOT_FULLY_LOADED, "Not scanned onto the vehicle yet: %s. Scan "
                    .formatted(String.join(", ", missing.stream().sorted().toList()))
                    + "them: the plan placed them on this vehicle");
        }
        List<String> rescan = new ArrayList<>();
        for (Loaded parcel : loaded.values()) {
            int current = labelVersions.getOrDefault(parcel.packageId(), 0);
            if (parcel.active() && current > 0 && !Objects.equals(parcel.scannedLabelVersion(), current)) {
                rescan.add(ShippingLabelCode.format(labels.getOrDefault(parcel.packageId(),
                        parcel.packageId().toString()), current));
            }
        }
        if (!rescan.isEmpty()) {
            List<String> sorted = rescan.stream().sorted().toList();
            throw new BusinessException(ErrorCode.HANDOVER_LABEL_RESCAN_NEEDED, ("%d carton(s) on load %s have a label "
                    + "printed again that is not scanned yet: %s").formatted(sorted.size(), code,
                    String.join(", ", sorted)), List.of(), Map.of("labelCodes", sorted));
        }
        status = LoadStatus.DISPATCHED;
        carrierRepresentative = representative;
        vehiclePlate = plate;
        driverPhone = trimmed(handover.driverPhone()) != null ? trimmed(handover.driverPhone()) : driverPhone;
        signatureRef = trimmed(handover.signatureRef());
        handoverNote = trimmed(handover.note());
        dispatchedAt = at;
        dispatchedBy = Objects.requireNonNull(by);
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
                    + "is cancelled under control (before loading: cancel its booking, or reopen or cancel the "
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
     * @throws BusinessException {@code INVALID_LOAD_TRANSITION} for any status but PLANNED (a booked
     *         vehicle has its booking cancelled first; one loading is called off under control);
     *         {@code VALIDATION_FAILED} without a code or a note
     * @return whether it changed the load
     */
    public boolean dropFromPlan(UnloadReasonCode reasonCode, String note, UUID by, Instant at) {
        if (status == LoadStatus.CANCELLED && cancelReasonCode != null) {
            return false;
        }
        if (status != LoadStatus.PLANNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s; only a vehicle still "
                    + "PLANNED is dropped from its plan (a booked vehicle: cancel its booking first; one being loaded: "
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
        return new Snapshot(id, code, requestId, warehouseId, carrierId, loadPlanVehicleId, vehiclePlate,
                driverName, driverPhone, status, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelledBy, cancelReason,
                version, List.copyOf(members.values()), List.copyOf(loaded.values()), bookedAt, bookedBy,
                bookingCancelledAt, bookingCancelledBy, bookingCancelReason, List.copyOf(unloads.values()),
                cancelReasonCode, waybillNo, bookedPrice);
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
    public UUID carrierId() { return carrierId; }
    public String waybillNo() { return waybillNo; }
    public Instant bookedAt() { return bookedAt; }
    /** VC-11: what the booking cost, or null. */
    public BookedPrice bookedPrice() { return bookedPrice; }
    /** The load-plan vehicle this load is (SCRUM-287 PR D); null only for a load of the parcel shipping removed. */
    public UUID loadPlanVehicleId() { return loadPlanVehicleId; }
    public LoadStatus status() { return status; }
    public long version() { return version; }
    public UnloadReasonCode cancelReasonCode() { return cancelReasonCode; }
    public Instant dispatchedAt() { return dispatchedAt; }
    public UUID dispatchedBy() { return dispatchedBy; }
}
