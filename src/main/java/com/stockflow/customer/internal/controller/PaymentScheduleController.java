package com.stockflow.customer.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.DefaultPaymentSchedule;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.customer.internal.controller.dto.ApprovePaymentScheduleRequest;
import com.stockflow.customer.internal.controller.dto.PaymentScheduleQueueRow;
import com.stockflow.customer.internal.controller.dto.PaymentScheduleResponse;
import com.stockflow.customer.internal.controller.dto.SavePaymentScheduleRequest;
import com.stockflow.customer.internal.service.PaymentSchedules;
import com.stockflow.identity.api.IdentityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * A customer's default payment schedule (4B-1; kltn-docs 18 §3, §4 steps 2 and 5, BR-03; 14 §4.3 step 12; 15 BR-12).
 * Sales propose it ({@code customer-payment-schedules:UPDATE}), for the customers they act for only (BR-S12 strict
 * mode); an installment after delivery needs the customer's approved credit, and accounting's approval
 * ({@code :APPROVE}) - given by saving it themselves or by approving what Sales proposed, from the queue of schedules
 * awaiting it. The Sales Manager reads it but no longer sets it (KE-HOACH §0 Q4, V20270130000100): Sales propose,
 * accounting decides. Back office only: the schedule is the business's terms, not the customer's page. Handlers are
 * public so the permission proxy advises them.
 */
@RestController
@RequestMapping("/api/v1/customers")
@Tag(name = "Customers")
@PermissionResource(code = CustomerResources.PAYMENT_SCHEDULES, group = "Customer", label = "Default payment schedule",
        route = "/customers", apiPath = "/api/v1/customers/{customerId}/payment-schedule",
        actions = {Action.READ, Action.UPDATE, Action.APPROVE})
class PaymentScheduleController {

    /** The queue's page size limit (role screens §C: 100 unless stated). */
    static final int MAX_QUEUE_PAGE = 100;

    private final PaymentSchedules schedules;
    private final SalesReach reach;
    private final IdentityService identity;

    PaymentScheduleController(PaymentSchedules schedules, SalesReach reach, IdentityService identity) {
        this.schedules = schedules;
        this.reach = reach;
        this.identity = identity;
    }

    @GetMapping("/{customerId}/payment-schedule")
    @Operation(summary = "The customer's default payment schedule: installments, shares, milestones, days, approval, "
            + "whether it pays after delivery and whether that awaits accounting")
    @RequiresPermission(resource = CustomerResources.PAYMENT_SCHEDULES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PaymentScheduleResponse> get(@PathVariable UUID customerId,
                                                    @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(schedules.defaultPaymentSchedule(customerId)));
    }

    @PutMapping("/{customerId}/payment-schedule")
    @Operation(summary = "Replace the customer's default payment schedule; the shares add up to 100. An installment "
            + "after delivery needs the customer's approved credit (409 PAYMENT_SCHEDULE_NEEDS_CREDIT); saved by "
            + "accounting it is approved, saved by anyone else it awaits accounting (awaitingApproval). Without the "
            + "approval permission only for a customer the caller acts for (409 CUSTOMER_OWNED_BY_OTHER_SALES)")
    @RequiresPermission(resource = CustomerResources.PAYMENT_SCHEDULES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<PaymentScheduleResponse> save(@PathVariable UUID customerId,
                                                     @Valid @RequestBody SavePaymentScheduleRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(schedules.save(new PaymentSchedules.Save(customerId,
                request.installments().stream().map(l -> new PaymentSchedules.Line(l.name(), l.percent(),
                        l.milestone(), l.dueDays())).toList(), request.note(), user.userId(),
                user.can(CustomerResources.PAYMENT_SCHEDULES, Action.APPROVE), request.expectedVersion()))));
    }

    @PostMapping("/{customerId}/payment-schedule/approval")
    @Operation(summary = "Accounting approves the installments after delivery of the schedule as read (15 BR-12); "
            + "approving it again changes nothing")
    @RequiresPermission(resource = CustomerResources.PAYMENT_SCHEDULES, action = Action.APPROVE, scope = DataScope.ALL)
    public ApiResponse<PaymentScheduleResponse> approve(@PathVariable UUID customerId,
                                                        @Valid @RequestBody ApprovePaymentScheduleRequest request,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(schedules.approve(customerId, request.expectedVersion(), user.userId())));
    }

    /**
     * Accounting's queue (role screens S-3): every schedule when {@code awaitingApproval} is left out, the row changed last
     * first (SORT-COL-0303); {@code awaitingApproval=true} lists only those awaiting approval, {@code false} the
     * configured schedules that wait for nothing. {@code responsibleToMe} keeps the customers the caller answers for today (owned or covered, read per
     * request); for a caller who answers for nobody that is an empty page.
     */
    @GetMapping("/payment-schedules")
    @Operation(summary = "Default payment schedules, all of them or - awaitingApproval=true - those awaiting "
            + "accounting's approval, or - awaitingApproval=false - the other configured ones; the one changed last first")
    @RequiresPermission(resource = CustomerResources.PAYMENT_SCHEDULES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<PaymentScheduleQueueRow>> queue(
            @AuthenticatedUser CurrentUser user,
            @RequestParam(required = false) Boolean awaitingApproval,
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        ScopeGuards.requireBackOffice(user);
        if (size > MAX_QUEUE_PAGE) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER,
                    "Page size must not exceed %d, got %d".formatted(MAX_QUEUE_PAGE, size));
        }
        Set<UUID> only = responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null;
        PageResponse<PaymentSchedules.QueueEntry> found = schedules.queue(awaitingApproval, only, page, size);
        Set<UUID> people = new HashSet<>();
        found.items().forEach(entry -> Stream.of(entry.salesOwnerId(), entry.schedule().setBy(),
                entry.schedule().approvedBy()).filter(Objects::nonNull).forEach(people::add));
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return ApiResponse.ok(found.map(entry -> new PaymentScheduleQueueRow(entry.customerId(), entry.customerCode(),
                entry.customerName(), entry.salesOwnerId(),
                entry.salesOwnerId() == null ? null : names.get(entry.salesOwnerId()),
                PaymentScheduleResponse.of(entry.schedule(), names))));
    }

    /** The schedule with the names of who set and who approved it, in one call. */
    private PaymentScheduleResponse response(DefaultPaymentSchedule schedule) {
        Set<UUID> people = new HashSet<>();
        Stream.of(schedule.setBy(), schedule.approvedBy()).filter(Objects::nonNull).forEach(people::add);
        return PaymentScheduleResponse.of(schedule, people.isEmpty() ? Map.of() : identity.displayNames(people));
    }
}
