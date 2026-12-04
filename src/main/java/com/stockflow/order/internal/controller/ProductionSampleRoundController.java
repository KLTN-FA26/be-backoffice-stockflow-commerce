package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.ReprintReason;
import com.stockflow.order.internal.domain.SampleRound;
import com.stockflow.order.internal.domain.SampleRounds;
import com.stockflow.order.internal.service.ProductionSampleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The print sample rounds of a production order, back office side (4A-4, kltn-docs 17 §4.3 step 9, BR-24): the
 * Production Coordinator uploads the photos and videos of each round - straight to the object store through
 * {@code /uploads}, then names the uploads - records when a physical sample went out, and classifies why a round is
 * printed again; Sales, the Sales Manager and the warehouse manager read them, with the warning when the rounds counted
 * pass the contract's free ones (14 BR-18). The customer's side is {@link CustomerProductionSampleController}.
 *
 * <p>The rounds carry no version: whether one may be opened or changed is decided under the production order's lock
 * from the rounds themselves (see {@code ProductionSampleService}). Handler methods are public, so the permission
 * aspect advises them.</p>
 */
@RestController
@RequestMapping("/api/v1/production-orders/{productionOrderId}/sample-rounds")
@Tag(name = "Production orders")
class ProductionSampleRoundController {

    /** Round 1, or a round printed again with why. */
    @Schema(name = "OpenSampleRoundRequest")
    record OpenRequest(@NotEmpty(message = "uploadIds is required")
                       @Size(max = SampleRounds.MEDIA_PER_UPLOAD_MAX, message = "at most 10 files at once")
                       List<@NotNull UUID> uploadIds,
                       @Schema(description = "D137: the production-order line (SKU) each upload shows, in the order of "
                               + "uploadIds - one per upload. May be left out only on a production order of one line")
                       List<UUID> productionOrderLineIds,
                       @Schema(description = "The day a physical sample went to the customer, if one did")
                       LocalDate physicalSampleSentOn,
                       @Schema(description = "Null for round 1; PRINT_DEFECT (not counted against the free rounds) or "
                               + "CUSTOMER_CHANGE after")
                       ReprintReason reprintReason) {
    }

    /** More photos or videos for the round waiting for the customer. */
    @Schema(name = "SampleRoundMediaRequest")
    record MediaRequest(@NotEmpty(message = "uploadIds is required")
                        @Size(max = SampleRounds.MEDIA_PER_UPLOAD_MAX, message = "at most 10 files at once")
                        List<@NotNull UUID> uploadIds,
                        @Schema(description = "D137: the line (SKU) each upload shows, in the order of uploadIds; each "
                                + "a SKU of the round still waiting. May be left out only on a one-line order")
                        List<UUID> productionOrderLineIds) {
    }

    /** The day a physical sample of the round went to the customer. */
    @Schema(name = "PhysicalSampleRequest")
    record PhysicalSampleRequest(@NotNull(message = "sentOn is required") LocalDate sentOn) {
    }

    /** A photo or video of a round; its bytes through {@code .../view-url}. */
    @Schema(name = "SampleMedia")
    record MediaResponse(UUID id, String fileName, String contentType, long sizeBytes, boolean video,
                         Instant uploadedAt,
                         @Schema(description = "D137: the line (SKU) it shows; null on a photo uploaded before the "
                                 + "answers per SKU, which shows the whole round") UUID productionOrderLineId) {

        static List<MediaResponse> of(SampleRound round) {
            return of(round.media());
        }

        static List<MediaResponse> of(List<SampleRound.Media> media) {
            return media.stream().map(m -> new MediaResponse(m.id(), m.fileName(), m.contentType(), m.sizeBytes(),
                    m.video(), m.uploadedAt(), m.productionOrderLineId())).toList();
        }
    }

    /** One SKU of a round: its photos and videos, and the customer's answer to it (D137). */
    @Schema(name = "SampleRoundSku")
    record SkuResponse(UUID productionOrderLineId, String sku,
                       @Schema(description = "The product name of a customer's own SKU; null otherwise") String name,
                       @Schema(description = "Null while it waits for the customer") SampleRound.Result answer,
                       @Schema(description = "What to change, with a reprint request") String note,
                       Instant answeredAt,
                       @Schema(description = "Its photos and videos, those of the whole round (legacy) included")
                       List<MediaResponse> media) {

        static List<SkuResponse> of(SampleRound round, ProductionSampleService.RoundsView view) {
            return round.lines().stream().map(line -> new SkuResponse(line.productionOrderLineId(), line.sku(),
                    view.skuName(line.sku()), line.result(), line.customerNote(), line.answeredAt(),
                    MediaResponse.of(round.mediaOf(line.productionOrderLineId())))).toList();
        }
    }

    /**
     * Where a line of the production order stands with its print sample (D137): APPROVED in some round, PENDING in the
     * round waiting, REPRINT_REQUESTED in the latest round (the next round shows it), NOT_SHOWN before round 1.
     */
    @Schema(name = "SampleLineState")
    record LineStateResponse(UUID productionOrderLineId, String sku, String name, int cartons,
                             @Schema(description = "APPROVED, PENDING, REPRINT_REQUESTED or NOT_SHOWN") String state,
                             @Schema(description = "The round that approved it; null otherwise") Integer approvedInRound) {

        static List<LineStateResponse> of(ProductionSampleService.RoundsView view) {
            List<SampleRound> rounds = view.rounds().rounds();
            return view.order().lines().stream().map(line -> {
                Integer approvedIn = null;
                String state = "NOT_SHOWN";
                for (SampleRound round : rounds) {
                    var answered = round.line(line.id());
                    if (answered.isEmpty()) {
                        continue;
                    }
                    if (answered.get().result() == SampleRound.Result.APPROVED) {
                        approvedIn = round.roundNo();
                        state = "APPROVED";
                    } else {
                        state = answered.get().result() == null ? "PENDING" : "REPRINT_REQUESTED";
                    }
                }
                return new LineStateResponse(line.id(), line.sku(), view.skuName(line.sku()), line.cartons(), state,
                        approvedIn);
            }).toList();
        }
    }

    /** One round, as the back office sees it. */
    @Schema(name = "SampleRound")
    record RoundResponse(UUID id, int roundNo,
                         @Schema(description = "Why it was printed again; null for round 1") ReprintReason reprintReason,
                         @Schema(description = "Counted against the contract's free sample rounds (not PRINT_DEFECT)")
                         boolean counted,
                         LocalDate physicalSampleSentOn, UUID openedBy, Instant openedAt,
                         @Schema(description = "Null while it waits for the customer") SampleRound.Result result,
                         @Schema(description = "Set when the round closed: every SKU answered - their notes, each after "
                                 + "its SKU, for a reprint") String customerNote,
                         UUID answeredBy, Instant answeredAt, List<MediaResponse> media,
                         @Schema(description = "Who opened the round: full name, else username; null when unknown")
                         String openedByName,
                         @Schema(description = "Who recorded the customer's answer (the customer's portal account, "
                                 + "or staff for them); null while it waits and when unknown")
                         String answeredByName,
                         @Schema(description = "D137: the SKUs the round shows, each with its photos and answer")
                         List<SkuResponse> skus) {
    }

    /** A production order's rounds, and its contract's free sample rounds against those counted. */
    @Schema(name = "SampleRounds")
    record RoundsResponse(UUID productionOrderId, String code, ProductionOrderStatus status,
                          boolean sampleApprovalRequired, long version,
                          @Schema(description = "14 BR-18: the contract's free sample rounds; null when its contract "
                                  + "is gone") Integer freeSampleRounds,
                          int countedRounds,
                          @Schema(description = "Past the free rounds: warn the coordinator and Sales - never blocks")
                          boolean freeRoundsExceeded,
                          @Schema(description = "The round waiting for the customer, if one does") UUID waitingRoundId,
                          List<RoundResponse> rounds,
                          @Schema(description = "D137: every line (SKU) of the production order and where its sample "
                                  + "stands - what the coordinator tags uploads with")
                          List<LineStateResponse> lines) {

        /** {@code names}: display names by user id, for who opened and who answered each round. */
        static RoundsResponse of(ProductionSampleService.RoundsView view, java.util.Map<UUID, String> names) {
            var p = view.order();
            return new RoundsResponse(p.id(), p.code(), p.status(), p.sampleApprovalRequired(), p.version(),
                    view.allowance().free(), view.allowance().counted(), view.allowance().exceeded(),
                    view.rounds().waiting().map(SampleRound::id).orElse(null),
                    view.rounds().rounds().stream().map(r -> new RoundResponse(r.id(), r.roundNo(), r.reprintReason(),
                            r.counted(), r.physicalSampleSentOn(), r.openedBy(), r.openedAt(), r.result(),
                            r.customerNote(), r.answeredBy(), r.answeredAt(), MediaResponse.of(r),
                            r.openedBy() == null ? null : names.get(r.openedBy()),
                            r.answeredBy() == null ? null : names.get(r.answeredBy()), SkuResponse.of(r, view)))
                            .toList(), LineStateResponse.of(view));
        }
    }

    /** A short-lived link showing a photo or video in the page. Never logged. */
    @Schema(name = "SampleMediaLink")
    record LinkResponse(String url, Instant expiresAt) {
    }

    private final ProductionSampleService samples;
    private final com.stockflow.identity.api.IdentityService identities;

    /** The rounds with who opened and who answered each named, in one lookup for the answer. */
    private RoundsResponse respond(ProductionSampleService.RoundsView view) {
        return RoundsResponse.of(view, identities.displayNames(view.rounds().rounds().stream()
                .flatMap(r -> java.util.stream.Stream.of(r.openedBy(), r.answeredBy()))
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet())));
    }

    ProductionSampleRoundController(ProductionSampleService samples,
                                    com.stockflow.identity.api.IdentityService identities) {
        this.identities = identities;
        this.samples = samples;
    }

    @GetMapping
    @Operation(summary = "A production order's print sample rounds, with the free-round warning")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<RoundsResponse> list(@PathVariable UUID productionOrderId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(samples.rounds(productionOrderId)));
    }

    @PostMapping(path = "/uploads", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Step one of a print sample photo or video: a signed PUT for the declared file "
            + "(images, MP4, QuickTime, WebM; up to 100 MB)")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ResponseEntity<ApiResponse<UploadSlot>> beginUpload(@PathVariable UUID productionOrderId,
                                                               @Valid @RequestBody UploadSlotRequest request,
                                                               @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(samples.beginUpload(productionOrderId, request, user.userId())));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Open the next print sample round with uploaded photos / videos, each naming the SKU it shows "
            + "(productionOrderLineIds): round 1 of an ACCEPTED production order (it becomes SAMPLE_PENDING; it shows "
            + "every SKU), or a round of the SKUs the customer sent back, with its reprint reason. The same uploadIds "
            + "again answer the rounds as they are. 404 SAMPLE_ROUND_LINE_NOT_FOUND for a SKU the round does not show")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<RoundsResponse> open(@PathVariable UUID productionOrderId,
                                            @Valid @RequestBody OpenRequest request,
                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(samples.open(productionOrderId, request.reprintReason(),
                request.physicalSampleSentOn(), IncomingFiles.uploaded(user.userId(), request.uploadIds()),
                request.productionOrderLineIds(), user.userId())));
    }

    @PostMapping(path = "/{roundId}/media", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Add uploaded photos / videos to the round waiting for the customer, each naming a SKU of it "
            + "still waiting (productionOrderLineIds). Tells the customer: the chat card, the bell and an e-mail")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<RoundsResponse> addMedia(@PathVariable UUID productionOrderId, @PathVariable UUID roundId,
                                                @Valid @RequestBody MediaRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(samples.addMedia(productionOrderId, roundId,
                IncomingFiles.uploaded(user.userId(), request.uploadIds()), request.productionOrderLineIds(),
                user.userId())));
    }

    @PutMapping("/{roundId}/physical-sample")
    @Operation(summary = "Record the day a physical sample of the round went to the customer, while it waits")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<RoundsResponse> physicalSample(@PathVariable UUID productionOrderId, @PathVariable UUID roundId,
                                                      @Valid @RequestBody PhysicalSampleRequest request,
                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(samples.physicalSampleSent(productionOrderId, roundId,
                request.sentOn())));
    }

    @GetMapping("/{roundId}/media/{mediaId}/view-url")
    @Operation(summary = "A short-lived link showing one photo or video of a round")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ResponseEntity<ApiResponse<LinkResponse>> view(@PathVariable UUID productionOrderId,
                                                          @PathVariable UUID roundId, @PathVariable UUID mediaId,
                                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var link = samples.mediaLink(productionOrderId, roundId, mediaId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new LinkResponse(link.url(), link.expiresAt())));
    }
}
