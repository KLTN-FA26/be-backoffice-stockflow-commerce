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
 * leave from, a Goong suggestion picked or the map pin dragged. Keyed by the warehouse, so not a {@code BaseEntity};
 * {@link Persistable} with an explicit new flag, because the key is assigned and the version a primitive (BaseEntity's
 * javadoc says what breaks otherwise).
 *
 * <p><b>Set once</b> (owner decision 2026-12-04): the point is given only to a new row ({@link #first}) and has no
 * setter, so a row read back never changes where the trucks leave. {@code tg_freight_origin_set_once}
 * (V20270315000100) refuses such an UPDATE in the database as well.</p>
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

    private FreightOriginJpaEntity(UUID warehouseId, String address, BigDecimal latitude, BigDecimal longitude,
                                   String geoSource, UUID by) {
        this.warehouseId = warehouseId;
        this.address = address;
        this.latitude = latitude;
        this.longitude = longitude;
        this.geoSource = geoSource;
        this.updatedBy = by;
        this.fresh = true;
    }

    /** A warehouse's first and only point, and who set it. */
    public static FreightOriginJpaEntity first(UUID warehouseId, String address, BigDecimal latitude,
                                               BigDecimal longitude, String geoSource, UUID by) {
        return new FreightOriginJpaEntity(warehouseId, address, latitude, longitude, geoSource, by);
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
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
