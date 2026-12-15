package com.stockflow.design.internal.entity;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;

/** Append-only business evidence, including unsuccessful technical reviews and customer feedback. */
@Entity
@Table(name = "design_decision", schema = "design")
public class DesignDecisionJpaEntity extends BaseEntity {
    @Column(name = "draft_id", nullable = false, updatable = false)
    private UUID draftId;
    @Column(name = "artifact_id", updatable = false)
    private UUID artifactId;
    @Column(name = "actor_id", nullable = false, updatable = false)
    private UUID actorId;
    @Column(name = "decision", nullable = false, updatable = false, length = 40)
    private String decision;
    @Column(name = "notes", nullable = false, updatable = false, length = 4000)
    private String notes;
    @Column(name = "draft_version", nullable = false, updatable = false)
    private long draftVersion;
    /**
     * The print method and layout Sales or the coordinator suggested when returning the design; both or neither, and
     * only on a return ({@code ck_design_decision_suggestion}). Written by tasks 2.4 and 2.14.
     */
    @Column(name = "suggested_print_method_code", updatable = false, length = 32)
    private String suggestedPrintMethodCode;
    @Column(name = "suggested_print_layout", updatable = false, length = 16)
    private String suggestedPrintLayout;
    protected DesignDecisionJpaEntity() { }
    public DesignDecisionJpaEntity(DesignDraftJpaEntity draft, UUID actor, String decision, String notes) {
        super(Identifiers.newId()); this.draftId = draft.getId(); this.artifactId = draft.getCurrentArtifactId();
        this.actorId = actor; this.decision = decision; this.notes = notes; this.draftVersion = draft.getVersion();
    }
    /**
     * A return suggesting another print method and layout (design-3d-print plan §11.3): staff never change the method
     * themselves, the customer takes the suggestion with one click and renders the files again.
     */
    public DesignDecisionJpaEntity(DesignDraftJpaEntity draft, UUID actor, String decision, String notes,
                                   String suggestedMethod, String suggestedLayout) {
        this(draft, actor, decision, notes);
        if ((suggestedMethod == null) != (suggestedLayout == null)
                || (suggestedMethod != null && !"RETURNED".equals(decision) && !"SALES_RETURNED".equals(decision))) {
            throw new IllegalArgumentException("Only a return suggests a print method, with its layout");
        }
        this.suggestedPrintMethodCode = suggestedMethod;
        this.suggestedPrintLayout = suggestedLayout;
    }
    public UUID getDraftId() { return draftId; }
    public UUID getArtifactId() { return artifactId; }
    public UUID getActorId() { return actorId; }
    public String getDecision() { return decision; }
    public String getNotes() { return notes; }
    public long getDraftVersion() { return draftVersion; }
    public String getSuggestedPrintMethodCode() { return suggestedPrintMethodCode; }
    public String getSuggestedPrintLayout() { return suggestedPrintLayout; }
}
