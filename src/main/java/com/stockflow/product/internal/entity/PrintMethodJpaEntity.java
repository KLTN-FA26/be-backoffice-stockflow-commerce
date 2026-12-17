package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.internal.domain.OverLimitPolicy;
import com.stockflow.product.internal.domain.PlateReuse;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintInkMode;
import com.stockflow.product.internal.domain.PrintToneMode;
import com.stockflow.product.internal.domain.TaperedCupArtwork;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * JPA mapping of a print method (table {@code product.print_methods}) with its matrix cells. The code is fixed at
 * creation ({@code tg_print_methods_code_frozen}); the cells are cascaded and orphan-removed because the aggregate owns
 * them, as {@code fk_print_method_rules_method ON DELETE CASCADE} says.
 */
@Entity
@Table(name = "print_methods", schema = "product")
public class PrintMethodJpaEntity extends BaseEntity {

    @Column(name = "code", nullable = false, length = 32, updatable = false)
    private String code;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "ink_mode", nullable = false, length = 16)
    private PrintInkMode inkMode;

    @Column(name = "max_colours", nullable = false)
    private short maxColours;

    @Column(name = "white_ink", nullable = false)
    private boolean whiteInk;

    @Column(name = "white_counts", nullable = false)
    private boolean whiteCounts;

    @Column(name = "white_underbase", nullable = false)
    private boolean whiteUnderbase;

    @Enumerated(EnumType.STRING)
    @Column(name = "tone_mode", nullable = false, length = 8)
    private PrintToneMode toneMode;

    @Column(name = "min_line_mm", nullable = false, precision = 6, scale = 2)
    private BigDecimal minLineMm;

    @Column(name = "min_text_pt", nullable = false, precision = 6, scale = 2)
    private BigDecimal minTextPt;

    @Column(name = "min_reverse_line_mm", nullable = false, precision = 6, scale = 2)
    private BigDecimal minReverseLineMm;

    @Column(name = "min_reverse_text_pt", nullable = false, precision = 6, scale = 2)
    private BigDecimal minReverseTextPt;

    @Column(name = "special_inks", nullable = false)
    private boolean specialInks;

    @Enumerated(EnumType.STRING)
    @Column(name = "over_limit_policy", nullable = false, length = 8)
    private OverLimitPolicy overLimitPolicy;

    @Enumerated(EnumType.STRING)
    @Column(name = "tapered_cup_artwork", nullable = false, length = 16)
    private TaperedCupArtwork taperedCupArtwork;

    @Column(name = "customer_note", length = 200)
    private String customerNote;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private PrintConfigStatus status;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    @Column(name = "min_order_quantity")
    private Integer minOrderQuantity;

    @Column(name = "lead_time_days")
    private Integer leadTimeDays;

    @Enumerated(EnumType.STRING)
    @Column(name = "plate_reuse", nullable = false, length = 16)
    private PlateReuse plateReuse = PlateReuse.REUSABLE;

    @Column(name = "plate_idle_months")
    private Short plateIdleMonths;

    @Column(name = "plate_life_units")
    private Long plateLifeUnits;

    @OneToMany(mappedBy = "printMethod", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private List<PrintMethodRuleJpaEntity> cells = new ArrayList<>();

    protected PrintMethodJpaEntity() {
    }

    public PrintMethodJpaEntity(UUID id, String code) {
        super(id);
        this.code = code;
    }

    @SuppressWarnings("java:S107") // one argument per column of the method's specification
    public void apply(String name, PrintInkMode inkMode, int maxColours, boolean whiteInk, boolean whiteCounts,
                      boolean whiteUnderbase, PrintToneMode toneMode, BigDecimal minLineMm, BigDecimal minTextPt,
                      BigDecimal minReverseLineMm, BigDecimal minReverseTextPt, boolean specialInks,
                      OverLimitPolicy overLimitPolicy, TaperedCupArtwork taperedCupArtwork, String customerNote,
                      PrintConfigStatus status, int sortOrder) {
        this.name = name;
        this.inkMode = inkMode;
        this.maxColours = (short) maxColours;
        this.whiteInk = whiteInk;
        this.whiteCounts = whiteCounts;
        this.whiteUnderbase = whiteUnderbase;
        this.toneMode = toneMode;
        this.minLineMm = minLineMm;
        this.minTextPt = minTextPt;
        this.minReverseLineMm = minReverseLineMm;
        this.minReverseTextPt = minReverseTextPt;
        this.specialInks = specialInks;
        this.overLimitPolicy = overLimitPolicy;
        this.taperedCupArtwork = taperedCupArtwork;
        this.customerNote = customerNote;
        this.status = status;
        this.sortOrder = sortOrder;
    }

    /** The method's minimum order quantity and lead time: shown beside it, not part of its print rule. */
    public void applyTerms(Integer minOrderQuantity, Integer leadTimeDays) {
        this.minOrderQuantity = minOrderQuantity;
        this.leadTimeDays = leadTimeDays;
    }

    /** How the method's plates live (V20270420000700): read by the plate sets, not part of the print rule. */
    public void applyPlateLife(PlateReuse plateReuse, Integer plateIdleMonths, Long plateLifeUnits) {
        this.plateReuse = plateReuse;
        this.plateIdleMonths = plateIdleMonths == null ? null : plateIdleMonths.shortValue();
        this.plateLifeUnits = plateLifeUnits;
    }

    /** Appends a cell and points it back here; it is inserted with the method on the next flush. */
    public void addCell(PrintMethodRuleJpaEntity cell) {
        cell.attachTo(this);
        cells.add(cell);
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public PrintInkMode getInkMode() { return inkMode; }
    public int getMaxColours() { return maxColours; }
    public boolean isWhiteInk() { return whiteInk; }
    public boolean isWhiteCounts() { return whiteCounts; }
    public boolean isWhiteUnderbase() { return whiteUnderbase; }
    public PrintToneMode getToneMode() { return toneMode; }
    public BigDecimal getMinLineMm() { return minLineMm; }
    public BigDecimal getMinTextPt() { return minTextPt; }
    public BigDecimal getMinReverseLineMm() { return minReverseLineMm; }
    public BigDecimal getMinReverseTextPt() { return minReverseTextPt; }
    public boolean isSpecialInks() { return specialInks; }
    public OverLimitPolicy getOverLimitPolicy() { return overLimitPolicy; }
    public TaperedCupArtwork getTaperedCupArtwork() { return taperedCupArtwork; }
    public String getCustomerNote() { return customerNote; }
    public PrintConfigStatus getStatus() { return status; }
    public int getSortOrder() { return sortOrder; }
    public Integer getMinOrderQuantity() { return minOrderQuantity; }
    public Integer getLeadTimeDays() { return leadTimeDays; }
    public PlateReuse getPlateReuse() { return plateReuse; }
    public Integer getPlateIdleMonths() { return plateIdleMonths == null ? null : plateIdleMonths.intValue(); }
    public Long getPlateLifeUnits() { return plateLifeUnits; }
    public List<PrintMethodRuleJpaEntity> getCells() { return cells; }
}
