package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.FreightOverrunReviewRequests;
import com.stockflow.fulfillment.internal.controller.dto.FreightOverrunReviewResponse;
import com.stockflow.fulfillment.internal.service.FreightOverrunReviews;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Freight overrun reviews (VC-12; HOP-DONG-API F5-F10): a dispatcher asks to book a trip at a price at or above its
 * budget plus the threshold ({@code fulfillment-dispatch:UPDATE}, the booking's own permission), withdraws it while it
 * waits; the Sales Manager approves or rejects it ({@code fulfillment-freight-overruns:APPROVE}, never their own); the
 * queue and a request are read with {@code fulfillment-freight-overruns:READ}. No {@code @PermissionResource} here: the
 * resource is declared by {@code FreightOverrunsResourceDeclaration}, since this controller guards with two.
 */
@RestController
@RequestMapping("/api/v1/fulfillment")
@Tag(name = "Fulfillment - freight overrun reviews")
class FreightOverrunReviewController {

    private final FreightOverrunReviews reviews;
    private final DispatchWebMapper mapper;

    FreightOverrunReviewController(FreightOverrunReviews reviews, DispatchWebMapper mapper) {
        this.reviews = reviews;
        this.mapper = mapper;
    }

    @PostMapping("/loads/{loadId}/freight-overrun-reviews")
    @Operation(summary = "F5: ask the Sales Manager to approve booking the trip at a price at or above its budget plus "
            + "the threshold (VC-12). agreedPrice (whole VND excl. VAT) for a carrier booked by hand; an API carrier's "
            + "estimate of the planned vehicle is taken (pickupAt, stopShipmentIds as the booking). 201 the review; "
            + "200 the same requestId again. 409 INVALID_LOAD_TRANSITION (loading started), FREIGHT_OVERRUN_NOT_NEEDED "
            + "(under the threshold, or no budget), FREIGHT_OVERRUN_REVIEW_PENDING, FREIGHT_PRICE_UNAVAILABLE; 400 "
            + "VALIDATION_FAILED; 404 LOAD_NOT_FOUND, CARRIER_NOT_FOUND. The approvers are told in their inbox")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.CREATE, resourceType = "freight-overrun-review", resourceId = "#loadId")
    public ResponseEntity<ApiResponse<FreightOverrunReviewResponse>> request(@PathVariable UUID loadId,
            @Valid @RequestBody FreightOverrunReviewRequests.Request request, @AuthenticatedUser CurrentUser actor) {
        FreightOverrunReviews.Requested done = reviews.request(loadId, new FreightOverrunReviews.Request(
                request.requestId(), request.carrierId(), request.agreedPrice(), request.pickupAt(),
                request.stopShipmentIds(), request.note()), actor);
        return ResponseEntity.status(done.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(ApiResponse.ok(mapper.toResponse(done.review())));
    }

    @PostMapping("/freight-overrun-reviews/{reviewId}/approval")
    @Operation(summary = "F6: approve a request waiting for a decision - never one's own (403 "
            + "FREIGHT_OVERRUN_REVIEW_SELF). The approval covers bookings of the load with that carrier, while its "
            + "budget is unchanged, up to the approved price. 404 FREIGHT_OVERRUN_REVIEW_NOT_FOUND; 409 OPTIMISTIC_LOCK, "
            + "FREIGHT_OVERRUN_REVIEW_NOT_PENDING. The requester is told")
    @RequiresPermission(resource = FulfillmentResources.FREIGHT_OVERRUNS, action = Action.APPROVE)
    @Auditable(action = AuditAction.APPROVE, resourceType = "freight-overrun-review", resourceId = "#reviewId")
    public ApiResponse<FreightOverrunReviewResponse> approve(@PathVariable UUID reviewId,
            @Valid @RequestBody FreightOverrunReviewRequests.Approval request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(reviews.approve(reviewId, request.version(), request.note(), actor)));
    }

    @PostMapping("/freight-overrun-reviews/{reviewId}/rejection")
    @Operation(summary = "F7: reject a request waiting for a decision, with the reason the dispatcher is told; never "
            + "one's own (403 FREIGHT_OVERRUN_REVIEW_SELF). The booking at that carrier and price stays refused. 404, "
            + "409 OPTIMISTIC_LOCK, FREIGHT_OVERRUN_REVIEW_NOT_PENDING")
    @RequiresPermission(resource = FulfillmentResources.FREIGHT_OVERRUNS, action = Action.APPROVE)
    @Auditable(action = AuditAction.REJECT, resourceType = "freight-overrun-review", resourceId = "#reviewId")
    public ApiResponse<FreightOverrunReviewResponse> reject(@PathVariable UUID reviewId,
            @Valid @RequestBody FreightOverrunReviewRequests.Rejection request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(reviews.reject(reviewId, request.version(), request.reason(), actor)));
    }

    @PostMapping("/freight-overrun-reviews/{reviewId}/withdrawal")
    @Operation(summary = "F8: withdraw a request still waiting (the load's warehouse only). 404, 409 OPTIMISTIC_LOCK, "
            + "FREIGHT_OVERRUN_REVIEW_NOT_PENDING")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "freight-overrun-review", resourceId = "#reviewId")
    public ApiResponse<FreightOverrunReviewResponse> withdraw(@PathVariable UUID reviewId,
            @Valid @RequestBody FreightOverrunReviewRequests.Withdrawal request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(reviews.withdraw(reviewId, request.version(), actor)));
    }

    @GetMapping("/freight-overrun-reviews")
    @Operation(summary = "F9: the requests of the caller's warehouses; status REQUESTED (oldest first: the queue; the "
            + "home tile reads its totalElements), APPROVED, REJECTED, WITHDRAWN (newest first) or absent (all, newest "
            + "first); 400 UNSUPPORTED_PARAMETER for another status")
    @RequiresPermission(resource = FulfillmentResources.FREIGHT_OVERRUNS, action = Action.READ)
    public ApiResponse<PageResponse<FreightOverrunReviewResponse>> list(
            @RequestParam(required = false) String status, @RequestParam(required = false) UUID warehouseId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(reviews.list(status, warehouseId, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size)
                .map(mapper::toResponse));
    }

    @GetMapping("/freight-overrun-reviews/{reviewId}")
    @Operation(summary = "F10: one request; 404 FREIGHT_OVERRUN_REVIEW_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.FREIGHT_OVERRUNS, action = Action.READ)
    public ApiResponse<FreightOverrunReviewResponse> get(@PathVariable UUID reviewId) {
        return ApiResponse.ok(mapper.toResponse(reviews.get(reviewId)));
    }
}
