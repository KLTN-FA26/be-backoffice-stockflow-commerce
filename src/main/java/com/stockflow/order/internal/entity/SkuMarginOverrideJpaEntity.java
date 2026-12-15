package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.sku_margin_override} with its {@code sku_margin_override_break} rows (V20270420000200; ADR-0021
 * layer (c)): the Sales Manager's band on one cost sheet in force. Changing the pairs per break replaces the element
 * collection, which Hibernate writes as a delete of the band's rows and inserts of the new ones - allowed while the
 * sheet is ACTIVE ({@code tg_sku_margin_override_break_sheet}).
 */
@Entity
@Table(name = "sku_margin_override", schema = "ordering")
public class SkuMarginOverrideJpaEntity extends BaseEntity {

    /** One row of {@code ordering.sku_margin_override_break}: the pair of one break of the band's sheet. */
    @Embeddable
    public static class BreakPair {

        @Column(name = "cost_sheet_id", nullable = false)
        private UUID costSheetId;

        @Column(name = "min_cartons", nullable = false)
        private int minCartons;

        @Column(name = "min_markup_percent", nullable = false, precision = 6, scale = 2)
        private BigDecimal minMarkupPercent;

        @Column(name = "target_markup_percent", nullable = false, precision = 6, scale = 2)
        private BigDecimal targetMarkupPercent;

        protected BreakPair() {
        }

        public BreakPair(UUID costSheetId, int minCartons, BigDecimal minMarkupPercent,
                         BigDecimal targetMarkupPercent) {
            this.costSheetId = costSheetId;
            this.minCartons = minCartons;
            this.minMarkupPercent = minMarkupPercent;
            this.targetMarkupPercent = targetMarkupPercent;
        }

        public UUID getCostSheetId() { return costSheetId; }
        public int getMinCartons() { return minCartons; }
        public BigDecimal getMinMarkupPercent() { return minMarkupPercent; }
        public BigDecimal getTargetMarkupPercent() { return targetMarkupPercent; }
    }

    @Column(name = "cost_sheet_id", nullable = false, updatable = false) private UUID costSheetId;
    @Column(name = "min_markup_percent", nullable = false, precision = 6, scale = 2) private BigDecimal minMarkupPercent;
    @Column(name = "target_markup_percent", nullable = false, precision = 6, scale = 2)
    private BigDecimal targetMarkupPercent;
    @Column(name = "reason", nullable = false, length = 500) private String reason;
    @Column(name = "set_by", nullable = false) private UUID setBy;
    @Column(name = "set_at", nullable = false) private Instant setAt;
    @Column(name = "kept_from_override_id") private UUID keptFromOverrideId;
    @Column(name = "from_price_review_id") private UUID fromPriceReviewId;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "sku_margin_override_break", schema = "ordering",
            joinColumns = @JoinColumn(name = "override_id"))
    private List<BreakPair> breaks = new ArrayList<>();

    protected SkuMarginOverrideJpaEntity() {
    }

    public SkuMarginOverrideJpaEntity(UUID id, UUID costSheetId) {
        super(id);
        this.costSheetId = costSheetId;
    }

    /** The band's values as the Sales Manager saved them; the version moves at flush. */
    public void apply(BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, List<BreakPair> breaks,
                      String reason, UUID setBy, Instant setAt, UUID keptFromOverrideId, UUID fromPriceReviewId) {
        this.minMarkupPercent = minMarkupPercent;
        this.targetMarkupPercent = targetMarkupPercent;
        this.reason = reason;
        this.setBy = setBy;
        this.setAt = setAt;
        this.keptFromOverrideId = keptFromOverrideId;
        this.fromPriceReviewId = fromPriceReviewId;
        this.breaks.clear();
        this.breaks.addAll(breaks);
    }

    public UUID getCostSheetId() { return costSheetId; }
    public BigDecimal getMinMarkupPercent() { return minMarkupPercent; }
    public BigDecimal getTargetMarkupPercent() { return targetMarkupPercent; }
    public String getReason() { return reason; }
    public UUID getSetBy() { return setBy; }
    public Instant getSetAt() { return setAt; }
    public UUID getKeptFromOverrideId() { return keptFromOverrideId; }
    public UUID getFromPriceReviewId() { return fromPriceReviewId; }
    public List<BreakPair> getBreaks() { return Collections.unmodifiableList(breaks); }
}
