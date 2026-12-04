package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A booking taken off a load (table {@code fulfillment.load_booking_cancellation}; kltn-docs 09 §4.2 step 6: the
 * waybill number, plate, driver and note leave the load "nhưng vẫn lưu trong lịch sử"). Append-only: every column
 * is insert-only. {@code cancelledBy} is null when the system cancelled it.
 */
@Entity
@Table(name = "load_booking_cancellation", schema = "fulfillment")
public class LoadBookingCancellationJpaEntity extends BaseEntity {

    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Column(name = "waybill_no", length = 64, updatable = false) private String waybillNo;
    @Column(name = "vehicle_plate", length = 20, updatable = false) private String vehiclePlate;
    @Column(name = "driver_name", length = 120, updatable = false) private String driverName;
    @Column(name = "driver_phone", length = 32, updatable = false) private String driverPhone;
    @Column(name = "booked_at", updatable = false) private Instant bookedAt;
    @Column(name = "booked_by", updatable = false) private UUID bookedBy;
    @Column(name = "cancelled_at", nullable = false, updatable = false) private Instant cancelledAt;
    @Column(name = "cancelled_by", updatable = false) private UUID cancelledBy;
    @Column(name = "reason", nullable = false, length = 500, updatable = false) private String reason;
    @Column(name = "booking_note", length = 500, updatable = false) private String bookingNote;
    /** VC-11: the price of the booking taken off, as the load had it. */
    @Column(name = "booked_price", precision = 19, scale = 4, updatable = false) private java.math.BigDecimal bookedPrice;

    protected LoadBookingCancellationJpaEntity() {
    }

    public LoadBookingCancellationJpaEntity(UUID id, UUID loadId, DispatchLoad.CancelledBooking b) {
        super(id);
        this.loadId = loadId;
        this.bookingNote = b.bookingNote();
        this.waybillNo = b.waybillNo();
        this.vehiclePlate = b.vehiclePlate();
        this.driverName = b.driverName();
        this.driverPhone = b.driverPhone();
        this.bookedAt = b.bookedAt();
        this.bookedBy = b.bookedBy();
        this.cancelledAt = b.cancelledAt();
        this.cancelledBy = b.cancelledBy();
        this.reason = b.reason();
        if (b.bookedPrice() != null) {
            this.bookedPrice = b.bookedPrice().price();
        }
    }

    public UUID getLoadId() { return loadId; }
    public java.math.BigDecimal getBookedPrice() { return bookedPrice; }
}
