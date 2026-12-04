package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.freight_origin} (V20270303000300; pricing plan 2026-12-03 section 2.2): the point a warehouse's trucks
 * leave from, picked from a Goong suggestion. Keyed by the warehouse, so not a {@code BaseEntity}; {@link Persistable}
 * with an explicit new flag, because the key is assigned and the version a primitive (BaseEntity's javadoc says what
 * breaks otherwise).
 */
@Entity
@Table(name = "freight_origin", schema = "ordering")
public class FreightOriginJpaEntity extends AuditableEntity implements Persistable<UUID> {

    @Id
    @Column(name = "warehouse_id", nullable = false, updatable = false)
    private UUID warehouseId;
    @Column(name = "address", length = 500) private String address;
    @Column(name = "latitude", nullable = false, precision = 9, scale = 6) private BigDecimal latitude;
    @Column(name = "longitude", nullable = false, precision = 9, scale = 6) private BigDecimal longitude;
    @Column(name = "geo_source", nullable = false, length = 16) private String geoSource;
    @Column(name = "updated_by", nullable = false) private UUID updatedBy;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Transient
    private boolean fresh;

    protected FreightOriginJpaEntity() {
    }

    public FreightOriginJpaEntity(UUID warehouseId) {
        this.warehouseId = warehouseId;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    /** The new point and who set it. */
    public void apply(String address, BigDecimal latitude, BigDecimal longitude, String geoSource, UUID by) {
        this.address = address;
        this.latitude = latitude;
        this.longitude = longitude;
        this.geoSource = geoSource;
        this.updatedBy = by;
    }

    @Override
    public UUID getId() { return warehouseId; }

    @Override
    public boolean isNew() { return fresh; }

    public String getAddress() { return address; }
    public BigDecimal getLatitude() { return latitude; }
    public BigDecimal getLongitude() { return longitude; }
    public String getGeoSource() { return geoSource; }
    public UUID getUpdatedBy() { return updatedBy; }
    public long getVersion() { return version; }
}
