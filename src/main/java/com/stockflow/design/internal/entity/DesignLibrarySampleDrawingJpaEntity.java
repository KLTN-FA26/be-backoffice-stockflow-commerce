package com.stockflow.design.internal.entity;

import com.stockflow.design.internal.domain.LibraryDrawing;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.List;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * {@code design.design_library_sample_drawing}: the outlines the finished samples are made of, each under what names
 * them ({@link LibraryDrawing#key()}). Rows are only added, by {@code DesignLibrarySampleDrawingJpaRepository}: a
 * studio that has a sample open can always fetch its drawings, whatever became of the sample or the item.
 */
@Entity
@Immutable
@Table(name = "design_library_sample_drawing", schema = "design")
public class DesignLibrarySampleDrawingJpaEntity {

    @Id
    @Column(name = "drawing_key", nullable = false, length = 64)
    private String key;

    @Column(name = "width", nullable = false)
    private double width;

    @Column(name = "height", nullable = false)
    private double height;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "shapes", nullable = false, columnDefinition = "jsonb")
    private List<LibraryDrawing.Shape> shapes;

    @Column(name = "colour_count", nullable = false)
    private int colourCount;

    protected DesignLibrarySampleDrawingJpaEntity() {
    }

    public String getKey() { return key; }
    public double getWidth() { return width; }
    public double getHeight() { return height; }
    public List<LibraryDrawing.Shape> getShapes() { return shapes; }
    public int getColourCount() { return colourCount; }
}
