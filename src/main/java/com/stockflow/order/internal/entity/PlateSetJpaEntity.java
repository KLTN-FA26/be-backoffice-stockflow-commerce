package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * {@code ordering.plate_set} (V20270420000800; KE-HOACH 3.11.3): the table mapping and nothing else. The rules are the
 * {@code PlateSet} aggregate's; {@link #apply} copies what a move changed - status, keeper, the day it was made, cost,
 * extension, retirement - and the columns a set never changes are not updatable. {@code base_set_id} is updatable
 * for one move only: a set built on a base adopting that base's remake ({@link #adoptBase}; owner decision D3,
 * {@code tg_plate_set_base_adopted}); {@code based_on_set_id}, the set a remake replaces, never changes
 * (V20270420002800, SOAT-CODE-9 #2). {@code cost} is null while the price list has no price for the set, and
 * {@code unit_price} is set exactly while the cost came from that list.
 */
@Entity
@Table(name = "plate_set", schema = "ordering")
public class PlateSetJpaEntity extends BaseEntity {

    @Column(name = "method_code", nullable = false, updatable = false, length = 32) private String methodCode;
    @Column(name = "plate_reuse", nullable = false, updatable = false, length = 16) private String plateReuse;
    @Column(name = "plate_count", nullable = false, updatable = false) private short plateCount;
    @Column(name = "cost", precision = 19, scale = 0) private BigDecimal cost;
    @Column(name = "unit_price", precision = 19, scale = 0) private BigDecimal unitPrice;
    @Column(name = "cause", nullable = false, updatable = false, length = 24) private String cause;
    // Written at birth, and once more only when an order cancelled after the plates were made leaves the making to the
    // company (SOAT-CODE-14 M3, bearAfterCancellation; tg_plate_set_transition).
    @Column(name = "company_borne", nullable = false) private boolean companyBorne;
    @Column(name = "fee_order_id") private UUID feeOrderId;
    @Column(name = "fee_state", nullable = false, length = 16) private String feeState;
    @Column(name = "borne_for_quote_id", updatable = false) private UUID borneForQuoteId;
    @Column(name = "borne_for_order_id", updatable = false) private UUID borneForOrderId;
    @Column(name = "borne_reason", length = 32) private String borneReason;
    @Column(name = "borne_after_order_id") private UUID borneAfterOrderId;
    @Column(name = "borne_amount", precision = 19, scale = 0) private BigDecimal borneAmount;
    @Column(name = "borne_at") private java.time.Instant borneAt;
    @Column(name = "origin_snapshot_id", updatable = false) private UUID originSnapshotId;
    @Column(name = "based_on_set_id", updatable = false) private UUID basedOnSetId;
    @Column(name = "base_set_id") private UUID baseSetId;
    @Column(name = "status", nullable = false, length = 16) private String status;
    @Column(name = "holder_workshop_id") private UUID holderWorkshopId;
    @Column(name = "made_on") private LocalDate madeOn;
    @Column(name = "extended_until") private LocalDate extendedUntil;
    @Column(name = "extended_units") private Long extendedUnits;
    @Column(name = "retired_kind", length = 32) private String retiredKind;
    @Column(name = "retired_reason", length = 500) private String retiredReason;
    @Column(name = "retired_by") private UUID retiredBy;
    @Column(name = "retired_at") private Instant retiredAt;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "entered_by", updatable = false) private UUID enteredBy;
    @Column(name = "entered_at", nullable = false, updatable = false) private Instant enteredAt;

    protected PlateSetJpaEntity() {
    }

    @SuppressWarnings("java:S107") // one argument per column written once
    public PlateSetJpaEntity(UUID id, String methodCode, String plateReuse, int plateCount, String cause,
                             boolean companyBorne, UUID originSnapshotId, UUID basedOnSetId, UUID baseSetId,
                             String note, UUID enteredBy, Instant enteredAt) {
        super(id);
        this.methodCode = methodCode;
        this.plateReuse = plateReuse;
        this.plateCount = (short) plateCount;
        this.cause = cause;
        this.companyBorne = companyBorne;
        this.originSnapshotId = originSnapshotId;
        this.basedOnSetId = basedOnSetId;
        this.baseSetId = baseSetId;
        this.note = note;
        this.enteredBy = enteredBy;
        this.enteredAt = enteredAt;
    }

    /** What a move of the set changed. */
    @SuppressWarnings("java:S107") // one argument per column a move changes
    public void apply(String status, BigDecimal cost, BigDecimal unitPrice, UUID feeOrderId, String feeState,
                      UUID holderWorkshopId, LocalDate madeOn, LocalDate extendedUntil, Long extendedUnits, String retiredKind,
                      String retiredReason, UUID retiredBy, Instant retiredAt) {
        this.status = status;
        this.cost = cost;
        this.unitPrice = unitPrice;
        this.feeOrderId = feeOrderId;
        this.feeState = feeState;
        this.holderWorkshopId = holderWorkshopId;
        this.madeOn = madeOn;
        this.extendedUntil = extendedUntil;
        this.extendedUnits = extendedUnits;
        this.retiredKind = retiredKind;
        this.retiredReason = retiredReason;
        this.retiredBy = retiredBy;
        this.retiredAt = retiredAt;
    }

    /**
     * SOAT-CODE-12 F3: the quote, or the order, a company-borne remake of expired plates is borne for - written once, at
     * birth ({@code ck_plate_set_expiry_standing}, {@code tg_plate_set_expired_borne}).
     */
    public void bearFor(UUID quoteId, UUID orderId) {
        this.borneForQuoteId = quoteId;
        this.borneForOrderId = orderId;
    }

    /**
     * SOAT-CODE-14 M3, SOAT-CODE-15 P1/P3: the company bears {@code amount} of this made set's making after order
     * {@code orderId}, which carried it, was cancelled at {@code at} with a fee that did not cover it - once
     * ({@code ck_plate_set_borne_reason}, {@code tg_plate_set_transition}).
     */
    public void bearAfterCancellation(UUID orderId, BigDecimal amount, java.time.Instant at) {
        this.companyBorne = true;
        this.borneReason = "CARRIER_CANCELLED_AFTER_MADE";
        this.borneAfterOrderId = orderId;
        this.borneAmount = amount;
        this.borneAt = at;
    }

    /** A set built on a base prints with that base's remake from now on ({@code PlateSet.baseAdopted}). */
    public void adoptBase(UUID remadeBaseId) {
        this.baseSetId = remadeBaseId;
    }

    public String getMethodCode() { return methodCode; }
    public String getPlateReuse() { return plateReuse; }
    public int getPlateCount() { return plateCount; }
    public BigDecimal getCost() { return cost; }
    public BigDecimal getUnitPrice() { return unitPrice; }
    public String getCause() { return cause; }
    public boolean isCompanyBorne() { return companyBorne; }
    public UUID getFeeOrderId() { return feeOrderId; }
    public String getFeeState() { return feeState; }
    public UUID getBorneForQuoteId() { return borneForQuoteId; }
    public UUID getBorneForOrderId() { return borneForOrderId; }
    public String getBorneReason() { return borneReason; }
    public UUID getBorneAfterOrderId() { return borneAfterOrderId; }
    public BigDecimal getBorneAmount() { return borneAmount; }
    public java.time.Instant getBorneAt() { return borneAt; }
    public UUID getOriginSnapshotId() { return originSnapshotId; }
    public UUID getBasedOnSetId() { return basedOnSetId; }
    public UUID getBaseSetId() { return baseSetId; }
    public String getStatus() { return status; }
    public UUID getHolderWorkshopId() { return holderWorkshopId; }
    public LocalDate getMadeOn() { return madeOn; }
    public LocalDate getExtendedUntil() { return extendedUntil; }
    public Long getExtendedUnits() { return extendedUnits; }
    public String getRetiredKind() { return retiredKind; }
    public String getRetiredReason() { return retiredReason; }
    public UUID getRetiredBy() { return retiredBy; }
    public Instant getRetiredAt() { return retiredAt; }
    public String getNote() { return note; }
    public UUID getEnteredBy() { return enteredBy; }
    public Instant getEnteredAt() { return enteredAt; }
}
