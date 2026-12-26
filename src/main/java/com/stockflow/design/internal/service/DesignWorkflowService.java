package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.internal.domain.DesignReadRights;
import com.stockflow.design.internal.domain.CustomerDesignRules;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.entity.DesignSnapshotJpaEntity;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignSnapshotJpaRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reading a design - the list of a user's own, one design, its history and its approved snapshot - and revising an
 * approved one. Who reads is {@link CustomerDesignRules#requireReader}: the owner, a reviewer while a customer's
 * design waits for review, and the sales staff while a quote request on it is open and it waits for review or is
 * approved (BR-03, plan D7). Starting, laying out, submitting and deciding a design are
 * {@link CustomerDesignService}, {@link DesignSubmissionService} and {@link DesignReviewService}.
 */
@Service
@Transactional
public class DesignWorkflowService {

    private final DesignDraftJpaRepository drafts;
    private final DesignSnapshotJpaRepository snapshots;
    private final DesignDecisionJpaRepository decisions;
    private final DraftViews views;
    private final CustomerDesignService customerDesigns;
    private final DesignProjectService projects;
    private final com.stockflow.product.api.CustomerSkus customerSkus;
    private final com.stockflow.design.internal.repository.DesignArtifactJpaRepository artifacts;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    @SuppressWarnings("java:S107")
    public DesignWorkflowService(DesignDraftJpaRepository drafts, DesignSnapshotJpaRepository snapshots,
                                 DesignDecisionJpaRepository decisions, DraftViews views,
                                 CustomerDesignService customerDesigns, DesignProjectService projects,
                                 com.stockflow.product.api.CustomerSkus customerSkus,
                                 com.stockflow.design.internal.repository.DesignArtifactJpaRepository artifacts,
                                 com.fasterxml.jackson.databind.ObjectMapper json) {
        this.artifacts = artifacts;
        this.json = json;
        this.drafts = drafts;
        this.snapshots = snapshots;
        this.decisions = decisions;
        this.views = views;
        this.customerDesigns = customerDesigns;
        this.projects = projects;
        this.customerSkus = customerSkus;
    }

    /**
     * A design as the API shows it. {@code sku} and
     * {@code templateCode} are null for a design staff started before customers designed; {@code reviewNotes} is the
     * coordinator's reason when it was returned; {@code updatedAt} is when the design or its layout last changed;
     * {@code customerSku} is the customer's own SKU, issued at approval, so null until the design is approved;
     * {@code customerName} names the customer whose design it is; {@code variantSlug} is the storefront page of the variant
     * it is drawn on (kltn-docs 13 chốt lại 2026-12-02), null for a design on no variant. {@code print} is how it
     * prints (design-3d-print plan §4.3), null before a method is chosen; {@code lastReturn} what the latest return
     * said, by Sales or the coordinator - only while the design is a draft returned for changes.
     */
    public record DraftView(UUID id, UUID customerId, UUID productId, UUID ownerUserId, String name, String spec,
            String status, UUID currentArtifactId, UUID reviewedBy, String reviewNotes, long version,
            UUID parentSnapshotId, String sku, String templateCode, Instant reviewRequestedAt,
            Instant reviewedAt, Instant updatedAt, UUID projectId, String previewUrl, String variantName,
            String productName, String customerSku, String customerName, Integer unitsPerCarton,
            String projectName, String projectStatus, String reviewedByName,
            String variantSlug, PrintView print, ReturnView lastReturn) { }

    /**
     * How a design prints (design-3d-print plan §4.3, §10.1 V6): the method and layout chosen; what the machine counted
     * at submission - the colours and the "needs checking" flags, null before submission -; and the method's colour
     * limit and over-limit policy ({@code REVIEW}, {@code BLOCK}) as they are now, null when it is no longer offered on
     * the template; {@code artworkForm} of a tapered cup's wall under that method ({@code RECT_MEDIAN},
     * {@code FLAT_DEVELOPED}), null for a bag, a box, a straight cup or a method no longer offered; {@code modelKind}
     * of the template ({@code parametric-box}): which faces a layout prints depends on it, null without a template.
     */
    public record PrintView(String methodCode, String methodName, String layout, Integer countedColours,
                            List<Map<String, Object>> reviewFlags, Integer maxColours, String overLimitPolicy,
                            ConfirmedPrintView confirmed, String artworkForm, String modelKind) { }

    /**
     * What an approved design is printed with, as its snapshot froze it (owner item 8; {@link ConfirmedPrints}): the
     * method and its name at approval, the layout, the colours and plates the coordinator confirmed, why it was approved
     * over the limit (null within it) and the fingerprint of the rule its print file was drawn under (null when the
     * file recorded none).
     */
    public record ConfirmedPrintView(String methodCode, String methodName, String layout, int colourCount,
                                     int plateCount, String overLimitReason, String ruleFingerprint) { }

    /**
     * The latest return of a design (plan §4.3, §11.3): {@code decision} {@code SALES_RETURNED} or {@code RETURNED},
     * the note, who and when, the issues to fix in order, and another print method offered on its template, both or
     * neither - which the customer takes with {@code POST /designs/{id}/print-choice}.
     */
    public record ReturnView(String decision, String notes, UUID returnedBy, Instant returnedAt, List<IssueView> issues,
                             String suggestedPrintMethodCode, String suggestedPrintLayout) { }

    /** One thing to fix: the rule broken, the print area and element it is about (absent for the whole design). */
    public record IssueView(String rule, String surfaceCode, String elementId, String note) { }

    /**
     * An approved design's snapshot. {@code document}, {@code documentChecksum}, {@code assets} and
     * {@code customerSku} are null for a snapshot of the staff workflow; {@code sourceFiles} is empty for it.
     */
    public record SnapshotView(UUID id, UUID draftId, UUID artifactId, String checksum, String spec,
            UUID confirmedBy, Instant confirmedAt, List<SnapshotArtifactView> artifacts, String document,
            String documentChecksum, List<SnapshotAssetView> assets, String customerSku,
            List<SnapshotSourceFileView> sourceFiles, ConfirmedPrintView print) { }

    public record SnapshotArtifactView(UUID artifactId, DesignArtifactRole role, String originalName,
                                       String contentType, long sizeBytes, String checksum) { }

    public record SnapshotAssetView(UUID assetId, String originalName, String contentType, long sizeBytes,
                                    String checksum, int widthPx, int heightPx) { }

    /** A source file the snapshot froze (task 4.3); downloaded through the design's own source-file link. */
    public record SnapshotSourceFileView(UUID sourceFileId, UUID assetId, String format, String originalName,
                                         String contentType, long sizeBytes, String checksum) { }

    public record DecisionView(UUID actorId, UUID artifactId, String decision, String notes, long version,
                               Instant at) { }

    /** What the design list shows when no status is asked for: every design but an archived one (§4.2 step 8). */
    private static final List<DesignStatus> LISTED = List.of(DesignStatus.DRAFT, DesignStatus.SALES_REVIEW,
            DesignStatus.PENDING_REVIEW, DesignStatus.APPROVED);

    /**
     * The user's own designs, newest first: in {@code status} when one is given (in any case; blank is none),
     * otherwise every one but an archived design. An archived design is listed for nobody (BR-16), so asking for
     * {@code ARCHIVED} - or for a status that does not exist - is a 400. {@code inProject} keeps only the designs in a
     * design project ({@code true}) or in none ({@code false}); null keeps both.
     */
    @Transactional(readOnly = true)
    public Page<DraftView> list(UUID actor, String status, Boolean inProject, Pageable page) {
        return list(actor, status, inProject, false, page);
    }

    /**
     * As {@link #list(UUID, String, Boolean, Pageable)}; {@code returned} keeps only the drafts a reviewer sent back
     * (a DRAFT with a review decision on it, the rule {@code DraftViews} reads a return by), the oldest return first -
     * what the customer's to-do list asks for. A status other than DRAFT with it is a 400: no such design exists.
     */
    @Transactional(readOnly = true)
    public Page<DraftView> list(UUID actor, String status, Boolean inProject, boolean returned, Pageable page) {
        authenticated(actor);
        List<DesignStatus> wanted = statuses(status);
        if (returned && !wanted.contains(DesignStatus.DRAFT)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "returned designs are drafts");
        }
        var spec = DesignDraftJpaRepository.ownedBy(actor, returned ? List.of(DesignStatus.DRAFT) : wanted, inProject);
        if (returned) spec = spec.and(DesignDraftJpaRepository.returnedForChanges());
        Page<DesignDraftJpaEntity> found = drafts.findAll(spec, Pages.of(page.getPageNumber(), page.getPageSize(),
                returned ? org.springframework.data.domain.Sort.by("reviewedAt", "id")
                        : com.stockflow.common.persistence.SortWhitelist.updatedFirst()));
        return new PageImpl<>(views.of(found.getContent()), found.getPageable(), found.getTotalElements());
    }

    private static List<DesignStatus> statuses(String status) {
        if (status == null || status.isBlank()) {
            return LISTED;
        }
        return LISTED.stream().filter(s -> s.name().equalsIgnoreCase(status.strip())).findFirst().map(List::of)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER,
                        "status must be one of " + LISTED));
    }

    @Transactional(readOnly = true)
    public DraftView get(UUID id, UUID actor, DesignReadRights rights) {
        return views.of(readable(id, actor, rights));
    }

    @Transactional(readOnly = true)
    public Page<DecisionView> history(UUID id, UUID actor, DesignReadRights rights, Pageable page) {
        readable(id, actor, rights);
        return decisions.findByDraftIdOrderByCreatedAtDescIdDesc(id, Pages.of(page.getPageNumber(),
                page.getPageSize())).map(d -> new DecisionView(d.getActorId(), d.getArtifactId(), d.getDecision(),
                d.getNotes(), d.getDraftVersion(), d.getCreatedAt()));
    }

    /** The approved design's snapshot, to its owner (approved designs are looked up by staff through snapshots). */
    @Transactional(readOnly = true)
    public SnapshotView snapshot(UUID id, UUID actor) {
        readable(id, actor, DesignReadRights.NONE);
        var snapshot = snapshots.findByDraftId(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        String fingerprint = snapshot.getArtifactId() == null ? null : artifacts.findById(snapshot.getArtifactId())
                .map(com.stockflow.design.internal.entity.DesignArtifactJpaEntity::getPrintRuleFingerprint)
                .orElse(null);
        return snapshotView(snapshot, customerSkus.ofSnapshot(snapshot.getId())
                .map(com.stockflow.product.api.CustomerSku::sku).orElse(null), ConfirmedPrints.of(
                snapshot.getPrintMethodCode(), snapshot.getPrintLayout(), snapshot.getColourCount(),
                snapshot.getPlateCount(), snapshot.getOverLimitReason(), snapshot.getPrintRule(), fingerprint, json));
    }

    /**
     * A revision of an approved design (kltn-docs 12 §4.7). A customer's design is revised by
     * {@link CustomerDesignService#revise}: same variant and template, the approved layout and images copied, counted
     * against the draft limit. A design staff started has no layout to copy: the revision is a new draft of the same
     * customer and product naming the same snapshot, counted against the limit too (B37).
     *
     * <p>Either way the revision is written into a project (BR-23.3): {@code projectId} when the caller names one,
     * else the source's own while it is open and has room; otherwise it is refused before anything is written
     * ({@link DesignProjectService#lockForCopy}).</p>
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design", resourceId = "#id")
    public DraftView fork(UUID id, UUID actor, UUID projectId) {
        var source = readable(id, actor, DesignReadRights.NONE);
        if (source.getTemplateId() != null) {
            return customerDesigns.revise(id, actor, projectId);
        }
        if (source.getStatus() != DesignStatus.APPROVED) {
            throw new BusinessException(ErrorCode.CONFLICT, "Only an approved design can be revised");
        }
        UUID snapshotId = snapshots.findByDraftId(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "The approved design has no snapshot"))
                .getId();
        DesignProjectJpaEntity project = projects.lockForCopy(id, projectId, actor, source.getCustomerId());
        customerDesigns.requireRoomForDraft(source.getCustomerId());
        var draft = new DesignDraftJpaEntity(com.stockflow.common.id.Identifiers.newId(), source.getCustomerId(),
                source.getProductId(), source.getName(), source.getSpec(), DesignStatus.DRAFT);
        draft.ownedBy(source.getOwnerUserId());
        draft.derivedFrom(snapshotId);
        projects.writeNew(project, draft, actor);
        decisions.save(new com.stockflow.design.internal.entity.DesignDecisionJpaEntity(draft, actor,
                com.stockflow.design.internal.domain.DesignDecisionType.DERIVED_FROM_SNAPSHOT.name(),
                snapshotId.toString()));
        return views.of(draft);
    }

    private DesignDraftJpaEntity readable(UUID id, UUID actor, DesignReadRights rights) {
        authenticated(actor);
        var draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireReader(actor, draft.getOwnerUserId(), draft.getCustomerId(), draft.getStatus(),
                draft.getTemplateId() != null, rights, () -> drafts.hasOpenQuoteRequest(id));
        return draft;
    }

    private static void authenticated(UUID actor) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
    }

    static SnapshotView snapshotView(DesignSnapshotJpaEntity s, String customerSku, ConfirmedPrintView print) {
        return new SnapshotView(s.getId(), s.getDraftId(), s.getArtifactId(), s.getChecksum(), s.getSpec(),
                s.getConfirmedBy(), s.getConfirmedAt(), s.getArtifactManifest().stream().map(value ->
                new SnapshotArtifactView(value.artifactId(), value.role(), value.originalName(), value.contentType(),
                        value.sizeBytes(), value.checksum())).toList(), s.getDocument(), s.getDocumentChecksum(),
                s.getAssets() == null ? null : s.getAssets().stream().map(asset -> new SnapshotAssetView(
                        asset.assetId(), asset.originalName(), asset.contentType(), asset.sizeBytes(),
                        asset.checksum(), asset.widthPx(), asset.heightPx())).toList(),
                customerSku, s.getSourceFiles().stream().map(file -> new SnapshotSourceFileView(file.sourceFileId(),
                        file.assetId(), file.format().name(), file.originalName(), file.contentType(),
                        file.sizeBytes(), file.checksum())).toList(), print);
    }
}
