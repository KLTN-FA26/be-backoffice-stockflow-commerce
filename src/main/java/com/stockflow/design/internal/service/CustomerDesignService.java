package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.StorageException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.idempotency.IdempotencyKeys;
import com.stockflow.common.json.CanonicalJson;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.design.internal.domain.CustomerDesignRules;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesignDocumentRules;
import com.stockflow.design.internal.domain.DesignReadRights;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.DesignWorkflow;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDocumentJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.repository.DesignAssetJpaRepository;
import com.stockflow.design.internal.repository.DesignSourceFileJpaRepository;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDocumentJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignSnapshotJpaRepository;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.ProductSummary;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A design a customer makes on their own (kltn-docs 12 §4.1, §4.2, §4.7): started on one variant's customization
 * template, laid out in the storefront's studio and saved as a document, renamed and deleted while it is a draft, and
 * revised from an approved design.
 *
 * <p>Every write takes the design's row lock first and checks the version the customer saw (BR-11); a layout save
 * moves the version as any other write does, though it rewrites only the layout's row. Only the owner reaches a design
 * here; anyone else, and everyone once it is archived, is told it does not exist (BR-03, B38).</p>
 */
@Service
@Transactional
public class CustomerDesignService {

    /** As {@code ck_design_document_size}, and as the request body limit of the layout save. */
    static final int MAX_DOCUMENT_BYTES = 1_000_000;

    /** JavaScript's largest exact integer: a version above it would not survive the browser. */
    private static final double MAX_VERSION = 9_007_199_254_740_991d;

    private final DesignDraftJpaRepository drafts;
    private final DesignDocumentJpaRepository documents;
    private final DesignAssetJpaRepository assets;
    private final DesignSourceFileJpaRepository sourceFiles;
    private final DesignDecisionJpaRepository decisions;
    private final DesignSnapshotJpaRepository snapshots;
    private final CustomerService customers;
    private final ProductService products;
    private final PrintConfigs printConfigs;
    private final DraftViews views;
    private final DesignProjectQuoteRequestService projectQuoteRequests;
    private final DesignProjectService projects;
    private final EntityManager entityManager;
    private final Clock clock;
    private final FileTransfers files;
    private final TemplateAvailability availability;
    private final com.stockflow.product.api.ProductPublication publication;
    private final PrintRules printRules;

    @SuppressWarnings("java:S107")
    public CustomerDesignService(DesignDraftJpaRepository drafts, DesignDocumentJpaRepository documents,
                                 DesignAssetJpaRepository assets, DesignSourceFileJpaRepository sourceFiles,
                                 DesignDecisionJpaRepository decisions, DesignSnapshotJpaRepository snapshots,
                                 CustomerService customers, ProductService products, PrintConfigs printConfigs,
                                 DraftViews views, DesignProjectQuoteRequestService projectQuoteRequests, DesignProjectService projects, EntityManager entityManager, Clock clock,
                                 FileTransfers files, TemplateAvailability availability,
                                 com.stockflow.product.api.ProductPublication publication, PrintRules printRules) {
        this.printRules = printRules;
        this.drafts = drafts;
        this.documents = documents;
        this.assets = assets;
        this.sourceFiles = sourceFiles;
        this.decisions = decisions;
        this.snapshots = snapshots;
        this.customers = customers;
        this.products = products;
        this.printConfigs = printConfigs;
        this.views = views;
        this.projectQuoteRequests = projectQuoteRequests;
        this.projects = projects;
        this.entityManager = entityManager;
        this.clock = clock;
        this.files = files;
        this.availability = availability;
        this.publication = publication;
    }

    /**
     * What a customer starts a design from: a product, one of its variants and that variant's template, a name, and the
     * design project to start it in, if the customer picks one (§4.1 step 3). Every new design belongs to a project:
     * without one it goes into the customer's default project (BR-23.2, owner decision 2026-12-01).
     */
    public record StartDesign(UUID productId, String sku, String templateCode, String name, UUID projectId,
                              String printMethodCode, String printLayout) {

        /** Started with no print method chosen yet: the studio asks for one. */
        public StartDesign(UUID productId, String sku, String templateCode, String name, UUID projectId) {
            this(productId, sku, templateCode, name, projectId, null, null);
        }
    }

    /** A design's layout as stored: canonical JSON, its checksum, and the design version it was read at. */
    public record DocumentView(UUID designId, long version, String document, String checksum, Instant updatedAt) {
    }

    /**
     * The customer signed in starts a draft (§4.1, BR-01, BR-02): on an ACTIVE variant of an approved or published
     * CUSTOMIZABLE product, drawn on the variant's active template, owned by them and stored with the empty layout
     * the studio starts from. A customer holds at most {@value CustomerDesignRules#MAX_DRAFTS} drafts (B37).
     *
     * <p>It is started in the project named, one of the caller's open projects with room, or else in the customer's
     * default project, made if needed (BR-23.2): either is checked and locked before the draft limit and before anything
     * is written, so a refused start leaves nothing behind.</p>
     *
     * <p>With a print method and layout (design-3d-print plan §4.1 step 1, §4.4), both or neither, offered on the
     * template: the empty layout is of schema version 2 and carries the choice, and so do the draft's columns. Without,
     * it is of version 1 and the studio asks for one before the design can be submitted.</p>
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design")
    public DesignWorkflowService.DraftView start(UUID actor, StartDesign command) {
        CustomerSummary customer = activeCustomerOf(actor);
        requireDesignable(command.productId());
        PrintConfig template = printConfigs.activeOfProduct(command.productId()).stream()
                .filter(t -> t.sku().equals(command.sku()) && t.code().equals(command.templateCode()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND,
                        "This variant has no active template " + command.templateCode()));
        requireOnStorefront(command.productId(), command.sku());
        DesignDocumentRules.PrintChoice choice = offeredChoice(template, command.printMethodCode(),
                command.printLayout());
        DesignProjectJpaEntity project = command.projectId() == null
                ? projects.lockDefaultForNewDesign(actor, customer.customerId())
                : projects.lockForNewDesign(command.projectId(), actor, customer.customerId());
        requireRoomForDraft(customer.customerId());

        var draft = new DesignDraftJpaEntity(Identifiers.newId(), customer.customerId(), command.productId(),
                command.name().strip(), null, DesignStatus.DRAFT);
        draft.ownedBy(actor);
        draft.drawOn(template.variantId(), template.sku(), template.templateId(), template.code());
        Map<String, Object> empty = DesignDocumentRules.empty(frame(template, List.of()), choice);
        choosePrintOf(draft, empty);
        projects.writeNew(project, draft, actor);
        String layout = CanonicalJson.canonical(empty);
        documents.save(new DesignDocumentJpaEntity(draft.getId(), layout, CanonicalJson.sha256Hex(layout),
                clock.instant()));
        decide(draft, actor, DesignDecisionType.CREATED, "SKU " + template.sku() + ", template " + template.code());
        return views.of(draft);
    }

    /** Renamed while it is a draft (§4.1). */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#id")
    public DesignWorkflowService.DraftView rename(UUID id, UUID actor, long version, String name) {
        DesignDraftJpaEntity draft = lockOwnDraft(id, actor, version);
        draft.rename(name.strip());
        return views.of(drafts.saveAndFlush(draft));
    }

    /**
     * Deleted while it is a draft (BR-16): archived, never removed, so its history stays. Its project's open quote
     * request - the design returned after it was asked - drops its line, and closes when that was its last
     * (12 BR-25.5, B40).
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#id")
    public DesignWorkflowService.DraftView archive(UUID id, UUID actor, long version) {
        DesignDraftJpaEntity draft = lockOwnDraft(id, actor, version);
        Instant now = clock.instant();
        draft.archive(now);
        drafts.saveAndFlush(draft);
        projectQuoteRequests.dropDeleted(id, now);
        decide(draft, actor, DesignDecisionType.ARCHIVED, "Deleted by the customer");
        return views.of(draft);
    }

    /** The design's layout, at the design's current version; to whoever reads the design (plan D7). */
    @Transactional(readOnly = true)
    public DocumentView document(UUID id, UUID actor, DesignReadRights rights) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireReader(actor, draft.getOwnerUserId(), draft.getCustomerId(), draft.getStatus(),
                draft.getTemplateId() != null, rights, () -> drafts.hasOpenQuoteRequest(id));
        DesignDocumentJpaEntity layout = documents.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "This design has no layout"));
        return new DocumentView(id, draft.getVersion(), layout.getDocument(), layout.getChecksum(),
                layout.getUpdatedAt());
    }

    /**
     * Saves a layout (§4.2 step 7, BR-11). {@code body} is the request as sent - {@code {"version": n, "document":
     * {...}}} - read here rather than by the web layer, so that what is checked and hashed is exactly what the
     * customer's browser hashed: a duplicate member is refused instead of silently dropped, and every number goes
     * through the double the browser holds it as. The layout is stored in canonical form (RFC 8785) with its SHA-256,
     * which the files a customer submits are later bound to (BR-08, BR-10).
     *
     * <p>A layout is checked only as far as {@link DesignDocumentRules} says; whether it prints is preflight's
     * question, at submission (BR-05). The template it is checked against is the design's own, as it is now, even if
     * it was deactivated since the design was started (B39).</p>
     */
    public DocumentView saveDocument(UUID id, UUID actor, String body) {
        Map<?, ?> request = requestObject(body);
        long version = version(request.get("version"));
        if (!(request.get("document") instanceof Map<?, ?> document)) {
            throw invalid("document", "document must be a JSON object", "NotNull");
        }
        DesignDraftJpaEntity draft = lockOwnDraft(id, actor, version);
        if (draft.getTemplateId() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "This design was not started on a template");
        }
        PrintConfig template = printConfigs.byId(draft.getTemplateId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND));
        String problem = DesignDocumentRules.problem(document,
                frame(template, assets.idsOf(id).stream().map(UUID::toString).toList()));
        if (problem != null) {
            throw invalid("document", problem, "DesignDocument");
        }
        DesignDocumentRules.PrintChoice named = DesignDocumentRules.printChoice(document);
        if (named != null && !printRules.methodExists(named.methodCode())) {
            throw invalid("document", "print.methodCode " + named.methodCode() + " names no print method",
                    "DesignDocument");
        }
        String layout = canonical(document);
        String checksum = CanonicalJson.sha256Hex(layout);
        Instant at = clock.instant();
        DesignDocumentJpaEntity stored = documents.findById(id).orElse(null);
        if (stored == null) {
            stored = new DesignDocumentJpaEntity(id, layout, checksum, at);
        } else {
            stored.replace(layout, checksum, at);
        }
        documents.saveAndFlush(stored);
        if (choosePrintOf(draft, document)) {
            drafts.saveAndFlush(draft);
        } else {
            // Only the layout's row changed; the design's version must still move, or a second tab holding the same
            // version would overwrite this save.
            entityManager.lock(draft, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
        }
        return new DocumentView(id, draft.getVersion(), layout, checksum, at);
    }

    /**
     * The draft printed with another method and layout offered on its template (design-3d-print plan §11.3: the
     * customer takes a return's suggestion with one click, or changes their mind): the layout's {@code print} block
     * names them, its underbase and inks kept, and the design's columns follow. The files rendered before no longer fit
     * the layout - its checksum moved - so the studio renders them again before the design is submitted.
     *
     * @throws BusinessException 404 for anyone but the owner; 409 {@code CONFLICT} on a stale version,
     *         {@code DESIGN_NOT_DRAFT}; 400 {@code VALIDATION_FAILED} on {@code printMethodCode} for a pair the
     *         template does not offer
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#id")
    public DocumentView choosePrint(UUID id, UUID actor, long version, String methodCode, String layoutCode) {
        if (methodCode == null || layoutCode == null) {
            throw invalid("printMethodCode", "printMethodCode and printLayout are given together", "PrintChoice");
        }
        DesignDraftJpaEntity draft = lockOwnDraft(id, actor, version);
        if (draft.getTemplateId() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "This design was not started on a template");
        }
        PrintConfig template = printConfigs.byId(draft.getTemplateId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND));
        DesignDocumentRules.PrintChoice choice = offeredChoice(template, methodCode.strip(), layoutCode.strip());
        DesignDocumentJpaEntity stored = documents.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "The design has no layout yet"));
        if (!(CanonicalJson.parse(stored.getDocument()) instanceof Map<?, ?> document)) {
            throw new BusinessException(ErrorCode.CONFLICT, "The design's layout is not a JSON object");
        }
        Map<String, Object> chosen = DesignDocumentRules.withPrintChoice(document, choice);
        String layout = canonical(chosen);
        Instant at = clock.instant();
        stored.replace(layout, CanonicalJson.sha256Hex(layout), at);
        documents.saveAndFlush(stored);
        if (choosePrintOf(draft, chosen)) {
            drafts.saveAndFlush(draft);
        } else {
            entityManager.lock(draft, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
        }
        return new DocumentView(id, draft.getVersion(), layout, stored.getChecksum(), at);
    }

    /**
     * The template the design is drawn on, as {@link TemplateShapes} writes it: for an approved design the template
     * frozen in its snapshot, so it reopens exactly as approved (BR-08); otherwise the template as it is now, whether
     * or not it is still active (B39).
     *
     * <p>Either way with {@code designable} and {@code hasCartonSpec} as they are now ({@link TemplateAvailability}, the
     * submission's own rule), never frozen: they answer "would a submission be refused for the variant", which the
     * studio asks before it offers "Gửi duyệt" (FE request 2026-11-18 BE-11).</p>
     *
     * <p>{@code frozen} tells the two apart: a design approved before snapshots kept their template answers the
     * template as it is now with {@code frozen: false}.</p>
     */
    @Transactional(readOnly = true)
    public String template(UUID id, UUID actor, DesignReadRights rights) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireReader(actor, draft.getOwnerUserId(), draft.getCustomerId(), draft.getStatus(),
                draft.getTemplateId() != null, rights, () -> drafts.hasOpenQuoteRequest(id));
        if (draft.getTemplateId() == null) {
            throw new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND, "This design was not started on a template");
        }
        TemplateAvailability.Availability available = availability.of(draft.getTemplateId(), draft.getSku());
        if (draft.getStatus() == DesignStatus.APPROVED) {
            var frozen = snapshots.findByDraftId(id).map(snapshot -> snapshot.getTemplate());
            if (frozen.isPresent() && frozen.get() != null) {
                return TemplateShapes.withAvailability(TemplateShapes.forReader(frozen.get(), this::modelLink),
                        available, true);
            }
        }
        return TemplateShapes.withAvailability(TemplateShapes.forReader(TemplateShapes.json(printConfigs
                .byId(draft.getTemplateId()).orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND))),
                this::modelLink), available, false);
    }

    /**
     * A link to a template's {@code .glb} the studio can cache for a working session (FE request 2026-11-13 B-3), or
     * null when this storage provider signs no browser links.
     */
    private String modelLink(String key) {
        try {
            return files.sessionViewLink(key).url();
        } catch (StorageException unsignable) {
            return null;
        }
    }

    /**
     * A revision of an approved customer design (§4.7): a new draft of the same customer, product, variant and
     * template, with the approved layout and the same images and source files (same ids, same stored files), naming the approved
     * snapshot as its source. Counted against the draft limit, and refused when the variant or its template can no
     * longer be designed on (BR-02) - the copied layout is drawn on that template and nothing else. An UNPUBLISHED
     * product or variant does not refuse it (12 BR-02, owner 2026-12-04, {@link PrintConfigs#revisable}): the
     * customer may revise what was approved, and only submitting the revision waits for the product to be published
     * again.
     *
     * <p>The layout is the approved design's own: once approved it cannot change (BR-08), so it is what was approved.
     * </p>
     *
     * <p>It is written into a project (BR-23.3): {@code projectId} when the caller names one, else the source's own
     * while it is open and has room; otherwise it is refused and nothing is written ({@link
     * DesignProjectService#lockForCopy}).</p>
     *
     * <p>Reached through {@link DesignWorkflowService#fork}, which audits the request.</p>
     */
    public DesignWorkflowService.DraftView revise(UUID sourceId, UUID actor, UUID projectId) {
        DesignDraftJpaEntity source = drafts.findById(sourceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireOwner(actor, source.getOwnerUserId(), source.getStatus());
        if (source.getStatus() != DesignStatus.APPROVED) {
            throw new BusinessException(ErrorCode.CONFLICT, "Only an approved design can be revised");
        }
        UUID snapshotId = snapshots.findByDraftId(sourceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "The approved design has no snapshot"))
                .getId();
        CustomerSummary customer = activeCustomerOf(actor);
        if (!customer.customerId().equals(source.getCustomerId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // Not requireDesignable: an UNPUBLISHED product or variant still takes a revision (12 BR-02, owner 2026-12-04);
        // submitting it is what the unpublication stops (DesignSubmissionService, PrintConfigs.designable).
        PrintConfig template = printConfigs.revisable(source.getTemplateId())
                .filter(t -> t.productId().equals(source.getProductId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND,
                        "The variant or its template can no longer be designed on; start a new design"));
        DesignProjectJpaEntity project = projects.lockForCopy(sourceId, projectId, actor, customer.customerId());
        requireRoomForDraft(customer.customerId());

        var draft = new DesignDraftJpaEntity(Identifiers.newId(), source.getCustomerId(), source.getProductId(),
                source.getName(), source.getSpec(), DesignStatus.DRAFT);
        draft.ownedBy(actor);
        draft.drawOn(template.variantId(), template.sku(), template.templateId(), template.code());
        draft.derivedFrom(snapshotId);
        DesignDocumentJpaEntity layout = documents.findById(sourceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "The approved design has no layout"));
        // The approved print choice comes with the approved layout; if no longer offered, the submission says so.
        choosePrintOf(draft, CanonicalJson.parse(layout.getDocument()));
        projects.writeNew(project, draft, actor);
        assets.copyAssets(sourceId, draft.getId());
        // After the images: a source file names its image in the same design (task 4.3).
        sourceFiles.copySourceFiles(sourceId, draft.getId());
        documents.save(new DesignDocumentJpaEntity(draft.getId(), layout.getDocument(), layout.getChecksum(),
                clock.instant()));
        decide(draft, actor, DesignDecisionType.DERIVED_FROM_SNAPSHOT, snapshotId.toString());
        return views.of(draft);
    }

    /**
     * Clones one of the caller's designs onto another variant of the same product (FE request 2026-11-13 E-3, accepted
     * beyond kltn-docs 12): a new draft on the target variant's active template, with the layout the studio fitted to
     * that template's print areas. {@code body} is {@code {"variantSku": ..., "document": {...}, "projectId": ...}}
     * ({@code projectId} optional), read here as
     * {@link #saveDocument} reads a layout, so what is checked and stored is exactly what the browser sent.
     *
     * <p>The source is any of the caller's designs but an archived one. The target follows what {@link #start} asks of
     * a variant (BR-01, BR-02): an ACTIVE variant of the same approved or published CUSTOMIZABLE product, other than the
     * source's, with the active template the layout names ({@code document.templateCode}); a variant of another
     * product, an inactive one, or the source's own is {@code DESIGN_CLONE_TARGET_INVALID}. The layout passes
     * {@link DesignDocumentRules} against that template, and every image it places must be one of the source's. A
     * print method the target does not offer in that layout is dropped from it (design-3d-print plan §10.1 V9): the
     * clone is stored as schema version 1, and the customer chooses a method there.</p>
     *
     * <p>The source's images and source files are given to the clone as a revision gets them ({@code copyAssets}: same ids, the same
     * stored files, never removed), so the layout's {@code assetId}s are valid on the clone unchanged. The clone counts
     * against the draft limit (B37) and is written into a project as a revision is (BR-23.3, {@link
     * DesignProjectService#lockForCopy}): {@code projectId} when the body names one, else the source's own while it is
     * open and has room; otherwise it is refused and nothing is written. A retry is answered by the
     * {@code Idempotency-Key} the endpoint requires (the HTTP idempotency filter): the same key and body return the
     * first response, the same key with another body is {@code IDEMPOTENCY_KEY_REUSED}.</p>
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design")
    public DesignWorkflowService.DraftView cloneDesign(UUID sourceId, UUID actor, String requestKey, String body) {
        // Whose design it is comes first: anyone else is told it does not exist, whatever they sent.
        DesignDraftJpaEntity source = drafts.findById(sourceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireOwner(actor, source.getOwnerUserId(), source.getStatus());
        if (requestKey == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A clone needs an Idempotency-Key header");
        }
        IdempotencyKeys.validate(requestKey);
        Map<?, ?> request = requestObject(body);
        if (!(request.get("variantSku") instanceof String sku) || sku.isBlank() || sku.length() > 64) {
            throw invalid("variantSku", "variantSku must name a variant in at most 64 characters", "NotBlank");
        }
        if (!(request.get("document") instanceof Map<?, ?> document)) {
            throw invalid("document", "document must be a JSON object", "NotNull");
        }
        if (!(document.get("templateCode") instanceof String templateCode) || templateCode.isBlank()) {
            throw invalid("document", "document.templateCode must name the target variant's template", "NotBlank");
        }
        UUID projectId = projectIdOf(request);
        String targetSku = sku.strip();
        CustomerSummary customer = activeCustomerOf(actor);
        if (!customer.customerId().equals(source.getCustomerId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (targetSku.equals(source.getSku())) {
            throw new BusinessException(ErrorCode.DESIGN_CLONE_TARGET_INVALID,
                    "The design is already on " + targetSku + "; pick another variant of the product");
        }
        requireDesignable(source.getProductId());
        PrintConfig template = cloneTarget(source.getProductId(), targetSku, templateCode);
        DesignProjectJpaEntity project = projects.lockForCopy(sourceId, projectId, actor, customer.customerId());
        requireRoomForDraft(customer.customerId());

        String problem = DesignDocumentRules.problem(document,
                frame(template, assets.idsOf(sourceId).stream().map(UUID::toString).toList()));
        if (problem != null) {
            throw invalid("document", problem, "DesignDocument");
        }
        Map<?, ?> kept = document;
        DesignDocumentRules.PrintChoice chosen = DesignDocumentRules.printChoice(document);
        if (chosen != null && printRules.effective(template.templateId(), chosen.methodCode(), chosen.layout())
                .isEmpty()) {
            // The target does not offer the method (plan §10.1 V9): the clone keeps the layout and asks for a method.
            kept = DesignDocumentRules.withoutPrintChoice(document);
        }
        String layout = canonical(kept);
        String name = source.getName() + " · " + template.sku();
        var draft = new DesignDraftJpaEntity(Identifiers.newId(), source.getCustomerId(), source.getProductId(),
                name.length() <= 200 ? name : name.substring(0, 200).strip(), null, DesignStatus.DRAFT);
        draft.ownedBy(actor);
        draft.drawOn(template.variantId(), template.sku(), template.templateId(), template.code());
        choosePrintOf(draft, kept);
        projects.writeNew(project, draft, actor);
        assets.copyAssets(sourceId, draft.getId());
        sourceFiles.copySourceFiles(sourceId, draft.getId());
        documents.save(new DesignDocumentJpaEntity(draft.getId(), layout, CanonicalJson.sha256Hex(layout),
                clock.instant()));
        decide(draft, actor, DesignDecisionType.CREATED, "Cloned from design " + sourceId + ": SKU " + template.sku()
                + ", template " + template.code());
        return views.of(draft);
    }

    /**
     * The design's print method and layout, as the layout just written chose them ({@link
     * DesignDocumentRules#printChoice}, the one reader of them); a layout with no {@code print} block clears them.
     *
     * @return whether they changed
     */
    private static boolean choosePrintOf(DesignDraftJpaEntity draft, Object document) {
        DesignDocumentRules.PrintChoice choice = DesignDocumentRules.printChoice(document);
        return choice == null ? draft.choosePrint(null, null) : draft.choosePrint(choice.methodCode(), choice.layout());
    }

    /**
     * The print method and layout a design is started with, both or neither (400 on {@code printMethodCode} for one
     * without the other or for a pair the template does not offer).
     */
    private DesignDocumentRules.PrintChoice offeredChoice(PrintConfig template, String methodCode, String layout) {
        if (methodCode == null && layout == null) {
            return null;
        }
        if (methodCode == null || layout == null) {
            throw invalid("printMethodCode", "printMethodCode and printLayout are given together", "PrintChoice");
        }
        if (printRules.effective(template.templateId(), methodCode, layout).isEmpty()) {
            throw invalid("printMethodCode", "The print method " + methodCode + " in " + layout
                    + " is not offered for this template", "PrintChoice");
        }
        return new DesignDocumentRules.PrintChoice(methodCode, layout);
    }

    /** The clone's {@code projectId}, when the body names one: a design project's id, or a 400. */
    private static UUID projectIdOf(Map<?, ?> request) {
        Object named = request.get("projectId");
        if (named == null) {
            return null;
        }
        if (named instanceof String text) {
            try {
                return UUID.fromString(text.strip());
            } catch (IllegalArgumentException notAnId) {
                // answered below
            }
        }
        throw invalid("projectId", "projectId must be a design project's id", "UUID");
    }

    /**
     * The active template {@code code} of the ACTIVE variant {@code sku} of {@code productId}. A variant of this product
     * whose template {@code code} exists but cannot be designed on now is {@code PRINT_CONFIG_NOT_FOUND}, as for
     * {@link #start}; any other variant is no target for a clone.
     */
    private PrintConfig cloneTarget(UUID productId, String sku, String code) {
        PrintConfig target = printConfigs.activeOfProduct(productId).stream()
                .filter(t -> t.sku().equals(sku) && t.code().equals(code))
                .findFirst()
                .orElseThrow(() -> printConfigs.ofVariant(sku, code)
                        .filter(t -> t.productId().equals(productId))
                        .map(t -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND,
                                "This variant has no active template " + code))
                        .orElseGet(() -> new BusinessException(ErrorCode.DESIGN_CLONE_TARGET_INVALID,
                                sku + " is not an active variant of this product with the template " + code)));
        requireOnStorefront(productId, sku);
        return target;
    }

    /**
     * kltn-docs 12 BR-02, 13 BR-19 (owner decision Q10 of 2026-12-02): a design is started on, or cloned onto, only a
     * variant marked for the storefront - taking a variant off the storefront stops new designs on it, enforced here,
     * not by the storefront hiding its button. Not checked for what already exists: reopening a draft, a revision, a
     * submission. A variant unmarked or unknown answers as a missing template, as the studio already reads it.
     */
    private void requireOnStorefront(UUID productId, String sku) {
        boolean marked = publication.read(productId).skus().stream().anyMatch(s -> s.sku().equals(sku));
        if (!marked) {
            throw new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND,
                    "The variant " + sku + " is not on the storefront: no new design starts on it");
        }
    }

    private DesignDraftJpaEntity lockOwnDraft(UUID id, UUID actor, long version) {
        DesignDraftJpaEntity draft = drafts.lockById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        // The lock read may hand back a copy this transaction loaded before: read the row as it is now.
        entityManager.refresh(draft);
        CustomerDesignRules.requireOwner(actor, draft.getOwnerUserId(), draft.getStatus());
        // Status before version, as a submission checks them (DesignSubmissionService.requireSubmittable): submitting
        // from another tab moved the version too, and "no longer a draft" is what the studio can act on, where a bare
        // version conflict only makes it reload and try again.
        CustomerDesignRules.requireDraft(draft.getStatus());
        DesignWorkflow.requireVersion(draft.getVersion(), version);
        return draft;
    }

    /** The customer whose own login {@code actor} is, while the customer may take on new work (BR-01). */
    private CustomerSummary activeCustomerOf(UUID actor) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        CustomerSummary customer = customers.findByUserId(actor).orElseThrow(() ->
                new BusinessException(ErrorCode.FORBIDDEN, "Only a customer designs on their own account"));
        if (!"ACTIVE".equals(customer.status())) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_ACTIVE,
                    "The customer is " + customer.status() + "; only an active customer starts a design");
        }
        return customer;
    }

    /**
     * A PUBLISHED CUSTOMIZABLE product (BR-02; kltn-docs 01 §5, chốt lại 2026-12-04: an UNPUBLISHED product takes no new
     * design); one in any other state does not exist to a customer. Its variant must be PUBLISHED too, which the
     * template lookup ({@code PrintConfigs.activeOfProduct}) already asks.
     */
    private void requireDesignable(UUID productId) {
        ProductSummary product = products.findById(productId)
                .filter(p -> p.status() == ProductStatus.PUBLISHED)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_NOT_FOUND));
        if (product.kind() != ProductKind.CUSTOMIZABLE) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_CUSTOMIZABLE);
        }
    }

    /**
     * Room for one more draft of {@code customerId} (B37), counted under a lock per customer held until the caller's
     * transaction ends, so two drafts started at once cannot both take the last place. Public for the staff
     * workflow's revision, which makes a customer's draft too.
     */
    public void requireRoomForDraft(UUID customerId) {
        drafts.lockCustomerDrafts("design-drafts:" + customerId);
        CustomerDesignRules.requireRoomForDraft(drafts.countByCustomerIdAndStatus(customerId, DesignStatus.DRAFT));
    }

    private void decide(DesignDraftJpaEntity draft, UUID actor, DesignDecisionType type, String notes) {
        decisions.save(new DesignDecisionJpaEntity(draft, actor, type.name(), notes));
    }

    private static DesignDocumentRules.Frame frame(PrintConfig template, List<String> assetIds) {
        return new DesignDocumentRules.Frame(template.code(), template.sku(),
                template.printAreas().stream().map(PrintArea::code).toList(), new HashSet<>(assetIds));
    }

    private static Map<?, ?> requestObject(String body) {
        Object parsed;
        try {
            parsed = CanonicalJson.parse(body);
        } catch (CanonicalJson.InvalidJsonException ex) {
            throw new BusinessException(ErrorCode.MALFORMED_REQUEST, ex.getMessage());
        }
        if (!(parsed instanceof Map<?, ?> request)) {
            throw new BusinessException(ErrorCode.MALFORMED_REQUEST, "The request must be a JSON object");
        }
        return request;
    }

    private static long version(Object value) {
        if (!(value instanceof Number number) || number.doubleValue() < 0 || number.doubleValue() > MAX_VERSION
                || number.doubleValue() != Math.rint(number.doubleValue())) {
            throw invalid("version", "version must be a whole number of 0 or more", "PositiveOrZero");
        }
        return (long) number.doubleValue();
    }

    /** The canonical text, refused when it is larger than the table holds: canonical form can outgrow the request. */
    private static String canonical(Map<?, ?> document) {
        String layout = CanonicalJson.canonical(document);
        if (layout.getBytes(StandardCharsets.UTF_8).length > MAX_DOCUMENT_BYTES) {
            throw new BusinessException(ErrorCode.REQUEST_BODY_TOO_LARGE,
                    "The design document is larger than " + MAX_DOCUMENT_BYTES + " bytes");
        }
        return layout;
    }

    private static BusinessException invalid(String field, String message, String code) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message, List.of(new FieldError(field, message, code)));
    }
}
