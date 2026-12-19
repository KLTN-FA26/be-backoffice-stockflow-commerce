package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.pricing_request_line} (V20270421000100): a line of a pricing request, written with it and never
 * changed ({@code tg_pricing_request_line_append_only}, {@code tg_pricing_request_line_born_with_request}) - hence
 * {@link Immutable}: Hibernate never issues an update of it. The association to the request tells the insert sorter
 * ({@code order_inserts}) that the request is inserted first.
 */
@Entity
@Immutable
@Table(name = "pricing_request_line", schema = "ordering")
public class PricingRequestLineJpaEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "pricing_request_id", nullable = false, updatable = false)
    private PricingRequestJpaEntity request;

    @Column(name = "line_no", nullable = false, updatable = false) private short lineNo;
    @Column(name = "customer_sku_id", nullable = false, updatable = false) private UUID customerSkuId;
    @Column(name = "sku", nullable = false, updatable = false, length = 64) private String sku;
    @Column(name = "design_snapshot_id", nullable = false, updatable = false) private UUID designSnapshotId;
    @Column(name = "design_id", updatable = false) private UUID designId;
    @Column(name = "uom_conversion_id", nullable = false, updatable = false) private UUID uomConversionId;
    @Column(name = "units_per_carton", nullable = false, updatable = false) private int unitsPerCarton;
    @Column(name = "cartons", nullable = false, updatable = false) private int cartons;
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "batch_cartons", nullable = false, updatable = false, columnDefinition = "integer[]")
    private Integer[] batchCartons;
    @Column(name = "amends_order_line_id", updatable = false) private UUID amendsOrderLineId;

    protected PricingRequestLineJpaEntity() {
    }

    public PricingRequestLineJpaEntity(UUID id, int lineNo, UUID customerSkuId, String sku, UUID designSnapshotId,
                                       UUID designId, UUID uomConversionId, int unitsPerCarton, int cartons,
                                       List<Integer> batchCartons, UUID amendsOrderLineId) {
        this.id = id;
        this.lineNo = (short) lineNo;
        this.customerSkuId = customerSkuId;
        this.sku = sku;
        this.designSnapshotId = designSnapshotId;
        this.designId = designId;
        this.uomConversionId = uomConversionId;
        this.unitsPerCarton = unitsPerCarton;
        this.cartons = cartons;
        this.batchCartons = batchCartons.toArray(Integer[]::new);
        this.amendsOrderLineId = amendsOrderLineId;
    }

    void belongTo(PricingRequestJpaEntity owner) {
        this.request = owner;
    }

    public UUID getId() { return id; }
    public int getLineNo() { return lineNo; }
    public UUID getCustomerSkuId() { return customerSkuId; }
    public String getSku() { return sku; }
    public UUID getDesignSnapshotId() { return designSnapshotId; }
    public UUID getDesignId() { return designId; }
    public UUID getUomConversionId() { return uomConversionId; }
    public int getUnitsPerCarton() { return unitsPerCarton; }
    public int getCartons() { return cartons; }
    public List<Integer> getBatchCartons() { return List.of(batchCartons); }
    public UUID getAmendsOrderLineId() { return amendsOrderLineId; }
}
