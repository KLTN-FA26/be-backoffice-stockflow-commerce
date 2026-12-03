package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One print of a vehicle's handover document pack (table {@code fulfillment.dispatch_load_document_print}; kltn-docs 09
 * BR-37): who printed it, when, the load's status then, and the hash of what the pack said - the pack is current while
 * the load still hashes to it. Append-only: every column is insert-only.
 */
@Entity
@Table(name = "dispatch_load_document_print", schema = "fulfillment")
public class DispatchLoadDocumentPrintJpaEntity extends BaseEntity {

    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Column(name = "printed_at", nullable = false, updatable = false) private Instant printedAt;
    @Column(name = "printed_by", nullable = false, updatable = false) private UUID printedBy;
    @Enumerated(EnumType.STRING)
    @Column(name = "load_status", nullable = false, updatable = false, length = 16) private LoadStatus loadStatus;
    @Column(name = "content_hash", nullable = false, updatable = false, length = 64) private String contentHash;

    protected DispatchLoadDocumentPrintJpaEntity() {
    }

    public DispatchLoadDocumentPrintJpaEntity(UUID id, UUID loadId, Instant printedAt, UUID printedBy,
                                              LoadStatus loadStatus, String contentHash) {
        super(id);
        this.loadId = loadId;
        this.printedAt = printedAt;
        this.printedBy = printedBy;
        this.loadStatus = loadStatus;
        this.contentHash = contentHash;
    }

    public UUID getLoadId() { return loadId; }
    public Instant getPrintedAt() { return printedAt; }
    public UUID getPrintedBy() { return printedBy; }
    public LoadStatus getLoadStatus() { return loadStatus; }
    public String getContentHash() { return contentHash; }
}
