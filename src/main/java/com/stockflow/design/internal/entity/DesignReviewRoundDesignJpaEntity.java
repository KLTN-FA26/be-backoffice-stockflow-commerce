package com.stockflow.design.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * {@code design.design_review_round_design}: one design of a review round and the decision on it, null while it waits
 * (kltn-docs 12 BR-20). Changed only under the round's row lock, which decides when the round closes.
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key Spring Data would otherwise merge.</p>
 */
@Entity
@Table(name = "design_review_round_design", schema = "design")
@IdClass(DesignReviewRoundDesignJpaEntity.Key.class)
public class DesignReviewRoundDesignJpaEntity implements Persistable<DesignReviewRoundDesignJpaEntity.Key> {

    /** The table's key: the round and the design. */
    public static class Key implements Serializable {
        private UUID roundId;
        private UUID draftId;

        protected Key() {
        }

        public Key(UUID roundId, UUID draftId) {
            this.roundId = roundId;
            this.draftId = draftId;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(roundId, key.roundId)
                    && Objects.equals(draftId, key.draftId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(roundId, draftId);
        }
    }

    @Id
    @Column(name = "round_id", nullable = false, updatable = false)
    private UUID roundId;

    @Id
    @Column(name = "draft_id", nullable = false, updatable = false)
    private UUID draftId;

    @Column(name = "outcome", length = 20)
    private String outcome;

    @Column(name = "decided_at")
    private Instant decidedAt;

    /**
     * The Sales step (design-3d-print plan §11): {@code FORWARDED} or {@code RETURNED}, when and by whom; null while
     * Sales have not handled the design ({@code ck_design_review_round_design_sales}).
     */
    @Column(name = "sales_outcome", length = 20)
    private String salesOutcome;

    @Column(name = "sales_decided_at")
    private Instant salesDecidedAt;

    @Column(name = "sales_decided_by")
    private UUID salesDecidedBy;

    @Transient
    private boolean fresh;

    protected DesignReviewRoundDesignJpaEntity() {
    }

    public DesignReviewRoundDesignJpaEntity(UUID roundId, UUID draftId) {
        this.roundId = roundId;
        this.draftId = draftId;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    /** The Sales outcome a design forwarded to the coordinator carries. */
    public static final String FORWARDED = "FORWARDED";
    /** The outcome, and the Sales outcome, of a design returned to its customer. */
    public static final String RETURNED = "RETURNED";
    /** The outcome of a design its customer withdrew while it waited for Sales; it carries no Sales outcome. */
    public static final String WITHDRAWN = "WITHDRAWN";

    /**
     * {@code APPROVED} or {@code RETURNED} by the coordinator ({@code ck_design_review_round_design_outcome}), on a
     * design Sales forwarded only ({@code ck_design_review_round_design_order}).
     */
    public void decide(String decided, Instant at) {
        if (!FORWARDED.equals(salesOutcome) || outcome != null) {
            throw new IllegalStateException("The coordinator decides only a design Sales forwarded, once");
        }
        outcome = decided;
        decidedAt = at;
    }

    /** Sales forwarded the design to the coordinator (plan §11.2 rule 2); the row waits for their decision. */
    public void salesForward(UUID by, Instant at) {
        requireWithSales();
        salesOutcome = FORWARDED;
        salesDecidedAt = at;
        salesDecidedBy = by;
    }

    /**
     * Sales returned the design to its customer: the row is closed at once, returned, so the round no longer waits for
     * it ({@code ck_design_review_round_design_sales_return}).
     */
    public void salesReturn(UUID by, Instant at) {
        requireWithSales();
        salesOutcome = RETURNED;
        salesDecidedAt = at;
        salesDecidedBy = by;
        outcome = RETURNED;
        decidedAt = at;
    }

    /**
     * The customer withdrew the design before Sales decided it (owner item 5): the row closes, withdrawn, with no Sales
     * outcome - nobody returned it ({@code ck_design_review_round_design_withdrawn}) - and the round no longer waits
     * for it.
     */
    public void withdraw(Instant at) {
        requireWithSales();
        outcome = WITHDRAWN;
        decidedAt = at;
    }

    /** Whether the customer withdrew the design on this row. */
    public boolean withdrawn() {
        return WITHDRAWN.equals(outcome);
    }

    /** Whether the design was returned on this row, by Sales or by the coordinator. */
    public boolean returned() {
        return RETURNED.equals(outcome);
    }

    /**
     * Where the design stands in this round, from this row alone: {@code APPROVED}, {@code RETURNED} or
     * {@code WITHDRAWN} once closed,
     * else {@code PENDING_REVIEW} once Sales forwarded it, else {@code SALES_REVIEW}.
     */
    public String roundState() {
        if (outcome != null) {
            return outcome;
        }
        return FORWARDED.equals(salesOutcome) ? "PENDING_REVIEW" : "SALES_REVIEW";
    }

    /** Whether the design still waits for Sales on this row. */
    public boolean withSales() {
        return salesOutcome == null && outcome == null;
    }

    /** Whether the design waits for the coordinator on this row. */
    public boolean withCoordinator() {
        return FORWARDED.equals(salesOutcome) && outcome == null;
    }

    private void requireWithSales() {
        if (!withSales()) {
            throw new IllegalStateException("Sales handle a design once, before the coordinator");
        }
    }

    @Override
    public Key getId() { return new Key(roundId, draftId); }

    @Override
    public boolean isNew() { return fresh; }

    public UUID getRoundId() { return roundId; }
    public UUID getDraftId() { return draftId; }
    public String getOutcome() { return outcome; }
    public Instant getDecidedAt() { return decidedAt; }
    public String getSalesOutcome() { return salesOutcome; }
    public Instant getSalesDecidedAt() { return salesDecidedAt; }
    public UUID getSalesDecidedBy() { return salesDecidedBy; }
}
