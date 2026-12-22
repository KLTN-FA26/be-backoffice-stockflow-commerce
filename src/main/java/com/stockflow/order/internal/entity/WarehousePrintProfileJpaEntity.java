package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import org.hibernate.annotations.BatchSize;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.warehouse_print_profile}: one row per warehouse, whose id is its key. The methods it prints are
 * {@code ordering.warehouse_print_method} rows, part of the profile and written under its version.
 */
@Entity
@Table(name = "warehouse_print_profile", schema = "ordering")
@AttributeOverride(name = "id", column = @Column(name = "warehouse_id", nullable = false, updatable = false))
public class WarehousePrintProfileJpaEntity extends BaseEntity {

    @Column(name = "standard_lead_days", nullable = false)
    private int standardLeadDays;

    /** Lazy, and fetched for up to 50 warehouses in one statement: a list reads them all without a query per warehouse. */
    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "warehouse_print_method", schema = "ordering",
            joinColumns = @JoinColumn(name = "warehouse_id"))
    @BatchSize(size = 50)
    private List<WarehousePrintMethodJpaEmbeddable> printMethods = new ArrayList<>();

    protected WarehousePrintProfileJpaEntity() {
    }

    public WarehousePrintProfileJpaEntity(UUID warehouseId) {
        super(warehouseId);
    }

    /**
     * The lead time, and the declared methods with their figures when they differ. A change of the methods alone also
     * touches the row at {@code at}: the version then moves (a second editor holding the old one must not overwrite the
     * set silently), which a change of the child rows alone would not do.
     */
    public void declare(int standardLeadDays, List<WarehousePrintMethodJpaEmbeddable> methods, Instant at) {
        this.standardLeadDays = standardLeadDays;
        if (new HashSet<>(printMethods).equals(new HashSet<>(methods))) {
            return;
        }
        printMethods.clear();
        printMethods.addAll(methods);
        if (!isNew()) {
            touch(at);
        }
    }

    public int getStandardLeadDays() { return standardLeadDays; }
    public List<WarehousePrintMethodJpaEmbeddable> getPrintMethods() { return printMethods; }
}
