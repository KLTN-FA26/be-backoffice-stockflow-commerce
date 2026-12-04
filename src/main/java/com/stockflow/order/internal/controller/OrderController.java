package com.stockflow.order.internal.controller;

import com.stockflow.order.api.ListOrdersQuery;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.controller.dto.OrderStatusChangeResponse;
import com.stockflow.order.internal.controller.dto.CloseRemainderRequest;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationOutcome;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.internal.controller.dto.AdminCancelOrderRequest;
import com.stockflow.order.internal.controller.dto.CancelOrderRequest;
import com.stockflow.order.internal.controller.dto.CancellationResultResponse;
import com.stockflow.order.internal.controller.dto.CustomerOrderCardResponse;
import com.stockflow.order.internal.controller.dto.CustomerOrderDetailResponse;
import com.stockflow.order.internal.controller.dto.OrderResponse;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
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
import com.stockflow.order.internal.service.CustomerOrders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * HTTP entry point for orders. Thin: request in, command out, response back.
 *
 * <p><b>No order is placed here.</b> The customer does not order on the portal, and "order again" opens a chat with
 * Sales (kltn-docs 14 BR-01, BR-02; 13 BR-08): an order is drawn up by Sales from an accepted quote
 * ({@code POST /api/v1/quotes/{id}/conversion}). Checkout and the reorder of a quoted order went with team plan 5-2.</p>
 *
 * <p><b>Handler methods are public.</b> {@code @RequiresPermission} and {@code @Auditable} are
 * applied by Spring AOP proxies, which advise a package-private method only when the generated
 * proxy happens to land in the same package and classloader. When that does not hold the advice is
 * skipped silently - and a skipped {@code @RequiresPermission} is an endpoint with no authorisation
 * at all. Public is the only form where the guard is guaranteed to run.</p>
 */
@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "Orders", description = "Order lookup, history and cancellation")
@PermissionResource(
        code = OrderResources.ORDERS,
        group = "Sales",
        label = "Orders",
        route = "/sales/orders",
        apiPath = "/api/v1/orders",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE, Action.EXPORT})
class OrderController {

    /**
     * The payment module's installments resource. Its permission decides whether a reader of the order list also reads
     * what each order paid and owes (audit bo-17): the warehouse manager and the production coordinator read orders but
     * not installments, and the list must not hand them what {@code GET /api/v1/installments/orders/{orderId}} refuses.
     */
    static final String PAYMENT_INSTALLMENTS = "payment-installments";

    private final OrderService orderService;
    private final CustomerService customerService;
    private final CustomerOrders customerOrders;
    private final com.stockflow.identity.api.IdentityService identities;

    private final com.stockflow.order.internal.service.PartialShipments partialShipments;
    private final com.stockflow.order.internal.service.ShippingAddressChanges addressChanges;
    private final com.stockflow.order.internal.service.OrderWarehouseVisibility warehouseVisibility;
    private final com.stockflow.order.internal.service.OrderSources sources;
    private final com.stockflow.order.internal.service.OrderSettlementService settlements;
    private final com.stockflow.warehouse.api.WarehouseService warehouses;
    private final com.stockflow.payment.api.PaymentService payments;
    /** 17 BR-32: staff cancellations and closures, recorded as done on the owner's behalf; the "làm hộ" history. */
    private final com.stockflow.order.internal.service.OrderOperations operations;
    private final com.stockflow.order.internal.service.ShippingWarehouseService shippingWarehouses;
    private final com.stockflow.order.internal.service.OrderReleases releases;
    /** Flow audit L4: whose customers "responsibleToMe" keeps, worked out per request (never cached). */
    private final com.stockflow.customer.api.SalesReach reach;

    OrderController(OrderService orderService, CustomerService customerService,
                    CustomerOrders customerOrders,
                    com.stockflow.identity.api.IdentityService identities,
                    com.stockflow.order.internal.service.PartialShipments partialShipments,
                    com.stockflow.order.internal.service.ShippingAddressChanges addressChanges,
                    com.stockflow.order.internal.service.OrderWarehouseVisibility warehouseVisibility,
                    com.stockflow.order.internal.service.OrderSources sources,
                    com.stockflow.order.internal.service.OrderSettlementService settlements,
                    com.stockflow.warehouse.api.WarehouseService warehouses,
                    com.stockflow.payment.api.PaymentService payments,
                    com.stockflow.order.internal.service.OrderOperations operations,
                    com.stockflow.order.internal.service.ShippingWarehouseService shippingWarehouses,
                    com.stockflow.order.internal.service.OrderReleases releases,
                    com.stockflow.customer.api.SalesReach reach) {
        this.reach = reach;
        this.shippingWarehouses = shippingWarehouses;
        this.releases = releases;
        this.operations = operations;
        this.payments = payments;
        this.warehouses = warehouses;
        this.sources = sources;
        this.settlements = settlements;
        this.addressChanges = addressChanges;
        this.warehouseVisibility = warehouseVisibility;
        this.partialShipments = partialShipments;
        this.identities = identities;
        this.orderService = orderService;
        this.customerService = customerService;
        this.customerOrders = customerOrders;
    }

    @GetMapping("/{orderId}")
    @Operation(summary = "Look up one order")
    @RequiresPermission(resource = OrderResources.ORDERS,
            action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<OrderResponse> findOne(@PathVariable UUID orderId,
                                              @AuthenticatedUser CurrentUser user) {
        UUID ownCustomerId = ownCustomerIdOrNull(user);
        return orderService.findById(orderId)
                // A customer sees only their own orders. The order carries the shipping address and
                // phone of whoever placed it, so answering 200 to anyone would leak both.
                .filter(order -> ownCustomerId == null || ownCustomerId.equals(order.customerId()))
                // 17 §5.2: a DRAFT order is Sales' work, not yet the customer's to see.
                .filter(order -> ownCustomerId == null || order.status() != OrderStatus.DRAFT)
                // A warehouse manager reads the orders of their warehouses only (5-7 review M1); 404 like any other.
                .filter(order -> ownCustomerId != null || warehouseVisibility.visible(orderId, user))
                .map(order -> ownCustomerId == null
                        // Staff read the customer's name on the order; a customer reads their own order as before.
                        ? forReader(withSupplements(withNextSteps(withWarehouse(withSettlement(
                                OrderWebMapper.toResponse(order, true, OrderWebMapper.labelOf(customerService.labels(
                                        java.util.List.of(order.customerId())), order.customerId()), extras(order))))),
                                false), user)
                        : withSupplements(OrderWebMapper.toResponse(order, false, null, extras(order)), true))
                .map(ApiResponse::ok)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.NOT_FOUND, "No order with id " + orderId));
    }

    /**
     * Cancel an order and release its stock.
     *
     * <p>POST rather than DELETE: cancelling is a state transition that keeps the row and its
     * history, not a deletion. A DELETE here would suggest the order disappears, which no
     * accounting system would accept.</p>
     *
     * <p>SCRUM-242/WBS 3.17.4: this is the customer-initiated path — {@code scope = OWN} means a
     * caller can only reach their own order, enforced by {@code OrderRepository.findByIdInScope}.
     * An admin or sales rep cancelling any order with a documented reason uses
     * {@link #adminCancel} instead, gated by a different action so the two cannot be confused at
     * the permission layer.</p>
     */
    @PostMapping("/{orderId}/cancellation")
    @Operation(summary = "Cancel your order; once released to production or the warehouse, ask for it to be "
            + "cancelled (202, decided by Sales)")
    @RequiresPermission(resource = OrderResources.ORDERS,
            action = Action.UPDATE, scope = DataScope.OWN)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "order", resourceId = "#orderId")
    public org.springframework.http.ResponseEntity<ApiResponse<CancellationResultResponse>> cancel(
            @PathVariable UUID orderId,
            @Valid @RequestBody(required = false) CancelOrderRequest request,
            @RequestParam(value = "reason", required = false) String reason,
            @AuthenticatedUser CurrentUser user) {
        UUID ownCustomerId = ownCustomerIdOrNull(user);
        if (ownCustomerId == null) {
            // Staff on the customer path: an immediate cancellation, as before reason codes.
            CancelOrderCommand command = request != null && request.reasonCode() != null
                    ? new CancelOrderCommand(request.reasonCode(), request.note(), null, user.userId())
                    : CancelOrderCommand.fromText(reason == null ? "CUSTOMER_REQUEST" : reason, user.userId());
            var order = operations.cancel(orderId, command);
            return org.springframework.http.ResponseEntity.ok(ApiResponse.ok(new CancellationResultResponse(
                    CancellationOutcome.Result.CANCELLED.name(), null, OrderWebMapper.toResponse(order))));
        }
        CancellationReasonCode code = request != null ? request.reasonCode() : null;
        String note = request != null ? request.note() : null;
        if (request == null && reason != null && !reason.isBlank()) {
            CancelOrderCommand legacy = CancelOrderCommand.fromText(reason, user.userId());
            code = legacy.reasonCode();
            note = legacy.note();
        }
        CancellationOutcome outcome = orderService.cancelOwn(orderId, ownCustomerId, code, note, user.userId());
        var body = ApiResponse.ok(new CancellationResultResponse(outcome.result().name(), outcome.requestId(),
                OrderWebMapper.toResponse(outcome.order(), false)));
        return outcome.result() == CancellationOutcome.Result.REQUESTED
                ? org.springframework.http.ResponseEntity.status(HttpStatus.ACCEPTED).body(body)
                : org.springframework.http.ResponseEntity.ok(body);
    }

    /**
     * Cancel any order as an admin or sales rep, with a documented reason.
     *
     * <p>SCRUM-242/WBS 3.17.4. Same underlying {@link OrderService#cancel}, but {@code scope =
     * ALL} and its own resource, {@code sales-order-cancellations:UPDATE}: kltn-docs 17 §2 has Sales
     * handle cancellations, while releasing an order ({@code sales-order-releases:UPDATE}) is the
     * warehouse manager's. A customer's role is never granted it, so this endpoint is
     * unreachable for them even though it accepts the same path shape as {@link #cancel}.</p>
     */
    @PostMapping("/{orderId}/admin-cancellation")
    @Operation(summary = "Cancel any order as an admin or sales rep, with a documented reason")
    @RequiresPermission(resource = OrderResources.ORDER_CANCELLATIONS,
            action = Action.UPDATE, scope = DataScope.ALL)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "order", resourceId = "#orderId")
    public ApiResponse<OrderResponse> adminCancel(@PathVariable UUID orderId,
                                                  @Valid @RequestBody AdminCancelOrderRequest request,
                                                  @AuthenticatedUser CurrentUser user) {
        CancelOrderCommand command;
        if (request.reasonCode() != null) {
            command = new CancelOrderCommand(request.reasonCode(), request.note(), request.retainedPercent(),
                    user.userId(), OrderWebMapper.toFee(request.agreedFee(), request.feeBearer(),
                    OrderWebMapper.keepsShare(request.retainedPercent())), request.feeBearer());
        } else if (request.reason() != null && !request.reason().isBlank()) {
            CancelOrderCommand legacy = CancelOrderCommand.fromText(request.reason(), user.userId());
            command = new CancelOrderCommand(legacy.reasonCode(), legacy.note(), request.retainedPercent(),
                    user.userId(), OrderWebMapper.toFee(request.agreedFee(), request.feeBearer(),
                    OrderWebMapper.keepsShare(request.retainedPercent())), request.feeBearer());
        } else {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "reasonCode is required");
        }
        return ApiResponse.ok(OrderWebMapper.toResponse(operations.cancel(orderId, command)));
    }

    /**
     * G3-2 (split shipments, G4-Q3): close what is left of a partly fulfilled order - the units not shipped will not
     * be delivered (kltn-docs 17 edge "short pick: phần còn lại huỷ + hoàn tiền phần thiếu"). Sales or the coordinator
     * decide it, as a cancellation: {@code sales-order-cancellations:UPDATE}. The money received above what the order
     * is now worth is asked back as PENDING refunds.
     */
    @PostMapping("/{orderId}/remainder-closure")
    @Operation(summary = "Close the rest of a partly fulfilled order: its unshipped units are not delivered; the "
            + "order shows its shipments and refunds what was paid for the rest. Cartons checked and labelled and not "
            + "handed over yet stay on the order and are delivered; the order stays PARTIALLY_FULFILLED until they are "
            + "handed over. 409 ORDER_INVALID_TRANSITION when nothing is left to close")
    @RequiresPermission(resource = OrderResources.ORDER_CANCELLATIONS,
            action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<OrderResponse> closeRemainder(@PathVariable UUID orderId,
                                                     @Valid @RequestBody CloseRemainderRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(OrderWebMapper.toResponse(operations.closeRemainder(orderId, request.reasonCode(),
                request.note(), OrderWebMapper.toFee(request.agreedFee(), request.feeBearer(), false),
                user.userId())));
    }

    /**
     * The back-office order list (SCRUM-443, FE 440). Staff only: a customer holds
     * {@code sales-orders:READ} too, for their own orders, and gets a 403 here rather than everyone's. A caller limited
     * to warehouses - the warehouse manager, since team plan 5-7 - lists only the orders shipping from or released to
     * their warehouses ({@code OrderWarehouseVisibility}), none when assigned none.
     * Parameters follow FE #12: {@code search}, {@code status} repeated, {@code sort=field,dir}.
     *
     * <p>Audit bo-17: each row carries what the order paid, still owes and owes past its due day, read for the whole
     * page in one batch from the payment module - the list would otherwise call the order's installments once per row.
     * Only for a caller who reads installments ({@link #PAYMENT_INSTALLMENTS}); null for anyone else, and for an order
     * with no installments yet.</p>
     */
    @GetMapping
    @Operation(summary = "List orders for the back office: search, status, customer, placed date, sort")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<OrderResponse>> list(
            @AuthenticatedUser CurrentUser user,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String search,
            @RequestParam(name = "status", required = false) List<String> statuses,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) LocalDate placedFrom,
            @RequestParam(required = false) LocalDate placedTo,
            @RequestParam(required = false) String sort,
            @Parameter(description = "D50: only orders whose cancellation or closure of the rest kept a fee borne by "
                    + "this side; COMPANY is the accountant's \"Phí do công ty chịu\" filter")
            @RequestParam(required = false) com.stockflow.order.api.CancellationFeeBearer feeBearer,
            @Parameter(description = "Flow audit L4: only the orders of the customers the caller owns or covers today "
                    + "(empty for a caller who owns or covers none)")
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @Parameter(description = "Flow audit L4: only orders confirmed by their contract whose shipping warehouse "
                    + "is not chosen yet - with responsibleToMe, the Sales home row \"Đơn đã xác nhận, cần chọn kho "
                    + "xuất\"; totalElements counts it")
            @RequestParam(defaultValue = "false") boolean awaitingShippingWarehouse) {
        // Customers hold sales-orders:READ for their own orders; this list is every customer's.
        ScopeGuards.requireBackOffice(user);
        var found = orderService.list(new ListOrdersQuery(page,
                        size == null ? Pages.DEFAULT_PAGE_SIZE : size, search, OrderStatusFilter.parse(statuses),
                        customerId,
                        placedFrom, placedTo, sort,
                        com.stockflow.order.internal.service.OrderWarehouseVisibility.limitOf(user), feeBearer,
                        // Role screens Q-5, QUYET-DINH B4: "mine" is whom the caller answers for today, per request.
                        responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null,
                        awaitingShippingWarehouse));
        // One query for the names of the whole page - not one per row.
        var labels = customerService.labels(found.items().stream().map(OrderSummary::customerId).toList());
        // And one for their warehouses.
        var sites = warehouses.findWarehouses(found.items().stream().map(OrderSummary::warehouseId)
                .filter(java.util.Objects::nonNull).distinct().toList());
        // And one for what they paid and owe, for a caller who may read it.
        var money = user.can(PAYMENT_INSTALLMENTS, Action.READ)
                ? payments.paymentAmounts(found.items().stream().map(OrderSummary::orderId).toList())
                : java.util.Map.<UUID, com.stockflow.payment.api.OrderPaymentAmounts>of();
        // D50: and for which of them the company bears a fee, for the badge.
        var companyFee = orderService.ordersWithFeeBorneByCompany(found.items().stream()
                .map(OrderSummary::orderId).toList());
        return ApiResponse.ok(found.map(order -> forReader(OrderWebMapper.withFeeBearerBadge(
                OrderWebMapper.withPayment(OrderWebMapper.withWarehouse(OrderWebMapper.toResponse(order,
                        OrderWebMapper.labelOf(labels, order.customerId())), sites), money), companyFee), user)));
    }

    /** The order as a back-office reader may read it: without its money unless they read installments (00 §2.1). */
    static OrderResponse forReader(OrderResponse response, CurrentUser user) {
        return user.can(PAYMENT_INSTALLMENTS, Action.READ) ? response : response.withoutMoney();
    }

    @GetMapping("/{orderId}/history")
    @Operation(summary = "Status history of one order, oldest first")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<List<OrderStatusChangeResponse>> history(@PathVariable UUID orderId,
                                                                @AuthenticatedUser CurrentUser user) {
        UUID ownCustomerId = ownCustomerIdOrNull(user);
        orderService.findById(orderId)
                .filter(order -> ownCustomerId == null || ownCustomerId.equals(order.customerId()))
                .filter(order -> ownCustomerId == null || order.status() != OrderStatus.DRAFT)
                .filter(order -> ownCustomerId != null || warehouseVisibility.visible(orderId, user))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        List<com.stockflow.order.api.OrderStatusChange> changes = orderService.history(orderId);
        if (ownCustomerId != null) {
            // A customer reads why their order was cancelled; a hold's note and who did what are the shop's (G3-2).
            // Its drafting is not theirs either (17 §5.2): the steps into DRAFT are left out.
            return ApiResponse.ok(changes.stream().filter(change -> change.to() != OrderStatus.DRAFT)
                    .map(change -> new OrderStatusChangeResponse(change.from(), change.to(),
                            change.to() == OrderStatus.CANCELLED ? change.reason() : null, change.occurredAt(),
                            null, null))
                    .toList());
        }
        // PACK-PARTIAL: Sales' decisions on shipping in parts are part of the order's history for staff - entries of
        // their own type (PARTIAL_SHIPMENT_DECISION), not status changes.
        List<com.stockflow.order.api.PartialShipmentDecision> decisions = partialShipments.decisions(orderId);
        // WF4-CLOSE-HIST-SCHEMA: so are the closures of the rest (REMAINDER_CLOSURE), whether or not one moved the status.
        List<com.stockflow.order.api.RemainderClosure> closures = orderService.remainderClosures(orderId);
        // WF-05 BE-52: and so are refund records voided while a claim was open, which moved no status (REFUND_VOIDED).
        List<com.stockflow.order.internal.service.OrderSettlementService.RefundVoid> voids =
                settlements.refundVoids(orderId);
        // WF04 G2: and so are Sales' changes of the delivery address (ADDRESS_CHANGE), before the first label.
        List<com.stockflow.order.internal.service.ShippingAddressChanges.Change> addresses =
                addressChanges.changes(orderId);
        // 17 BR-32: and so is the work someone did for the customer's owner (ON_BEHALF, "làm hộ").
        List<com.stockflow.order.internal.service.OrderOperations.OnBehalfEntry> onBehalf =
                operations.onBehalfHistory(orderId);
        // WF4-F2C: and so are the cartons the check station removed (CARTON_REMOVAL), held order or not.
        List<com.stockflow.order.internal.service.OrderOperations.CartonRemovalEntry> removals =
                operations.cartonRemovals(orderId);
        java.util.Map<UUID, String> names = identities.displayNames(java.util.stream.Stream.of(
                        removals.stream().map(com.stockflow.order.internal.service.OrderOperations.CartonRemovalEntry::removedBy),
                        changes.stream().map(com.stockflow.order.api.OrderStatusChange::actorId),
                        decisions.stream().map(com.stockflow.order.api.PartialShipmentDecision::decidedBy),
                        closures.stream().map(com.stockflow.order.api.RemainderClosure::closedBy),
                        addresses.stream().map(com.stockflow.order.internal.service.ShippingAddressChanges.Change::changedBy),
                        voids.stream().map(com.stockflow.order.internal.service.OrderSettlementService.RefundVoid::voidedBy),
                        onBehalf.stream().flatMap(entry -> java.util.stream.Stream.of(entry.actorId(),
                                entry.actingForUserId())))
                .flatMap(stream -> stream)
                .filter(java.util.Objects::nonNull).distinct().toList());
        // Listed first so that a closure and the status change it caused, stamped alike, read closure first.
        return ApiResponse.ok(java.util.stream.Stream.of(
                closures.stream().map(closure -> OrderStatusChangeResponse.remainderClosure(closure.reasonCode().name(),
                        closure.note(), closure.closedAt(), closure.closedBy(),
                        closure.closedBy() == null ? null : names.get(closure.closedBy()))),
                changes.stream()
                        .map(change -> new OrderStatusChangeResponse(change.from(), change.to(), change.reason(),
                                change.occurredAt(), change.actorId(),
                                change.actorId() == null ? null : names.get(change.actorId()))),
                decisions.stream().map(decision -> OrderStatusChangeResponse.partialShipmentDecision(
                        decision.allowed(), decision.note(), decision.decidedAt(), decision.decidedBy(),
                        decision.decidedBy() == null ? null : names.get(decision.decidedBy()))),
                addresses.stream().map(change -> OrderStatusChangeResponse.addressChange(
                        OrderWebMapper.toAddress(change.previous()), OrderWebMapper.toAddress(change.next()),
                        change.changedAt(), change.changedBy(), names.get(change.changedBy()))),
                voids.stream().map(voided -> OrderStatusChangeResponse.refundVoided(voided.reason(),
                        voided.voidedAt(), voided.voidedBy(),
                        voided.voidedBy() == null ? null : names.get(voided.voidedBy()))),
                removals.stream().map(removal -> OrderStatusChangeResponse.cartonRemoval(removal.lpn(),
                        removal.reason(), removal.note(), removal.continuesPartial(), removal.removedAt(),
                        removal.removedBy(), removal.removedBy() == null ? null : names.get(removal.removedBy()))),
                onBehalf.stream().map(entry -> OrderStatusChangeResponse.onBehalf(entry.action(), entry.actedAt(),
                        entry.actorId(), names.get(entry.actorId()), entry.actingForUserId(),
                        entry.actingForUserId() == null ? null : names.get(entry.actingForUserId()))))
                .flatMap(stream -> stream)
                .sorted(java.util.Comparator.comparing(OrderStatusChangeResponse::occurredAt))
                .toList());
    }

    /**
     * SCRUM-245/WBS 3.17.7 and SCRUM-264. The signed-in customer's own orders as cards: one unified
     * status, the total, the line count and where delivery stands. Newest first unless {@code sort} says
     * otherwise; {@code status} may be repeated.
     *
     * <p>{@code customerId} is the customer profile of the sign-in, resolved here from
     * {@code @AuthenticatedUser}, never from a request parameter - there is deliberately no way to ask for
     * anyone else's orders through this endpoint. A signed-in account without a customer profile (staff)
     * gets 404 {@code CUSTOMER_NOT_FOUND}. The back office lists every order with {@link #list}.</p>
     */
    @GetMapping("/me")
    @Operation(summary = "List the signed-in customer's own orders: status filter, search, placed date, sort")
    @RequiresPermission(resource = OrderResources.ORDERS,
            action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<PageResponse<CustomerOrderCardResponse>> myOrders(
            @AuthenticatedUser CurrentUser user,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(name = "status", required = false) List<String> statuses,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) LocalDate placedFrom,
            @RequestParam(required = false) LocalDate placedTo,
            @RequestParam(required = false) String sort) {
        return ApiResponse.ok(customerOrders
                .myOrders(requiredOwnCustomerId(user), new CustomerOrders.Query(page,
                        size == null ? Pages.DEFAULT_PAGE_SIZE : size, OrderStatusFilter.parse(statuses), search,
                        placedFrom, placedTo, sort))
                .map(CustomerOrderWebMapper::toResponse));
    }

    /**
     * One of the signed-in customer's own orders: status, timeline, what is printed, where delivery stands.
     * Someone else's order, or none, is 404 either way.
     *
     * <p>A path of its own rather than {@code /{orderId}}, which answers staff with the whole order: this
     * one never carries reservations, checksums, actors or the contact block.</p>
     */
    @GetMapping("/me/{orderId}")
    @Operation(summary = "Look up one of the signed-in customer's own orders, with its timeline")
    @RequiresPermission(resource = OrderResources.ORDERS,
            action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<CustomerOrderDetailResponse> myOrder(@PathVariable UUID orderId,
                                                            @AuthenticatedUser CurrentUser user) {
        CustomerOrders.Detail detail = customerOrders.myOrder(requiredOwnCustomerId(user), orderId);
        return ApiResponse.ok(CustomerOrderWebMapper.toResponse(detail, sources.of(detail.orderId(),
                detail.lines().stream().map(CustomerOrders.Line::sku).toList()),
                supplementViews == null ? java.util.List.of() : supplementViews.amendments(orderId),
                supplementViews == null ? null : supplementViews.open(orderId, true)));
    }

    /** The quote an order came from and its lines' designs (R5-3, R5-7), for the one order a detail page shows. */
    private com.stockflow.order.internal.service.OrderSources.Extras extras(com.stockflow.order.api.OrderSummary order) {
        return sources.of(order.orderId(), order.lines().stream().map(com.stockflow.order.api.OrderSummary.LineSummary::sku)
                .toList());
    }

    /**
     * Orders are stored under the customer profile id, but the token identifies the sign-in account,
     * so "my orders" has to go through the profile: comparing an order's customer with the sign-in id
     * never matches once a customer has a profile of their own.
     *
     * <p>Data scope, not access: the endpoint's permission already decided the caller may act. The back office
     * acts on any customer's order; a portal account on its own customer's only.</p>
     *
     * @return null for the back office, who may see and cancel any order
     */
    private UUID ownCustomerIdOrNull(CurrentUser user) {
        if (ScopeGuards.isBackOffice(user)) {
            return null;
        }
        return requiredOwnCustomerId(user);
    }

    private UUID requiredOwnCustomerId(CurrentUser user) {
        return customerService.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND))
                .customerId();
    }

    private com.stockflow.order.internal.service.OrderSupplementViews supplementViews;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void supplementViews(com.stockflow.order.internal.service.OrderSupplementViews supplementViews) {
        this.supplementViews = supplementViews;
    }

    /**
     * Flow audit 2026-12-03 §6.4-§6.5: the detail names the supplements applied to the order and the one still open, so
     * neither screen searches the quotes for {@code <base>-BS} (the customer reads an open one only once sent).
     */
    private OrderResponse withSupplements(OrderResponse response, boolean forCustomer) {
        return supplementViews == null ? response : response.withSupplements(
                supplementViews.amendments(response.orderId()), supplementViews.open(response.orderId(), forCustomer));
    }

    /** The staff detail names the warehouse it was released from (null until released). */
    private OrderResponse withWarehouse(OrderResponse response) {
        return response.warehouseId() == null ? response : OrderWebMapper.withWarehouse(response,
                warehouses.findWarehouses(java.util.List.of(response.warehouseId())));
    }

    /**
     * Flow audit L1, L2 / L7: the staff detail names the warehouse Sales chose (beside the one it was released from) and
     * whether the warehouse may release it now - what the header's "Kho xuất" and the "Xuất kho" button read.
     */
    private OrderResponse withNextSteps(OrderResponse response) {
        var chosen = shippingWarehouses.chosenWarehouse(response.orderId()).orElse(null);
        var readiness = releases.readiness(response.orderId());
        OrderResponse next = response.withShippingWarehouse(chosen == null ? null : chosen.id(), chosen == null ? null
                        : chosen.code(), chosen == null ? null : chosen.name())
                .withReleaseReadiness(OrderWebMapper.toReadiness(readiness));
        // Audit C6: a PAYMENT hold is resolved only once the installments due on signing are paid again.
        return "ON_HOLD".equals(response.status()) && "PAYMENT".equals(response.holdReason())
                ? next.withSigningInstallmentsPaid(payments.installmentStanding(response.orderId()).onSigningPaid())
                : next;
    }

    /** F-1 (BE-34): the order's detail for staff carries when it was refunded and what it still waits for. */
    private OrderResponse withSettlement(OrderResponse response) {
        return settlements.readiness(response.orderId())
                .map(found -> response.withSettlement(found.refundedAt(), OrderWebMapper.toSettlement(found.view())))
                .orElse(response);
    }
}
