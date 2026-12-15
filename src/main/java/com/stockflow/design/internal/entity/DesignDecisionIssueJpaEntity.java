package com.stockflow.design.internal.entity;

import com.stockflow.design.internal.domain.DesignDecisionType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.io.Serializable;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * {@code design.design_decision_issue}: one element a return names (design-3d-print data design c13), in display
 * order - the rule broken, where, and a note. Only a return carries them, by the coordinator ({@code RETURNED}) or by
 * Sales ({@code SALES_RETURNED}); the decision type is repeated so the foreign key to {@code (id, decision)} holds it.
 * Append-only ({@code tg_design_decision_issue_append_only}). Written by tasks 2.4 and 2.14.
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key Spring Data would otherwise merge.</p>
 */
@Entity
@Table(name = "design_decision_issue", schema = "design")
@IdClass(DesignDecisionIssueJpaEntity.Key.class)
public class DesignDecisionIssueJpaEntity implements Persistable<DesignDecisionIssueJpaEntity.Key> {

    /** The decisions that carry issues ({@code ck_design_decision_issue_decision}). */
    public static final Set<DesignDecisionType> RETURNS = Set.of(DesignDecisionType.RETURNED,
            DesignDecisionType.SALES_RETURNED);

    /** The table's key: the decision and the issue's place in it. */
    public static class Key implements Serializable {
        private UUID decisionId;
        private short position;

        protected Key() {
        }

        public Key(UUID decisionId, short position) {
            this.decisionId = decisionId;
            this.position = position;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(decisionId, key.decisionId) && position == key.position;
        }

        @Override
        public int hashCode() {
            return Objects.hash(decisionId, position);
        }
    }

    @Id
    @Column(name = "decision_id", nullable = false, updatable = false)
    private UUID decisionId;

    @Id
    @Column(name = "position", nullable = false, updatable = false)
    private short position;

    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false, updatable = false, length = 40)
    private DesignDecisionType decision;

    @Column(name = "rule", nullable = false, updatable = false, length = 40)
    private String rule;

    @Column(name = "surface_code", updatable = false, length = 50)
    private String surfaceCode;

    @Column(name = "element_id", updatable = false, length = 100)
    private String elementId;

    @Column(name = "note", updatable = false, length = 500)
    private String note;

    @Transient
    private boolean fresh;

    protected DesignDecisionIssueJpaEntity() {
    }

    public DesignDecisionIssueJpaEntity(UUID decisionId, int position, DesignDecisionType decision, String rule,
                                        String surfaceCode, String elementId, String note) {
        if (!RETURNS.contains(decision) || position < 0 || position > Short.MAX_VALUE || rule == null
                || (elementId != null && surfaceCode == null)) {
            throw new IllegalArgumentException("An issue belongs to a return, at a position, with a rule; an element "
                    + "is on a surface");
        }
        this.decisionId = decisionId;
        this.position = (short) position;
        this.decision = decision;
        this.rule = rule;
        this.surfaceCode = surfaceCode;
        this.elementId = elementId;
        this.note = note;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    @Override
    public Key getId() { return new Key(decisionId, position); }

    @Override
    public boolean isNew() { return fresh; }

    public UUID getDecisionId() { return decisionId; }
    public int getPosition() { return position; }
    public DesignDecisionType getDecision() { return decision; }
    public String getRule() { return rule; }
    public String getSurfaceCode() { return surfaceCode; }
    public String getElementId() { return elementId; }
    public String getNote() { return note; }
}
