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
import com.stockflow.customer.api.CustomerSearch;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.payment.api.BatchDeliveries;
import com.stockflow.payment.internal.controller.dto.InstallmentResponse;
import com.stockflow.payment.internal.controller.dto.InstallmentTransferResponse;
import com.stockflow.payment.internal.controller.dto.OrderInstallmentsResponse;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.domain.PaymentReceiptStatus;
import com.stockflow.payment.internal.service.InstallmentService;
import com.stockflow.payment.internal.service.RefundService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The installments of signed contracts (4B-6, kltn-docs 15 §2, §4.1-§4.3, §5.1, §5.2): the accountant's list of what is
 * due and owed, Sales' view of an order's installments and the transfer details to send the customer, and the
 * customer's own installments and how to pay each.
 *
 * <p>What the customer owes after delivery (15 §4.3 step 8, "công nợ phải thu") is
 * {@code ?milestone=AFTER_DELIVERY&reached=true}, next to the money ledger's {@code /receivables} until 4B-10. The
 * receivables screen's "due and still owed", every milestone and the fee items with it, is {@code ?owing=true}.</p>
 */
@RestController
@RequestMapping("/api/v1/installments")
@Tag(name = "Installments")
@PermissionResource(code = PaymentResources.INSTALLMENTS, group = "Payment", label = "Installments",
        route = "/payment/installments", apiPath = "/api/v1/installments",
        actions = {Action.VIEW_PAGE, Action.READ})
class InstallmentController {

    /**
     * The customer's own installments stay by due date, the earliest first (owner decision SORT-KH-0303, an exception to
     * the newest-change-first default of every other list): what a customer reads there is what to pay next.
     */
    private static final String MY_INSTALLMENTS_SORT = "dueDate,asc";

    private final InstallmentService installments;
    private final CustomerService customers;
    private final CustomerSearch customerSearch;
    /** Role screens Q-9: whose customers "responsibleToMe" keeps, worked out per request (never cached). */
    private final SalesReach reach;
    /** HOP-DONG-API-2 §C6 BS3: when the tied batches were delivered, asked once per answer (the order module's). */
    private final BatchDeliveries batchDeliveries;
    private final RefundService refunds;
    private final com.stockflow.payment.internal.service.HandoverGrantService handoverGrants;

    InstallmentController(InstallmentService installments, CustomerService customers, CustomerSearch customerSearch,
                          SalesReach reach, BatchDeliveries batchDeliveries,
                          RefundService refunds,
                          com.stockflow.payment.internal.service.HandoverGrantService handoverGrants) {
        this.handoverGrants = handoverGrants;
        this.installments = installments;
        this.customers = customers;
        this.customerSearch = customerSearch;
        this.reach = reach;
        this.batchDeliveries = batchDeliveries;
        this.refunds = refunds;
    }

    @GetMapping
    @Operation(summary = "Installments, the one changed last first (sort=dueDate,asc for the earliest due first); filter by customer (its id, or search: a part of its name "
            + "or tax code, case and accents aside - or of the contract number or the order number), the amount still "
            + "owed (outstanding), order, status, milestone, due day, whether their milestone came, "
            + "whether they are overdue (the aged-receivables reading: overdue is a flag worked out from the due day, "
            + "not a status: status=OVERDUE is refused with 400 INSTALLMENT_OVERDUE_IS_A_FLAG) and whether they are "
            + "owing: owing=true keeps what is due and still owed - the milestone came and it is DUE or PARTIALLY_PAID, "
            + "fee items and overdue ones included; owing=false or absent filters nothing; with milestone=AFTER_DELIVERY "
            + "too (delivered, not collected) those tied to a batch closed with nothing delivered are left out; "
            + "responsibleToMe=true keeps the customers the caller owns or covers today (none for a caller who owns or "
            + "covers none)")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<InstallmentResponse>> list(
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = "A part of the customer's name or tax code (case and accents aside), or of the "
                    + "contract number or the order number (case aside); 400 VALIDATION_FAILED when it matches more "
                    + "than 1,000 customers")
            @RequestParam(required = false) String search,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) InstallmentStatus status,
            @RequestParam(required = false) InstallmentMilestone milestone,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueBefore,
            @RequestParam(required = false) Boolean reached,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) Boolean owing,
            @Parameter(description = "Keeps the installments still owing exactly this amount - the outstanding the "
                    + "rows show: amount less paid and reduced, 0 once cancelled. For the bank transfer page's "
                    + "installments that could match a transfer; combine with owing=true for those due")
            @RequestParam(required = false) BigDecimal outstanding,
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        // Customers hold payment-installments:READ for /me; this list is every customer's.
        ScopeGuards.requireBackOffice(user);
        LocalDate today = installments.today();
        // Role screens Q-9, QUYET-DINH B4: "mine" is whom the caller answers for today, worked out per request.
        var found = installments.installments(customerId, CustomerSearchTerms.idsMatching(customerSearch, search),
                search, orderId, status, milestone, dueBefore, reached, overdue, owing, outstanding,
                responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null,
                deliveredNotCollected(milestone, owing) ? batchDeliveries::closedUndelivered : null, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort);
        // One query for the names of the whole page - not one per row.
        var labels = customers.labels(found.items().stream().map(i -> i.customerId()).toList());
        // And one for when their batches were delivered (BS3).
        var delivered = deliveredOf(found.items());
        // And one for the live handover grants of their batches.
        var granted = grantedOf(found.items());
        return ApiResponse.ok(found.map(i -> PaymentWebMapper.toResponse(i, null, today, labels, delivered)
                .withHandoverGrant(granted)));
    }

    @GetMapping("/me")
    @Operation(summary = "The signed-in customer's installments, the earliest due first")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<PageResponse<InstallmentResponse>> mine(
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) InstallmentStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        LocalDate today = installments.today();
        var found = installments.installments(customerOf(user), orderId, status, null, null, null, null,
                page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, MY_INSTALLMENTS_SORT);
        var delivered = deliveredOf(found.items());
        var received = installments.receivedUnderReview(found.items().stream().map(i -> i.id()).toList());
        return ApiResponse.ok(found.map(i -> PaymentWebMapper.toResponse(i, null, today, null, delivered)
                .withReceivedUnderReview(received.getOrDefault(i.id(), BigDecimal.ZERO))));
    }

    @GetMapping("/me/orders/{orderId}")
    @Operation(summary = "The installments of one of the signed-in customer's orders, and where they stand")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<OrderInstallmentsResponse> myOrder(@PathVariable UUID orderId,
                                                          @AuthenticatedUser CurrentUser user) {
        var order = installments.ofOrder(orderId, customerOf(user));
        return ApiResponse.ok(PaymentWebMapper.toResponse(order, installments.today(), null,
                deliveredOf(order.installments()), null).withReceivedUnderReview(installments.receivedUnderReview(
                        order.installments().stream().map(i -> i.id()).toList())));
    }

    @GetMapping("/me/{installmentId}")
    @Operation(summary = "One of the signed-in customer's installments, with the receipts that paid it")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<InstallmentResponse> myOne(@PathVariable UUID installmentId,
                                                  @AuthenticatedUser CurrentUser user) {
        var detail = installments.detail(installmentId, customerOf(user));
        // A voided receipt is the accountant's correction, not the customer's payment.
        List<InstallmentBook.ReceiptOfInstallment> live = detail.receipts().stream()
                .filter(r -> r.status() == PaymentReceiptStatus.RECORDED).toList();
        return ApiResponse.ok(PaymentWebMapper.toResponse(detail.installment(), live, installments.today(), null,
                deliveredOf(List.of(detail.installment()))).withReceivedUnderReview(installments.receivedUnderReview(
                        List.of(installmentId)).getOrDefault(installmentId, BigDecimal.ZERO)));
    }

    @GetMapping("/me/{installmentId}/transfer-instructions")
    @Operation(summary = "How the signed-in customer pays one of their installments by bank transfer")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<InstallmentTransferResponse> myTransferInstructions(@PathVariable UUID installmentId,
                                                                           @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(PaymentWebMapper.toResponse(
                installments.transferInstructions(installmentId, customerOf(user))));
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "An order's installments and where they stand (15 §5.2)")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<OrderInstallmentsResponse> ofOrder(@PathVariable UUID orderId,
                                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var order = installments.ofOrder(orderId, null);
        var labels = customers.labels(order.installments().stream().map(i -> i.customerId()).toList());
        return ApiResponse.ok(PaymentWebMapper.toResponse(order, installments.today(), labels,
                deliveredOf(order.installments()), refunds.feeBorneByCompany(orderId))
                .withHandoverGrants(grantedOf(order.installments())));
    }

    @GetMapping("/{installmentId}")
    @Operation(summary = "One installment, with the receipts that paid it, voided ones included")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<InstallmentResponse> one(@PathVariable UUID installmentId,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var detail = installments.detail(installmentId, null);
        var labels = customers.labels(java.util.List.of(detail.installment().customerId()));
        return ApiResponse.ok(PaymentWebMapper.toResponse(detail.installment(), detail.receipts(),
                installments.today(), labels, deliveredOf(List.of(detail.installment())))
                .withHandoverGrant(grantedOf(List.of(detail.installment()))));
    }

    /** 15 §2, 16: the transfer details Sales sends the customer for one installment. */
    @GetMapping("/{installmentId}/transfer-instructions")
    @Operation(summary = "How the customer pays one installment by bank transfer")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<InstallmentTransferResponse> transferInstructions(@PathVariable UUID installmentId,
                                                                         @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(PaymentWebMapper.toResponse(installments.transferInstructions(installmentId, null)));
    }

    /**
     * The live handover grants of the batches {@code shown} are tied to, batch id to grant id: one call for the whole
     * answer; none when no installment of it is tied to a batch.
     */
    private java.util.Map<UUID, UUID> grantedOf(java.util.Collection<Installment> shown) {
        java.util.Set<UUID> batches = shown.stream().map(Installment::deliveryBatchId)
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        return batches.isEmpty() ? java.util.Map.of() : handoverGrants.liveGrantsOfBatches(batches);
    }

    /**
     * When the batches {@code shown} are tied to were delivered in full, and whether they were closed (HOP-DONG-API-2
     * §C6 BS3): one call for the whole answer, never one per row; none when no installment of it is tied to a batch.
     */
    private java.util.Map<UUID, BatchDeliveries.BatchDelivery> deliveredOf(java.util.Collection<Installment> shown) {
        java.util.Set<UUID> batches = shown.stream().map(Installment::deliveryBatchId)
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        return batches.isEmpty() ? java.util.Map.of() : batchDeliveries.of(batches);
    }

    /** The accountant's "delivered, not collected" (HOP-DONG-API-2 §C6): {@code milestone=AFTER_DELIVERY&owing=true}. */
    private static boolean deliveredNotCollected(InstallmentMilestone milestone, Boolean owing) {
        return milestone == InstallmentMilestone.AFTER_DELIVERY && Boolean.TRUE.equals(owing);
    }

    private UUID customerOf(CurrentUser user) {
        return customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND))
                .customerId();
    }
}
