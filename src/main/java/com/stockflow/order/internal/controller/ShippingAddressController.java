package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.order.internal.controller.dto.OrderResponse;
import com.stockflow.order.internal.controller.dto.ShippingAddressChangeRequest;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.ShippingAddressChanges;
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

import java.util.List;
import java.util.UUID;

/**
 * WF04 G2 (kltn-docs 17 §4.7 steps 23-24, BR-16; 08 BR-04, §6 edge case): Sales change an order's delivery address
 * until its first carton is labelled. Guarded by {@code sales-order-addresses:UPDATE} with scope ALL - every customer's
 * order, from the back office; the portal customer is never granted it.
 *
 * <p>After signing (HOP-DONG-API-2 AC) the change carries the customer's consent: the upload slot for a file and the
 * picker of the customer's messages are under the same permission, as a window move's are under its own.</p>
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "Orders")
@PermissionResource(
        code = OrderResources.ADDRESSES,
        group = "Sales",
        label = "Order delivery address",
        route = "/sales/orders",
        apiPath = "/api/v1/orders/{orderId}/shipping-address",
        actions = {Action.UPDATE})
class ShippingAddressController {

    /** 17 BR-32: the change, recorded as done on the owner's behalf when someone else makes it. */
    private final com.stockflow.order.internal.service.OrderOperations operations;
    /** AC1, AC2: the consent's upload slot and the customer's messages - reads, nothing done on anyone's behalf. */
    private final ShippingAddressChanges changes;

    ShippingAddressController(com.stockflow.order.internal.service.OrderOperations operations,
                              ShippingAddressChanges changes) {
        this.operations = operations;
        this.changes = changes;
    }

    @PutMapping("/{orderId}/shipping-address")
    @Operation(summary = "Change the delivery address of an order (Sales) to one of its customer's shipping addresses, "
            + "until the order's first carton is labelled. Recorded in the order's history; the same address again "
            + "changes nothing. Once the contract is signed a note and exactly one evidence (evidenceUploadId or "
            + "evidenceMessageId) are required - 400 ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED - the address changes at "
            + "once and goes on the contract's appendix; its surcharge is entered later by the Accountant (owner "
            + "decision 18/12/2026, POST .../address-changes/{changeId}/surcharge) and nothing waits for it. Before "
            + "signing, evidence is refused (400 VALIDATION_FAILED). 404 ADDRESS_NOT_FOUND for an address not the "
            + "customer's; 409 ORDER_ADDRESS_LOCKED once a carton is labelled, or while the contract sent waits for "
            + "its signature, or from PACKED on")
    @RequiresPermission(resource = OrderResources.ADDRESSES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<OrderResponse> change(@PathVariable UUID orderId,
                                             @Valid @RequestBody ShippingAddressChangeRequest request,
                                             @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(OrderWebMapper.toResponse(operations.changeShippingAddress(user, orderId,
                new ShippingAddressChanges.AddressChange(request.shippingAddressId(), request.note(),
                        request.evidenceUploadId(), request.evidenceMessageId()))));
    }

    @PostMapping("/{orderId}/address-changes/{changeId}/surcharge")
    @Operation(summary = "Owner decision 18/12/2026: the Accountant enters the surcharge of a delivery address changed "
            + "after signing - before VAT, whole VND, 0 for none, once. Above 0 it is taxed as carriage at today's "
            + "STANDARD rate and opens the contract's ADDRESS_CHANGE_FEE item, due from now; it then shows on the "
            + "contract's appendix and the next invoice. 404 NOT_FOUND; 409 ORDER_ADDRESS_CHANGE_SURCHARGE_NOT_EXPECTED "
            + "(a change before signing), ORDER_ADDRESS_CHANGE_SURCHARGE_ALREADY_ENTERED, CONTRACT_FEE_ITEMS_EXHAUSTED; "
            + "400 VALIDATION_FAILED on amount")
    @RequiresPermission(resource = OrderResources.ADDRESS_CHANGE_FEES, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ShippingAddressChanges.SurchargeView> enterSurcharge(@PathVariable UUID orderId,
            @PathVariable UUID changeId, @Valid @RequestBody SurchargeEntry request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(changes.enterSurcharge(orderId, changeId, request.amount(), user.userId()));
    }

    @GetMapping("/address-changes/surcharges-pending")
    @Operation(summary = "Owner decision 18/12/2026: Accounting's worklist - the address changes after signing whose "
            + "surcharge is still to enter, oldest first, at most 200")
    @RequiresPermission(resource = OrderResources.ADDRESS_CHANGE_FEES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<ShippingAddressChanges.SurchargeView>> surchargesPending(
            @RequestParam(defaultValue = "50") int limit, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(changes.surchargesPending(limit));
    }

    /** The Accountant's surcharge: before VAT, whole VND, 0 for none. */
    record SurchargeEntry(
            @jakarta.validation.constraints.NotNull(message = "amount is required")
            @jakarta.validation.constraints.PositiveOrZero(message = "amount is not negative")
            @jakarta.validation.constraints.Digits(integer = 12, fraction = 0, message = "amount is whole VND")
            java.math.BigDecimal amount) {
    }

    @PostMapping("/{orderId}/shipping-address/evidence/uploads")
    @Operation(summary = "Where the browser uploads the customer's consent to an address change after signing (an "
            + "e-mail, a signed note) before the change is sent. 404 NOT_FOUND; 409 ORDER_ADDRESS_LOCKED when the "
            + "address no longer changes")
    @RequiresPermission(resource = OrderResources.ADDRESSES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<UploadSlot> beginEvidenceUpload(@PathVariable UUID orderId,
                                                       @Valid @RequestBody UploadSlotRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(changes.beginEvidenceUpload(user, orderId, request));
    }

    @GetMapping("/{orderId}/shipping-address/evidence/messages")
    @Operation(summary = "The customer's chat messages Sales may cite as consent to an address change after signing: "
            + "the customer's own words in any of their conversations, newest first - to be "
            + "sent back as evidenceMessageId. Only messages of conversations the caller may read on the chat screen "
            + "(chat supervisor, who may act for the customer, the open conversation's agent); anyone else gets an "
            + "empty list and cites an uploaded file. 404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.ADDRESSES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<List<DeliveryBatchService.ConsentMessageView>> consentMessages(
            @PathVariable UUID orderId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(changes.consentMessages(user, orderId));
    }
}
