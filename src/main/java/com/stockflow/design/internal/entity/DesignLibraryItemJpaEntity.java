package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.design.internal.domain.LibraryDrawing;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.domain.LibraryStatus;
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

/**
 * {@code design.design_library_item}: a background or an element of the studio's library (kltn-docs 12 §4.13), as the
 * server read it from the SVG kept under {@code source_key}.
 */
@Entity
@Table(name = "design_library_item", schema = "design")
public class DesignLibraryItemJpaEntity extends BaseEntity {

    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, updatable = false, length = 16)
    private LibraryKind kind;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "group_id", nullable = false)
    private DesignLibraryGroupJpaEntity group;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "drawing_key", nullable = false, length = 64)
    private String drawingKey;

    @Column(name = "width", nullable = false)
    private double width;

    @Column(name = "height", nullable = false)
    private double height;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "shapes", nullable = false, columnDefinition = "jsonb")
    private List<LibraryDrawing.Shape> shapes;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "colours", nullable = false, columnDefinition = "jsonb")
    private List<String> colours;

    @Column(name = "colour_count", nullable = false)
    private int colourCount;

    @Column(name = "source_key", nullable = false, length = 500)
    private String sourceKey;

    @Column(name = "source_name", nullable = false, length = 255)
    private String sourceName;

    @Column(name = "source_size", nullable = false)
    private long sourceSize;

    @Column(name = "source_sha256", nullable = false, length = 64)
    private String sourceSha256;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private LibraryStatus status;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected DesignLibraryItemJpaEntity() {
    }

    /** A new item, hidden until someone shows it. */
    public DesignLibraryItemJpaEntity(UUID id, LibraryKind kind, DesignLibraryGroupJpaEntity group, String name,
                                      int sortOrder) {
        super(id);
        this.kind = kind;
        this.status = LibraryStatus.INACTIVE;
        update(group, name, sortOrder);
    }

    public void update(DesignLibraryGroupJpaEntity group, String name, int sortOrder) {
        this.group = group;
        this.name = name;
        this.sortOrder = sortOrder;
    }

    /** The drawing and the file it was read from, always together. */
    public void draw(LibraryDrawing drawing, String sourceKey, String sourceName, long sourceSize,
                     String sourceSha256) {
        this.drawingKey = drawing.key();
        this.width = drawing.width();
        this.height = drawing.height();
        this.shapes = drawing.shapes();
        this.colours = drawing.colours();
        this.colourCount = drawing.colours().size();
        this.sourceKey = sourceKey;
        this.sourceName = sourceName;
        this.sourceSize = sourceSize;
        this.sourceSha256 = sourceSha256;
    }

    public void setStatus(LibraryStatus status) {
        this.status = status;
    }

    public LibraryKind getKind() { return kind; }
    public DesignLibraryGroupJpaEntity getGroup() { return group; }
    public String getName() { return name; }
    public String getDrawingKey() { return drawingKey; }
    public double getWidth() { return width; }
    public double getHeight() { return height; }
    public List<LibraryDrawing.Shape> getShapes() { return shapes; }
    public List<String> getColours() { return colours; }
    public int getColourCount() { return colourCount; }
    public String getSourceKey() { return sourceKey; }
    public String getSourceName() { return sourceName; }
    public long getSourceSize() { return sourceSize; }
    public String getSourceSha256() { return sourceSha256; }
    public LibraryStatus getStatus() { return status; }
    public int getSortOrder() { return sortOrder; }
}
