package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.freight_distance_band} (V20270303000300): one distance band of a policy version. Append-only, as its
 * version; the rule across a version's bands is {@code ck_freight_distance_policy_bands}, checked at commit.
 */
@Entity
@Table(name = "freight_distance_band", schema = "ordering")
public class FreightDistanceBandJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "policy_id", nullable = false, updatable = false) private UUID policyId;
    @Column(name = "band_no", nullable = false, updatable = false) private short bandNo;
    @Column(name = "code", nullable = false, updatable = false, length = 10) private String code;
    @Column(name = "from_km", nullable = false, updatable = false, precision = 6, scale = 1) private BigDecimal fromKm;
    @Column(name = "to_km", updatable = false, precision = 6, scale = 1) private BigDecimal toKm;
    @Column(name = "drop_fee", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal dropFee;
    @Column(name = "price_per_m3", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal pricePerM3;
    @Column(name = "price_per_extra_km", updatable = false, precision = 19, scale = 4)
    private BigDecimal pricePerExtraKm;

    @Transient
    private boolean fresh;

    protected FreightDistanceBandJpaEntity() {
    }

    /** Band {@code bandNo} of {@code policyId}, as {@code band} says. */
    public FreightDistanceBandJpaEntity(UUID id, UUID policyId, int bandNo, String code, BigDecimal fromKm,
                                        BigDecimal toKm, BigDecimal dropFee, BigDecimal pricePerM3,
                                        BigDecimal pricePerExtraKm) {
        this.id = id;
        this.policyId = policyId;
        this.bandNo = (short) bandNo;
        this.code = code;
        this.fromKm = fromKm;
        this.toKm = toKm;
        this.dropFee = dropFee;
        this.pricePerM3 = pricePerM3;
        this.pricePerExtraKm = pricePerExtraKm;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    @Override
    public UUID getId() { return id; }

    @Override
    public boolean isNew() { return fresh; }

    public UUID getPolicyId() { return policyId; }
    public int getBandNo() { return bandNo; }
    public String getCode() { return code; }
    public BigDecimal getFromKm() { return fromKm; }
    public BigDecimal getToKm() { return toKm; }
    public BigDecimal getDropFee() { return dropFee; }
    public BigDecimal getPricePerM3() { return pricePerM3; }
    public BigDecimal getPricePerExtraKm() { return pricePerExtraKm; }
}
