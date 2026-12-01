package com.stockflow.fulfillment.internal.entity;

import java.math.BigDecimal;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.util.UUID;

/**
 * Where an API_BOOKING carrier picks up at one warehouse (table {@code fulfillment.carrier_pickup_point}; kltn-docs 09
 * BR-29 "điểm lấy hàng là kho xuất", E24). The address is written the way the carrier reads it, which a warehouse's own
 * free-text address need not be; the province picks the service code and bounds the drop-offs.
 */
@Entity
@Table(name = "carrier_pickup_point", schema = "fulfillment")
public class CarrierPickupPointJpaEntity extends BaseEntity {

    @Column(name = "carrier_id", nullable = false, updatable = false) private UUID carrierId;
    @Column(name = "warehouse_id", nullable = false, updatable = false) private UUID warehouseId;
    @Column(name = "province_code", nullable = false, length = 20) private String provinceCode;
    @Column(name = "address", nullable = false, length = 500) private String address;
    @Column(name = "contact_name", length = 120) private String contactName;
    @Column(name = "contact_phone", length = 32) private String contactPhone;
    /** V20270201000300 (09 BR-29, 18 BR-13): the picked suggestion's point, all three or none. */
    @Column(name = "latitude", precision = 9, scale = 6) private BigDecimal latitude;
    @Column(name = "longitude", precision = 9, scale = 6) private BigDecimal longitude;
    @Column(name = "geo_source", length = 16) private String geoSource;

    protected CarrierPickupPointJpaEntity() {
    }

    public CarrierPickupPointJpaEntity(UUID id, UUID carrierId, UUID warehouseId, String provinceCode, String address,
                                       String contactName, String contactPhone) {
        super(id);
        this.carrierId = carrierId;
        this.warehouseId = warehouseId;
        this.provinceCode = provinceCode;
        this.address = address;
        this.contactName = contactName;
        this.contactPhone = contactPhone;
    }

    public void applyGeo(GeoPoint geo) {
        this.latitude = GeoPoint.latitudeOf(geo);
        this.longitude = GeoPoint.longitudeOf(geo);
        this.geoSource = GeoPoint.sourceOf(geo);
    }

    public UUID getCarrierId() { return carrierId; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getProvinceCode() { return provinceCode; }
    public String getAddress() { return address; }
    public String getContactName() { return contactName; }
    public String getContactPhone() { return contactPhone; }
    /** Where the pickup is on the map, or null: booking then sends the address text alone (09 BR-29). */
    public GeoPoint getGeo() { return GeoPoint.ofNullable(latitude, longitude, geoSource); }
}
