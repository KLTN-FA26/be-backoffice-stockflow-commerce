package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.ColumnTransformer;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * {@code ordering.pricing_policy} (V20270420000100; ADR-0021 layer (a)): the one row of the company's markup pair and
 * the settings of the cost flow. Not a {@code BaseEntity}: its key is the constant 1 ({@code ck_pricing_policy_single})
 * and the migration seeds the row, so the application only loads and updates it - as
 * the price-approval threshold's row did for the threshold this replaces (dropped with B2.3).
 */
@Entity
@Table(name = "pricing_policy", schema = "ordering")
public class PricingPolicyJpaEntity extends AuditableEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Short id;

    @Column(name = "min_markup_percent", nullable = false, precision = 6, scale = 2)
    private BigDecimal minMarkupPercent;

    @Column(name = "target_markup_percent", nullable = false, precision = 6, scale = 2)
    private BigDecimal targetMarkupPercent;

    @Column(name = "suggested_price_step", nullable = false)
    private int suggestedPriceStep;

    @Column(name = "cost_validity_days", nullable = false)
    private short costValidityDays;

    @Column(name = "cost_expiry_notice_days", nullable = false)
    private short costExpiryNoticeDays;

    /**
     * The digest's hour, carried as text: {@code hibernate.jdbc.time_zone: UTC} shifts a {@code LocalTime} bound to a
     * {@code TIME} column by the JVM's offset (08:00 read back as 16:00 on a machine at UTC+8), and an hour of the day
     * has no zone to convert.
     */
    @Column(name = "cost_digest_time", nullable = false, columnDefinition = "time")
    @ColumnTransformer(read = "to_char(cost_digest_time, 'HH24:MI')", write = "CAST(? AS time)")
    private String costDigestTime;

    @Column(name = "cost_request_due_hours", nullable = false)
    private short costRequestDueHours;

    @Column(name = "price_review_due_hours", nullable = false)
    private short priceReviewDueHours;

    /** V20270421000600: the routing step's working hours; read only here, no screen edits it yet. */
    @Column(name = "route_due_hours", nullable = false, insertable = false, updatable = false)
    private short routeDueHours;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("HH:mm");

    protected PricingPolicyJpaEntity() {
    }

    /** The values of a save and who made it; the version moves at flush. */
    public void apply(BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, int suggestedPriceStep,
                      int costValidityDays, int costExpiryNoticeDays, LocalTime costDigestTime,
                      int costRequestDueHours, int priceReviewDueHours, UUID by) {
        this.minMarkupPercent = minMarkupPercent;
        this.targetMarkupPercent = targetMarkupPercent;
        this.suggestedPriceStep = suggestedPriceStep;
        this.costValidityDays = (short) costValidityDays;
        this.costExpiryNoticeDays = (short) costExpiryNoticeDays;
        this.costDigestTime = costDigestTime.format(HOUR);
        this.costRequestDueHours = (short) costRequestDueHours;
        this.priceReviewDueHours = (short) priceReviewDueHours;
        this.updatedBy = by;
    }

    public Short getId() { return id; }
    public BigDecimal getMinMarkupPercent() { return minMarkupPercent; }
    public BigDecimal getTargetMarkupPercent() { return targetMarkupPercent; }
    public int getSuggestedPriceStep() { return suggestedPriceStep; }
    public int getCostValidityDays() { return costValidityDays; }
    public int getCostExpiryNoticeDays() { return costExpiryNoticeDays; }
    public LocalTime getCostDigestTime() { return LocalTime.parse(costDigestTime, HOUR); }
    public int getCostRequestDueHours() { return costRequestDueHours; }
    public int getPriceReviewDueHours() { return priceReviewDueHours; }
    public int getRouteDueHours() { return routeDueHours; }
    public UUID getUpdatedBy() { return updatedBy; }
    public long getVersion() { return version; }
}
