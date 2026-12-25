package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.design.internal.domain.LibraryKind;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.UUID;

/** {@code design.design_library_group}: a heading library items are listed under (kltn-docs 12 §4.13). */
@Entity
@Table(name = "design_library_group", schema = "design")
public class DesignLibraryGroupJpaEntity extends BaseEntity {

    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, updatable = false, length = 16)
    private LibraryKind kind;

    @Column(name = "name", nullable = false, length = 60)
    private String name;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected DesignLibraryGroupJpaEntity() {
    }

    public DesignLibraryGroupJpaEntity(UUID id, LibraryKind kind, String name, int sortOrder) {
        super(id);
        this.kind = kind;
        this.name = name;
        this.sortOrder = sortOrder;
    }

    public void update(String name, int sortOrder) {
        this.name = name;
        this.sortOrder = sortOrder;
    }

    public LibraryKind getKind() { return kind; }
    public String getName() { return name; }
    public int getSortOrder() { return sortOrder; }
}
