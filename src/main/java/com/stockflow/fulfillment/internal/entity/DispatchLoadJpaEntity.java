package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.UnloadReasonCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of a trip's header (table {@code fulfillment.dispatch_load}). Not the domain model: {@link DispatchLoad}
 * holds the rules; the store copies between the two. {@code shipment_count} follows what is on the manifest, so a
 * shipment added or taken off moves the row's version: the version the handover is sent against is the load as the
 * dispatcher saw it. {@code package_count} follows the parcels scanned onto the vehicle on a load that was scanned
 * (before 04/12/2026), and is the parcels the plan placed on it once it is handed over.
 */
@Entity
@Table(name = "dispatch_load", schema = "fulfillment")
public class DispatchLoadJpaEntity extends BaseEntity {

    @Column(name = "code", nullable = false, updatable = false, length = 64) private String code;
    @Column(name = "request_id", nullable = false, updatable = false) private UUID requestId;
    @Column(name = "warehouse_id", nullable = false, updatable = false) private UUID warehouseId;
    @Column(name = "load_plan_vehicle_id") private UUID loadPlanVehicleId;
    @Column(name = "vehicle_plate", length = 20) private String vehiclePlate;
    @Column(name = "driver_name", length = 120) private String driverName;
    @Column(name = "driver_phone", length = 32) private String driverPhone;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16) private LoadStatus status;
    @Column(name = "booked_at") private Instant bookedAt;
    @Column(name = "booked_by") private UUID bookedBy;
    @Column(name = "booking_cancelled_at") private Instant bookingCancelledAt;
    @Column(name = "booking_cancelled_by") private UUID bookingCancelledBy;
    @Column(name = "booking_cancel_reason", length = 500) private String bookingCancelReason;
    @Column(name = "loading_started_at") private Instant loadingStartedAt;
    @Column(name = "loading_started_by") private UUID loadingStartedBy;
    @Column(name = "dispatched_at") private Instant dispatchedAt;
    @Column(name = "dispatched_by") private UUID dispatchedBy;
    @Column(name = "carrier_representative", length = 120) private String carrierRepresentative;
    @Column(name = "signature_ref", length = 255) private String signatureRef;
    @Column(name = "handover_note", length = 500) private String handoverNote;
    @Column(name = "shipment_count", nullable = false) private int shipmentCount;
    @Column(name = "package_count", nullable = false) private int packageCount;
    @Column(name = "cancelled_at") private Instant cancelledAt;
    @Column(name = "cancelled_by") private UUID cancelledBy;
    @Column(name = "cancel_reason", length = 500) private String cancelReason;
    /** SCRUM-474 UNLOAD-DESIGN point 7: set only by a controlled cancel (V20261102020000). */
    @Enumerated(EnumType.STRING)
    @Column(name = "cancel_reason_code", length = 20) private UnloadReasonCode cancelReasonCode;
    @Column(name = "waybill_no", length = 64) private String waybillNo;
    @Column(name = "booking_note", length = 500) private String bookingNote;
    // VC-11: the price agreed for the booking, excluding VAT, and when it was recorded; ck_dispatch_load_booked_price.
    @Column(name = "booked_price", precision = 19, scale = 4) private BigDecimal bookedPrice;
    @Column(name = "booked_price_at") private Instant bookedPriceAt;
    // XR-2: the company's vehicle and driver on the trip; ck_dispatch_load_assignment_whole, tg_dispatch_load_assignment.
    @Column(name = "vehicle_id") private UUID vehicleId;
    @Column(name = "driver_user_id") private UUID driverUserId;
    @Column(name = "assigned_at") private Instant assignedAt;
    @Column(name = "assigned_by") private UUID assignedBy;
    @Column(name = "assignment_note", length = 500) private String assignmentNote;
    // BR-55 "Về kho": ck_dispatch_load_completed, tg_dispatch_load_completed (V20270330000200).
    @Column(name = "completed_at") private Instant completedAt;
    @Column(name = "completed_by") private UUID completedBy;
    @Column(name = "completed_on_behalf", nullable = false) private boolean completedOnBehalf;

    protected DispatchLoadJpaEntity() {
    }

    public DispatchLoadJpaEntity(DispatchLoad.Snapshot s) {
        super(s.id());
        this.code = s.code();
        this.requestId = s.requestId();
        this.warehouseId = s.warehouseId();
    }

    /** Everything that may change after the load was opened. */
    public void apply(DispatchLoad.Snapshot s) {
        this.bookingNote = s.bookingNote();
        this.loadPlanVehicleId = s.loadPlanVehicleId();
        this.vehiclePlate = s.vehiclePlate();
        this.driverName = s.driverName();
        this.driverPhone = s.driverPhone();
        this.status = s.status();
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
        this.shipmentCount = (int) s.members().stream().filter(DispatchLoad.Member::active).count();
        // From the handover on it is the parcels the plan placed on the vehicle (nobody scans them any more); before it,
        // and on a load handed over by scanning, what is scanned onto the vehicle.
        this.packageCount = s.parcelCount() != null ? s.parcelCount()
                : (int) s.loaded().stream().filter(DispatchLoad.Loaded::active).count();
        this.cancelledAt = s.cancelledAt();
        this.cancelledBy = s.cancelledBy();
        this.cancelReason = s.cancelReason();
        this.cancelReasonCode = s.cancelReasonCode();
        this.waybillNo = s.waybillNo();
        DispatchLoad.BookedPrice p = s.bookedPrice();
        this.bookedPrice = p == null ? null : p.price();
        this.bookedPriceAt = p == null ? null : p.at();
        DispatchLoad.Assignment a = s.assignment();
        this.vehicleId = a == null ? null : a.vehicleId();
        this.driverUserId = a == null ? null : a.driverUserId();
        this.assignedAt = a == null ? null : a.assignedAt();
        this.assignedBy = a == null ? null : a.assignedBy();
        this.assignmentNote = a == null ? null : a.note();
        DispatchLoad.Completion c = s.completion();
        this.completedAt = c == null ? null : c.at();
        this.completedBy = c == null ? null : c.by();
        this.completedOnBehalf = c != null && c.onBehalf();
    }

    /** BR-55: the trip's return to its warehouse, or null while it is not COMPLETED. */
    public DispatchLoad.Completion completion() {
        return completedAt == null ? null : new DispatchLoad.Completion(completedAt, completedBy, completedOnBehalf);
    }

    /**
     * Something the trip's screens show as part of it changed without a column of its own - a milestone of its journey
     * (09 §4.5): the row is stamped changed, and its version moves (the version the app and the screen send back).
     */
    public void touchedAt(Instant at) {
        touch(at);
    }

    /** XR-2: the vehicle and driver of the company on the trip, or null. */
    public DispatchLoad.Assignment assignment() {
        return vehicleId == null ? null
                : new DispatchLoad.Assignment(vehicleId, driverUserId, assignedAt, assignedBy, assignmentNote);
    }

    /** VC-11: the booking's price as recorded, or null (not booked, or booked before the price was recorded). */
    public DispatchLoad.BookedPrice bookedPrice() {
        return bookedPrice == null ? null : new DispatchLoad.BookedPrice(bookedPrice, bookedPriceAt);
    }

    public String getCode() { return code; }
    public UUID getRequestId() { return requestId; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getBookingNote() { return bookingNote; }
    public UUID getLoadPlanVehicleId() { return loadPlanVehicleId; }
    public String getVehiclePlate() { return vehiclePlate; }
    public String getDriverName() { return driverName; }
    public String getDriverPhone() { return driverPhone; }
    public LoadStatus getStatus() { return status; }
    public Instant getBookedAt() { return bookedAt; }
    public UUID getBookedBy() { return bookedBy; }
    public Instant getBookingCancelledAt() { return bookingCancelledAt; }
    public UUID getBookingCancelledBy() { return bookingCancelledBy; }
    public String getBookingCancelReason() { return bookingCancelReason; }
    public Instant getLoadingStartedAt() { return loadingStartedAt; }
    public UUID getLoadingStartedBy() { return loadingStartedBy; }
    public Instant getDispatchedAt() { return dispatchedAt; }
    public UUID getDispatchedBy() { return dispatchedBy; }
    public String getCarrierRepresentative() { return carrierRepresentative; }
    public String getSignatureRef() { return signatureRef; }
    public String getHandoverNote() { return handoverNote; }
    public int getShipmentCount() { return shipmentCount; }
    public int getPackageCount() { return packageCount; }
    public Instant getCancelledAt() { return cancelledAt; }
    public UUID getCancelledBy() { return cancelledBy; }
    public String getCancelReason() { return cancelReason; }
    public UnloadReasonCode getCancelReasonCode() { return cancelReasonCode; }
    public String getWaybillNo() { return waybillNo; }
    public UUID getVehicleId() { return vehicleId; }
    public UUID getDriverUserId() { return driverUserId; }
    public Instant getAssignedAt() { return assignedAt; }
    public UUID getAssignedBy() { return assignedBy; }
    public String getAssignmentNote() { return assignmentNote; }
    public Instant getCompletedAt() { return completedAt; }
    public UUID getCompletedBy() { return completedBy; }
    public boolean isCompletedOnBehalf() { return completedOnBehalf; }
}
