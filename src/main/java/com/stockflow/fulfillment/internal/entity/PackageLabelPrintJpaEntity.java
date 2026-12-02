package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of {@code fulfillment.package_label_print}: one print of a shipping carton's label - the first, a reprint
 * with its reason, or the label a carton already had when labels got a code (LC-REPRINT). Written once, never changed.
 */
@Entity
@Table(name = "package_label_print", schema = "fulfillment")
public class PackageLabelPrintJpaEntity extends BaseEntity {

    @Column(name = "package_id", nullable = false, updatable = false) private UUID packageId;
    @Column(name = "label_code", nullable = false, updatable = false, length = 48) private String labelCode;
    @Column(name = "label_version", nullable = false, updatable = false) private int labelVersion;
    @Column(name = "printed_at", nullable = false, updatable = false) private Instant printedAt;
    @Column(name = "printed_by", updatable = false) private UUID printedBy;
    @Column(name = "kind", nullable = false, updatable = false, length = 24) private String kind;
    @Column(name = "reason", updatable = false, length = 16) private String reason;

    protected PackageLabelPrintJpaEntity() {
    }

    public PackageLabelPrintJpaEntity(UUID id, UUID packageId, String labelCode, int labelVersion, Instant printedAt,
                                      UUID printedBy, String kind, String reason) {
        super(id);
        this.packageId = packageId;
        this.labelCode = labelCode;
        this.labelVersion = labelVersion;
        this.printedAt = printedAt;
        this.printedBy = printedBy;
        this.kind = kind;
        this.reason = reason;
    }

    public UUID getPackageId() { return packageId; }
    public String getLabelCode() { return labelCode; }
    public int getLabelVersion() { return labelVersion; }
    public Instant getPrintedAt() { return printedAt; }
    public UUID getPrintedBy() { return printedBy; }
    public String getKind() { return kind; }
    public String getReason() { return reason; }
}
