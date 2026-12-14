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
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.internal.controller.dto.CustomerPayableResponses;
import com.stockflow.payment.internal.domain.CustomerCredit;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import com.stockflow.payment.internal.service.CustomerPayableService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * P8 (kltn-docs 15 §4.5 steps 15-16b, §5.2, §5.6, BR-36, BR-39; TT-1, TT-11, TT-15): the sums the system owes a customer
 * on an order and their choice - refund, or keep as a credit - and the credits they kept. No permission of its own:
 * reading is the refunds' ({@code payment-refunds:READ}); Sales record a choice and a change of mind as they carry out
 * a shortfall card ({@code sales-order-holds:UPDATE}); the customer chooses on the portal as on the card
 * ({@code sales-orders:UPDATE}, OWN).
 */
@RestController
@Tag(name = "Customer payables and credits")
class CustomerPayableController {

    private final CustomerPayableService payables;
    private final CustomerService customers;
    private final IdentityService identities;

    CustomerPayableController(CustomerPayableService payables, CustomerService customers, IdentityService identities) {
        this.payables = payables;
        this.customers = customers;
        this.identities = identities;
    }

    // ---- an order's payables ----------------------------------------------------------------------------------------

    @GetMapping("/api/v1/orders/{orderId}/payables")
    @Operation(summary = "What the order owes its customer: phải hoàn, đã hoàn, đã chuyển thành khoản trừ, còn phải "
            + "hoàn, and each sum with the customer's choice")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<CustomerPayableResponses.OrderPayables> ofOrder(@PathVariable UUID orderId,
                                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(payables.payables(orderId, null), true));
    }

    @GetMapping("/api/v1/orders/me/{orderId}/payables")
    @Operation(summary = "What one of the signed-in customer's orders owes them, and their choices")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<CustomerPayableResponses.OrderPayables> mine(@PathVariable UUID orderId,
                                                                    @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(view(payables.payables(orderId, customerOf(user)), false));
    }

    @PostMapping("/api/v1/orders/{orderId}/payables/{payableId}/choice")
    @Operation(summary = "Record the customer's choice for a sum owed to them: REFUND or keep as a CREDIT",
            description = "TT-11: Sales record it; none chosen is a refund. CREDIT keeps what of the order is still to "
                    + "refund, at most the sum (TT-19), as a credit OPEN for the customer's other orders. 404 "
                    + "CUSTOMER_PAYABLE_NOT_FOUND; 409 OPTIMISTIC_LOCK, CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED "
                    + "(details.reason ALREADY_CREDIT | CANCELLED | NOTHING_TO_REFUND)")
    @RequiresPermission(resource = PaymentResources.SALES_ORDER_HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<CustomerPayableResponses.OrderPayables> choose(
            @PathVariable UUID orderId, @PathVariable UUID payableId,
            @Valid @RequestBody CustomerPayableResponses.ChoiceRequest request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(payables.choose(orderId, payableId, choiceOf(request.choice()), request.version(),
                request.note(), user.userId(), null), true));
    }

    @PostMapping("/api/v1/orders/me/{orderId}/payables/{payableId}/choice")
    @Operation(summary = "The signed-in customer chooses: refund the sum, or keep it as a credit")
    @RequiresPermission(resource = PaymentResources.SALES_ORDERS, action = Action.UPDATE, scope = DataScope.OWN)
    public ApiResponse<CustomerPayableResponses.OrderPayables> chooseMine(
            @PathVariable UUID orderId, @PathVariable UUID payableId,
            @Valid @RequestBody CustomerPayableResponses.ChoiceRequest request, @AuthenticatedUser CurrentUser user) {
        UUID customer = customerOf(user);
        return ApiResponse.ok(view(payables.choose(orderId, payableId, choiceOf(request.choice()), request.version(),
                request.note(), user.userId(), customer), false));
    }

    // ---- credits ----------------------------------------------------------------------------------------------------

    @GetMapping("/api/v1/customer-credits")
    @Operation(summary = "Customer credits, changed last first; filter by customer, status and source order")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<CustomerPayableResponses.Credit>> credits(
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) CustomerCredit.Status status,
            @RequestParam(required = false) UUID sourceOrderId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PageResponse<CustomerCredit> found = payables.credits(customerId, status, sourceOrderId, null, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        Map<UUID, CustomerLabel> labels = labelsOf(found.items().stream().map(CustomerCredit::customerId).toList());
        Map<UUID, String> names = namesOf(found.items().stream()
                .flatMap(c -> Stream.of(c.createdBy(), c.refundedBy())).toList());
        Map<UUID, CustomerPayable> sources = payables.payablesById(found.items().stream()
                .map(CustomerCredit::payableId).toList());
        return ApiResponse.ok(found.map(c -> credit(c, kindOf(sources, c), null, labels, names)));
    }

    @GetMapping("/api/v1/customer-credits/summary")
    @Operation(summary = "What is left of a customer's credits (khoản trừ còn lại)")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<CustomerPayableResponses.Totals> summary(@RequestParam UUID customerId,
                                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(totals(payables.summary(customerId)));
    }

    @GetMapping("/api/v1/customer-credits/{creditId}")
    @Operation(summary = "A customer credit and the offset receipts that used it")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<CustomerPayableResponses.Credit> credit(@PathVariable UUID creditId,
                                                               @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(detail(payables.credit(creditId, null), true));
    }

    @PostMapping("/api/v1/customer-credits/{creditId}/refund-conversion")
    @Operation(summary = "The customer changed their mind: what is left of the credit becomes refundable again",
            description = "15 §4.5 step 16b, TT-11: Sales record it. The credit is REFUNDED; its source order's "
                    + "\"còn phải hoàn\" grows by what was left. 404 CUSTOMER_CREDIT_NOT_FOUND; 409 "
                    + "CUSTOMER_CREDIT_NOT_OPEN, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = PaymentResources.SALES_ORDER_HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<CustomerPayableResponses.Credit> refundConversion(
            @PathVariable UUID creditId, @Valid @RequestBody CustomerPayableResponses.RefundConversionRequest request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(detail(payables.turnIntoRefund(creditId, request.reason(), request.version(),
                user.userId()), true));
    }

    @GetMapping("/api/v1/customer-credits/me")
    @Operation(summary = "The signed-in customer's credits")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<PageResponse<CustomerPayableResponses.Credit>> myCredits(
            @RequestParam(required = false) CustomerCredit.Status status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        UUID customer = customerOf(user);
        PageResponse<CustomerCredit> found = payables.credits(null, status, null, customer, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        Map<UUID, CustomerPayable> sources = payables.payablesById(found.items().stream()
                .map(CustomerCredit::payableId).toList());
        return ApiResponse.ok(found.map(c -> credit(c, kindOf(sources, c), null, Map.of(), Map.of())));
    }

    @GetMapping("/api/v1/customer-credits/me/summary")
    @Operation(summary = "What is left of the signed-in customer's credits")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<CustomerPayableResponses.Totals> mySummary(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(totals(payables.summary(customerOf(user))));
    }

    @GetMapping("/api/v1/customer-credits/me/{creditId}")
    @Operation(summary = "One of the signed-in customer's credits and its uses")
    @RequiresPermission(resource = PaymentResources.REFUNDS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<CustomerPayableResponses.Credit> myCredit(@PathVariable UUID creditId,
                                                                 @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(detail(payables.credit(creditId, customerOf(user)), false));
    }

    // ---- mapping ----------------------------------------------------------------------------------------------------

    private UUID customerOf(CurrentUser user) {
        return customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND))
                .customerId();
    }

    private static CustomerPayable.Choice choiceOf(String choice) {
        try {
            return CustomerPayable.Choice.valueOf(choice.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException wrong) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "choice is REFUND or CREDIT",
                    List.of(new com.stockflow.common.api.FieldError("choice", "choice is REFUND or CREDIT",
                            "Pattern")));
        }
    }

    private CustomerPayableResponses.OrderPayables view(CustomerPayableService.OrderPayables owed, boolean staff) {
        Map<UUID, String> names = staff ? namesOf(owed.payables().stream().map(CustomerPayable::chosenBy).toList())
                : Map.of();
        CustomerMoneyBook.RefundFigures f = owed.figures();
        return new CustomerPayableResponses.OrderPayables(owed.orderId(), owed.orderNumber(), owed.currency(),
                f.payable(), f.refunded(), f.credited(), f.remaining(),
                owed.payables().stream().map(p -> payable(owed, p, names)).toList(),
                owed.credits().stream().map(CustomerPayableController::summaryOf).toList());
    }

    static CustomerPayableResponses.Payable payable(CustomerPayableService.OrderPayables owed, CustomerPayable p,
                                                    Map<UUID, String> names) {
        CustomerCredit credit = owed.creditOf(p);
        return new CustomerPayableResponses.Payable(p.id(), p.orderId(), p.orderNumber(), p.sourceKind().name(),
                owed.sourceLabel(p), p.sourceId(), p.failureCaseId(), p.amount(),
                p.choice() == null ? null : p.choice().name(),
                p.choiceSource() == null ? null : p.choiceSource().name(), p.chosenAt(),
                p.chosenBy() == null ? null : names.get(p.chosenBy()), p.creditId(),
                credit == null ? null : credit.code(), credit == null ? null : credit.amount(), !p.inForce(),
                p.createdAt(), owed.canChooseCredit(p), p.version());
    }

    static CustomerPayableResponses.CreditSummary summaryOf(CustomerCredit c) {
        return new CustomerPayableResponses.CreditSummary(c.id(), c.code(), c.amount(), c.usedAmount(),
                c.refundedAmount(), c.remaining(), c.status().name(), c.createdAt(), c.version());
    }

    private CustomerPayableResponses.Credit detail(CustomerPayableService.CreditDetail detail, boolean staff) {
        CustomerCredit c = detail.credit();
        Map<UUID, CustomerLabel> labels = staff ? labelsOf(List.of(c.customerId())) : Map.of();
        Map<UUID, String> names = staff ? namesOf(Stream.of(c.createdBy(), c.refundedBy()).toList()) : Map.of();
        List<CustomerPayableResponses.Use> uses = detail.uses().stream()
                .map(u -> new CustomerPayableResponses.Use(u.receiptId(), u.receiptStatus(), u.installmentId(),
                        u.orderId(), u.orderNumber(), u.contractNumber(), u.installmentSeq(), u.installmentName(),
                        u.amount(), u.recordedAt(), u.voidedAt())).toList();
        return credit(c, detail.sourceLabel(), uses, labels, names);
    }

    private static CustomerPayableResponses.Credit credit(CustomerCredit c, String sourceLabel,
                                                          List<CustomerPayableResponses.Use> uses,
                                                          Map<UUID, CustomerLabel> labels, Map<UUID, String> names) {
        CustomerLabel label = labels.get(c.customerId());
        return new CustomerPayableResponses.Credit(c.id(), c.code(), c.customerId(),
                label == null ? null : label.name(), label == null ? null : label.code(), c.sourceOrderId(),
                c.sourceOrderNumber(), sourceKindOf(c, sourceLabel), sourceLabel, c.payableId(), c.currency(),
                c.amount(), c.usedAmount(), c.refundedAmount(), c.remaining(), c.status().name(), c.createdAt(),
                c.createdBy() == null ? null : names.get(c.createdBy()), c.refundedAt(),
                c.refundedBy() == null ? null : names.get(c.refundedBy()), uses, c.version());
    }

    /** The payable's kind, as its label says it; SETTLEMENT for a settlement's kind or when not read. */
    private static String sourceKindOf(CustomerCredit c, String label) {
        return "REDUCTION".equals(label) || "FAILURE_TERMINATION".equals(label) || "FEE_CANCELLED".equals(label)
                ? label : "SETTLEMENT";
    }

    /** In a list, the kind of the credit's payable stands for its label (the settlement's kind is not read there). */
    private static String kindOf(Map<UUID, CustomerPayable> sources, CustomerCredit c) {
        CustomerPayable source = sources.get(c.payableId());
        return source == null ? null : source.sourceKind().name();
    }

    private static CustomerPayableResponses.Totals totals(CustomerMoneyBook.CreditSummary s) {
        return new CustomerPayableResponses.Totals(s.customerId(), "VND", s.openCount(), s.remaining());
    }

    private Map<UUID, CustomerLabel> labelsOf(Collection<UUID> ids) {
        List<UUID> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        return distinct.isEmpty() ? Map.of() : customers.labels(distinct);
    }

    private Map<UUID, String> namesOf(Collection<UUID> ids) {
        List<UUID> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        return distinct.isEmpty() ? Map.of() : identities.displayNames(distinct);
    }
}
