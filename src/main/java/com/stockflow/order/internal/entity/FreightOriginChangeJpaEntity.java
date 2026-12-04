package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.freight_origin_change} (V20270306000100; pricing round 2 item 9): one change of a warehouse's
 * departure point, before and after - the history the one-row-per-warehouse {@code freight_origin} does not keep.
 * Append-only; written by {@code FreightOriginChangeJpaRepository.keep}. Since the point is set once (owner decision
 * 2026-12-04, V20270315000100) a new entry is a first set, with nothing before; entries with a point before are from
 * when it could still be moved.
 */
@Entity
@Table(name = "freight_origin_change", schema = "ordering")
public class FreightOriginChangeJpaEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "warehouse_id", nullable = false, updatable = false) private UUID warehouseId;
    @Column(name = "address_before", updatable = false, length = 500) private String addressBefore;
    @Column(name = "latitude_before", updatable = false, precision = 9, scale = 6) private BigDecimal latitudeBefore;
    @Column(name = "longitude_before", updatable = false, precision = 9, scale = 6) private BigDecimal longitudeBefore;
    @Column(name = "address_after", updatable = false, length = 500) private String addressAfter;
    @Column(name = "latitude_after", nullable = false, updatable = false, precision = 9, scale = 6)
    private BigDecimal latitudeAfter;
    @Column(name = "longitude_after", nullable = false, updatable = false, precision = 9, scale = 6)
    private BigDecimal longitudeAfter;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;

    protected FreightOriginChangeJpaEntity() {
    }

    public UUID getId() { return id; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getAddressBefore() { return addressBefore; }
    public BigDecimal getLatitudeBefore() { return latitudeBefore; }
    public BigDecimal getLongitudeBefore() { return longitudeBefore; }
    public String getAddressAfter() { return addressAfter; }
    public BigDecimal getLatitudeAfter() { return latitudeAfter; }
    public BigDecimal getLongitudeAfter() { return longitudeAfter; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
}
