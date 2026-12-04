package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A tick: the warehouse confirmed one document of a printed pack with the handover (table
 * {@code fulfillment.dispatch_load_document_confirmation}; kltn-docs 09 §4.2 step 8). One row per document, written
 * with the handover. Append-only.
 */
@Entity
@Table(name = "dispatch_load_document_confirmation", schema = "fulfillment")
public class DispatchLoadDocumentConfirmationJpaEntity extends BaseEntity {

    @Column(name = "print_id", nullable = false, updatable = false) private UUID printId;
    @Column(name = "doc_key", nullable = false, updatable = false, length = 80) private String docKey;
    @Column(name = "confirmed_by", nullable = false, updatable = false) private UUID confirmedBy;
    @Column(name = "confirmed_at", nullable = false, updatable = false) private Instant confirmedAt;

    protected DispatchLoadDocumentConfirmationJpaEntity() {
    }

    public DispatchLoadDocumentConfirmationJpaEntity(UUID id, UUID printId, String docKey, UUID confirmedBy,
                                                     Instant confirmedAt) {
        super(id);
        this.printId = printId;
        this.docKey = docKey;
        this.confirmedBy = confirmedBy;
        this.confirmedAt = confirmedAt;
    }

    public UUID getPrintId() { return printId; }
    public String getDocKey() { return docKey; }
    public UUID getConfirmedBy() { return confirmedBy; }
    public Instant getConfirmedAt() { return confirmedAt; }
}
