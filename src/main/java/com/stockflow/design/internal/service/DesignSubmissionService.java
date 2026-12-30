package com.stockflow.design.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.json.CanonicalJson;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.internal.domain.CustomerDesignRules;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.DesignWorkflow;
import com.stockflow.design.internal.domain.ImageAnalysis;
import com.stockflow.design.internal.domain.LayoutPreflight;
import com.stockflow.design.internal.entity.DesignArtifactJpaEntity;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDocumentJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.repository.DesignArtifactJpaRepository;
import com.stockflow.design.internal.repository.DesignAssetJpaRepository;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDocumentJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.PrintOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * How one design is checked and submitted for review (kltn-docs 12 §4.3): the server's preflight runs on the layout as
 * it is saved, under the design's print method (BR-05; design-3d-print plan §4.3; {@link LayoutPreflight}), and the three files the studio rendered from it must name that layout's
 * checksum, the template's print version and the effective print rule's fingerprint (BR-10; plan D2; design-3d-print
 * plan §10.1 V1). Passing, the design is locked (BR-07) and waits for Sales, then the coordinator (plan §11). Failing,
 * it stays a
 * draft and the failure is written to its history ({@code PREFLIGHT_FAILED}), without moving its version.
 *
 * <p>A design is submitted only through its project, one or more at a time ({@link DesignBatchSubmissionService};
 * BR-19, owner decision 2026-12-01: no single submission any more). This class holds the per-design steps the batch
 * runs.</p>
 *
 * <h2>Three steps</h2>
 * <ol>
 *   <li>A short read checks the design and its print choice, reads its layout, its template, its effective print rule
 *       and its images, and finds the files submitted with it: each must name the layout's checksum and the template's
 *       version, and the print file and the technical spec must be PDFs.</li>
 *   <li>With no transaction held, the server reads each image (task 2.5, {@link DesignImageAnalysisService}) and runs
 *       the layout preflight with its levels ({@link LayoutPreflight#assess}): a BLOCK finding refuses the design, a
 *       REVIEW finding goes with it as a "needs checking" flag, a NOTE only advises. Then the print file - up to 50 MB -
 *       is copied to disk, checked against its checksum, and checked to be the studio's for this template and print
 *       method ({@link PrintFileGeometry}): a file the press cannot use never reaches the coordinator. A failure is written to
 *       the history in a transaction of its own, committed before the 422.</li>
 *   <li>A short transaction locks the design and submits it - only if its version is still the one read in step 1:
 *       every change to the layout or the files moves it - with the colours counted and the flags.</li>
 * </ol>
 */
@Service
@Transactional
public class DesignSubmissionService {

    /** What the studio renders when the customer submits (plan D2); the coordinator approves exactly these. */
    static final Set<DesignArtifactRole> SUBMITTED_FILES = EnumSet.of(DesignArtifactRole.CUSTOMER_PREVIEW,
            DesignArtifactRole.PRINT_READY, DesignArtifactRole.TECHNICAL_SPEC);

    private static final int NOTES_MAX = 4000;

    /** The most findings a browser may report at once (A-3, and a project's E-4 per design). */
    public static final int REPORTED_ISSUES_MAX = 50;

    /** The longest rule, surface code or element id a browser may report. */
    public static final int REPORTED_FIELD_MAX = 64;

    /**
     * The most images the server reads in one design's preflight: each is a decode of up to tens of megapixels, and a
     * project round may submit many designs. Past it the design goes flagged, never refused.
     */
    static final int MAX_IMAGES_READ = 12;

    private final DesignDraftJpaRepository drafts;
    private final DesignDocumentJpaRepository documents;
    private final DesignAssetJpaRepository assets;
    private final DesignArtifactJpaRepository artifacts;
    private final DesignDecisionJpaRepository decisions;
    private final PrintConfigs printConfigs;
    private final TemplateAvailability availability;
    private final Clock clock;
    private final FileStorage storage;
    private final PrintRules printRules;
    private final DesignImageAnalysisService imageAnalysis;
    private final ObjectMapper json;
    private final TransactionOperations tx;

    @SuppressWarnings("java:S107")
    public DesignSubmissionService(DesignDraftJpaRepository drafts, DesignDocumentJpaRepository documents,
                                   DesignAssetJpaRepository assets, DesignArtifactJpaRepository artifacts,
                                   DesignDecisionJpaRepository decisions, PrintConfigs printConfigs,
                                   TemplateAvailability availability, Clock clock, FileStorage storage,
                                   PrintRules printRules, DesignImageAnalysisService imageAnalysis,
                                   ObjectMapper json, TransactionOperations tx) {
        this.printRules = printRules;
        this.imageAnalysis = imageAnalysis;
        this.json = json;
        this.tx = tx;
        this.drafts = drafts;
        this.documents = documents;
        this.assets = assets;
        this.artifacts = artifacts;
        this.decisions = decisions;
        this.printConfigs = printConfigs;
        this.availability = availability;
        this.clock = clock;
        this.storage = storage;
    }

    /**
     * The design is still a draft, then at the version its owner saw: status first, so a design submitted, approved or
     * returned elsewhere answers {@code DESIGN_NOT_DRAFT} - the reason - rather than {@code CONFLICT}, which its version
     * would also give (FE request 2026-11-17 S-6). A draft at another version is {@code CONFLICT}.
     */
    static void requireSubmittable(DesignDraftJpaEntity draft, long version) {
        CustomerDesignRules.requireDraft(draft.getStatus());
        DesignWorkflow.requireVersion(draft.getVersion(), version);
    }

    /**
     * What the first read found, in its transaction: the design's layout and everything its preflight reads - the
     * template, the effective print rule (null when the design has no print method, or one no longer offered), the
     * images - the findings already known (the variant, the carton spec, the print method), and the files submitted with
     * it: the roles to render again, or the print file to check and what is wrong with the files' types.
     */
    record Plan(UUID designId, List<LayoutPreflight.Issue> issues, List<String> outdatedFiles, PrintConfig template,
                PrintOption rule, Object document, Map<String, LayoutPreflight.Asset> assets, String printFileKey,
                String printFileChecksum, List<LayoutPreflight.Issue> fileIssues) {
    }

    /**
     * The preflight's answer, read with no transaction held: every finding with its level, the colours counted, the
     * colour limit, the plates, and the "needs checking" flags a submission records (a JSON array of the REVIEW
     * findings; {@code []} passes by itself, "Tự đạt").
     */
    public record Assessment(List<LayoutPreflight.Issue> issues, Integer countedColours, Integer colourLimit,
                             Integer plates, String reviewFlags) {
        public boolean blocked() {
            return issues.stream().anyMatch(LayoutPreflight.Issue::blocks);
        }

        List<LayoutPreflight.Issue> blocking() {
            return issues.stream().filter(LayoutPreflight.Issue::blocks).toList();
        }
    }

    /**
     * The first, read-only step (see the class javadoc), in the caller's transaction: how a batch checks each of its
     * designs. {@code version} null is the studio's dry run, which asks only that the design is a draft.
     */
    Plan plan(UUID id, UUID actor, Long version) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireOwner(actor, draft.getOwnerUserId(), draft.getStatus());
        if (version == null) {
            CustomerDesignRules.requireDraft(draft.getStatus());
        } else {
            requireSubmittable(draft, version);
        }
        if (draft.getTemplateId() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "This design was not started on a template").localized("refusal.design.noTemplate");
        }
        PrintConfig template = printConfigs.byId(draft.getTemplateId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND));
        DesignDocumentJpaEntity layout = documents.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "This design has no layout")
                        .localized("refusal.design.noLayout"));

        List<LayoutPreflight.Issue> issues = new ArrayList<>();
        TemplateAvailability.Availability available = availability.of(draft.getTemplateId(), draft.getSku());
        if (!available.designable()) {
            issues.add(new LayoutPreflight.Issue("VARIANT_UNAVAILABLE", null, null,
                    "The variant or its product can no longer be designed on"));
        }
        if (!available.hasCartonSpec()) {
            // B25: what a customer orders in; without it nothing printed could be quoted or packed.
            issues.add(new LayoutPreflight.Issue("CARTON_SPEC_MISSING", null, null,
                    "The variant has no carton specification yet; ask the sales staff"));
        }
        PrintOption rule = printRule(draft, issues);
        Map<DesignArtifactRole, DesignArtifactJpaEntity> files = currentFiles(draft);
        List<String> outdated = outdatedFiles(files, layout.getChecksum(), template.printVersion(),
                rule == null ? null : rule.fingerprint());
        List<LayoutPreflight.Issue> fileIssues = new ArrayList<>();
        DesignArtifactJpaEntity print = outdated.isEmpty() ? files.get(DesignArtifactRole.PRINT_READY) : null;
        if (outdated.isEmpty()) {
            // The press reads the print file, the printer the technical spec: both are documents, never a picture.
            for (DesignArtifactRole role : List.of(DesignArtifactRole.PRINT_READY, DesignArtifactRole.TECHNICAL_SPEC)) {
                if (!"application/pdf".equals(files.get(role).storedFile().contentType())) {
                    fileIssues.add(new LayoutPreflight.Issue("PRINT_FILE_INVALID", null, null,
                            "The " + role + " file must be a PDF"));
                }
            }
        }
        return new Plan(id, issues, outdated, template, rule, CanonicalJson.parse(layout.getDocument()), assetsOf(id),
                print == null ? null : print.storedFile().key(), print == null ? null : print.getChecksum(),
                fileIssues);
    }

    /**
     * The design's print choice against its template (design-3d-print plan §4.4): a design drawn on a template goes
     * with a print method offered there ({@code PRINT_METHOD_REQUIRED} for a layout of schema version 1, which has
     * none; {@code PRINT_METHOD_UNAVAILABLE} for one no longer offered). The effective rule, or null.
     */
    private PrintOption printRule(DesignDraftJpaEntity draft, List<LayoutPreflight.Issue> issues) {
        if (draft.getPrintMethodCode() == null) {
            issues.add(new LayoutPreflight.Issue("PRINT_METHOD_REQUIRED", null, null,
                    "Choose how the design is printed: open it in the studio and pick a print method"));
            return null;
        }
        var rule = printRules.effective(draft.getTemplateId(), draft.getPrintMethodCode(), draft.getPrintLayout());
        if (rule.isEmpty()) {
            issues.add(new LayoutPreflight.Issue("PRINT_METHOD_UNAVAILABLE", null, null,
                    "The print method " + draft.getPrintMethodCode() + " in " + draft.getPrintLayout()
                            + " is not offered for this template any more; choose another",
                    Map.of("methodCode", draft.getPrintMethodCode(), "printLayout", draft.getPrintLayout())));
            return null;
        }
        return rule.get().option();
    }

    /**
     * The second step's preflight, with no transaction held: the server reads each image of the layout - at most
     * {@value #MAX_IMAGES_READ}, each a decode of up to tens of megapixels; the rest go flagged
     * ({@code IMAGES_NOT_ANALYSED}) - counts the colours it found there itself, and runs the layout preflight
     * under the design's print rule ({@link LayoutPreflight#assess}). Images are read only under a print rule: without
     * one the design is refused anyway.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Assessment assess(Plan plan) {
        LayoutPreflight.ImageReadings readings = plan.rule() == null ? LayoutPreflight.ImageReadings.NONE
                : readImages(plan);
        LayoutPreflight.Result result = LayoutPreflight.assess(plan.document(), plan.template(), plan.assets(),
                plan.rule(), readings);
        List<LayoutPreflight.Issue> issues = new ArrayList<>(plan.issues());
        issues.addAll(result.issues());
        return new Assessment(issues, result.countedColours(), result.colourLimit(), result.plates(),
                flags(result.reviewFlags()));
    }

    private LayoutPreflight.ImageReadings readImages(Plan plan) {
        Map<String, ImageAnalysis> read = new LinkedHashMap<>();
        Set<String> skipped = new HashSet<>();
        for (LayoutPreflight.PlacedImage image : LayoutPreflight.placedImages(plan.document())) {
            String assetId = image.assetId();
            if (read.containsKey(assetId) || skipped.contains(assetId) || !plan.assets().containsKey(assetId)) {
                continue;
            }
            if (read.size() >= MAX_IMAGES_READ) {
                skipped.add(assetId);
                continue;
            }
            try {
                read.put(assetId, imageAnalysis.analyse(plan.designId(), UUID.fromString(assetId)));
            } catch (BusinessException gone) {
                // Removed since the first read: the preflight's ASSET_INVALID already speaks for it.
            }
        }
        return new LayoutPreflight.ImageReadings(read, skipped.size());
    }

    /**
     * The REVIEW findings as {@code design_draft.review_flags} keeps them: {@code rule}, {@code surfaceCode},
     * {@code elementId}, the {@code estimated} colours and the {@code limit} where the finding has them (the column's
     * documented keys), then its {@code message} and every value behind it.
     */
    private String flags(List<LayoutPreflight.Issue> review) {
        ArrayNode tree = json.createArrayNode();
        // A tree, not maps: the application's mapper leaves null members out, and a flag about the whole design keeps
        // its null surfaceCode and elementId, as the column documents.
        for (LayoutPreflight.Issue issue : review) {
            ObjectNode flag = tree.addObject();
            flag.put("rule", issue.rule());
            flag.put("surfaceCode", issue.surfaceCode());
            flag.put("elementId", issue.elementId());
            Object estimated = issue.values().containsKey("estimated") ? issue.values().get("estimated")
                    : issue.values().get("counted");
            if (estimated != null) {
                flag.set("estimated", json.valueToTree(estimated));
            }
            if (issue.values().get("limit") != null) {
                flag.set("limit", json.valueToTree(issue.values().get("limit")));
            }
            flag.put("message", issue.message());
            flag.set("values", json.valueToTree(issue.values()));
        }
        try {
            return json.writeValueAsString(tree);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * The studio's dry run (design-3d-print plan §4.3): the submission's own preflight on the design's layout as it is
     * saved now - the images read, the print rule applied - without its files and without changing anything. Its owner
     * only, on a draft.
     *
     * @throws BusinessException 404 for anyone but the owner or an archived design; 409 {@code DESIGN_NOT_DRAFT}; 409
     *         {@code CONFLICT} for a design without a template or a layout
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Assessment preflight(UUID id, UUID actor) {
        Plan plan = tx.execute(status -> plan(id, actor, null));
        return assess(plan);
    }

    /** {@code PREFLIGHT_FAILED} in the history, without touching the design: its version does not move. */
    DesignDecisionJpaEntity recordFailure(UUID id, UUID actor, List<LayoutPreflight.Issue> issues) {
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return decide(draft, actor, DesignDecisionType.PREFLIGHT_FAILED, summary(issues));
    }

    /**
     * One finding of the studio's own preflight, which checks what this server cannot - text overrun by font metrics,
     * {@code ON_SEAM}. Only the rule and where it is are kept (Q-7): a browser's free text is not trusted into the
     * history.
     */
    public record ReportedIssue(String rule, String surfaceCode, String elementId) {
    }

    /**
     * A submission the studio's preflight refused before it reached this server (kltn-docs 12 §5.3, BR-13): its owner
     * writes {@code PREFLIGHT_FAILED} to the draft's history, the way a failing server preflight does, and the design
     * does not change - its version stays.
     *
     * @throws BusinessException 404 for anyone but the owner or for an archived design; 409 {@code CONFLICT} on a stale
     *         version; 409 {@code DESIGN_NOT_DRAFT}; 400 {@code VALIDATION_FAILED} for no findings, more than
     *         {@value #REPORTED_ISSUES_MAX}, or a blank or over-long field
     */
    public DesignWorkflowService.DecisionView recordReportedFailure(UUID id, UUID actor, long version,
                                                                   List<ReportedIssue> reported) {
        List<LayoutPreflight.Issue> issues = reportedIssues(reported);
        DesignDraftJpaEntity draft = drafts.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireOwner(actor, draft.getOwnerUserId(), draft.getStatus());
        requireSubmittable(draft, version);
        DesignDecisionJpaEntity decision = recordFailure(id, actor, issues);
        return new DesignWorkflowService.DecisionView(decision.getActorId(), decision.getArtifactId(),
                decision.getDecision(), decision.getNotes(), decision.getDraftVersion(),
                decision.getCreatedAt() != null ? decision.getCreatedAt() : clock.instant());
    }

    /**
     * A browser's findings as the history records them, checked again here whatever the caller validated: 1 to
     * {@value #REPORTED_ISSUES_MAX}, each with a rule, every field at most {@value #REPORTED_FIELD_MAX} characters.
     */
    public static List<LayoutPreflight.Issue> reportedIssues(List<ReportedIssue> reported) {
        if (reported == null || reported.isEmpty() || reported.size() > REPORTED_ISSUES_MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Report between 1 and " + REPORTED_ISSUES_MAX + " findings");
        }
        return reported.stream().map(issue -> {
            if (issue == null || issue.rule() == null || issue.rule().isBlank() || tooLong(issue.rule())
                    || tooLong(issue.surfaceCode()) || tooLong(issue.elementId())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Each finding names a rule; no field is longer than " + REPORTED_FIELD_MAX + " characters");
            }
            return new LayoutPreflight.Issue(issue.rule().strip(), blankToNull(issue.surfaceCode()),
                    blankToNull(issue.elementId()), null);
        }).toList();
    }

    private static boolean tooLong(String value) {
        return value != null && value.length() > REPORTED_FIELD_MAX;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /**
     * The print file checked against the template and the print method (plan D2; design-3d-print plan §10.0 N1, N2),
     * read from storage with no transaction held - also when a batch calls it through the proxy: a BLOCK finding for
     * each reason it is not the studio's for this template under this method ({@link PrintFileGeometry}), none when it
     * is.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<LayoutPreflight.Issue> printFileIssues(Plan plan) {
        if (!plan.fileIssues().isEmpty()) {
            return plan.fileIssues();
        }
        List<PrintFileGeometry.Finding> found;
        try (PrintFileCopy print = PrintFileCopy.download(storage, plan.printFileKey(), plan.printFileChecksum())) {
            found = PrintFileGeometry.findings(print, plan.template(), plan.rule());
        }
        // Every finding blocks: a file the press cannot use is never one the coordinator should weigh.
        return found.stream().map(finding -> new LayoutPreflight.Issue(finding.rule(), surfaceOf(finding), null,
                finding.message(), finding.values())).toList();
    }

    private static String surfaceOf(PrintFileGeometry.Finding finding) {
        return finding.values().get("surfaceCode") instanceof String code ? code : null;
    }

    /**
     * Submits a design already locked and read as it is now, if nothing it was checked on moved: its owner, its version,
     * its status, its template. No event: the batch announces the round ({@link DesignBatchSubmissionService}).
     *
     * @param roundId the project's review round it is submitted in
     * @return when it was submitted
     */
    Instant submitOne(DesignDraftJpaEntity draft, UUID actor, long version, Plan plan, Assessment assessment,
                      UUID roundId) {
        CustomerDesignRules.requireOwner(actor, draft.getOwnerUserId(), draft.getStatus());
        requireSubmittable(draft, version);
        // The print version, not the lock's: a template renamed or (de)activated meanwhile still fits the files.
        long templateNow = printConfigs.byId(draft.getTemplateId()).map(PrintConfig::printVersion).orElse(-1L);
        if (templateNow != plan.template().printVersion()) {
            throw new BusinessException(ErrorCode.DESIGN_FILES_OUTDATED,
                    "The template changed while the design was being submitted", List.of(),
                    Map.of("roles", SUBMITTED_FILES.stream().map(Enum::name).sorted().toList()),
                    "refusal.design.templateChanged");
        }
        // The effective rule too: a configuration edit meanwhile outdates the files as a template edit does (V1).
        String ruleNow = printRules.effective(draft.getTemplateId(), draft.getPrintMethodCode(), draft.getPrintLayout())
                .map(PrintRules.Rule::fingerprint).orElse(null);
        if (plan.rule() != null && !plan.rule().fingerprint().equals(ruleNow)) {
            throw new BusinessException(ErrorCode.DESIGN_FILES_OUTDATED,
                    "The print rule changed while the design was being submitted", List.of(),
                    Map.of("roles", SUBMITTED_FILES.stream().map(Enum::name).sorted().toList()),
                    "refusal.design.printRuleChanged");
        }
        Instant now = clock.instant();
        // Under a print rule the colours were counted; a design without one never passed its preflight.
        draft.submitForReview(now, assessment.countedColours() == null ? 0 : assessment.countedColours(),
                assessment.reviewFlags());
        drafts.saveAndFlush(draft);
        decide(draft, actor, DesignDecisionType.SUBMITTED_FOR_REVIEW, "Layout " + documents.findById(draft.getId())
                .map(DesignDocumentJpaEntity::getChecksum).orElse("-")
                + ", review round " + roundId);
        return now;
    }

    /** The design's images as the preflight reads them: stored type and size, measured pixels. */
    private Map<String, LayoutPreflight.Asset> assetsOf(UUID designId) {
        Map<String, LayoutPreflight.Asset> found = new HashMap<>();
        assets.findByDraftIdOrderByCreatedAtDescIdDesc(designId).forEach(asset -> found.put(
                asset.getAssetId().toString(), new LayoutPreflight.Asset(asset.getContentType(), asset.getSizeBytes(),
                        asset.getWidthPx(), asset.getHeightPx())));
        return found;
    }

    /**
     * The submitted files to render again, by role name, sorted: missing, or drawn on another layout, another print
     * version of the template, or - when {@code ruleFingerprint} is given - another effective print rule (design-3d-print
     * plan §10.1 V1). The one check of the files' freshness, at submission, at Sales' forward and at approval.
     */
    static List<String> outdatedFiles(Map<DesignArtifactRole, DesignArtifactJpaEntity> files, String layoutChecksum,
                                      long printVersion, String ruleFingerprint) {
        List<String> outdated = new ArrayList<>();
        for (DesignArtifactRole role : SUBMITTED_FILES) {
            DesignArtifactJpaEntity file = files.get(role);
            if (file == null || !layoutChecksum.equals(file.getDocumentChecksum())
                    || !Long.valueOf(printVersion).equals(file.getTemplateVersion())
                    || (ruleFingerprint != null && !ruleFingerprint.equals(file.getPrintRuleFingerprint()))) {
                outdated.add(role.name());
            }
        }
        outdated.sort(String::compareTo);
        return outdated;
    }

    /**
     * The submitted files of a design under review, by id, each with whether it no longer fits its layout, its
     * template or its print rule ({@link #outdatedFiles}): what Sales' forward and the coordinator's approval refuse,
     * told to whoever reads the design before they decide. A print method no longer offered outdates them all, since
     * both steps refuse it too. Empty for a design no review is about. The caller has checked the reader.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Boolean> outdatedAtReview(UUID designId) {
        DesignDraftJpaEntity draft = drafts.findById(designId)
                .filter(found -> found.getTemplateId() != null && (found.getStatus() == DesignStatus.SALES_REVIEW
                        || found.getStatus() == DesignStatus.PENDING_REVIEW))
                .orElse(null);
        if (draft == null) {
            return Map.of();
        }
        Map<DesignArtifactRole, DesignArtifactJpaEntity> files = currentFiles(draft);
        files.keySet().retainAll(SUBMITTED_FILES);
        String layout = documents.findById(designId).map(DesignDocumentJpaEntity::getChecksum).orElse("");
        Long printVersion = printConfigs.byId(draft.getTemplateId()).map(PrintConfig::printVersion).orElse(null);
        String rule = printRules.effective(draft.getTemplateId(), draft.getPrintMethodCode(), draft.getPrintLayout())
                .map(PrintRules.Rule::fingerprint).orElse(null);
        Set<String> outdated = printVersion == null || rule == null
                ? files.keySet().stream().map(Enum::name).collect(Collectors.toSet())
                : Set.copyOf(outdatedFiles(files, layout, printVersion, rule));
        return files.entrySet().stream().collect(Collectors.toMap(file -> file.getValue().getId(),
                file -> outdated.contains(file.getKey().name())));
    }

    /** The design's current file of each role, its own. */
    Map<DesignArtifactRole, DesignArtifactJpaEntity> currentFiles(DesignDraftJpaEntity draft) {
        Map<DesignArtifactRole, UUID> current = draft.getCurrentArtifacts();
        Map<UUID, DesignArtifactJpaEntity> stored = artifacts.findAllById(current.values()).stream()
                .filter(file -> file.getDraftId().equals(draft.getId()))
                .collect(Collectors.toMap(DesignArtifactJpaEntity::getId, file -> file));
        Map<DesignArtifactRole, DesignArtifactJpaEntity> files = new java.util.EnumMap<>(DesignArtifactRole.class);
        current.forEach((role, artifactId) -> {
            if (stored.containsKey(artifactId)) {
                files.put(role, stored.get(artifactId));
            }
        });
        return files;
    }

    private DesignDecisionJpaEntity decide(DesignDraftJpaEntity draft, UUID actor, DesignDecisionType type,
                                           String notes) {
        return decisions.save(new DesignDecisionJpaEntity(draft, actor, type.name(), notes));
    }

    /** The findings as one line each, cut to what the history holds. */
    private static String summary(List<LayoutPreflight.Issue> issues) {
        String text = issues.stream().map(issue -> issue.rule()
                        + (issue.surfaceCode() == null ? "" : " " + issue.surfaceCode())
                        + (issue.elementId() == null ? "" : "/" + issue.elementId()))
                .collect(Collectors.joining("; "));
        return text.length() <= NOTES_MAX ? text : text.substring(0, NOTES_MAX - 3) + "...";
    }
}
