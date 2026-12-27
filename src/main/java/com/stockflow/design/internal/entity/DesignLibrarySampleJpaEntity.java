package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.design.internal.domain.LibrarySample;
import com.stockflow.design.internal.domain.LibrarySample.Family;
import com.stockflow.design.internal.domain.LibraryStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * {@code design.design_library_sample}: a finished sample of the studio's library (kltn-docs 12 §4.13 steps 51-53,
 * BR-30). It keeps its own drawings, so an item it was made from may change or go.
 */
@Entity
@Table(name = "design_library_sample", schema = "design")
public class DesignLibrarySampleJpaEntity extends BaseEntity {

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "layout", nullable = false, length = 16)
    private LibrarySample.Layout layout;

    @Column(name = "cup_place")
    private Integer cupPlace;

    @Column(name = "bowl_place")
    private Integer bowlPlace;

    @Column(name = "box_place")
    private Integer boxPlace;

    @Column(name = "bag_place")
    private Integer bagPlace;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "colours", nullable = false, columnDefinition = "jsonb")
    private Map<LibrarySample.Ink, String> colours;

    @Enumerated(EnumType.STRING)
    @Column(name = "face", nullable = false, length = 16)
    private LibrarySample.Face face;

    @Enumerated(EnumType.STRING)
    @Column(name = "name_ink", nullable = false, length = 8)
    private LibrarySample.Ink nameInk;

    @Enumerated(EnumType.STRING)
    @Column(name = "line_ink", nullable = false, length = 8)
    private LibrarySample.Ink lineInk;

    @Enumerated(EnumType.STRING)
    @Column(name = "label_style", length = 16)
    private LibrarySample.LabelStyle labelStyle;

    @Enumerated(EnumType.STRING)
    @Column(name = "label_fill", length = 8)
    private LibrarySample.Ink labelFill;

    @Enumerated(EnumType.STRING)
    @Column(name = "label_line", length = 8)
    private LibrarySample.Ink labelLine;

    @Column(name = "spaced", nullable = false)
    private boolean spaced;

    @Column(name = "say_small", nullable = false)
    private boolean saySmall;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "pieces", nullable = false, columnDefinition = "jsonb")
    private List<LibrarySample.Piece> pieces;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private LibraryStatus status;

    protected DesignLibrarySampleJpaEntity() {
    }

    /** A new sample, hidden until someone shows it. */
    public DesignLibrarySampleJpaEntity(UUID id, String name, LibrarySample sample) {
        super(id);
        this.status = LibraryStatus.INACTIVE;
        update(name, sample);
    }

    /** @param sample one {@code LibrarySampleRules} accepted */
    public void update(String name, LibrarySample sample) {
        this.name = name;
        this.layout = sample.layout();
        this.cupPlace = sample.placements().get(Family.CUP);
        this.bowlPlace = sample.placements().get(Family.BOWL);
        this.boxPlace = sample.placements().get(Family.BOX);
        this.bagPlace = sample.placements().get(Family.BAG);
        this.colours = sample.colours();
        this.face = sample.face();
        this.nameInk = sample.nameInk();
        this.lineInk = sample.lineInk();
        this.labelStyle = sample.labelStyle();
        this.labelFill = sample.labelFill();
        this.labelLine = sample.labelLine();
        this.spaced = sample.spaced();
        this.saySmall = sample.saySmall();
        this.pieces = sample.pieces();
    }

    public void setStatus(LibraryStatus status) {
        this.status = status;
    }

    public LibrarySample getSample() {
        Map<Family, Integer> placements = new EnumMap<>(Family.class);
        put(placements, Family.CUP, cupPlace);
        put(placements, Family.BOWL, bowlPlace);
        put(placements, Family.BOX, boxPlace);
        put(placements, Family.BAG, bagPlace);
        return new LibrarySample(layout, placements, colours, face, nameInk, lineInk, labelStyle, labelFill, labelLine,
                spaced, saySmall, pieces);
    }

    private static void put(Map<Family, Integer> placements, Family family, Integer at) {
        if (at != null) {
            placements.put(family, at);
        }
    }

    public String getName() { return name; }
    public LibraryStatus getStatus() { return status; }
}
