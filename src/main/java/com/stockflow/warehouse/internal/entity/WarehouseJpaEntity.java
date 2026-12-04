package com.stockflow.warehouse.internal.entity;

import com.stockflow.warehouse.internal.domain.MapUnit;
import com.stockflow.warehouse.internal.domain.WarehouseStatus;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * JPA mapping of a warehouse and its map frame (table {@code warehouse.warehouse}). Not the domain
 * model.
 *
 * <p>{@code prefix} is the start of every location code and document number raised at this
 * warehouse, and {@code mapUnit} gives every coordinate on its map a meaning; neither changes once
 * the row exists (docs module 06 BR-13, trigger {@code tg_warehouse_immutable}).</p>
 *
 * <p>The flat model's {@code code}, {@code address_line} and {@code city} were dropped by contract
 * C2; the prefix is what {@code code} meant.</p>
 */
@Entity
@Table(name = "warehouse", schema = "warehouse",
        uniqueConstraints = @UniqueConstraint(name = "uk_warehouse_prefix", columnNames = "prefix"))
public class WarehouseJpaEntity extends BaseEntity {

    @Column(name = "prefix", nullable = false, length = 10, updatable = false)
    private String prefix;

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Column(name = "address", nullable = false, length = 500)
    private String address;

    /** Where returned parcels go, if not to {@link #address}. Used by shipping (docs module 09). */
    @Column(name = "return_address", length = 500)
    private String returnAddress;

    @Enumerated(EnumType.STRING)
    @Column(name = "map_unit", nullable = false, length = 8, updatable = false)
    private MapUnit mapUnit;

    @Column(name = "map_width", nullable = false, precision = 10, scale = 3)
    private BigDecimal mapWidth;

    @Column(name = "map_height", nullable = false, precision = 10, scale = 3)
    private BigDecimal mapHeight;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private WarehouseStatus status;

    /**
     * The share of the bins' computed volume the capacity board counts and putaway fills a bin to, [0.7, 1]
     * (kltn-docs 06 §4.6, C43 as re-decided 2026-12-04; {@code ck_warehouse_utilization_factor}); 1 unless the
     * warehouse manager set another.
     */
    @Column(name = "utilization_factor", nullable = false, precision = 5, scale = 4)
    private BigDecimal utilizationFactor = BigDecimal.ONE;

    /** The trial packing's gap in this warehouse's bins, 0..50 mm ({@code ck_warehouse_bin_clearance_mm}). */
    @Column(name = "bin_clearance_mm", nullable = false)
    private int binClearanceMm = 10;

    protected WarehouseJpaEntity() {
    }

    public WarehouseJpaEntity(UUID id, String prefix, String name, String address,
                              String returnAddress, MapUnit mapUnit, BigDecimal mapWidth,
                              BigDecimal mapHeight, WarehouseStatus status) {
        super(id);
        this.prefix = prefix;
        this.name = name;
        this.address = address;
        this.returnAddress = returnAddress;
        this.mapUnit = mapUnit;
        this.mapWidth = mapWidth;
        this.mapHeight = mapHeight;
        this.status = status;
    }

    public WarehouseJpaEntity(UUID id, String prefix, String name, String address,
                              String returnAddress, MapUnit mapUnit, BigDecimal mapWidth,
                              BigDecimal mapHeight, WarehouseStatus status, BigDecimal utilizationFactor,
                              int binClearanceMm) {
        this(id, prefix, name, address, returnAddress, mapUnit, mapWidth, mapHeight, status);
        this.utilizationFactor = utilizationFactor;
        this.binClearanceMm = binClearanceMm;
    }

    /** Everything a warehouse may change after registration; prefix and map unit never do. */
    public void apply(String name, String address, String returnAddress, BigDecimal mapWidth,
                      BigDecimal mapHeight, WarehouseStatus status, BigDecimal utilizationFactor,
                      int binClearanceMm) {
        this.name = name;
        this.address = address;
        this.returnAddress = returnAddress;
        this.mapWidth = mapWidth;
        this.mapHeight = mapHeight;
        this.status = status;
        this.utilizationFactor = utilizationFactor;
        this.binClearanceMm = binClearanceMm;
    }

    public String getPrefix() { return prefix; }
    public String getName() { return name; }
    public String getAddress() { return address; }
    public String getReturnAddress() { return returnAddress; }
    public MapUnit getMapUnit() { return mapUnit; }
    public BigDecimal getMapWidth() { return mapWidth; }
    public BigDecimal getMapHeight() { return mapHeight; }
    public WarehouseStatus getStatus() { return status; }
    public BigDecimal getUtilizationFactor() { return utilizationFactor; }
    public int getBinClearanceMm() { return binClearanceMm; }
}
