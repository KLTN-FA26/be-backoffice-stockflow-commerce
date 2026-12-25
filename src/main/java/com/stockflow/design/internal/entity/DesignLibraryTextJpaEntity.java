package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.domain.TextTemplate;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** {@code design.design_library_text}: a text template of the studio's library (kltn-docs 12 §4.13 step 48, BR-28). */
@Entity
@Table(name = "design_library_text", schema = "design")
public class DesignLibraryTextJpaEntity extends BaseEntity {

    /** Always {@link LibraryKind#TEXT}: the group's foreign key is on both. */
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, updatable = false, length = 16)
    private LibraryKind kind;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "group_id", nullable = false)
    private DesignLibraryGroupJpaEntity group;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "parts", nullable = false, columnDefinition = "jsonb")
    private List<TextTemplate.Part> parts;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "colours", nullable = false, columnDefinition = "jsonb")
    private List<String> colours;

    @Column(name = "colour_count", nullable = false)
    private int colourCount;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "font_codes", nullable = false, columnDefinition = "text[]")
    private String[] fontCodes;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private LibraryStatus status;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected DesignLibraryTextJpaEntity() {
    }

    /** A new template, hidden until someone shows it. */
    public DesignLibraryTextJpaEntity(UUID id, DesignLibraryGroupJpaEntity group, String name, int sortOrder,
                                      TextTemplate template) {
        super(id);
        this.kind = LibraryKind.TEXT;
        this.status = LibraryStatus.INACTIVE;
        update(group, name, sortOrder, template);
    }

    /** @param template one {@code TextTemplateRules} accepted */
    public void update(DesignLibraryGroupJpaEntity group, String name, int sortOrder, TextTemplate template) {
        this.group = group;
        this.name = name;
        this.sortOrder = sortOrder;
        this.parts = template.parts();
        this.colours = template.colours();
        this.colourCount = template.colours().size();
        this.fontCodes = template.fontCodes().toArray(String[]::new);
    }

    public void setStatus(LibraryStatus status) {
        this.status = status;
    }

    public DesignLibraryGroupJpaEntity getGroup() { return group; }
    public String getName() { return name; }
    public List<TextTemplate.Part> getParts() { return parts; }
    public List<String> getColours() { return colours; }
    public int getColourCount() { return colourCount; }
    public List<String> getFontCodes() { return List.of(fontCodes); }
    public LibraryStatus getStatus() { return status; }
    public int getSortOrder() { return sortOrder; }
}
