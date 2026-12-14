package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignCloneResponse;
import com.stockflow.design.internal.controller.dto.DesignDecisionResponse;
import com.stockflow.design.internal.controller.dto.DesignDocumentResponse;
import com.stockflow.design.internal.controller.dto.DesignDraftResponse;
import com.stockflow.design.internal.controller.dto.LayoutPreflightResponse;
import com.stockflow.design.internal.controller.dto.PreflightFailureRequest;
import com.stockflow.design.internal.domain.LayoutPreflight;
import com.stockflow.design.internal.service.CustomerDesignService;
import com.stockflow.design.internal.service.DesignSubmissionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A customer's own designs (kltn-docs 12 §4.1, §4.2): start one on a template, save its layout, rename it, delete it
 * while it is a draft, and read the template it is drawn on. Reading and listing designs, their history and revisions
 * stay on {@code DesignWorkflowController}. Handlers are public so the permission proxy advises them; the resource is
 * declared once, on {@code DesignController}.
 */
@RestController
@RequestMapping("/api/v1/designs")
@Tag(name = "Customer designs", description = "Designs a customer makes on their own in the storefront's studio")
class CustomerDesignController {

    private final CustomerDesignService service;
    private final DesignSubmissionService submissions;
    private final DesignWorkflowWebMapper drafts;
    private final CustomerDesignWebMapper mapper;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final DesignReaders readers;
    private final com.stockflow.design.internal.service.DesignWithdrawalService withdrawals;

    CustomerDesignController(CustomerDesignService service, DesignSubmissionService submissions,
                             DesignWorkflowWebMapper drafts, CustomerDesignWebMapper mapper,
                             com.fasterxml.jackson.databind.ObjectMapper json, DesignReaders readers,
                             com.stockflow.design.internal.service.DesignWithdrawalService withdrawals) {
        this.readers = readers;
        this.withdrawals = withdrawals;
        this.service = service;
        this.submissions = submissions;
        this.drafts = drafts;
        this.mapper = mapper;
        this.json = json;
    }

    /**
     * {@code printMethodCode} and {@code printLayout}, both or neither (design-3d-print plan §4.4): the print method the
     * customer picked on the variant, offered on its template; the design then starts as layout version 2.
     */
    record StartRequest(@NotNull UUID productId, @NotBlank @Size(max = 64) String sku,
                        @NotBlank @Size(max = 50) String templateCode, @NotBlank @Size(max = 200) String name,
                        UUID projectId, @Size(max = 32) String printMethodCode, @Size(max = 16) String printLayout) {
    }

    record RenameRequest(@PositiveOrZero long version, @NotBlank @Size(max = 200) String name) {
    }

    record VersionRequest(@PositiveOrZero long version) {
    }

    @PostMapping("/mine")
    @Operation(summary = "Start a design on a variant's template, in the caller's open project named (with room) or "
            + "else in the customer's default project, made if needed (kltn-docs 12 BR-23.2); the customer and owner "
            + "are the caller")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.CREATE)
    public ResponseEntity<ApiResponse<DesignDraftResponse>> start(@Valid @RequestBody StartRequest request,
                                                                  @AuthenticatedUser CurrentUser user) {
        var started = service.start(actor(user), new CustomerDesignService.StartDesign(request.productId(),
                request.sku(), request.templateCode(), request.name(), request.projectId(), request.printMethodCode(),
                request.printLayout()));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(drafts.toResponse(started)));
    }

    @PutMapping("/{id}/name")
    @Operation(summary = "Rename a draft")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    public ApiResponse<DesignDraftResponse> rename(@PathVariable UUID id, @Valid @RequestBody RenameRequest request,
                                                   @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(drafts.toResponse(service.rename(id, actor(user), request.version(), request.name())));
    }

    @PostMapping("/{id}/archive")
    @Operation(summary = "Delete a draft: it is archived and no longer shown")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    public ApiResponse<DesignDraftResponse> archive(@PathVariable UUID id, @Valid @RequestBody VersionRequest request,
                                                    @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(drafts.toResponse(service.archive(id, actor(user), request.version())));
    }

    @PostMapping("/{id}/withdrawal")
    @Operation(summary = "Withdraw a design that still waits for Sales: it is a draft again and its row of the review "
            + "round closes WITHDRAWN (owner item 5). Owner only (404 otherwise); 409 DESIGN_NOT_IN_SALES_REVIEW once "
            + "Sales forwarded or returned it, or when it does not wait for them; 409 CONFLICT at another version")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    public ApiResponse<DesignDraftResponse> withdraw(@PathVariable UUID id, @Valid @RequestBody VersionRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(drafts.toResponse(withdrawals.withdraw(id, actor(user), request.version())));
    }

    /** The layout is private to its owner and changes on every save: never cached. */
    @GetMapping("/{id}/document")
    @Operation(summary = "The design's layout, with its checksum and the design version")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ResponseEntity<ApiResponse<DesignDocumentResponse>> document(@PathVariable UUID id,
                                                                        @AuthenticatedUser CurrentUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(mapper.toResponse(service.document(id, actor(user),
                        readers.of(user)))));
    }

    /**
     * The body is taken as text and read by the service, which needs the JSON exactly as sent (see
     * {@link CustomerDesignService#saveDocument}); its size is capped before it is read
     * ({@code stockflow.web.body-limits}).
     */
    @PutMapping(path = "/{id}/document", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Save the design's layout: {version, document}; at most 1,000,000 bytes")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    public ApiResponse<DesignDocumentResponse> saveDocument(@PathVariable UUID id, @RequestBody String body,
                                                            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(service.saveDocument(id, actor(user), body)));
    }

    /** Another print method and layout, offered on the draft's template, at the version the studio read. */
    record PrintChoiceRequest(@PositiveOrZero long version, @NotBlank @Size(max = 50) String printMethodCode,
                              @NotBlank @Size(max = 20) String printLayout) {
    }

    /**
     * The draft printed with another offered method and layout (design-3d-print plan §11.3): the layout's print block
     * rewritten, its underbase and inks kept; the answer is the layout as now stored. The files must be rendered again.
     */
    @PostMapping("/{id}/print-choice")
    @Operation(summary = "Switch a draft's print method and layout to another the template offers")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    public ApiResponse<DesignDocumentResponse> choosePrint(@PathVariable UUID id,
                                                           @Valid @RequestBody PrintChoiceRequest request,
                                                           @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(service.choosePrint(id, actor(user), request.version(),
                request.printMethodCode(), request.printLayout())));
    }

    /**
     * A submission the studio's own preflight refused before sending it (kltn-docs 12 §5.3): one {@code PREFLIGHT_FAILED}
     * row in the draft's history, notes built from each finding's rule, surface and element; the design and its version
     * do not change. The browser's word is not trusted beyond that: its owner only, a draft only, the version it read,
     * at most 50 findings, a {@code message} ignored, and a budget per user so nobody floods the history. 404 for anyone
     * but the owner or an archived design; 409 {@code CONFLICT} on a stale version, {@code DESIGN_NOT_DRAFT}; 429.
     */
    @PostMapping("/{id}/preflight-failures")
    @Operation(summary = "Record that the studio's preflight refused a submission: one PREFLIGHT_FAILED history row")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    @RateLimit(limit = 60, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "design-preflight-failures")
    public ResponseEntity<ApiResponse<DesignDecisionResponse>> recordPreflightFailure(
            @PathVariable UUID id, @Valid @RequestBody PreflightFailureRequest request,
            @AuthenticatedUser CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(drafts.toResponse(
                submissions.recordReportedFailure(id, actor(user), request.version(), request.reported()))));
    }

    /**
     * The submission's own preflight as a dry run (design-3d-print plan §4.3): the layout as saved, the images read by
     * the server, the print method's rules applied, each finding with its level - and nothing written, nothing locked.
     * The owner's draft only: 404 for anyone else or an archived design; 409 {@code DESIGN_NOT_DRAFT}; 409
     * {@code CONFLICT} for a design with no template or layout. Reading images costs: a budget per user of 60 an hour,
     * as the reported failures have - the studio runs it on demand, and each image's reading is kept once made
     * ({@code DesignImageAnalysisService}).
     */
    @PostMapping("/{id}/preflight")
    @Operation(summary = "Dry-run the submission's preflight on the saved layout: issues with level BLOCK, REVIEW or "
            + "NOTE, the colours counted; changes nothing")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    @RateLimit(limit = 60, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "design-layout-preflight")
    public ApiResponse<LayoutPreflightResponse> preflight(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        var assessment = submissions.preflight(id, actor(user));
        return ApiResponse.ok(new LayoutPreflightResponse(!assessment.blocked(), assessment.countedColours(),
                assessment.colourLimit(), assessment.plates(),
                (int) assessment.issues().stream().filter(i -> i.level() == LayoutPreflight.Level.REVIEW).count(),
                LayoutPreflight.asMaps(assessment.issues())));
    }

    /**
     * In the shape of one template of the storefront's P2, plus {@code active}: as it is now, or for an approved design
     * as it was approved.
     */
    @GetMapping("/{id}/template")
    @Operation(summary = "The template the design is drawn on: as it is now, or as approved")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ResponseEntity<ApiResponse<com.fasterxml.jackson.databind.JsonNode>> template(@PathVariable UUID id,
            @AuthenticatedUser CurrentUser user) throws com.fasterxml.jackson.core.JsonProcessingException {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                json.readTree(service.template(id, actor(user), readers.of(user)))));
    }

    /**
     * Clones the design onto another variant of its product (FE request 2026-11-13 E-3): {@code {variantSku,
     * document, projectId?}}, the layout already fitted to the target's print areas, into the project named or else the
     * source's (BR-23.3). {@code notInProject} stays in the answer for the clients that read it and is always null now:
     * a clone is written into a project or not at all. The body is taken as text, as a layout save's
     * is, and capped before it is read ({@code stockflow.web.body-limits}). The {@code Idempotency-Key} is required: the
     * idempotency filter answers a retry with the first response, so a lost answer never makes a second clone.
     */
    @PostMapping(path = "/{id}/clones", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Clone the design onto another variant of its product: {variantSku, document, projectId?}; "
            + "Idempotency-Key required")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.CREATE)
    public ResponseEntity<ApiResponse<DesignCloneResponse>> cloneDesign(@PathVariable UUID id,
            @RequestHeader(name = "Idempotency-Key", required = false) String requestKey, @RequestBody String body,
            @AuthenticatedUser CurrentUser user) {
        // Required, but checked by the service after the owner check: a stranger learns nothing from a 400.
        var clone = service.cloneDesign(id, actor(user), requestKey, body);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(
                new DesignCloneResponse(drafts.toResponse(clone), null)));
    }

    private static UUID actor(CurrentUser user) {
        return user == null ? null : user.userId();
    }
}
