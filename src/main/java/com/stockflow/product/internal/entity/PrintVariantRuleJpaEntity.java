package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.SeamMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * JPA mapping of a variant's exception to the matrix (table {@code product.print_variant_rules}). Its key - variant,
 * method, layout - never changes; a null value is the cell's.
 */
@Entity
@Table(name = "print_variant_rules", schema = "product")
public class PrintVariantRuleJpaEntity extends BaseEntity {

    @Column(name = "variant_id", nullable = false, updatable = false)
    private UUID variantId;

    @Column(name = "print_method_id", nullable = false, updatable = false)
    private UUID printMethodId;

    @Enumerated(EnumType.STRING)
    @Column(name = "print_layout", nullable = false, length = 16, updatable = false)
    private PrintLayout layout;

    @Column(name = "allowed", nullable = false)
    private boolean allowed;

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

    @Column(name = "safe_top_mm", precision = 10, scale = 2)
    private BigDecimal safeTopMm;

    @Column(name = "safe_bottom_mm", precision = 10, scale = 2)
    private BigDecimal safeBottomMm;

    @Column(name = "safe_side_mm", precision = 10, scale = 2)
    private BigDecimal safeSideMm;

    @Column(name = "bleed_mm", precision = 10, scale = 2)
    private BigDecimal bleedMm;

    @Column(name = "reason", nullable = false, length = 200)
    private String reason;

    protected PrintVariantRuleJpaEntity() {
    }

    public PrintVariantRuleJpaEntity(UUID id, UUID variantId, UUID printMethodId, PrintLayout layout) {
        super(id);
        this.variantId = variantId;
        this.printMethodId = printMethodId;
        this.layout = layout;
    }

    @SuppressWarnings("java:S107") // one argument per value column of the exception
    public void apply(boolean allowed, Integer maxColours, BigDecimal frameWidthMm, BigDecimal frameHeightMm,
                      SeamMode seamMode, BigDecimal seamGapMm, BigDecimal safeTopMm, BigDecimal safeBottomMm,
                      BigDecimal safeSideMm, BigDecimal bleedMm, String reason) {
        this.allowed = allowed;
        this.maxColours = maxColours == null ? null : maxColours.shortValue();
        this.frameWidthMm = frameWidthMm;
        this.frameHeightMm = frameHeightMm;
        this.seamMode = seamMode;
        this.seamGapMm = seamGapMm;
        this.safeTopMm = safeTopMm;
        this.safeBottomMm = safeBottomMm;
        this.safeSideMm = safeSideMm;
        this.bleedMm = bleedMm;
        this.reason = reason;
    }

    public UUID getVariantId() { return variantId; }
    public UUID getPrintMethodId() { return printMethodId; }
    public PrintLayout getLayout() { return layout; }
    public boolean isAllowed() { return allowed; }
    public Integer getMaxColours() { return maxColours == null ? null : maxColours.intValue(); }
    public BigDecimal getFrameWidthMm() { return frameWidthMm; }
    public BigDecimal getFrameHeightMm() { return frameHeightMm; }
    public SeamMode getSeamMode() { return seamMode; }
    public BigDecimal getSeamGapMm() { return seamGapMm; }
    public BigDecimal getSafeTopMm() { return safeTopMm; }
    public BigDecimal getSafeBottomMm() { return safeBottomMm; }
    public BigDecimal getSafeSideMm() { return safeSideMm; }
    public BigDecimal getBleedMm() { return bleedMm; }
    public String getReason() { return reason; }
}
