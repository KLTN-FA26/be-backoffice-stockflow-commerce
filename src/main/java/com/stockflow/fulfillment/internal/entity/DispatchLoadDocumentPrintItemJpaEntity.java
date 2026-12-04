package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.util.UUID;

/**
 * One document of a printed pack (table {@code fulfillment.dispatch_load_document_print_item}), in page order: its key
 * ({@code ISSUE_VOUCHER:<orderId>}, {@code MANIFEST}, {@code DELIVERY_NOTE:<shipmentId>}, {@code LOADING_SHEET}), its
 * kind and the code the screen names it by. Append-only.
 */
@Entity
@Table(name = "dispatch_load_document_print_item", schema = "fulfillment")
public class DispatchLoadDocumentPrintItemJpaEntity extends BaseEntity {

    @Column(name = "print_id", nullable = false, updatable = false) private UUID printId;
    @Column(name = "seq", nullable = false, updatable = false) private int seq;
    @Column(name = "doc_key", nullable = false, updatable = false, length = 80) private String docKey;
    @Column(name = "kind", nullable = false, updatable = false, length = 16) private String kind;
    @Column(name = "ref_code", nullable = false, updatable = false, length = 80) private String refCode;

    protected DispatchLoadDocumentPrintItemJpaEntity() {
    }

    public DispatchLoadDocumentPrintItemJpaEntity(UUID id, UUID printId, int seq, String docKey, String kind,
                                                  String refCode) {
        super(id);
        this.printId = printId;
        this.seq = seq;
        this.docKey = docKey;
        this.kind = kind;
        this.refCode = refCode;
    }

    public UUID getPrintId() { return printId; }
    public int getSeq() { return seq; }
    public String getDocKey() { return docKey; }
    public String getKind() { return kind; }
    public String getRefCode() { return refCode; }
}
