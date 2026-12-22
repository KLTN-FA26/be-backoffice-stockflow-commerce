package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code ordering.warehouse_print_method}: a print method the warehouse prints, with the minimum order
 * quantity and lead time it states for it (null: the method's).
 *
 * <p>Mapped as an element of a bag ({@code List} without an order column), never a {@code Set}: Hibernate rewrites a
 * changed bag whole (delete the warehouse's rows, insert the new ones), while a set deletes row by row with every column
 * in the WHERE clause - and {@code min_order_quantity = NULL} matches nothing, so a row with an unstated figure would
 * never be deleted.</p>
 */
@Embeddable
public class WarehousePrintMethodJpaEmbeddable {

    @Column(name = "print_method_id", nullable = false)
    private UUID printMethodId;

    @Column(name = "min_order_quantity")
    private Integer minOrderQuantity;

    @Column(name = "lead_time_days")
    private Integer leadTimeDays;

    protected WarehousePrintMethodJpaEmbeddable() {
    }

    public WarehousePrintMethodJpaEmbeddable(UUID printMethodId, Integer minOrderQuantity, Integer leadTimeDays) {
        this.printMethodId = printMethodId;
        this.minOrderQuantity = minOrderQuantity;
        this.leadTimeDays = leadTimeDays;
    }

    public UUID getPrintMethodId() { return printMethodId; }
    public Integer getMinOrderQuantity() { return minOrderQuantity; }
    public Integer getLeadTimeDays() { return leadTimeDays; }

    @Override
    public boolean equals(Object other) {
        return other instanceof WarehousePrintMethodJpaEmbeddable that && Objects.equals(printMethodId,
                that.printMethodId) && Objects.equals(minOrderQuantity, that.minOrderQuantity)
                && Objects.equals(leadTimeDays, that.leadTimeDays);
    }

    @Override
    public int hashCode() {
        return Objects.hash(printMethodId, minOrderQuantity, leadTimeDays);
    }
}
