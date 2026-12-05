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

    /**
     * The address's point (D146): numeric(9,6), all three or none ({@code ck_warehouse_address_geo}); none only for a
     * warehouse registered before whose address was not set once yet. Set once with the address
     * ({@code tg_warehouse_address_set_once}).
     */
    @Column(name = "latitude", precision = 9, scale = 6)
    private BigDecimal latitude;

    @Column(name = "longitude", precision = 9, scale = 6)
    private BigDecimal longitude;

    @Column(name = "geo_source", length = 16)
    private String geoSource;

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
     * The share of the bins' computed volume the capacity board counts, (0, 1] (kltn-docs 06 §4.6, C43;
     * {@code ck_warehouse_utilization_factor}); 1 unless the warehouse manager set another.
     */
    @Column(name = "utilization_factor", nullable = false, precision = 5, scale = 4)
    private BigDecimal utilizationFactor = BigDecimal.ONE;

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
                              BigDecimal mapHeight, WarehouseStatus status, BigDecimal utilizationFactor) {
        this(id, prefix, name, address, returnAddress, mapUnit, mapWidth, mapHeight, status);
        this.utilizationFactor = utilizationFactor;
    }

    /** Everything a warehouse may change after registration; prefix and map unit never do. */
    public void apply(String name, String address, String returnAddress, BigDecimal mapWidth,
                      BigDecimal mapHeight, WarehouseStatus status, BigDecimal utilizationFactor) {
        this.name = name;
        this.address = address;
        this.returnAddress = returnAddress;
        this.mapWidth = mapWidth;
        this.mapHeight = mapHeight;
        this.status = status;
        this.utilizationFactor = utilizationFactor;
    }

    /** The address's point; the database refuses to move one once set. */
    public void locate(BigDecimal latitude, BigDecimal longitude, String geoSource) {
        this.latitude = latitude;
        this.longitude = longitude;
        this.geoSource = geoSource;
    }

    public String getPrefix() { return prefix; }
    public String getName() { return name; }
    public String getAddress() { return address; }
    public String getReturnAddress() { return returnAddress; }
    public BigDecimal getLatitude() { return latitude; }
    public BigDecimal getLongitude() { return longitude; }
    public String getGeoSource() { return geoSource; }
    public MapUnit getMapUnit() { return mapUnit; }
    public BigDecimal getMapWidth() { return mapWidth; }
    public BigDecimal getMapHeight() { return mapHeight; }
    public WarehouseStatus getStatus() { return status; }
    public BigDecimal getUtilizationFactor() { return utilizationFactor; }
}
