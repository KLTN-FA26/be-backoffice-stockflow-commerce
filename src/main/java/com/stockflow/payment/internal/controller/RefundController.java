package com.stockflow.payment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.payment.internal.controller.dto.OrderRefundResponse;
import com.stockflow.payment.internal.controller.dto.RecordRefundRequest;
import com.stockflow.payment.internal.controller.dto.RefundRecordResponse;
import com.stockflow.payment.internal.controller.dto.VoidRefundRecordRequest;
import com.stockflow.payment.internal.domain.RefundRecord;
import com.stockflow.payment.internal.service.RefundService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Refunds of contract orders (4B-9, kltn-docs 15 §4.5, §5.3, BR-14; D15): what a cancellation or a closure of the rest
 * left to refund, and the accountant's record of each refund made outside the system - never more than what is left,
 * voided with a reason when wrong. The customer sees their order's refund on the portal (17 §5.2).
 */
@RestController
@RequestMapping("/api/v1/refunds")
@Tag(name = "Refunds")
@PermissionResource(code = PaymentResources.REFUNDS, group = "Payment", label = "Refunds", route = "/payment/refunds",
        apiPath = "/api/v1/refunds", actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
class RefundController {

    private final RefundService refunds;
    private final CustomerService customers;
    private final com.stockflow.identity.api.IdentityService identities;
    /** Role screens Q-10: whose customers "responsibleToMe" keeps, worked out per request (never cached). */
    private final com.stockflow.customer.api.SalesReach reach;

    RefundController(RefundService refunds, CustomerService customers,
                     com.stockflow.identity.api.IdentityService identities,
                     com.stockflow.customer.api.SalesReach reach) {
        this.reach = reach;
        this.refunds = refunds;
        this.customers = customers;
        this.identities = identities;
    }

    /** An order's refund as the accountant reads it: each record with who made and voided it, and whose it is. */
    private OrderRefundResponse staffView(RefundService.OrderRefundDetail detail) {
        return PaymentWebMapper.toResponse(detail, false, PaymentWebMapper.namesOf(identities, detail.records()),
                PaymentWebMapper.labelsOf(customers, detail.records()));
    }

    /**
     * The accountant's work list: orders with something to refund ({@code outstanding=true}: not refunded in full), the
     * the order whose refund moved last first (a settlement, a refund recorded or voided, a fee item - SORT-COL-0303),
     * each with what is still to refund ({@code remaining}). An order is not closed while it is on the outstanding list (TT-4); one closed before a
     * refund of it was voided stays on it until the refund is recorded again.
     */
    @GetMapping
    @Operation(summary = "Orders with money to refund, the one whose refund moved last first",
            description = "outstanding=true: only orders not refunded in full. responsibleToMe=true: only the orders "
                    + "of the customers the caller owns or covers today (none for a caller who owns or covers "
                    + "none). Sorted by the last change of the order's refund (a settlement, "
                    + "a refund recorded or voided, a fee item), newest first; remaining = refundable - refunded (never below zero) is what is still owed.")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<OrderRefundResponse>> list(
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) Boolean outstanding,
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // Role screens Q-10, QUYET-DINH B4: "mine" is whom the caller answers for today, worked out per request.
        return ApiResponse.ok(refunds.orderRefunds(customerId,
                responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null, outstanding, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size).map(PaymentWebMapper::toResponse));
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "An order's refund: what is to refund, what was refunded, and why")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<OrderRefundResponse> ofOrder(@PathVariable UUID orderId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(staffView(refunds.detail(orderId, null)));
    }

    /** 15 §4.5 step 16: refunded outside the system, recorded here; at most what is still to refund (BR-14). */
    @PostMapping("/orders/{orderId}/records")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Record a refund made to the customer for the order")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<OrderRefundResponse> record(@PathVariable UUID orderId,
                                                   @Valid @RequestBody RecordRefundRequest request,
                                                   @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(staffView(refunds.record(new RefundService.RecordRefundCommand(orderId,
                request.amount(), request.refundedOn(), request.reference(), request.note(), user.userId()))));
    }

    @GetMapping("/records")
    @Operation(summary = "Refund records, changed last first; filter by customer, order and status")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<RefundRecordResponse>> records(
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) RefundRecord.Status status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PageResponse<RefundRecord> found = refunds.records(customerId, orderId, status, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        var names = PaymentWebMapper.namesOf(identities, found.items());
        var labels = PaymentWebMapper.labelsOf(customers, found.items());
        return ApiResponse.ok(found.map(r -> PaymentWebMapper.toResponse(r, names, labels)));
    }

    /** 15 §4.5 step 16: a record made wrong is voided with a reason and kept; its amount is to refund again. */
    @PostMapping("/records/{recordId}/void")
    @Operation(summary = "Void a refund record made wrong")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<OrderRefundResponse> voidRecord(@PathVariable UUID recordId,
                                                       @Valid @RequestBody VoidRefundRecordRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(staffView(refunds.voidRecord(recordId, request.reason(), user.userId())));
    }

    /** 17 §5.2: the customer follows their cancelled order's refund on the portal. */
    @GetMapping("/me/orders/{orderId}")
    @Operation(summary = "The refund of one of the signed-in customer's orders")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<OrderRefundResponse> myOrder(@PathVariable UUID orderId, @AuthenticatedUser CurrentUser user) {
        UUID customerId = customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND))
                .customerId();
        return ApiResponse.ok(PaymentWebMapper.toResponse(refunds.detail(orderId, customerId), true));
    }
}
