package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintShape;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * JPA mapping of a print product type (table {@code product.print_product_types}) with its materials (table
 * {@code product.print_product_type_materials}). Code and shape are fixed at creation
 * ({@code tg_print_product_types_frozen}).
 *
 * <p>A material row carries its type's shape and status ({@code fk_print_product_type_materials_type}, a composite key
 * ON UPDATE CASCADE), so the partial unique index can allow one ACTIVE type per (shape, material). The rows are value
 * rows written whole with the type: {@link #apply} rebuilds them with the type's current status, so a collection
 * written after a status change never carries the old one. Hibernate flushes the type's own UPDATE before the
 * collection, so a re-activation that clashes is refused on the type's row, by the cascade.</p>
 */
@Entity
@Table(name = "print_product_types", schema = "product")
public class PrintProductTypeJpaEntity extends BaseEntity {

    /** One material the type takes by itself. */
    @Embeddable
    public static class MaterialRow {
        @Column(name = "material", nullable = false, length = 32) private String material;
        @Enumerated(EnumType.STRING)
        @Column(name = "shape", nullable = false, length = 8) private PrintShape shape;
        @Enumerated(EnumType.STRING)
        @Column(name = "type_status", nullable = false, length = 16) private PrintConfigStatus typeStatus;

        protected MaterialRow() {
        }

        MaterialRow(String material, PrintShape shape, PrintConfigStatus typeStatus) {
            this.material = material;
            this.shape = shape;
            this.typeStatus = typeStatus;
        }

        public String getMaterial() { return material; }

        @Override
        public boolean equals(Object other) {
            return other instanceof MaterialRow row && Objects.equals(material, row.material) && shape == row.shape
                    && typeStatus == row.typeStatus;
        }

        @Override
        public int hashCode() {
            return Objects.hash(material, shape, typeStatus);
        }
    }

    @Column(name = "code", nullable = false, length = 32, updatable = false)
    private String code;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "shape", nullable = false, length = 8, updatable = false)
    private PrintShape shape;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private PrintConfigStatus status;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "print_product_type_materials", schema = "product",
            joinColumns = @JoinColumn(name = "print_product_type_id"))
    private List<MaterialRow> materials = new ArrayList<>();

    protected PrintProductTypeJpaEntity() {
    }

    public PrintProductTypeJpaEntity(UUID id, String code, PrintShape shape) {
        super(id);
        this.code = code;
        this.shape = shape;
    }

    /** The type's values, and its materials rebuilt with its status (only when they differ, to spare the rewrite). */
    public void apply(String name, PrintConfigStatus status, int sortOrder, List<String> materials) {
        this.name = name;
        this.status = status;
        this.sortOrder = sortOrder;
        List<MaterialRow> rows = materials.stream().map(m -> new MaterialRow(m, shape, status)).toList();
        if (!this.materials.equals(rows)) {
            this.materials.clear();
            this.materials.addAll(rows);
        }
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public PrintShape getShape() { return shape; }
    public PrintConfigStatus getStatus() { return status; }
    public int getSortOrder() { return sortOrder; }
    public List<String> getMaterials() { return materials.stream().map(MaterialRow::getMaterial).toList(); }
}
