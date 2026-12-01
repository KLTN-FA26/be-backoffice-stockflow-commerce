package com.stockflow.order.internal.entity;

import java.math.BigDecimal;
import com.stockflow.common.domain.GeoPoint;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

@Embeddable
public class OrderAddressJpaEmbeddable {
    @Column(name = "recipient_name", length = 200) private String recipientName;
    @Column(name = "phone", length = 32) private String phone;
    @Column(name = "line1", length = 255) private String line1;
    @Column(name = "line2", length = 255) private String line2;
    @Column(name = "ward_code", length = 20) private String wardCode;
    @Column(name = "ward_name", length = 120) private String wardName;
    @Column(name = "province_code", length = 20) private String provinceCode;
    @Column(name = "province_name", length = 120) private String provinceName;
    @Column(name = "country_code", length = 2) private String countryCode;
    @Column(name = "postal_code", length = 20) private String postalCode;
    /** V20270201000200 (14 BR-24): the point the address book had, all three or none (ck_*_geo). */
    @Column(name = "latitude", precision = 9, scale = 6) private BigDecimal latitude;
    @Column(name = "longitude", precision = 9, scale = 6) private BigDecimal longitude;
    @Column(name = "geo_source", length = 16) private String geoSource;

    protected OrderAddressJpaEmbeddable() {
    }

    public OrderAddressJpaEmbeddable(String recipientName, String phone, String line1, String line2,
                                     String wardCode, String wardName, String provinceCode,
                                     String provinceName, String countryCode, String postalCode) {
        this.recipientName = recipientName;
        this.phone = phone;
        this.line1 = line1;
        this.line2 = line2;
        this.wardCode = wardCode;
        this.wardName = wardName;
        this.provinceCode = provinceCode;
        this.provinceName = provinceName;
        this.countryCode = countryCode;
        this.postalCode = postalCode;
    }

    public OrderAddressJpaEmbeddable(String recipientName, String phone, String line1, String line2,
                                     String wardCode, String wardName, String provinceCode,
                                     String provinceName, String countryCode, String postalCode, GeoPoint geo) {
        this(recipientName, phone, line1, line2, wardCode, wardName, provinceCode, provinceName, countryCode,
                postalCode);
        this.latitude = GeoPoint.latitudeOf(geo);
        this.longitude = GeoPoint.longitudeOf(geo);
        this.geoSource = GeoPoint.sourceOf(geo);
    }

    public String getRecipientName() { return recipientName; }
    public String getPhone() { return phone; }
    public String getLine1() { return line1; }
    public String getLine2() { return line2; }
    public String getWardCode() { return wardCode; }
    public String getWardName() { return wardName; }
    public String getProvinceCode() { return provinceCode; }
    public String getProvinceName() { return provinceName; }
    public String getCountryCode() { return countryCode; }
    public String getPostalCode() { return postalCode; }
    public GeoPoint getGeo() { return GeoPoint.ofNullable(latitude, longitude, geoSource); }
}
