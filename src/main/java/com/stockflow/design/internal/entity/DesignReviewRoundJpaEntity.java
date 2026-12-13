package com.stockflow.design.internal.entity;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code design.design_review_round}: drafts of a project submitted together (kltn-docs 12 §4.10; BR-19, BR-20), one
 * item in the Production Coordinator's queue. Each design in it is decided on its own
 * ({@link DesignReviewRoundDesignJpaEntity}); the round closes once every one is.
 */
@Entity
@Table(name = "design_review_round", schema = "design")
public class DesignReviewRoundJpaEntity extends BaseEntity {

    @Column(name = "project_id", nullable = false, updatable = false)
    private UUID projectId;
    @Column(name = "submitted_by", nullable = false, updatable = false)
    private UUID submittedBy;
    @Column(name = "submitted_at", nullable = false, updatable = false)
    private Instant submittedAt;
    @Column(name = "closed_at")
    private Instant closedAt;
    /**
     * The wording of the commitment the customer agreed to when submitting the round: they hold the rights to every
     * image of its designs (task 3.6). Who and when are {@code submittedBy} and {@code submittedAt}: the commitment is
     * part of the submission ({@code ck_design_review_round_image_rights}).
     */
    @Column(name = "image_rights_terms", nullable = false, updatable = false, length = 32)
    private String imageRightsTerms;

    protected DesignReviewRoundJpaEntity() {
    }

    public DesignReviewRoundJpaEntity(UUID projectId, UUID submittedBy, Instant submittedAt, String imageRightsTerms) {
        super(Identifiers.newId());
        if (imageRightsTerms == null || !imageRightsTerms.matches("[A-Z][A-Z0-9-]*/[0-9]{1,4}")) {
            throw new IllegalArgumentException("A round records the image rights wording the customer agreed to");
        }
        this.projectId = projectId;
        this.submittedBy = submittedBy;
        this.submittedAt = submittedAt;
        this.imageRightsTerms = imageRightsTerms;
    }

    /** Every design in it has been approved or returned (BR-20). */
    public void close(Instant at) {
        closedAt = at;
    }

    /**
     * A design of the round was decided at {@code at}, whether or not others still wait: the round's own columns may
     * not have changed, so auditing would not stamp it and the list - changed last first - would not move it up
     * (SORT-COL-0303). Never moves the stamp back.
     */
    public void decisionMadeAt(Instant at) {
        touch(at);
    }

    public UUID getProjectId() { return projectId; }
    public UUID getSubmittedBy() { return submittedBy; }
    public Instant getSubmittedAt() { return submittedAt; }
    public Instant getClosedAt() { return closedAt; }
    public String getImageRightsTerms() { return imageRightsTerms; }
}
