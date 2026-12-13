package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.domain.SeamMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * JPA mapping of a matrix cell (table {@code product.print_method_rules}), written only through
 * {@link PrintMethodJpaEntity}. Its key - method, type, layout - and the shape copied from its type never change;
 * {@code fk_print_method_rules_type} keeps the copy true.
 */
@Entity
@Table(name = "print_method_rules", schema = "product")
public class PrintMethodRuleJpaEntity extends BaseEntity {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "print_method_id", nullable = false, updatable = false)
    private PrintMethodJpaEntity printMethod;

    @Column(name = "print_product_type_id", nullable = false, updatable = false)
    private UUID printProductTypeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "shape", nullable = false, length = 8, updatable = false)
    private PrintShape shape;

    @Enumerated(EnumType.STRING)
    @Column(name = "print_layout", nullable = false, length = 16, updatable = false)
    private PrintLayout layout;

    @Column(name = "max_colours")
    private Short maxColours;

    @Column(name = "frame_width_mm", precision = 10, scale = 2)
    private BigDecimal frameWidthMm;

    @Column(name = "frame_height_mm", precision = 10, scale = 2)
    private BigDecimal frameHeightMm;

    @Enumerated(EnumType.STRING)
    @Column(name = "seam_mode", length = 8)
    private SeamMode seamMode;

    @Column(name = "seam_gap_mm", precision = 10, scale = 2)
    private BigDecimal seamGapMm;

    @Column(name = "safe_top_mm", nullable = false, precision = 10, scale = 2)
    private BigDecimal safeTopMm;

    @Column(name = "safe_bottom_mm", nullable = false, precision = 10, scale = 2)
    private BigDecimal safeBottomMm;

    @Column(name = "safe_side_mm", nullable = false, precision = 10, scale = 2)
    private BigDecimal safeSideMm;

    @Column(name = "bleed_mm", nullable = false, precision = 10, scale = 2)
    private BigDecimal bleedMm;

    protected PrintMethodRuleJpaEntity() {
    }

    public PrintMethodRuleJpaEntity(UUID id, UUID printProductTypeId, PrintShape shape, PrintLayout layout) {
        super(id);
        this.printProductTypeId = printProductTypeId;
        this.shape = shape;
        this.layout = layout;
    }

    void attachTo(PrintMethodJpaEntity printMethod) {
        this.printMethod = printMethod;
    }

    @SuppressWarnings("java:S107") // one argument per value column of the cell
    public void apply(Integer maxColours, BigDecimal frameWidthMm, BigDecimal frameHeightMm, SeamMode seamMode,
                      BigDecimal seamGapMm, BigDecimal safeTopMm, BigDecimal safeBottomMm, BigDecimal safeSideMm,
                      BigDecimal bleedMm) {
        this.maxColours = maxColours == null ? null : maxColours.shortValue();
        this.frameWidthMm = frameWidthMm;
        this.frameHeightMm = frameHeightMm;
        this.seamMode = seamMode;
        this.seamGapMm = seamGapMm;
        this.safeTopMm = safeTopMm;
        this.safeBottomMm = safeBottomMm;
        this.safeSideMm = safeSideMm;
        this.bleedMm = bleedMm;
    }

    public UUID getPrintProductTypeId() { return printProductTypeId; }
    public PrintShape getShape() { return shape; }
    public PrintLayout getLayout() { return layout; }
    public Integer getMaxColours() { return maxColours == null ? null : maxColours.intValue(); }
    public BigDecimal getFrameWidthMm() { return frameWidthMm; }
    public BigDecimal getFrameHeightMm() { return frameHeightMm; }
    public SeamMode getSeamMode() { return seamMode; }
    public BigDecimal getSeamGapMm() { return seamGapMm; }
    public BigDecimal getSafeTopMm() { return safeTopMm; }
    public BigDecimal getSafeBottomMm() { return safeBottomMm; }
    public BigDecimal getSafeSideMm() { return safeSideMm; }
    public BigDecimal getBleedMm() { return bleedMm; }
}
