package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.SampleRound;
import com.stockflow.order.internal.domain.SampleRounds;
import com.stockflow.order.internal.service.ProductionSampleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The storefront's print samples to approve (4A-4; kltn-docs 13 §4.3 step 5, BR-03, BR-13; 17 §4.3 step 9; answers
 * per SKU since the owner's decision of 2026-12-03, D134): the signed-in customer's production orders with print
 * sample rounds - those waiting for them, or every one, pending first - each round's SKUs with their photos and videos,
 * and the customer's answer to each SKU - approve, or ask for a reprint with a note - or one answer for every SKU of
 * the round still waiting (the whole-round buttons kept from before). Every SKU of the order approved starts mass
 * printing.
 *
 * <p>The customer is resolved from the sign-in, never from the request; a round of another customer's production
 * order answers 404 as one that does not exist (13 BR-13), and so does every round for a customer whose profile is not
 * ACTIVE (13 BR-03: print samples are shown to ACTIVE customers only). The reprint reason the coordinator classified is
 * internal - it decides what the round costs - and is not shown here. The chat card the system posts (16 §4.5) answers
 * through the same service. Handler methods are public, so the permission aspect advises them.</p>
 */
@RestController
@RequestMapping("/api/v1/customer/production-samples")
@Tag(name = "Production orders")
@PermissionResource(code = OrderResources.PRODUCTION_SAMPLES, group = "Production",
        label = "Storefront: print samples to approve", route = "/my-designs/print-samples",
        apiPath = "/api/v1/customer/production-samples", actions = {Action.VIEW_PAGE, Action.READ, Action.APPROVE})
class CustomerProductionSampleController {

    private static final String ACTIVE = "ACTIVE";

    /** What to change, for the round printed again. */
    @Schema(name = "ReprintRequest")
    record ReprintRequest(@NotBlank(message = "note is required")
                          @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** A line of the production order: the customer's own SKU and how much of it. */
    @Schema(name = "CustomerSampleLine")
    record LineResponse(String sku, int cartons, int unitsPerCarton, UUID productionOrderLineId, String name) {
    }

    /** The customer's answers to SKUs of a round (D134), each SKU once. */
    @Schema(name = "SampleAnswersRequest")
    record AnswersRequest(@NotEmpty(message = "answers is required") List<@NotNull @Valid SkuAnswer> answers) {
    }

    /** One SKU's answer: APPROVED, or REPRINT_REQUESTED with what to change. */
    @Schema(name = "SampleSkuAnswer")
    record SkuAnswer(@NotNull(message = "productionOrderLineId is required") UUID productionOrderLineId,
                     @NotNull(message = "answer is required") SampleRound.Result answer,
                     @Schema(description = "Required with REPRINT_REQUESTED, ignored with APPROVED")
                     @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** One SKU of a round, as the customer sees it: its photos and videos and their answer (D134). */
    @Schema(name = "CustomerSampleSku")
    record SkuResponse(UUID productionOrderLineId, String sku,
                       @Schema(description = "The product name of the customer's SKU") String name,
                       @Schema(description = "Null while it waits for the customer's answer") SampleRound.Result answer,
                       String note, Instant answeredAt,
                       @Schema(description = "Its photos and videos; their links through .../media/{mediaId}/view-url")
                       List<ProductionSampleRoundController.MediaResponse> media) {
    }

    /** One round, as the customer sees it. */
    @Schema(name = "CustomerSampleRound")
    record RoundResponse(UUID id, int roundNo, Instant openedAt, LocalDate physicalSampleSentOn,
                         @Schema(description = "Null while some SKU waits for the customer's answer; once every SKU "
                                 + "is answered, APPROVED when all were, else REPRINT_REQUESTED") SampleRound.Result result,
                         String customerNote, Instant answeredAt,
                         List<ProductionSampleRoundController.MediaResponse> media,
                         @Schema(description = "WAITING, APPROVED or REPRINT_REQUESTED") String status,
                         @Schema(description = "SKUs of the round still waiting for an answer") int pendingSkuCount,
                         @Schema(description = "D134: the SKUs the round shows, each with its photos and answer")
                         List<SkuResponse> skus) {

        static RoundResponse of(SampleRound r, ProductionSampleService.RoundsView view) {
            return new RoundResponse(r.id(), r.roundNo(), r.openedAt(), r.physicalSampleSentOn(), r.result(),
                    r.customerNote(), r.answeredAt(), ProductionSampleRoundController.MediaResponse.of(r),
                    r.result() == null ? "WAITING" : r.result().name(),
                    (int) r.lines().stream().filter(SampleRound.Line::awaitingAnswer).count(),
                    r.lines().stream().map(line -> new SkuResponse(line.productionOrderLineId(), line.sku(),
                            view.skuName(line.sku()), line.result(), line.customerNote(), line.answeredAt(),
                            ProductionSampleRoundController.MediaResponse.of(r.mediaOf(line.productionOrderLineId()))))
                            .toList());
        }
    }

    /** A production order of the customer's and its print sample rounds. */
    @Schema(name = "CustomerProductionSample")
    record SampleResponse(UUID productionOrderId, String code, UUID salesOrderId,
                          @Schema(example = "SO-20261203-0001", description = "The number of the sales order the "
                                  + "production order prints for (G4): the customer knows their order by it; null "
                                  + "when it cannot be read") String salesOrderNumber,
                          ProductionOrderStatus status, List<LineResponse> lines,
                          @Schema(description = "The round to answer, if one waits") UUID waitingRoundId,
                          List<RoundResponse> rounds) {

        static SampleResponse of(ProductionSampleService.RoundsView view) {
            var p = view.order();
            return new SampleResponse(p.id(), p.code(), p.salesOrderId(), view.salesOrderNumber(), p.status(),
                    p.lines().stream().map(l -> new LineResponse(l.sku(), l.cartons(), l.unitsPerCarton(), l.id(),
                            view.skuName(l.sku()))).toList(),
                    p.status() == ProductionOrderStatus.SAMPLE_PENDING
                            ? view.rounds().waiting().map(SampleRound::id).orElse(null) : null,
                    view.rounds().rounds().stream().map(r -> RoundResponse.of(r, view)).toList());
        }
    }

    private final ProductionSampleService samples;
    private final CustomerService customers;

    CustomerProductionSampleController(ProductionSampleService samples, CustomerService customers) {
        this.samples = samples;
        this.customers = customers;
    }

    @GetMapping
    @Operation(summary = "The signed-in customer's print samples waiting for their answer, oldest first")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<List<SampleResponse>> awaiting(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(activeCustomer(user).map(id -> samples.awaiting(id).stream().map(SampleResponse::of)
                .toList()).orElse(List.of()));
    }

    @GetMapping("/rounds")
    @Operation(summary = "Every production order of the signed-in customer's with print sample rounds - the page "
            + "/my-designs/print-samples: those with a round waiting for them first, then the latest round first; each "
            + "round with its SKUs, their photos and answers")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<PageResponse<SampleResponse>> rounds(@RequestParam(defaultValue = "0") int page,
                                                            @RequestParam(required = false) Integer size,
                                                            @AuthenticatedUser CurrentUser user) {
        int pageSize = size == null ? Pages.DEFAULT_PAGE_SIZE : size;
        return ApiResponse.ok(activeCustomer(user).map(id -> samples.customerRounds(id, page, pageSize)
                .map(SampleResponse::of)).orElse(PageResponse.empty(page, pageSize)));
    }

    @GetMapping("/{roundId}")
    @Operation(summary = "One of the signed-in customer's rounds, with its production order's other rounds - answered "
            + "or not")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<SampleResponse> one(@PathVariable UUID roundId, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(SampleResponse.of(samples.customerRound(requireActive(user, roundId), roundId)));
    }

    @GetMapping("/{roundId}/media/{mediaId}/view-url")
    @Operation(summary = "A short-lived link showing one photo or video of the customer's own round")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.READ, scope = DataScope.OWN)
    public ResponseEntity<ApiResponse<ProductionSampleRoundController.LinkResponse>> view(
            @PathVariable UUID roundId, @PathVariable UUID mediaId, @AuthenticatedUser CurrentUser user) {
        var link = samples.customerMediaLink(requireActive(user, roundId), roundId, mediaId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new ProductionSampleRoundController.LinkResponse(link.url(), link.expiresAt())));
    }

    @PostMapping("/{roundId}/answers")
    @Operation(summary = "Answer SKUs of the round (D134): each APPROVED, or REPRINT_REQUESTED with a note. Each SKU "
            + "once - 409 SAMPLE_ROUND_ANSWERED; 404 SAMPLE_ROUND_LINE_NOT_FOUND for a SKU not in the round; 409 "
            + "SAMPLE_ROUND_LINE_NO_MEDIA for one without a photo yet. The round closes when every SKU is answered; every "
            + "SKU of the order approved starts mass printing. Another customer's round is 404")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.APPROVE, scope = DataScope.OWN)
    public ApiResponse<SampleResponse> answer(@PathVariable UUID roundId, @Valid @RequestBody AnswersRequest request,
                                              @AuthenticatedUser CurrentUser user) {
        Map<UUID, SampleRounds.Answer> answers = new LinkedHashMap<>();
        for (SkuAnswer answer : request.answers()) {
            if (answers.put(answer.productionOrderLineId(), new SampleRounds.Answer(answer.answer(),
                    answer.note())) != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A SKU is answered once: "
                        + answer.productionOrderLineId() + " is named twice");
            }
        }
        return ApiResponse.ok(SampleResponse.of(samples.answerSkus(requireActive(user, roundId), user.userId(),
                roundId, answers)));
    }

    @PostMapping("/{roundId}/approval")
    @Operation(summary = "Approve every SKU of the round still waiting (the whole-round answer). Once - 409 "
            + "SAMPLE_ROUND_ANSWERED; 409 SAMPLE_ROUND_LINE_NO_MEDIA while a waiting SKU has no photo; another "
            + "customer's round is 404")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.APPROVE, scope = DataScope.OWN)
    public ApiResponse<SampleResponse> approve(@PathVariable UUID roundId, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(SampleResponse.of(samples.answer(requireActive(user, roundId), user.userId(), roundId,
                SampleRound.Result.APPROVED, null)));
    }

    @PostMapping("/{roundId}/reprint-request")
    @Operation(summary = "Ask for every SKU of the round still waiting to be printed again, saying what to change (the "
            + "whole-round answer). Once - 409 SAMPLE_ROUND_ANSWERED; another customer's round is 404")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SAMPLES, action = Action.APPROVE, scope = DataScope.OWN)
    public ApiResponse<SampleResponse> requestReprint(@PathVariable UUID roundId,
                                                      @Valid @RequestBody ReprintRequest request,
                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(SampleResponse.of(samples.answer(requireActive(user, roundId), user.userId(), roundId,
                SampleRound.Result.REPRINT_REQUESTED, request.note())));
    }

    /** The caller's customer if its profile is ACTIVE (13 BR-03); a caller who is no customer at all is refused. */
    private Optional<UUID> activeCustomer(CurrentUser user) {
        CustomerSummary customer = customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        return ACTIVE.equals(customer.status()) ? Optional.of(customer.customerId()) : Optional.empty();
    }

    private UUID requireActive(CurrentUser user, UUID roundId) {
        return activeCustomer(user).orElseThrow(() -> new BusinessException(ErrorCode.SAMPLE_ROUND_NOT_FOUND,
                "No print sample round " + roundId));
    }
}
