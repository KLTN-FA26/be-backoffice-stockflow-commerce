package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.margin_policy_product_type} (V20270420000100; ADR-0021 layer (b)): the markup pair of one print
 * product type. The type never changes on a row ({@code uk_margin_policy_product_type}): back to the default is the row
 * deleted.
 */
@Entity
@Table(name = "margin_policy_product_type", schema = "ordering")
public class MarginPolicyProductTypeJpaEntity extends BaseEntity {

    @Column(name = "print_product_type_id", nullable = false, updatable = false)
    private UUID printProductTypeId;

    @Column(name = "min_markup_percent", nullable = false, precision = 6, scale = 2)
    private BigDecimal minMarkupPercent;

    @Column(name = "target_markup_percent", nullable = false, precision = 6, scale = 2)
    private BigDecimal targetMarkupPercent;

    protected MarginPolicyProductTypeJpaEntity() {
    }

    public MarginPolicyProductTypeJpaEntity(UUID id, UUID printProductTypeId, BigDecimal minMarkupPercent,
                                            BigDecimal targetMarkupPercent) {
        super(id);
        this.printProductTypeId = printProductTypeId;
        this.minMarkupPercent = minMarkupPercent;
        this.targetMarkupPercent = targetMarkupPercent;
    }

    /** The new pair; the version moves at flush. */
    public void apply(BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent) {
        this.minMarkupPercent = minMarkupPercent;
        this.targetMarkupPercent = targetMarkupPercent;
    }

    public UUID getPrintProductTypeId() { return printProductTypeId; }
    public BigDecimal getMinMarkupPercent() { return minMarkupPercent; }
    public BigDecimal getTargetMarkupPercent() { return targetMarkupPercent; }
}
