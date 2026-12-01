package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.DeliveryFailureCaseRequests;
import com.stockflow.order.internal.controller.dto.DeliveryFailureCaseResponse;
import com.stockflow.order.internal.controller.dto.DeliveryFailureCountResponse;
import com.stockflow.order.internal.controller.dto.DeliveryFailureFeeRefundResponse;
import com.stockflow.order.internal.controller.dto.QuoteShippingEstimateResponses;
import com.stockflow.order.internal.controller.dto.RedeliveryFeeSuggestionResponse;
import com.stockflow.order.internal.service.RedeliveryFeeSuggestionService;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.service.DeliveryFailureService;
import com.stockflow.order.internal.service.OrderWarehouseVisibility;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Delivery failure cases for Sales (WF-05 fix plan, sections 2-3; kltn-docs 09 §4.3, 17 §4.8): the shipments the
 * carrier brought back, once their goods are received. Since RTM-RETURNED and WF-05 Q-7 a case is a record of what came
 * back, closed by the system when the receipt settled the shipment ({@code closure} RECORDED_ON_RETURN); only an order
 * from before RTM-RETURNED still owing the shipment's units waits for Sales to cancel what was not delivered.
 *
 * <p>No resource of its own. Reading is reading orders ({@code sales-orders:READ}, back office only - the portal
 * customer holds it for their own orders), limited for a warehouse manager as the order endpoints are
 * ({@link OrderWarehouseVisibility}), by one rule for both reads (WF-05 review N5): the cases whose goods came back to
 * their warehouses, in the list, its count and on one order. An order with none of those is not found unless the order itself is
 * of their warehouses (then its list is empty), so the endpoint does not confirm another warehouse's order. Delivering again lifts the order's hold, so it answers to
 * {@code sales-order-holds:UPDATE}, Sales' (QD-12); cancelling what was not delivered is the closure of the rest with
 * its fee, so it answers to {@code sales-order-cancellations:UPDATE}, as {@code POST /orders/{id}/remainder-closure}
 * does - with a case, or, for goods never received back, without one. The release of a redelivery is the warehouse manager's, on the release endpoint as any release.</p>
 *
 * <p>Handler methods are public: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "Orders")
class DeliveryFailureController {

    private final DeliveryFailureService failures;
    private final OrderWarehouseVisibility warehouseVisibility;
    private final com.stockflow.identity.api.IdentityService identities;
    private final com.stockflow.customer.api.CustomerService customers;
    private final com.stockflow.warehouse.api.WarehouseService warehouses;
    /** 17 BR-32: Sales' decisions on a case, recorded as done on the owner's behalf when someone else makes them. */
    private final com.stockflow.order.internal.service.OrderOperations operations;
    /** Role screens Q-6, Q-7: whose customers "responsibleToMe" keeps, worked out per request (never cached). */
    private final com.stockflow.customer.api.SalesReach reach;
    /** Redelivery spec §3.9: the fee suggestion Sales may ask for before deciding to deliver again. */
    private final RedeliveryFeeSuggestionService feeSuggestions;

    private static final String RESPONSIBLE_TO_ME = "true: only the cases of orders of the customers the caller owns "
            + "or covers today (role screens Q-6, Q-7; none for a caller who owns or covers none)";
    private static final String OVERDUE = "true: only OPEN cases waiting for Sales whose customer's answer period - "
            + "the contract's days, or the configured default - is over (redelivery spec R3)";

    DeliveryFailureController(DeliveryFailureService failures, OrderWarehouseVisibility warehouseVisibility,
                              com.stockflow.identity.api.IdentityService identities,
                              com.stockflow.customer.api.CustomerService customers,
                              com.stockflow.warehouse.api.WarehouseService warehouses,
                              com.stockflow.order.internal.service.OrderOperations operations,
                              com.stockflow.customer.api.SalesReach reach,
                              RedeliveryFeeSuggestionService feeSuggestions) {
        this.feeSuggestions = feeSuggestions;
        this.operations = operations;
        this.reach = reach;
        this.failures = failures;
        this.warehouseVisibility = warehouseVisibility;
        this.identities = identities;
        this.customers = customers;
        this.warehouses = warehouses;
    }

    @GetMapping("/delivery-failures")
    @Operation(summary = "Delivery failure cases, newest first (at most 200): shipments the carrier brought back "
            + "whose goods were received. status=OPEN is what waits for Sales' decision (every return but LOST and "
            + "DAMAGED, redelivery spec R1); overdue=true keeps those past the customer's answer period")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryFailureCaseResponse>> list(
            @RequestParam(required = false) DeliveryFailureCase.Status status,
            @RequestParam(defaultValue = "50") int limit,
            @Parameter(description = RESPONSIBLE_TO_ME)
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @Parameter(description = OVERDUE)
            @RequestParam(defaultValue = "false") boolean overdue,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // A warehouse manager reads the cases of goods that came back to their warehouses only (5-7 review M1).
        return ApiResponse.ok(toResponses(failures.list(status, OrderWarehouseVisibility.limitOf(user),
                responsibleCustomers(user, responsibleToMe), overdue, limit)));
    }

    @GetMapping("/delivery-failures/refunds-owed")
    @Operation(summary = "Round 3/4: the delivery failure cases still owing the customer back what was paid on a "
            + "redelivery fee item cancelled since (redeliveryFeeRefundOwed above 0), newest first - Accounting's "
            + "worklist: they refund it by hand and record it (POST .../redelivery-fee-refunds), which takes the case "
            + "off this list. Not part of the order's refund (GET /api/v1/refunds). A warehouse-bound caller sees the "
            + "cases of their warehouses only; responsibleToMe as for the list")
    @RequiresPermission(resource = OrderResources.PAYMENT_REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryFailureCaseResponse>> refundsOwed(
            @RequestParam(defaultValue = "50") int limit,
            @Parameter(description = RESPONSIBLE_TO_ME)
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(failures.withRefundOwed(OrderWarehouseVisibility.limitOf(user),
                responsibleCustomers(user, responsibleToMe), limit)));
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/redelivery-fee-refunds")
    @Operation(summary = "Round 4: Accounting record that they refunded the customer what the case owes back "
            + "(redeliveryFeeRefundOwed) - the whole figure, the day it was made and its bank reference or voucher, "
            + "with a note. The case then owes nothing and leaves the worklist. 404 DELIVERY_FAILURE_CASE_NOT_FOUND, "
            + "NOT_FOUND; 400 VALIDATION_FAILED on amount (not the whole figure owed, or nothing owed), refundedOn (in "
            + "the future, or before the trip whose fee it gives back), reference. A warehouse-bound caller records "
            + "for the cases of their warehouses only, as the worklist shows them")
    @RequiresPermission(resource = OrderResources.PAYMENT_REFUNDS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> recordFeeRefund(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @Valid @RequestBody DeliveryFailureCaseRequests.FeeRefund request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(failures.recordFeeRefund(orderId, caseId,
                new DeliveryFailureService.FeeRefund(request.amount(), request.refundedOn(), request.reference(),
                        request.note()), OrderWarehouseVisibility.limitOf(user), user.userId()))).getFirst());
    }

    @GetMapping("/{orderId}/delivery-failures/{caseId}/redelivery-fee-refunds")
    @Operation(summary = "Round 5: the refunds recorded for the case's redelivery fee, voided ones included, oldest "
            + "first. 404 DELIVERY_FAILURE_CASE_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PAYMENT_REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryFailureFeeRefundResponse>> feeRefunds(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(failures.feeRefunds(orderId, caseId, OrderWarehouseVisibility.limitOf(user)).stream()
                .map(r -> new DeliveryFailureFeeRefundResponse(r.id(), r.caseId(), r.amount(), r.refundedOn(),
                        r.reference(), r.note(), r.recordedBy(), r.recordedAt(), r.voidedAt(), r.voidedBy(),
                        r.voidReason()))
                .toList());
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/redelivery-fee-refunds/{refundId}/void")
    @Operation(summary = "Round 5: Accounting void a refund recorded by mistake, saying why - the record stays, "
            + "marked void, and the case owes its amount back again (back on the worklist). Audited. 404 "
            + "DELIVERY_FAILURE_CASE_NOT_FOUND, NOT_FOUND (no such refund of the case); 409 CONFLICT (voided already); "
            + "400 VALIDATION_FAILED on reason")
    @RequiresPermission(resource = OrderResources.PAYMENT_REFUNDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> voidFeeRefund(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @PathVariable UUID refundId,
            @Valid @RequestBody DeliveryFailureCaseRequests.FeeRefundVoid request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(failures.voidFeeRefund(orderId, caseId, refundId, request.reason(),
                OrderWarehouseVisibility.limitOf(user), user.userId()))).getFirst());
    }

    @GetMapping("/delivery-failures/count")
    @Operation(summary = "How many delivery failure cases the list would hold under the same filters, without its cap "
            + "(role screens Q-7: a work-queue tile; status=OPEN&responsibleToMe=true is what waits for the caller, "
            + "with &overdue=true what is past the customer's answer period)")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCountResponse> count(
            @RequestParam(required = false) DeliveryFailureCase.Status status,
            @Parameter(description = RESPONSIBLE_TO_ME)
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @Parameter(description = OVERDUE)
            @RequestParam(defaultValue = "false") boolean overdue,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // The list's rules exactly: a warehouse manager counts the cases of goods back at their warehouses only.
        return ApiResponse.ok(new DeliveryFailureCountResponse(failures.count(status,
                OrderWarehouseVisibility.limitOf(user), responsibleCustomers(user, responsibleToMe), overdue)));
    }

    /**
     * QUYET-DINH B4: the customers the caller owns or covers today, worked out per request, when
     * {@code responsibleToMe}; null (no filter) otherwise. A manager who owns or covers no customer: empty.
     */
    private java.util.Set<UUID> responsibleCustomers(CurrentUser user, boolean responsibleToMe) {
        return responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null;
    }

    @GetMapping("/{orderId}/delivery-failures")
    @Operation(summary = "The delivery failure cases of one order, oldest first")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryFailureCaseResponse>> ofOrder(@PathVariable UUID orderId,
                                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // The list's rule (WF-05 review N5): a warehouse manager reads the cases whose goods came back to their
        // warehouses, whichever warehouse the order ships from.
        java.util.Set<UUID> limit = OrderWarehouseVisibility.limitOf(user);
        List<DeliveryFailureService.CaseView> cases = failures.ofOrder(orderId, limit);
        if (cases.isEmpty() && limit != null && !warehouseVisibility.visible(orderId, user)) {
            // As GET /orders/{id}: an order of another warehouse, with nothing of it back at theirs, is not found.
            throw new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId);
        }
        return ApiResponse.ok(toResponses(cases));
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/redelivery")
    @Operation(summary = "Deliver again the goods of a shipment that came back (Sales; redelivery spec R2a / R2b): "
            + "OWN_TRIP - a trip of its own, the next batch released only once it is handed over - or WITH_NEXT_BATCH "
            + "- released with the case's nextBatch and loaded on the same vehicle. cause (the actual cause found) and "
            + "redeliveryFee (VND before VAT, whole, 0 allowed, no default) are required; a fee above 0 needs a cause "
            + "of the customer's (CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS) and a contract with the failed-delivery "
            + "clause. VAT at the STANDARD rate of today, fixed on the case; the fee item is opened only when the "
            + "trip delivering them again has its outcome (delivered, or back again for a cause of the customer's; "
            + "dropped when it comes back LOST, DAMAGED or for another cause). WITH_NEXT_BATCH only while nextBatch "
            + "is set: that batch is not released, nothing of the order is on its way out, and it ships from the "
            + "warehouse the goods came back to. The order leaves its hold once no other case waits. 404 "
            + "DELIVERY_FAILURE_CASE_NOT_FOUND, NOT_FOUND; 409 DELIVERY_FAILURE_INVALID_TRANSITION (not OPEN, or "
            + "nothing owed), DELIVERY_FAILURE_GOODS_NOT_RECEIVED (goods still on their way back), "
            + "DELIVERY_FAILURE_NO_NEXT_BATCH, DELIVERY_BATCH_NOT_NEXT, DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT; 400 "
            + "VALIDATION_FAILED on mode, cause, redeliveryFee, travelsWithBatchId (missing with WITH_NEXT_BATCH, "
            + "sent with OWN_TRIP), feeSuggestionId, note, or WITH_NEXT_BATCH for a shipment that carried no batch")
    @RequiresPermission(resource = OrderResources.HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> redeliver(@PathVariable UUID orderId, @PathVariable UUID caseId,
            @Valid @RequestBody DeliveryFailureCaseRequests.Redelivery request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(operations.redeliver(orderId, caseId,
                new DeliveryFailureService.Redeliver(request.mode(), request.travelsWithBatchId(), request.cause(),
                        request.redeliveryFee(), request.feeSuggestionId(), request.note()),
                user.userId()))).getFirst());
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/redelivery-fee-suggestions")
    @Operation(summary = "Suggest a redelivery fee for an OPEN case (Sales; redelivery spec §3.9): vehicles x the "
            + "reference rental price of the cheapest complete priced vehicle type for the returned cartons - for "
            + "WITH_NEXT_BATCH, what they add to the next batch's trip, never below 0. Stored, so the decision can name "
            + "it (feeSuggestionId); never copied into the fee. Takes seconds. amount null with notPricedBecause when "
            + "nothing could be priced. 404 DELIVERY_FAILURE_CASE_NOT_FOUND; 409 DELIVERY_FAILURE_INVALID_TRANSITION, "
            + "DELIVERY_FAILURE_GOODS_NOT_RECEIVED, DELIVERY_FAILURE_NO_NEXT_BATCH, DELIVERY_BATCH_NOT_NEXT, "
            + "QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE; 422 QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS")
    @RequiresPermission(resource = OrderResources.HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<RedeliveryFeeSuggestionResponse> suggestFee(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @Valid @RequestBody DeliveryFailureCaseRequests.FeeSuggestion request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponse(feeSuggestions.suggest(user, orderId, caseId, request.mode(),
                request.travelsWithBatchId())));
    }

    @GetMapping("/{orderId}/delivery-failures/{caseId}/redelivery-fee-suggestions")
    @Operation(summary = "The redelivery fee suggestions of a case, newest first. A warehouse manager reads them only "
            + "for a case whose goods came back to their warehouses, as the case list. 404 "
            + "DELIVERY_FAILURE_CASE_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<RedeliveryFeeSuggestionResponse>> feeSuggestions(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // Review A3: the list's rule - rental prices are not another warehouse's to read.
        return ApiResponse.ok(feeSuggestions.ofCase(orderId, caseId, OrderWarehouseVisibility.limitOf(user)).stream()
                .map(DeliveryFailureController::toResponse).toList());
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/redelivery-withdrawal")
    @Operation(summary = "Withdraw a decision to deliver again before the warehouse released it (Sales; owner "
            + "decision 1): REDELIVERY -> OPEN, the cause, mode and fee cleared, nothing charged; the order goes back "
            + "on its DELIVERY_FAILED hold and the case waits for a new decision. A released redelivery is not "
            + "withdrawn here - terminate it. 404 DELIVERY_FAILURE_CASE_NOT_FOUND, NOT_FOUND; 409 "
            + "DELIVERY_FAILURE_INVALID_TRANSITION (not REDELIVERY, released already, or decided before PR 2); 400 "
            + "VALIDATION_FAILED on note")
    @RequiresPermission(resource = OrderResources.HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> withdrawRedelivery(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @Valid @RequestBody DeliveryFailureCaseRequests.RedeliveryWithdrawal request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(operations.withdrawRedelivery(orderId, caseId, request.note(),
                user.userId()))).getFirst());
    }

    private static RedeliveryFeeSuggestionResponse toResponse(RedeliveryFeeSuggestionService.Suggestion s) {
        return new RedeliveryFeeSuggestionResponse(s.suggestionId(), s.caseId(), s.mode().name(),
                s.travelsWithBatchId(), s.travelsWithBatchSeq(), s.amount(), s.currency(), s.source(),
                s.notPricedBecause(), toResponse(s.withReturnedGoods()), toResponse(s.nextBatchAlone()),
                s.missing().stream().map(m -> new QuoteShippingEstimateResponses.Missing(m.sku(), m.reason().name()))
                        .toList(), s.computedAt(), s.computedByName());
    }

    private static RedeliveryFeeSuggestionResponse.Estimate toResponse(RedeliveryFeeSuggestionService.Estimate e) {
        return e == null ? null : new RedeliveryFeeSuggestionResponse.Estimate(e.cartons(), e.volumeM3(),
                e.weightKg(), e.options() == null ? List.of() : e.options().stream()
                .map(o -> new QuoteShippingEstimateResponses.VehicleOption(o.vehicleTypeId(), o.code(), o.name(),
                        o.vehicles(), o.lastVehicleFillPercent(), o.unplacedCartons(), o.rentalPrice(), o.currency(),
                        o.budgetExhausted(), o.timedOut())).toList());
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/cancellation")
    @Operation(summary = "Terminate what a failed delivery left undelivered (Sales), from the carrier's report on: "
            + "cause (the actual cause Sales found) is required for an OPEN case (field cause), every other open case "
            + "of the order needs its own in otherCauses, and basis (AGREED or NOTICE) is required - 400 "
            + "VALIDATION_FAILED otherwise. The whole undelivered rest of the order is closed - goods still on their "
            + "way back and cartons labelled for later batches included (their later receipt only books the goods in) "
            + "- with the fee agreed for the goods already made - they are not refunded by default - "
            + "and the plate and shipping fee lines stay owed (open decision A1: a cause that is not the customer's "
            + "waives the returned shipment's shipping fee share as a carrier's return does) - and what was "
            + "collected above the goods delivered and the fee becomes refundable. Every undecided case of the order "
            + "is cancelled with it, and a redelivery released to the warehouse and not handed over is withdrawn - "
            + "picked or labelled goods go back to the put-back queue, nothing charged. basis NOTICE only once the "
            + "goods are back and the answer period passed on every case it decides (noticeAllowed) - 400 "
            + "VALIDATION_FAILED, field basis, otherwise. A stray OPEN record (goods owed to nobody) is only closed: "
            + "basis not required, agreedFee above 0 refused with 400 VALIDATION_FAILED. 404 "
            + "DELIVERY_FAILURE_CASE_NOT_FOUND, NOT_FOUND; 409 DELIVERY_FAILURE_INVALID_TRANSITION when the case is "
            + "closed; 409 DELIVERY_FAILURE_REST_NOT_CLOSABLE while the order still owes units and is on hold for "
            + "another reason or packed")
    @RequiresPermission(resource = OrderResources.ORDER_CANCELLATIONS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> cancel(@PathVariable UUID orderId, @PathVariable UUID caseId,
            @Valid @RequestBody DeliveryFailureCaseRequests.Cancellation request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(operations.cancelUndelivered(orderId, caseId,
                new DeliveryFailureService.Cancel(request.note(),
                        OrderWebMapper.toFee(request.agreedFee(), request.feeBearer(), false), request.cause(),
                        request.basis(), request.otherCauses()),
                user.userId()))).getFirst());
    }

    @PostMapping("/{orderId}/delivery-failures/cancellation")
    @Operation(summary = "Cancel what was not delivered while the order is held for a shipment that came back and has "
            + "no case yet - its goods lost on the way back, or their return receipt not made (Sales). The same "
            + "closure and money as the case's cancellation; the note and basis are mandatory. Goods received back "
            + "later are only booked in. Answers the order's cases. 409 DELIVERY_FAILURE_INVALID_TRANSITION when "
            + "the order is not held for a failed delivery or every shipment that came back has its case")
    @RequiresPermission(resource = OrderResources.ORDER_CANCELLATIONS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryFailureCaseResponse>> cancelWithoutCase(@PathVariable UUID orderId,
            @Valid @RequestBody DeliveryFailureCaseRequests.Cancellation request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(operations.cancelUndeliveredWithoutCase(orderId,
                new DeliveryFailureService.Cancel(request.note(),
                        OrderWebMapper.toFee(request.agreedFee(), request.feeBearer(), false), request.cause(),
                        request.basis(), request.otherCauses()),
                user.userId())));
    }

    /**
     * The cases with the names beside their ids: one lookup each for the people, the customers and the warehouses of
     * the whole answer - not one per case.
     */
    private List<DeliveryFailureCaseResponse> toResponses(List<DeliveryFailureService.CaseView> views) {
        java.util.Map<UUID, String> people = identities.displayNames(views.stream()
                .flatMap(v -> java.util.stream.Stream.of(v.failure().decidedBy(), v.failure().releasedBy()))
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
        java.util.Map<UUID, com.stockflow.customer.api.CustomerLabel> labels = customers.labels(views.stream()
                .map(DeliveryFailureService.CaseView::customerId).filter(java.util.Objects::nonNull).distinct()
                .toList());
        java.util.Map<UUID, com.stockflow.warehouse.api.WarehouseView> sites = warehouses.findWarehouses(views.stream()
                .map(v -> v.failure().warehouseId()).filter(java.util.Objects::nonNull).distinct().toList());
        return views.stream().map(view -> toResponse(view, people, labels, sites)).toList();
    }

    private static DeliveryFailureCaseResponse toResponse(DeliveryFailureService.CaseView view,
            java.util.Map<UUID, String> people,
            java.util.Map<UUID, com.stockflow.customer.api.CustomerLabel> labels,
            java.util.Map<UUID, com.stockflow.warehouse.api.WarehouseView> sites) {
        DeliveryFailureCase c = view.failure();
        DeliveryFailureCase.Redelivery r = c.redelivery();
        // WF-05 F-4 (BE-42): a case the system closed carries its English note, which the back office showed as it is;
        // the machine-readable closure says it, and the note is not passed on.
        String closure = DeliveryFailureCaseResponse.closureOf(c.status().name(), c.decisionNote(),
                DeliveryFailureService.systemClosureNote());
        String decisionNote = "RECORDED_ON_RETURN".equals(closure) ? null : c.decisionNote();
        com.stockflow.customer.api.CustomerLabel label = view.customerId() == null ? null
                : labels.get(view.customerId());
        com.stockflow.warehouse.api.WarehouseView site = c.warehouseId() == null ? null : sites.get(c.warehouseId());
        return new DeliveryFailureCaseResponse(c.id(), c.orderId(), view.orderNumber(), view.customerId(),
                view.orderStatus().name(), c.shipmentId(), c.deliveryBatchId(), c.receiptId(), c.receiptNumber(),
                c.warehouseId(), c.failureReason().name(), c.failureNote(), c.customerPaysFailedTrip(),
                c.status().name(), closure, c.openedAt(), c.decidedBy(), c.decidedAt(), decisionNote, c.failedTripFee(),
                c.feeInstallmentId(), c.carrierClaim(), view.readyForRelease(), c.releasedAt(), c.releasedBy(),
                c.redeliveryShipmentId(), c.redeliveredAt(), c.closedAt(),
                c.units().entrySet().stream().map(line -> new DeliveryFailureCaseResponse.Line(line.getKey(),
                        line.getValue(), view.heldUnits().getOrDefault(line.getKey(), 0))).toList(),
                c.cartons().stream().map(carton -> new DeliveryFailureCaseResponse.Carton(carton.lpn(), carton.sku(),
                        carton.lotNumber(), carton.quantity(), carton.condition())).toList(),
                c.version(), c.decidedBy() == null ? null : people.get(c.decidedBy()),
                c.releasedBy() == null ? null : people.get(c.releasedBy()),
                label == null ? null : label.name(), label == null ? null : label.code(),
                site == null ? null : site.prefix(), site == null ? null : site.name(),
                c.failureReason().customerAttributable(),
                c.decidedCause() == null ? null : c.decidedCause().name(),
                c.decidedCause() != null && c.decidedCause().customerAttributable(),
                view.awaitingDecision(), view.replyDays(), view.decisionDueAt(), view.overdue(),
                view.contractHasFailedDeliveryClause(), c.awaitingReceipt(), c.goodsBackAt(),
                c.terminationBasis() == null ? null : c.terminationBasis().name(),
                r == null ? null : r.mode().name(), r == null ? null : r.travelsWithBatchId(),
                view.travelsWithBatchSeq(), r == null ? null : r.feeNet(), r == null ? null : r.feeTaxRate(),
                r == null ? null : r.feeTax(), r == null ? null : r.feeGross(),
                r == null ? null : r.feeSuggestionId(), r == null ? null : r.feeSuggested(),
                view.feeSuggestionSource(),
                view.nextBatch() == null ? null : new DeliveryFailureCaseResponse.NextBatch(view.nextBatch().id(),
                        view.nextBatch().seq(), view.nextBatch().windowStart(), view.nextBatch().windowEnd()),
                view.decisionOptions(), view.noticeAllowed(), view.terminationFee(),
                view.terminationFeeBearer(),
                c.redeliveryFeeCancelledAt(), c.feeState() == null ? null : c.feeState().name(), c.feeRefundOwed(),
                c.withdrawnReason() == null ? null : c.withdrawnReason().name(), c.withdrawnAt());
    }
}
