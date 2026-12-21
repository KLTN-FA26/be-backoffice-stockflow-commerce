package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintMaterialTone;
import com.stockflow.product.internal.domain.PrintShape;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.util.UUID;

/**
 * JPA mapping of a print material (table {@code product.print_materials}). Code and shape are fixed at creation
 * ({@code tg_print_materials_frozen}).
 */
@Entity
@Table(name = "print_materials", schema = "product")
public class PrintMaterialJpaEntity extends BaseEntity {

    @Column(name = "code", nullable = false, length = 32, updatable = false)
    private String code;

    @Enumerated(EnumType.STRING)
    @Column(name = "shape", nullable = false, length = 8, updatable = false)
    private PrintShape shape;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "tone", nullable = false, length = 8)
    private PrintMaterialTone tone;

    @Column(name = "customer_note", length = 300)
    private String customerNote;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private PrintConfigStatus status;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected PrintMaterialJpaEntity() {
    }

    public PrintMaterialJpaEntity(UUID id, String code, PrintShape shape) {
        super(id);
        this.code = code;
        this.shape = shape;
    }

    public void apply(String name, PrintMaterialTone tone, String customerNote, PrintConfigStatus status, int sortOrder) {
        this.name = name;
        this.tone = tone;
        this.customerNote = customerNote;
        this.status = status;
        this.sortOrder = sortOrder;
    }

    public String getCode() { return code; }
    public PrintShape getShape() { return shape; }
    public String getName() { return name; }
    public PrintMaterialTone getTone() { return tone; }
    public String getCustomerNote() { return customerNote; }
    public PrintConfigStatus getStatus() { return status; }
    public int getSortOrder() { return sortOrder; }
}
