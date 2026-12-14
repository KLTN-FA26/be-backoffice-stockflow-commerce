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
import com.stockflow.order.api.AfterSalesCards;
import com.stockflow.order.internal.controller.dto.ShortfallCardRequests;
import com.stockflow.order.internal.controller.dto.ShortfallCardResponse;
import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.service.OrderOperations;
import com.stockflow.order.internal.service.ShortfallCardService;
import io.swagger.v3.oas.annotations.Operation;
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
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The "Giao thiếu N thùng" cards (P7b; kltn-docs 17 §4.16, §5.8): staff read them on the order and in Sales' work
 * list; Sales choose and carry the choice out in one step under the permission deciding a delivery failure
 * (sales-order-holds:UPDATE). GT-43 (14/12/2026): the customer only reads their own order's cards (sales-orders:READ,
 * own scope) - they no longer choose - and a reduction is final (no reversal). Handler methods are public: the
 * permission aspect needs a proxied public method.
 */
@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "Orders")
class ShortfallCardController {

    private final ShortfallCardService cards;
    private final OrderOperations operations;
    private final com.stockflow.identity.api.IdentityService identities;
    private final com.stockflow.customer.api.CustomerService customers;
    private final com.stockflow.customer.api.SalesReach reach;

    ShortfallCardController(ShortfallCardService cards, OrderOperations operations,
                            com.stockflow.identity.api.IdentityService identities,
                            com.stockflow.customer.api.CustomerService customers,
                            com.stockflow.customer.api.SalesReach reach) {
        this.cards = cards;
        this.operations = operations;
        this.identities = identities;
        this.customers = customers;
        this.reach = reach;
    }

    @GetMapping("/{orderId}/shortfall-cards")
    @Operation(summary = "P7b: the order's shortfall cards, oldest first. 404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<ShortfallCardResponse>> ofOrder(@PathVariable UUID orderId,
                                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(staff(cards.ofOrder(orderId)));
    }

    @GetMapping("/shortfall-cards")
    @Operation(summary = "P7b: Sales' work list - shortfall cards in status (SENT: waiting for Sales to choose; "
            + "ANSWERED: chosen by the threshold or pre-selected past the day, waiting to be carried out), "
            + "changed last first, at most limit (200); responsibleToMe=true keeps the cards of the customers the "
            + "caller owns or covers today")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<ShortfallCardResponse>> list(@RequestParam(required = false) ShortfallCard.Status status,
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @RequestParam(defaultValue = "50") int limit, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        java.util.Set<UUID> mine = responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null;
        return ApiResponse.ok(staff(cards.list(status, mine, limit)));
    }

    @PostMapping("/{orderId}/shortfall-cards/{cardId}/execution")
    @Operation(summary = "P7b, GT-43 (17 §4.16 steps 72-74): Sales choose and carry the card out in one step - on a "
            + "SENT card choice is required (MAKE_UP_WITH_NEXT_BATCH with targetBatchId, MAKE_UP_SEPARATE, or REDUCE); "
            + "an ANSWERED card is carried out as chosen. REDUCE makes the reduction (OrderReduced, P8 lowers the "
            + "money); a make-up is handed to the warehouse. Final. 404 NOT_FOUND; 409 OPTIMISTIC_LOCK, "
            + "SHORTFALL_CARD_NOT_ACTIONABLE, DELIVERY_BATCH_NOT_NEXT; 400 VALIDATION_FAILED")
    @RequiresPermission(resource = OrderResources.HOLDS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ShortfallCardResponse> execute(@PathVariable UUID orderId, @PathVariable UUID cardId,
            @Valid @RequestBody ShortfallCardRequests.Execution request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(staff(List.of(operations.executeShortfall(orderId, cardId, request.version(),
                request.choice(), request.targetBatchId(), user.userId()))).getFirst());
    }

    @GetMapping("/me/{orderId}/shortfall-cards")
    @Operation(summary = "P7b: the signed-in customer's order's shortfall cards, as information (GT-43: Sales choose) "
            + "- no LPN, incident, internal note or staff name. 404 NOT_FOUND for another customer's order")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<List<ShortfallCardResponse>> mine(@PathVariable UUID orderId,
                                                         @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(cards.ofOwnOrder(ownCustomerId(user), orderId).stream()
                .map(view -> toResponse(view, Map.of(), false)).toList());
    }

    private UUID ownCustomerId(CurrentUser user) {
        return customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND))
                .customerId();
    }

    private List<ShortfallCardResponse> staff(List<AfterSalesCards.ShortfallCardView> views) {
        Map<UUID, String> people = identities.displayNames(views.stream()
                .flatMap(v -> Stream.of(v.chosenBy(), v.executedBy())).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet()));
        return views.stream().map(view -> toResponse(view, people, true)).toList();
    }

    private static ShortfallCardResponse toResponse(AfterSalesCards.ShortfallCardView v, Map<UUID, String> people,
                                                    boolean staff) {
        return new ShortfallCardResponse(v.cardId(), v.code(), v.orderId(), v.orderNumber(), v.shipmentId(),
                v.shipmentCode(), v.deliveryBatchId(), v.deliveryBatchSeq(), null, v.deliveredOn(), v.status(),
                v.missingCartons(), v.thresholdPercent(), v.thresholdCartons(), v.aboveThreshold(), v.legacyContract(),
                v.lines().stream().map(l -> new ShortfallCardResponse.Line(l.orderLineId(), l.sku(), l.productName(),
                        l.shipmentCartons(), l.receivedCartons(), l.missingCartons(), l.reasons())).toList(),
                v.options().stream().map(o -> new ShortfallCardResponse.Option(o.choice(), o.available(),
                        o.targetBatchSeq(), null, o.targetBatchId())).toList(),
                v.choice(), v.choiceSource(), v.chosenAt(),
                staff && v.chosenBy() != null ? people.get(v.chosenBy()) : null, v.chooseDueOn(), v.executedAt(),
                staff && v.executedBy() != null ? people.get(v.executedBy()) : null, v.makeUpShipmentId(),
                v.makeUpShipmentCode(), v.reductionId(), v.reductionReversedAt(), v.version(),
                v.makeUpTravelsWithBatchSeq(), v.makeUpReleasedAt(), v.makeUpSwitchedToSeparate());
    }
}
