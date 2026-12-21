package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.json.CanonicalJson;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.storage.Checksums;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.RecordRetention;
import com.stockflow.common.storage.StorageException;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.contracts.DesignReviewed;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesignSnapshotAsset;
import com.stockflow.design.internal.domain.DesignSnapshotPrint;
import com.stockflow.design.internal.domain.DesignSnapshotSourceFile;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.DesignWorkflow;
import com.stockflow.design.internal.domain.LayoutPreflight;
import com.stockflow.design.internal.domain.PrintArtwork;
import com.stockflow.design.internal.entity.DesignArtifactJpaEntity;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDocumentJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignSnapshotJpaEntity;
import com.stockflow.design.internal.repository.DesignArtifactJpaRepository;
import com.stockflow.design.internal.repository.DesignAssetJpaRepository;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDocumentJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignSnapshotJpaRepository;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.design.spi.PlateSets;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.IssueCustomerSkuCommand;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductSummary;
import jakarta.persistence.EntityManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The Production Coordinator's side of a customer's design (kltn-docs 12 §4.4, §4.5): the queue of designs submitted
 * alone, and the decision on one - also on one in a project's review round, which the decision counts towards closing
 * (§4.10, {@link DesignReviewRounds}). Who may decide is the permission on the endpoint
 * ({@code design-designs:APPROVE}; BR-06), not who owns the design.
 *
 * <h2>Approving is one step (BR-09)</h2>
 * <p>The files are checked, the print file stamped for the press, the production instruction drawn, the snapshot
 * written with the layout, the images and the source files, every file and image retained, and the customer's SKU
 * issued - or none of it: if anything fails, the design stays pending review. The slow part - copying the print file (up to 50 MB) to
 * disk, stamping it and storing the stamped copy - runs with no transaction held; a short transaction then locks the
 * design, checks that nothing moved meanwhile, and does the rest.</p>
 *
 * <p>The production instruction is drawn inside that transaction: it names the customer's SKU, which is issued there
 * for the snapshot the instruction is frozen in. The SKU's code is the one the Production Coordinator typed (12 §4.5,
 * chốt lại 2026-12-05), checked before the print file is stamped ({@link CustomerSkus#checkSku}) and claimed again with
 * its product locked until the approval commits ({@link CustomerSkus#claimSku}), the one-page sheet drawn and stored - a rollback deletes it - and
 * the code checked once the SKU is issued.</p>
 */
@Service
@Transactional(readOnly = true)
public class DesignReviewService {

    /** What the Production Coordinator approves: the files the customer submitted (plan D2). */
    private static final List<DesignArtifactRole> SUBMITTED = List.of(DesignArtifactRole.CUSTOMER_PREVIEW,
            DesignArtifactRole.PRINT_READY, DesignArtifactRole.TECHNICAL_SPEC);
    private static final int REASON_MAX = DesignReturns.NOTE_MAX;

    private final DesignDraftJpaRepository drafts;
    private final DesignDocumentJpaRepository documents;
    private final DesignAssetJpaRepository assets;
    private final DesignArtifactJpaRepository artifacts;
    private final DesignSnapshotJpaRepository snapshots;
    private final DesignDecisionJpaRepository decisions;
    private final PrintConfigs printConfigs;
    private final CustomerSkus customerSkus;
    private final ProductService products;
    private final UomConversionService units;
    private final FileStorage storage;
    private final FileTransfers files;
    private final PrintReadyStamp stamp;
    private final ProductionInstructionSheet instructions;
    private final ApplicationEventPublisher events;
    private final DraftViews views;
    private final DesignProjectQuoteRequestService projectQuoteRequests;
    private final DesignReviewRounds reviewRounds;
    private final DesignSourceFileService sourceFiles;
    private final EntityManager entityManager;
    private final TransactionOperations tx;
    private final Clock clock;
    private final PrintRules printRules;
    private final DesignReturns returns;
    /** {@code order}'s plate sets; absent only in a test that starts the design module alone. */
    private final ObjectProvider<PlateSets> plateSets;
    private final com.stockflow.identity.api.IdentityService identities;

    @SuppressWarnings("java:S107")
    public DesignReviewService(DesignDraftJpaRepository drafts, DesignDocumentJpaRepository documents,
                               DesignAssetJpaRepository assets, DesignArtifactJpaRepository artifacts,
                               DesignSnapshotJpaRepository snapshots, DesignDecisionJpaRepository decisions,
                               PrintConfigs printConfigs, CustomerSkus customerSkus,
                               ProductService products, UomConversionService units, FileStorage storage,
                               FileTransfers files, PrintReadyStamp stamp, ProductionInstructionSheet instructions,
                               ApplicationEventPublisher events, DraftViews views,
                               DesignProjectQuoteRequestService projectQuoteRequests, DesignReviewRounds reviewRounds,
                               DesignSourceFileService sourceFiles, EntityManager entityManager,
                               TransactionOperations tx, Clock clock, PrintRules printRules,
                               DesignReturns returns, ObjectProvider<PlateSets> plateSets,
                               com.stockflow.identity.api.IdentityService identities) {
        this.plateSets = plateSets;
        this.identities = identities;
        this.printRules = printRules;
        this.returns = returns;
        this.drafts = drafts;
        this.documents = documents;
        this.assets = assets;
        this.artifacts = artifacts;
        this.snapshots = snapshots;
        this.decisions = decisions;
        this.printConfigs = printConfigs;
        this.customerSkus = customerSkus;
        this.products = products;
        this.units = units;
        this.storage = storage;
        this.files = files;
        this.stamp = stamp;
        this.instructions = instructions;
        this.events = events;
        this.views = views;
        this.projectQuoteRequests = projectQuoteRequests;
        this.reviewRounds = reviewRounds;
        this.sourceFiles = sourceFiles;
        this.entityManager = entityManager;
        this.tx = tx;
        this.clock = clock;
    }

    /** Customers' designs waiting for review, the longest waiting first. */
    public Page<DesignWorkflowService.DraftView> queue(Pageable page) {
        Page<DesignDraftJpaEntity> found = drafts.reviewQueue(Pages.of(page.getPageNumber(), page.getPageSize()));
        return new PageImpl<>(views.of(found.getContent()), found.getPageable(), found.getTotalElements());
    }

    /**
     * What the coordinator confirms when approving (design-3d-print plan §4.3, §10.1 V6): the colours - null for the
     * machine's count, never fewer -, the plates - null for those colours plus what the method's white rules add -, and
     * why a design over its colour limit is approved, required exactly then and only under a {@code REVIEW} rule
     * ({@link DesignSnapshotPrint#confirmed}). Frozen into the snapshot and printed on the production instruction.
     */
    public record Confirmation(Integer colourCount, Integer plateCount, String overLimitReason, Plates plates) {
        /** Nothing typed and no plates chosen: refused by an approval, which needs {@link #plates}. */
        public static final Confirmation AS_COUNTED = new Confirmation(null, null, null, null);

        /** The machine's colours and the derived plates, within the limit, with the plates chosen. */
        public static Confirmation asCounted(Plates plates) {
            return new Confirmation(null, null, null, plates);
        }
    }

    /**
     * The coordinator's plate choice (KE-HOACH 3.11.3; LUONG-NGHIEP-VU 4.1), written by {@code order} with the SKU.
     *
     * @param cost          NEW, PARTIAL, PER_RUN: whole dong above 0; REUSE_PARENT: none
     * @param partialPlates PARTIAL: the plates made again; null for every plate
     */
    public record Plates(PlateSets.Choice choice, java.math.BigDecimal cost, Integer partialPlates) {
    }

    /**
     * What the coordinator may choose for the plates of a design waiting for review ({@code GET
     * /designs/{id}/plate-options}): read without a lock, answered again by the approval.
     */
    public PlateSets.Options plateOptions(UUID id) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        PlateSets sets = plateSets.getIfAvailable();
        if (draft.getStatus() != DesignStatus.PENDING_REVIEW || draft.getTemplateId() == null || sets == null
                || draft.getPrintMethodCode() == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return sets.optionsFor(draft.getPrintMethodCode(), draft.getParentSnapshotId());
    }

    /**
     * Returns a design waiting for review at {@code version} (BR-06, BR-11) with a note, the issues to fix and perhaps
     * another print method offered on its template ({@link DesignReturns}). It is a draft again; resubmitted, it goes
     * through Sales again (design-3d-print plan §11.2 rule 6).
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#id")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public DesignWorkflowService.DraftView returnDesign(UUID id, UUID actor, long version, DesignReturns.Note asked) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        DesignReturns.Note note = DesignReturns.checked(asked);
        return tx.execute(status -> returned(id, actor, version, note));
    }

    /**
     * Approves a design waiting for review, at {@code version} (BR-09, BR-11), naming the customer's SKU it issues,
     * {@code customerSku}: typed by the reviewer, the source variant's SKU, a hyphen and more, held by nothing else
     * (kltn-docs 12 §4.5, chốt lại 2026-12-05), with the colours and plates {@code confirmation} confirms.
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#id")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public DesignWorkflowService.DraftView approve(UUID id, UUID actor, long version, String notes,
                                                   String customerSku, Confirmation confirmation) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        Confirmation confirmed = confirmation == null ? Confirmation.AS_COUNTED : confirmation;
        String note = notes == null || notes.isBlank() ? null : notes.strip();
        if (note != null && note.length() > REASON_MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A note on an approval is at most " + REASON_MAX + " characters");
        }
        Approval approval = tx.execute(status -> approval(id, version, customerSku, confirmed));
        try (PrintFileCopy submitted = PrintFileCopy.download(storage, approval.printReady().key(),
                approval.printReadyChecksum());
             PrintFileCopy stamped = PrintFileCopy.empty()) {
            // Titled by its template and design: the customer's SKU exists only once the approval commits.
            int pages = stamp.stamp(submitted, approval.template(), approval.rule(),
                    "Print file " + approval.template().code() + ", design " + id, stamped);
            long size = stamped.size();
            if (size > FileCategory.DESIGN_RENDER.maxBytes()) {
                throw new BusinessException(ErrorCode.DESIGN_PRINT_FILE_INVALID, "Stamped, the print file is larger than "
                        + FileCategory.DESIGN_RENDER.maxBytes() / (1024 * 1024) + " MB");
            }
            try (InputStream content = Files.newInputStream(stamped.path());
                 PreparedFiles print = files.prepare(FileCategory.DESIGN_RENDER,
                         new FileUpload("print-ready.pdf", "application/pdf", size, content))) {
                return tx.execute(status -> approveLocked(id, actor, note, approval, print, pages));
            }
        } catch (IOException ex) {
            throw new StorageException("Could not read the stamped print file", ex);
        }
    }

    /**
     * {@code requested} as approving design {@code id} would store it as the customer's SKU, still free when read
     * (kltn-docs 12 §4.5, chốt lại 2026-12-05). Only a customer's design waiting for review has one to check; any other
     * is answered as if it did not exist, as to the reviewer reading it (BR-03).
     */
    public String checkCustomerSku(UUID id, String requested) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (draft.getStatus() != DesignStatus.PENDING_REVIEW || draft.getTemplateId() == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return customerSkus.checkSku(draft.getSku(), requested);
    }

    // ---- returning ----

    private DesignWorkflowService.DraftView returned(UUID id, UUID actor, long version, DesignReturns.Note note) {
        DesignDraftJpaEntity draft = lockPending(id, version);
        returns.requireSuggestionOffered(draft, note);
        draft.returnToDraft(actor, note.note(), clock.instant());
        drafts.saveAndFlush(draft);
        returns.record(draft, actor, DesignDecisionType.RETURNED, note);
        reviewRounds.decided(id, "RETURNED", actor, draft.getReviewedAt());
        events.publishEvent(new DesignReviewed(id, draft.getOwnerUserId(), "RETURNED", draft.getSku(),
                draft.getReviewedAt()));
        return views.of(draft);
    }

    // ---- approving ----

    /** What the approval reads first, and checks again under the lock: nothing it was decided on may have moved. */
    private record Approval(long version, String layoutChecksum, Map<DesignArtifactRole, UUID> files,
                            StoredFile printReady, String printReadyChecksum, PrintConfig template,
                            String productName, UomConversion carton, String customerSku, String ruleFingerprint,
                            Confirmation confirmation, com.stockflow.product.api.PrintOption rule) {
    }

    private Approval approval(UUID id, long version, String customerSku, Confirmation confirmation) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        requirePending(draft, version);
        // Checked before the slow stamping: a code the rules refuse or something else holds fails at once (12 §4.5).
        String sku = customerSkus.checkSku(draft.getSku(), customerSku);
        DesignDocumentJpaEntity layout = documents.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "The design has no layout"));
        Map<DesignArtifactRole, UUID> current = draft.getCurrentArtifacts();
        Map<DesignArtifactRole, UUID> submitted = new java.util.EnumMap<>(DesignArtifactRole.class);
        for (DesignArtifactRole role : SUBMITTED) {
            DesignArtifactJpaEntity file = current.containsKey(role)
                    ? artifacts.findById(current.get(role)).orElse(null) : null;
            submitted.put(role, file == null ? null : file.getId());
        }
        PrintConfig template = printConfigs.byId(draft.getTemplateId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND));
        // Checked before the slow stamping, and again under the lock: the rule, and what the coordinator confirms.
        PrintRules.Rule rule = printRuleToApprove(draft);
        confirmedPrint(draft, rule, template, layout.getDocument(), confirmation);
        requirePlateChoice(draft, confirmation.plates());
        for (DesignArtifactRole role : SUBMITTED) {
            DesignArtifactJpaEntity file = submitted.get(role) == null ? null
                    : artifacts.findById(submitted.get(role)).orElse(null);
            if (file == null || !file.getDraftId().equals(id) || !layout.getChecksum().equals(file.getDocumentChecksum())
                    || !Long.valueOf(template.printVersion()).equals(file.getTemplateVersion())
                    || !rule.fingerprint().equals(file.getPrintRuleFingerprint())) {
                // What the files are drawn on changed after the design was submitted (its print version moved: a
                // rename or an activation does not move it; or the effective print rule of its method changed, design-
                // 3d-print plan §10.1 V1): they no longer fit it. Return it.
                // Only a reviewer gets here, and only the customer can render the files again: told as such, under
                // the same code the customer's own refusal carries.
                throw new BusinessException(ErrorCode.DESIGN_FILES_OUTDATED, "The submitted " + role
                        + " file no longer matches the layout or the template", List.of(),
                        Map.of("roles", List.of(role.name())), "refusal.design.filesOutdatedAtReview");
            }
        }
        DesignArtifactJpaEntity print = artifacts.findById(submitted.get(DesignArtifactRole.PRINT_READY)).orElseThrow();
        if (!"application/pdf".equals(print.storedFile().contentType())) {
            throw new BusinessException(ErrorCode.DESIGN_PRINT_FILE_INVALID, "The print file must be a PDF");
        }
        String productName = products.findById(draft.getProductId()).map(ProductSummary::name).orElse(null);
        UomConversion carton = units.conversionsOf(List.of(new Sku(draft.getSku()))).getOrDefault(draft.getSku(),
                List.of()).stream().filter(unit -> unit.active() && unit.factor() > 1)
                .max(Comparator.comparingInt(UomConversion::factor)).orElse(null);
        return new Approval(draft.getVersion(), layout.getChecksum(), submitted, print.storedFile(),
                print.getChecksum(), template, productName, carton, sku, rule.fingerprint(), confirmation,
                rule.option());
    }

    private DesignWorkflowService.DraftView approveLocked(UUID id, UUID actor, String note, Approval approval,
                                                          PreparedFiles print, int printPages) {
        DesignDraftJpaEntity draft = lockPending(id, approval.version());
        DesignDocumentJpaEntity layout = documents.findById(id).orElseThrow();
        if (!layout.getChecksum().equals(approval.layoutChecksum()) || !draft.getCurrentArtifacts().entrySet()
                .containsAll(approval.files().entrySet())) {
            throw new BusinessException(ErrorCode.CONFLICT, "The design changed while it was being approved");
        }
        Instant now = clock.instant();
        // The stamped print file replaces the submitted one; the instruction is new. Both name the approved layout.
        if (printConfigs.byId(draft.getTemplateId()).map(PrintConfig::printVersion).orElse(-1L)
                != approval.template().printVersion()) {
            throw new BusinessException(ErrorCode.CONFLICT, "The template changed while the design was being approved");
        }
        PrintRules.Rule rule = printRuleToApprove(draft);
        String ruleFingerprint = rule.fingerprint();
        if (!ruleFingerprint.equals(approval.ruleFingerprint())) {
            throw new BusinessException(ErrorCode.CONFLICT,
                    "The print rule of the design's method changed while the design was being approved");
        }
        DesignArtifactJpaEntity stampedFile = newArtifact(id, DesignArtifactRole.PRINT_READY, print,
                approval.layoutChecksum(), approval.template().printVersion(), ruleFingerprint);
        // The code of the SKU issued below, still free, its product locked from here until this commits.
        String customerSku = customerSkus.claimSku(draft.getSku(), approval.customerSku());
        // What it is printed with, frozen below and printed on the instruction first (task 3.3).
        DesignSnapshotPrint approvedPrint = confirmedPrint(draft, rule, approval.template(), layout.getDocument(),
                approval.confirmation());
        byte[] sheet = instructions.render(new ProductionInstructionSheet.Facts(customerSku, approval.productName(),
                draft.getSku(), approval.template(), approval.carton(), approval.layoutChecksum(),
                stampedFile.getChecksum(), actor, identities.displayNames(List.of(actor)).get(actor), now,
                printPages, approvedPrint, rule.option().methodName(),
                layout.getDocument(), PrintArtwork.pages(approval.template(), rule.option())));
        DesignArtifactJpaEntity sheetFile = drawnArtifact(id, DesignArtifactRole.PRODUCTION_INSTRUCTION, sheet,
                "production-instruction.pdf", approval.layoutChecksum(), approval.template().printVersion(),
                ruleFingerprint);
        draft.attachArtifact(DesignArtifactRole.PRINT_READY, stampedFile.getId());
        draft.attachArtifact(DesignArtifactRole.PRODUCTION_INSTRUCTION, sheetFile.getId());

        List<DesignArtifactJpaEntity> bundle = new ArrayList<>();
        bundle.add(artifacts.findById(approval.files().get(DesignArtifactRole.CUSTOMER_PREVIEW)).orElseThrow());
        bundle.add(stampedFile);
        bundle.add(artifacts.findById(approval.files().get(DesignArtifactRole.TECHNICAL_SPEC)).orElseThrow());
        bundle.add(sheetFile);
        List<DesignSnapshotAsset> placed = placedImages(id, layout.getDocument());
        // Every source file of the design, placed or not: the producer separates colours from the originals (4.3).
        List<DesignSnapshotSourceFile> originals = sourceFiles.frozen(id);
        UUID snapshotId = Identifiers.newId();
        DesignSnapshotJpaEntity snapshot = snapshots.saveAndFlush(DesignSnapshotJpaEntity.approved(snapshotId, draft,
                bundle, layout.getDocument(), layout.getChecksum(), placed, originals,
                TemplateShapes.json(approval.template()), approvedPrint, actor, now));

        CustomerSku issued = customerSkus.issue(new IssueCustomerSkuCommand(snapshotId, draft.getCustomerId(),
                customerSku, draft.getSku(), draft.getName()));
        if (!issued.sku().equals(customerSku)) {
            // Its product is locked since the code was read: only something issuing around that lock gets here.
            throw new BusinessException(ErrorCode.CONFLICT,
                    "The customer's SKU changed while the design was being approved; approve it again");
        }
        // Born with its plate set (SOAT-THIET-KE #3): order writes the choice in this transaction, checking it again.
        PlateSets sets = plateSets.getIfAvailable();
        if (sets != null) {
            Plates plates = approval.confirmation().plates();
            sets.record(new PlateSets.RecordPlates(issued.id(), issued.sku(), snapshotId, approvedPrint.methodCode(),
                    approvedPrint.plateCount(), draft.getParentSnapshotId(), plates.choice(), plates.cost(),
                    plates.partialPlates(), actor));
        }

        // From here what was approved is what is printed: no file or image of it can be overwritten or deleted for the
        // confirmed-design retention period once this commits (S3 Object Lock).
        bundle.forEach(file -> files.retainAfterCommit(file.storedFile().key(), RecordRetention.CONFIRMED_DESIGN));
        placed.forEach(asset -> files.retainAfterCommit(asset.storageKey(), RecordRetention.CONFIRMED_DESIGN));
        originals.forEach(file -> files.retainAfterCommit(file.storageKey(), RecordRetention.CONFIRMED_DESIGN));
        print.adopt();

        draft.approve(actor, now);
        drafts.saveAndFlush(draft);
        decide(draft, actor, DesignDecisionType.APPROVED, "Snapshot " + snapshotId + ", SKU " + issued.sku()
                + ", checksum " + snapshot.getChecksum() + (note == null ? "" : ". " + note));
        reviewRounds.decided(id, "APPROVED", actor, now);
        // The last design of a project request to be approved tells Sales they can quote it (12 BR-25.2).
        projectQuoteRequests.designApproved(id, now);
        events.publishEvent(new DesignReviewed(id, draft.getOwnerUserId(), "APPROVED", issued.sku(), now));
        return views.of(draft);
    }

    /**
     * Refuses an approval without a plate choice, or with one not offered now (checked before the slow stamping, and
     * again by {@code order} when it writes it).
     */
    private void requirePlateChoice(DesignDraftJpaEntity draft, Plates plates) {
        PlateSets sets = plateSets.getIfAvailable();
        if (sets == null) {
            return;
        }
        if (plates == null || plates.choice() == null) {
            throw new BusinessException(ErrorCode.PLATE_CHOICE_REQUIRED, "Choose the plates of the design first");
        }
        PlateSets.Options options = sets.optionsFor(draft.getPrintMethodCode(), draft.getParentSnapshotId());
        if (!options.allows(plates.choice())) {
            String reason = options.refused().getOrDefault(plates.choice(), "NOT_OFFERED");
            throw new BusinessException(ErrorCode.PLATE_CHOICE_NOT_ALLOWED, "Plate choice " + plates.choice()
                    + " is not available: " + reason, List.of(),
                    Map.of("reason", reason, "choice", plates.choice().name()));
        }
    }

    /**
     * The effective print rule the design is approved under and frozen into its snapshot: the rule of its print method
     * and layout as it is now. A method no longer offered for the template is refused - the customer chooses again.
     */
    private PrintRules.Rule printRuleToApprove(DesignDraftJpaEntity draft) {
        return printRules.effective(draft.getTemplateId(), draft.getPrintMethodCode(), draft.getPrintLayout())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT,
                        "The print method chosen is not offered for this template any more")
                        .localized("refusal.design.printMethodUnavailable"));
    }

    /**
     * What the snapshot freezes of how the design prints: its method and layout - always the draft's, staff never change
     * them (owner decision 2026-12-14) - and the colours and plates the coordinator confirmed, checked against the
     * limit the submission was held to: the rule's ({@link DesignSnapshotPrint#confirmed}).
     */
    private static DesignSnapshotPrint confirmedPrint(DesignDraftJpaEntity draft, PrintRules.Rule rule,
                                                      PrintConfig template, String layout, Confirmation confirmation) {
        Integer counted = draft.getCountedColours();
        if (counted == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "The design was submitted without its colours counted");
        }
        return DesignSnapshotPrint.confirmed(draft.getPrintMethodCode(),
                draft.getPrintLayout(), counted,
                confirmation.colourCount(), confirmation.plateCount(),
                LayoutPreflight.platesBeyondColours(CanonicalJson.parse(layout), template, rule.option()),
                confirmation.overLimitReason(), rule.maxColours(), rule.option().overLimitPolicy(), rule.json());
    }

    private DesignArtifactJpaEntity newArtifact(UUID designId, DesignArtifactRole role, PreparedFiles prepared,
                                                String layoutChecksum, long templateVersion, String ruleFingerprint) {
        PreparedFiles.PreparedFile file = prepared.single();
        var row = new DesignArtifactJpaEntity(Identifiers.newId(), designId, role, file.file(), file.sha256());
        row.renderedFrom(layoutChecksum, templateVersion, ruleFingerprint);
        return artifacts.saveAndFlush(row);
    }

    /** A PDF drawn in the approval's transaction, stored so that a rollback deletes it again. */
    private DesignArtifactJpaEntity drawnArtifact(UUID designId, DesignArtifactRole role, byte[] pdf, String name,
                                                  String layoutChecksum, long templateVersion,
                                                  String ruleFingerprint) {
        String checksum = Checksums.sha256Hex(pdf);
        StoredFile file = files.store(FileCategory.DESIGN_RENDER, new FileUpload(name, "application/pdf", pdf.length,
                new ByteArrayInputStream(pdf), checksum));
        var row = new DesignArtifactJpaEntity(Identifiers.newId(), designId, role, file, checksum);
        row.renderedFrom(layoutChecksum, templateVersion, ruleFingerprint);
        return artifacts.saveAndFlush(row);
    }

    /** The images the approved layout places, as the snapshot keeps them. */
    private List<DesignSnapshotAsset> placedImages(UUID designId, String layout) {
        Set<String> named = new HashSet<>();
        if (CanonicalJson.parse(layout) instanceof Map<?, ?> root && root.get("surfaces") instanceof Map<?, ?> surfaces) {
            for (Object surface : surfaces.values()) {
                if (surface instanceof Map<?, ?> content && content.get("elements") instanceof List<?> elements) {
                    for (Object element : elements) {
                        if (element instanceof Map<?, ?> map && "image".equals(map.get("type"))
                                && map.get("assetId") instanceof String assetId) {
                            named.add(assetId);
                        }
                    }
                }
            }
        }
        return assets.findByDraftIdOrderByCreatedAtDescIdDesc(designId).stream()
                .filter(asset -> named.contains(asset.getAssetId().toString()))
                .map(asset -> new DesignSnapshotAsset(asset.getAssetId(), asset.getStorageKey(), asset.getOriginalName(),
                        asset.getContentType(), asset.getSizeBytes(), asset.getChecksum(), asset.getWidthPx(),
                        asset.getHeightPx()))
                .sorted(Comparator.comparing(asset -> asset.assetId().toString()))
                .toList();
    }

    // ---- shared ----

    private DesignDraftJpaEntity lockPending(UUID id, long version) {
        DesignDraftJpaEntity draft = drafts.lockById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        // The lock read may hand back a copy loaded before: read the row as it is now.
        entityManager.refresh(draft);
        requirePending(draft, version);
        return draft;
    }

    /** A customer's design waiting for review, at the version the reviewer saw (BR-11). */
    private static void requirePending(DesignDraftJpaEntity draft, long version) {
        if (draft.getTemplateId() == null || draft.getStatus() == DesignStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        DesignWorkflow.requireVersion(draft.getVersion(), version);
        if (draft.getStatus() != DesignStatus.PENDING_REVIEW) {
            throw new BusinessException(ErrorCode.CONFLICT, "Only a design waiting for review is decided");
        }
    }

    private void decide(DesignDraftJpaEntity draft, UUID actor, DesignDecisionType type, String notes) {
        decisions.save(new DesignDecisionJpaEntity(draft, actor, type.name(), notes));
    }
}
