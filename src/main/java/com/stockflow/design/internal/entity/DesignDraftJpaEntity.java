package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.internal.domain.DesignStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A design (kltn-docs 12 §5.1): the customer's own, from start to approval. File uploads, layout saves, the submission
 * and the review all serialise through its row lock.
 *
 * <p>A design a customer started is drawn on one variant's customization template (BR-01): the variant, its SKU, the
 * template and its code are set when it is started and never change ({@code ck_design_draft_template}: all four or
 * none - a design staff started before customers designed has none, and is only read).</p>
 */
@Entity
@Table(name = "design_draft", schema = "design")
public class DesignDraftJpaEntity extends BaseEntity {

    @Column(name = "customer_id", nullable = false)
    private UUID customerId;

    @Column(name = "product_id", nullable = false)
    private UUID productId;

    @Column(name = "name", length = 200)
    private String name;

    @Column(name = "spec", length = 4000)
    private String spec;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private DesignStatus status;

    @Column(name = "owner_user_id")
    private UUID ownerUserId;
    @Column(name = "current_artifact_id")
    private UUID currentArtifactId;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "current_artifacts", nullable = false, columnDefinition = "jsonb")
    private Map<DesignArtifactRole, UUID> currentArtifacts = new EnumMap<>(DesignArtifactRole.class);

    /** Who last decided the review, and the reason given when it was returned. */
    @Column(name = "reviewed_by")
    private UUID reviewedBy;
    @Column(name = "review_notes", length = 2000)
    private String reviewNotes;
    @Column(name = "parent_snapshot_id", updatable = false)
    private UUID parentSnapshotId;
    @Column(name = "variant_id", updatable = false)
    private UUID variantId;
    @Column(name = "sku", length = 64, updatable = false)
    private String sku;
    @Column(name = "template_id", updatable = false)
    private UUID templateId;
    @Column(name = "template_code", length = 50, updatable = false)
    private String templateCode;
    @Column(name = "review_requested_at")
    private Instant reviewRequestedAt;
    @Column(name = "reviewed_at")
    private Instant reviewedAt;
    @Column(name = "archived_at")
    private Instant archivedAt;
    @Column(name = "project_id", nullable = false)
    private UUID projectId;

    /**
     * The print method and layout the customer chose, copied from the layout document's {@code print} block on every
     * write of the layout ({@code tg_design_draft_print_block} keeps the two equal); null while not chosen, and always
     * on a design without a template ({@code ck_design_draft_print_choice}).
     */
    @Column(name = "print_method_code", length = 32)
    private String printMethodCode;
    @Column(name = "print_layout", length = 16)
    private String printLayout;
    /**
     * What the machine counted when the design was submitted, and its "needs checking" flags as a JSON array; set
     * while it waits for review and once approved, cleared when it is returned ({@code ck_design_draft_print_count},
     * {@code ck_design_draft_print_submitted}).
     */
    @Column(name = "counted_colours")
    private Short countedColours;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "review_flags", columnDefinition = "jsonb")
    private String reviewFlags;

    protected DesignDraftJpaEntity() {
    }

    public DesignDraftJpaEntity(UUID id, UUID customerId, UUID productId, String name,
                                String spec, DesignStatus status) {
        super(id);
        this.customerId = customerId;
        this.productId = productId;
        this.name = name;
        this.spec = spec;
        this.status = status;
    }

    /** The customer's own login that owns the design (BR-01); set once, when it is started. */
    public void ownedBy(UUID owner) { ownerUserId = owner; }

    /** The variant and template a customer's design is drawn on; called once, before the draft is first saved. */
    public void drawOn(UUID variant, String variantSku, UUID template, String code) {
        variantId = variant;
        sku = variantSku;
        templateId = template;
        templateCode = code;
    }

    public void derivedFrom(UUID snapshotId) { parentSnapshotId = snapshotId; }

    /** Joins a project of its own customer (kltn-docs 12 BR-17; fk_design_draft_project). */
    public void joinProject(UUID project) { projectId = project; }

    /** Leaves its project; never while it waits for review (tg_design_draft_project_while_pending). */

    public void rename(String nextName) { name = nextName; }

    /** The current file of {@code role}; the customer preview is also the design's current artifact. */
    public void attachArtifact(DesignArtifactRole role, UUID artifactId) {
        currentArtifacts.put(role, artifactId);
        if (role == DesignArtifactRole.CUSTOMER_PREVIEW) {
            currentArtifactId = artifactId;
        }
    }

    /**
     * The print method and layout of the layout just written ({@code null} for a layout with no {@code print} block).
     *
     * @return whether they changed
     */
    public boolean choosePrint(String methodCode, String layout) {
        if ((methodCode == null) != (layout == null) || (methodCode != null && templateId == null)) {
            throw new IllegalArgumentException("A print method goes with a layout, on a design drawn on a template");
        }
        boolean changed = !java.util.Objects.equals(printMethodCode, methodCode)
                || !java.util.Objects.equals(printLayout, layout);
        printMethodCode = methodCode;
        printLayout = layout;
        return changed;
    }

    /**
     * Passed preflight (kltn-docs 12 §4.3 step 12): it waits for Sales first (design-3d-print plan §11.2 rule 1), then
     * the coordinator, and nothing changes it meanwhile (BR-07). It carries what was counted at submission: the colours
     * and the flags (a JSON array, empty when nothing needs checking). A design on a template is submitted only with a
     * print choice.
     */
    public void submitForReview(Instant at, int counted, String flags) {
        if (templateId != null && printMethodCode == null) {
            throw new IllegalStateException("A design drawn on a template is submitted with a print method");
        }
        if (counted < 0 || flags == null) {
            throw new IllegalArgumentException("A submission records the colours counted and its flags");
        }
        status = DesignStatus.SALES_REVIEW;
        reviewRequestedAt = at;
        countedColours = (short) counted;
        reviewFlags = flags;
    }

    /**
     * Sales forwarded it to the coordinator (plan §11.2 rule 2): it waits for the technical review, still unchanged,
     * with what was counted at its submission.
     */
    public void forwardToCoordinator() {
        if (status != DesignStatus.SALES_REVIEW) {
            throw new IllegalStateException("Only a design waiting for Sales is forwarded");
        }
        status = DesignStatus.PENDING_REVIEW;
    }

    /**
     * Returned with a reason (BR-06) by the Production Coordinator, or by Sales before them (plan §11.2 rule 2): a
     * draft again, for the customer to change. What was counted at the submission goes with it: the next submission
     * counts again, and goes through Sales again (rule 6).
     */
    public void returnToDraft(UUID reviewer, String reason, Instant at) {
        if (status != DesignStatus.SALES_REVIEW && status != DesignStatus.PENDING_REVIEW) {
            throw new IllegalStateException("Only a design waiting for review is returned");
        }
        status = DesignStatus.DRAFT;
        reviewedBy = reviewer;
        reviewNotes = reason;
        reviewedAt = at;
        countedColours = null;
        reviewFlags = null;
    }

    /**
     * Withdrawn by its customer while it waited for Sales (owner item 5): the draft it was before the submission.
     * Nobody reviewed it, so the last review stays as it was - none for a first submission, the earlier return
     * otherwise - and what was counted at the submission goes, as the next submission counts again.
     */
    public void withdrawToDraft() {
        if (status != DesignStatus.SALES_REVIEW) {
            throw new IllegalStateException("Only a design waiting for Sales is withdrawn");
        }
        status = DesignStatus.DRAFT;
        countedColours = null;
        reviewFlags = null;
    }

    /** Approved (BR-09): files, snapshot and the customer's SKU were issued in the same step; final (BR-08). */
    public void approve(UUID reviewer, Instant at) {
        status = DesignStatus.APPROVED;
        reviewedBy = reviewer;
        reviewNotes = null;
        reviewedAt = at;
    }

    /**
     * A deleted draft (BR-16): kept with its history, seen by nobody. Only a submitted or approved design keeps a
     * count ({@code ck_design_draft_print_submitted}), so an archived one drops it; the approved snapshot keeps what was
     * confirmed.
     */
    public void archive(Instant at) {
        status = DesignStatus.ARCHIVED;
        archivedAt = at;
        countedColours = null;
        reviewFlags = null;
    }

    public UUID getCustomerId() { return customerId; }
    public UUID getProductId() { return productId; }
    public String getName() { return name; }
    public String getSpec() { return spec; }
    public DesignStatus getStatus() { return status; }
    public UUID getOwnerUserId() { return ownerUserId; }
    public UUID getCurrentArtifactId() { return currentArtifactId; }
    public Map<DesignArtifactRole, UUID> getCurrentArtifacts() { return Map.copyOf(currentArtifacts); }
    public UUID getReviewedBy() { return reviewedBy; }
    public String getReviewNotes() { return reviewNotes; }
    public UUID getParentSnapshotId() { return parentSnapshotId; }
    public UUID getVariantId() { return variantId; }
    public String getSku() { return sku; }
    public UUID getTemplateId() { return templateId; }
    public String getTemplateCode() { return templateCode; }
    public Instant getReviewRequestedAt() { return reviewRequestedAt; }
    public Instant getReviewedAt() { return reviewedAt; }
    public Instant getArchivedAt() { return archivedAt; }
    public UUID getProjectId() { return projectId; }
    public String getPrintMethodCode() { return printMethodCode; }
    public String getPrintLayout() { return printLayout; }
    public Integer getCountedColours() { return countedColours == null ? null : countedColours.intValue(); }
    public String getReviewFlags() { return reviewFlags; }
}
