package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One print of a check session's whole set (table {@code fulfillment.pack_print_set}; XUAT3-KT): every shipping label
 * of the session and the print-all sheet, as one PDF. The session may be completed ("Đã kiểm thùng") only once it has a
 * row. Written once, never changed (append-only in the database too).
 */
@Entity
@Table(name = "pack_print_set", schema = "fulfillment")
public class PackPrintSetJpaEntity extends BaseEntity {

    @Column(name = "pack_id", nullable = false, updatable = false) private UUID packId;
    @Column(name = "printed_at", nullable = false, updatable = false) private Instant printedAt;
    @Column(name = "printed_by", nullable = false, updatable = false) private UUID printedBy;
    @Column(name = "carton_count", nullable = false, updatable = false) private int cartonCount;

    protected PackPrintSetJpaEntity() {
    }

    public PackPrintSetJpaEntity(UUID id, UUID packId, Instant printedAt, UUID printedBy, int cartonCount) {
        super(id);
        this.packId = packId;
        this.printedAt = printedAt;
        this.printedBy = printedBy;
        this.cartonCount = cartonCount;
    }

    public UUID getPackId() { return packId; }
    public Instant getPrintedAt() { return printedAt; }
    public UUID getPrintedBy() { return printedBy; }
    public int getCartonCount() { return cartonCount; }
}
