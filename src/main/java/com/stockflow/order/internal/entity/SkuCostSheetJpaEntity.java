package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.sku_cost_sheet} with its {@code sku_cost_break} rows (V20270420000200; ADR-0021): a customer SKU's unit
 * cost by carton break and its validity. Everything a sheet says is written once, at its insert, and never updated
 * ({@code tg_sku_cost_sheet_immutable}, {@code tg_sku_cost_break_append_only}); the only update is the one-way move to
 * SUPERSEDED ({@link #supersede}).
 *
 * <p>The breaks are an element collection written with the sheet in the same flush, after the sheet's insert - the
 * order {@code tg_sku_cost_break_born_with_sheet} asks for - and never touched again: nothing replaces the list, so
 * Hibernate never issues the delete-and-reinsert a changed element collection would, which the append-only trigger
 * would refuse.</p>
 */
@Entity
@Table(name = "sku_cost_sheet", schema = "ordering")
public class SkuCostSheetJpaEntity extends BaseEntity {

    /** One row of {@code ordering.sku_cost_break}. */
    @Embeddable
    public static class Break {

        @Column(name = "min_cartons", nullable = false, updatable = false)
        private int minCartons;

        @Column(name = "unit_cost", nullable = false, updatable = false, precision = 19, scale = 0)
        private BigDecimal unitCost;

        protected Break() {
        }

        public Break(int minCartons, BigDecimal unitCost) {
            this.minCartons = minCartons;
            this.unitCost = unitCost;
        }

        public int getMinCartons() { return minCartons; }
        public BigDecimal getUnitCost() { return unitCost; }
    }

    @Column(name = "customer_sku_id", nullable = false, updatable = false) private UUID customerSkuId;
    @Column(name = "sku", nullable = false, updatable = false, length = 64) private String sku;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "status", nullable = false, length = 16) private String status;
    @Column(name = "valid_from", nullable = false, updatable = false) private LocalDate validFrom;
    @Column(name = "valid_until", nullable = false, updatable = false) private LocalDate validUntil;
    @Column(name = "origin", nullable = false, updatable = false, length = 24) private String origin;
    @Column(name = "source_sheet_id", updatable = false) private UUID sourceSheetId;
    @Column(name = "copied_for_plate_set_id", updatable = false) private UUID copiedForPlateSetId;
    @Column(name = "entered_by", updatable = false) private UUID enteredBy;
    @Column(name = "entered_at", nullable = false, updatable = false) private Instant enteredAt;
    @Column(name = "superseded_at") private Instant supersededAt;
    @Column(name = "superseded_by_id") private UUID supersededById;
    @Column(name = "note", updatable = false, length = 500) private String note;
    /** V20270421000300: the pricing request whose line it costs, and the route version; null for SKU-level sheets. */
    @Column(name = "pricing_request_id", updatable = false) private UUID pricingRequestId;
    @Column(name = "pricing_request_route_id", updatable = false) private UUID pricingRequestRouteId;
    @Column(name = "closed_at") private Instant closedAt;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "sku_cost_break", schema = "ordering", joinColumns = @JoinColumn(name = "cost_sheet_id"))
    private List<Break> breaks = new ArrayList<>();

    protected SkuCostSheetJpaEntity() {
    }

    public SkuCostSheetJpaEntity(UUID id, UUID customerSkuId, String sku, UUID customerId, String status,
                                 LocalDate validFrom, LocalDate validUntil, String origin, UUID sourceSheetId,
                                 UUID copiedForPlateSetId, UUID enteredBy, Instant enteredAt, String note,
                                 List<Break> breaks) {
        this(id, customerSkuId, sku, customerId, status, validFrom, validUntil, origin, sourceSheetId,
                copiedForPlateSetId, enteredBy, enteredAt, note, breaks, null, null);
    }

    public SkuCostSheetJpaEntity(UUID id, UUID customerSkuId, String sku, UUID customerId, String status,
                                 LocalDate validFrom, LocalDate validUntil, String origin, UUID sourceSheetId,
                                 UUID copiedForPlateSetId, UUID enteredBy, Instant enteredAt, String note,
                                 List<Break> breaks, UUID pricingRequestId, UUID pricingRequestRouteId) {
        super(id);
        this.pricingRequestId = pricingRequestId;
        this.pricingRequestRouteId = pricingRequestRouteId;
        this.customerSkuId = customerSkuId;
        this.sku = sku;
        this.customerId = customerId;
        this.status = status;
        this.validFrom = validFrom;
        this.validUntil = validUntil;
        this.origin = origin;
        this.sourceSheetId = sourceSheetId;
        this.copiedForPlateSetId = copiedForPlateSetId;
        this.enteredBy = enteredBy;
        this.enteredAt = enteredAt;
        this.note = note;
        this.breaks.addAll(breaks);
    }

    /** The one update a sheet takes: replaced by {@code byId} at {@code at}. */
    public void supersede(UUID byId, Instant at) {
        this.status = "SUPERSEDED";
        this.supersededById = byId;
        this.supersededAt = at;
    }

    public UUID getCustomerSkuId() { return customerSkuId; }
    public String getSku() { return sku; }
    public UUID getCustomerId() { return customerId; }
    public String getStatus() { return status; }
    public LocalDate getValidFrom() { return validFrom; }
    public LocalDate getValidUntil() { return validUntil; }
    public String getOrigin() { return origin; }
    public UUID getSourceSheetId() { return sourceSheetId; }
    public UUID getCopiedForPlateSetId() { return copiedForPlateSetId; }
    public UUID getEnteredBy() { return enteredBy; }
    public Instant getEnteredAt() { return enteredAt; }
    public Instant getSupersededAt() { return supersededAt; }
    public UUID getSupersededById() { return supersededById; }
    public String getNote() { return note; }
    public UUID getPricingRequestId() { return pricingRequestId; }
    public UUID getPricingRequestRouteId() { return pricingRequestRouteId; }
    public Instant getClosedAt() { return closedAt; }
    public List<Break> getBreaks() { return Collections.unmodifiableList(breaks); }
}
