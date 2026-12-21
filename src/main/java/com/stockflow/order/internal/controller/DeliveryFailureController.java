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

    private static final String RESPONSIBLE_TO_ME = "true: only the cases of orders of the customers the caller owns "
            + "or covers today (role screens Q-6, Q-7; none for a caller who owns or covers none)";
    private static final String OVERDUE = "true: only OPEN cases waiting for Sales whose customer's answer period - "
            + "the contract's days, or the configured default - is over (redelivery spec R3)";

    DeliveryFailureController(DeliveryFailureService failures, OrderWarehouseVisibility warehouseVisibility,
                              com.stockflow.identity.api.IdentityService identities,
                              com.stockflow.customer.api.CustomerService customers,
                              com.stockflow.warehouse.api.WarehouseService warehouses,
                              com.stockflow.order.internal.service.OrderOperations operations,
                              com.stockflow.customer.api.SalesReach reach) {
        this.operations = operations;
        this.reach = reach;
        this.failures = failures;
        this.warehouseVisibility = warehouseVisibility;
        this.identities = identities;
        this.customers = customers;
        this.warehouses = warehouses;
    }

    @GetMapping("/delivery-failures")
    @Operation(summary = "Delivery failure cases, changed last first (at most 200): shipments the carrier brought back "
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

    @PostMapping("/{orderId}/delivery-failures/{caseId}/decisions")
    @Operation(summary = "P7a (17 §4.15 step 64, §5.7): Sales decide a delivery failure case - faultGroup (the customer's "
            + "or the seller's fault), basisNote, and one of REDELIVER_SEPARATE, REDELIVER_WITH_NEXT_BATCH (travelsWithBatchId, a "
            + "batch of nextBatches), REDELIVER_NEW_ADDRESS (addressAmendmentId, an address change of the order), "
            + "HOLD_FOR_CUSTOMER (customer's fault: AWAITING_CUSTOMER, no deadline) or TERMINATE (customer's fault; "
            + "terminationBasis AGREED any time, NOTICE after replyDueOn; cancellationFee + cancellationFeeBearer; the "
            + "rest of the order closed). A redelivery waits for the goods back (goodsBack). No fee (owner decision "
            + "18/12/2026): a redelivery for the customer's fault under the failed-delivery clause expects one "
            + "(decisions[].feeExpected) that the Accountant enters (POST .../decisions/{decisionId}/fee); nothing "
            + "waits for it. 404 DELIVERY_FAILURE_CASE_NOT_FOUND; 409 OPTIMISTIC_LOCK, "
            + "DELIVERY_FAILURE_INVALID_TRANSITION (legacy, or not waiting), DELIVERY_FAILURE_GOODS_NOT_RECEIVED, "
            + "DELIVERY_FAILURE_DECISION_NOT_ALLOWED (details.allowed), DELIVERY_FAILURE_NOTICE_TOO_EARLY, "
            + "DELIVERY_BATCH_NOT_NEXT; 400 VALIDATION_FAILED")
    @RequiresPermission(resource = OrderResources.HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> decide(@PathVariable UUID orderId, @PathVariable UUID caseId,
            @Valid @RequestBody DeliveryFailureCaseRequests.Decision request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(operations.decideFailureCase(orderId, caseId,
                new DeliveryFailureService.Decide(request.version(), request.faultGroup(), request.basisNote(),
                        request.decision(), request.travelsWithBatchId(), request.addressAmendmentId(),
                        request.terminationBasis(), request.cancellationFee(), request.cancellationFeeBearer()),
                user.userId()))).getFirst());
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/decisions/{decisionId}/fee")
    @Operation(summary = "Owner decision 18/12/2026: the Accountant enters the redelivery fee of a decision that expects "
            + "one (feeExpected: a redelivery for the customer's fault under the failed-delivery clause) - before VAT, "
            + "whole VND, 0 for none, once. A fee above 0 opens its FAILED_TRIP_FEE item at once (fee + VAT of the "
            + "entry day, due from now). Nothing of the redelivery waits for it. 404 DELIVERY_FAILURE_CASE_NOT_FOUND, "
            + "NOT_FOUND (decision); 409 OPTIMISTIC_LOCK, DELIVERY_FAILURE_FEE_NOT_EXPECTED, "
            + "DELIVERY_FAILURE_FEE_ALREADY_ENTERED, DELIVERY_FAILURE_INVALID_TRANSITION (withdrawn, or legacy), "
            + "DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT, CONTRACT_FEE_ITEMS_EXHAUSTED; 400 VALIDATION_FAILED on amount")
    @RequiresPermission(resource = OrderResources.REDELIVERY_FEES, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> enterFee(@PathVariable UUID orderId, @PathVariable UUID caseId,
            @PathVariable UUID decisionId, @Valid @RequestBody DeliveryFailureCaseRequests.FeeEntry request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(failures.enterRedeliveryFee(orderId, caseId, decisionId,
                request.amount(), request.version(), OrderWarehouseVisibility.limitOf(user), user.userId())))
                .getFirst());
    }

    @GetMapping("/delivery-failures/fees-pending")
    @Operation(summary = "Owner decision 18/12/2026: Accounting's worklist - the delivery failure cases with a decision "
            + "in force whose redelivery fee is still to enter (decisions[].feePending), oldest decision first, at "
            + "most 200")
    @RequiresPermission(resource = OrderResources.REDELIVERY_FEES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryFailureCaseResponse>> feesPending(@RequestParam(defaultValue = "50") int limit,
                                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(failures.withFeePending(OrderWarehouseVisibility.limitOf(user), limit)));
    }

    @PostMapping("/{orderId}/delivery-failures/{caseId}/decisions/{decisionId}/withdrawal")
    @Operation(summary = "P7a: withdraw the decision in force - a redelivery only before the warehouse released it, a "
            + "hold at any time; the case is OPEN again (a fee charged stays). 404 DELIVERY_FAILURE_CASE_NOT_FOUND; 409 "
            + "OPTIMISTIC_LOCK, DELIVERY_FAILURE_ALREADY_RELEASED, DELIVERY_FAILURE_INVALID_TRANSITION (not the decision "
            + "in force, or a legacy case); 400 VALIDATION_FAILED on reason")
    @RequiresPermission(resource = OrderResources.HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<DeliveryFailureCaseResponse> withdrawDecision(@PathVariable UUID orderId,
            @PathVariable UUID caseId, @PathVariable UUID decisionId,
            @Valid @RequestBody DeliveryFailureCaseRequests.DecisionWithdrawal request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponses(List.of(operations.withdrawFailureDecision(orderId, caseId, decisionId,
                request.reason(), request.version(), user.userId()))).getFirst());
    }

    /**
     * The cases with the names beside their ids: one lookup each for the people, the customers and the warehouses of
     * the whole answer - not one per case.
     */
    private List<DeliveryFailureCaseResponse> toResponses(List<DeliveryFailureService.CaseView> views) {
        java.util.Map<UUID, String> people = identities.displayNames(views.stream()
                .flatMap(v -> java.util.stream.Stream.concat(java.util.stream.Stream.of(v.failure().decidedBy(),
                        v.failure().releasedBy()), v.failure().decisions().stream()
                        .flatMap(d -> java.util.stream.Stream.of(d.decidedBy(), d.feeEnteredBy()))))
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
        java.util.Map<UUID, com.stockflow.customer.api.CustomerLabel> labels = customers.labels(views.stream()
                .map(DeliveryFailureService.CaseView::customerId).filter(java.util.Objects::nonNull).distinct()
                .toList());
        java.util.Map<UUID, com.stockflow.warehouse.api.WarehouseView> sites = warehouses.findWarehouses(views.stream()
                .map(v -> v.failure().warehouseId()).filter(java.util.Objects::nonNull).distinct().toList());
        return views.stream().map(view -> toResponse(view, people, labels, sites)).toList();
    }

    /**
     * The case's redelivery fee as shown: net, rate, VAT. A D58 case keeps its own columns. A GT case's fee is its
     * redelivery decision's, entered by the Accountant (owner decision 18/12/2026): null while it is still to enter, the
     * case's columns (0) when none is expected.
     */
    static java.math.BigDecimal[] redeliveryFeeOf(DeliveryFailureCase c, DeliveryFailureCase.Redelivery r) {
        if (r == null) {
            return null;
        }
        if (!c.legacy()) {
            com.stockflow.order.internal.domain.DeliveryFailureDecision latest = c.decisions().stream()
                    .filter(d -> d.kind().redelivers()).reduce((first, second) -> second).orElse(null);
            if (latest != null && latest.feeEnteredAt() != null) {
                return new java.math.BigDecimal[] {latest.feeNet(), latest.feeTaxRate(), latest.feeTax()};
            }
            if (latest != null && latest.feeExpected()) {
                return null;
            }
        }
        return new java.math.BigDecimal[] {r.feeNet(), r.feeTaxRate(), r.feeTax()};
    }

    private static DeliveryFailureCaseResponse toResponse(DeliveryFailureService.CaseView view,
            java.util.Map<UUID, String> people,
            java.util.Map<UUID, com.stockflow.customer.api.CustomerLabel> labels,
            java.util.Map<UUID, com.stockflow.warehouse.api.WarehouseView> sites) {
        DeliveryFailureCase c = view.failure();
        DeliveryFailureCase.Redelivery r = c.redelivery();
        java.math.BigDecimal[] fee = redeliveryFeeOf(c, r);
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
                view.travelsWithBatchSeq(), fee == null ? null : fee[0], fee == null ? null : fee[1],
                fee == null ? null : fee[2], fee == null ? null : fee[0].add(fee[2]),
                view.nextBatch() == null ? null : new DeliveryFailureCaseResponse.NextBatch(view.nextBatch().id(),
                        view.nextBatch().seq(), view.nextBatch().windowStart(), view.nextBatch().windowEnd()),
                view.decisionOptions(), view.noticeAllowed(), view.terminationFee(),
                view.terminationFeeBearer(),
                c.redeliveryFeeCancelledAt(), c.feeState() == null ? null : c.feeState().name(), c.feeRefundOwed(),
                c.withdrawnReason() == null ? null : c.withdrawnReason().name(), c.withdrawnAt(),
                view.straightToCheck(), c.legacy(), view.shipmentCode(c.shipmentId()), view.deliveryBatchSeq(),
                c.firstFailedOn(), c.replyDueOn(), c.faultGroup() == null ? null : c.faultGroup().name(),
                c.closedReason() == null ? null : c.closedReason().name(), c.goodsBack(),
                c.legacy() ? List.of() : view.decisionOptions(),
                view.nextBatch() == null ? List.of() : List.of(new DeliveryFailureCaseResponse.RideableBatch(
                        view.nextBatch().id(), view.nextBatch().seq(), c.warehouseId())),
                c.decisions().stream().map(d -> new DeliveryFailureCaseResponse.Decision(d.id(), d.seq(),
                        d.kind().name(), d.faultGroup().name(), d.basisNote(), d.travelsWithBatchId(),
                        d.addressAmendmentId(), d.terminationBasis() == null ? null : d.terminationBasis().name(),
                        d.cancellationFee(), d.cancellationFeeBearer(), d.feeNet(), d.feeTax(), d.feeInstallmentId(),
                        d.redeliveryShipmentId(), view.shipmentCode(d.redeliveryShipmentId()), d.decidedAt(),
                        d.decidedBy(), people.get(d.decidedBy()), d.onBehalf(), d.withdrawnAt(),
                        d.withdrawnReason(), d.feeExpected(), d.feePending(), d.feeEnteredAt(), d.feeEnteredBy(),
                        d.feeEnteredBy() == null ? null : people.get(d.feeEnteredBy()))).toList(),
                c.legacy() ? null : c.failedShipmentId(),
                view.addressAmendments().stream().map(a -> new DeliveryFailureCaseResponse.AddressAmendment(
                        a.amendmentId(), a.address(), a.effectiveAt())).toList());
    }
}
