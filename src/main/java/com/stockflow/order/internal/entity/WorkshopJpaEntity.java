package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.order.internal.domain.Workshop;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
 * {@code ordering.workshop}. The methods it prints are {@code ordering.workshop_print_method} rows, part of the workshop
 * and written under its version.
 */
@Entity
@Table(name = "workshop", schema = "ordering")
public class WorkshopJpaEntity extends BaseEntity {

    @Column(name = "warehouse_id", nullable = false, updatable = false)
    private UUID warehouseId;

    @Column(name = "code", nullable = false, updatable = false, length = 32)
    private String code;

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Column(name = "manager_name", length = 200)
    private String managerName;

    @Column(name = "manager_phone", length = 32)
    private String managerPhone;

    @Column(name = "standard_lead_days", nullable = false)
    private int standardLeadDays;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Workshop.Status status;

    /** Lazy, and fetched for up to 50 workshops in one statement: a list reads them all without a query per workshop. */
    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "workshop_print_method", schema = "ordering", joinColumns = @JoinColumn(name = "workshop_id"))
    @BatchSize(size = 50)
    private List<WorkshopPrintMethodJpaEmbeddable> printMethods = new ArrayList<>();

    protected WorkshopJpaEntity() {
    }

    public WorkshopJpaEntity(UUID id, UUID warehouseId, String code) {
        super(id);
        this.warehouseId = warehouseId;
        this.code = code;
    }

    /**
     * What may change of it. A change of the methods alone also touches the row at {@code at}: the version then moves (a
     * second editor holding the old one must not overwrite the set silently), which a change of the child rows alone would
     * not do.
     */
    public void apply(Workshop workshop, List<WorkshopPrintMethodJpaEmbeddable> methods, Instant at) {
        this.name = workshop.name();
        this.managerName = workshop.managerName();
        this.managerPhone = workshop.managerPhone();
        this.standardLeadDays = workshop.standardLeadDays();
        this.status = workshop.status();
        if (new HashSet<>(printMethods).equals(new HashSet<>(methods))) {
            return;
        }
        printMethods.clear();
        printMethods.addAll(methods);
        if (!isNew()) {
            touch(at);
        }
    }

    public UUID getWarehouseId() { return warehouseId; }
    public String getCode() { return code; }
    public String getName() { return name; }
    public String getManagerName() { return managerName; }
    public String getManagerPhone() { return managerPhone; }
    public int getStandardLeadDays() { return standardLeadDays; }
    public Workshop.Status getStatus() { return status; }
    public List<WorkshopPrintMethodJpaEmbeddable> getPrintMethods() { return printMethods; }
}
