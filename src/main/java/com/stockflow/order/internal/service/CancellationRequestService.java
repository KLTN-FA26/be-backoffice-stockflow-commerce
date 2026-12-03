package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.CancellationRequest;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.CancellationRequestStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.repository.CancellationRequestSearch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.UUID;

/**
 * Deciding a customer's cancellation request (SCRUM-460, kltn-docs 17 §2, §4.4): approving cancels
 * the order in the same transaction, with any fee kept for work already done; rejecting tells the
 * customer why. Back-office only, reached from {@code CancellationRequestController}.
 */
@Service
@Transactional
public class CancellationRequestService {

    private static final Logger log = LoggerFactory.getLogger(CancellationRequestService.class);

    private static final SortWhitelist SORT = SortWhitelist.of("requestedAt", "status")
            .withDefaultUpdated();

    private final CancellationRequestRepository requests;
    private final CancellationRequestSearch search;
    private final OrderServiceImpl orders;
    private final OrderService orderService;
    private final Clock clock;
    private final com.stockflow.order.internal.repository.OrderTouch orderTouch;

    CancellationRequestService(CancellationRequestRepository requests, CancellationRequestSearch search,
                               OrderServiceImpl orders, OrderService orderService, Clock clock,
                               com.stockflow.order.internal.repository.OrderTouch orderTouch) {
        this.requests = requests;
        this.search = search;
        this.orders = orders;
        this.orderService = orderService;
        this.clock = clock;
        this.orderTouch = orderTouch;
    }

    @Transactional(readOnly = true)
    public PageResponse<CancellationRequest> list(CancellationRequestStatus status, UUID orderId, int page, int size,
                                                  String sort) {
        return list(status, orderId, null, null, page, size, sort);
    }

    /**
     * The same, of the orders of {@code customerId} (null: any) and of one of {@code customerIds} (role screens Q-5:
     * the customers the caller owns or covers today; null: any). Empty answers an empty page without a read: a caller
     * who answers for no customer is never shown every request.
     */
    @Transactional(readOnly = true)
    public PageResponse<CancellationRequest> list(CancellationRequestStatus status, UUID orderId, UUID customerId,
                                                  java.util.Set<UUID> customerIds, int page, int size, String sort) {
        var pageable = Pages.of(page, size, SORT.parse(sort));
        if (customerIds != null && customerIds.isEmpty()) {
            return PageResponse.empty(page, size);
        }
        return Pages.toResponse(search.search(status, orderId, customerId, customerIds, pageable));
    }

    /**
     * @throws BusinessException {@code ORDER_NOT_CANCELLABLE} when the order shipped in the meantime;
     *         {@code ORDER_CANCELLATION_REQUEST_NOT_PENDING} when it was already decided
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "order-cancellation-request", resourceId = "#requestId")
    public OrderSummary approve(UUID orderId, UUID requestId, BigDecimal retainedPercent, String note, UUID by) {
        return approve(orderId, requestId, retainedPercent, null, note, by);
    }

    /** The same, keeping an amount agreed with the customer instead of a percentage (decision Q2). */
    @Auditable(action = AuditAction.APPROVE, resourceType = "order-cancellation-request", resourceId = "#requestId")
    public OrderSummary approve(UUID orderId, UUID requestId, BigDecimal retainedPercent,
                                com.stockflow.order.api.CancellationFee agreedFee, String note, UUID by) {
        return approve(orderId, requestId, retainedPercent, agreedFee, null, note, by);
    }

    /**
     * The same, with who bears the fee (D46, D50): required whenever the approval keeps something; an agreed fee names
     * its own, {@code feeBearer} is for a percentage.
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "order-cancellation-request", resourceId = "#requestId")
    public OrderSummary approve(UUID orderId, UUID requestId, BigDecimal retainedPercent,
                                com.stockflow.order.api.CancellationFee agreedFee,
                                com.stockflow.order.api.CancellationFeeBearer feeBearer, String note, UUID by) {
        CancellationRequest request = load(orderId, requestId);
        request.approve(by, retainedPercent, note, clock.instant());
        Order order = orders.loadForUpdate(orderId);
        // Saved before the order is cancelled: cancelling closes a request still pending (as EXPIRED), and this one is
        // decided. A refusal below rolls both back.
        requests.save(request);
        orders.cancelLoaded(order, new CancelOrderCommand(request.reasonCode(), request.note(), retainedPercent, by,
                agreedFee, feeBearer));
        // CHAT-HOP-DONG D11.1 (F13): whoever follows the request - the chat's card - learns it was approved.
        orders.cancellationDecided(request, order);
        log.info("Cancellation request {} approved; order {} cancelled", requestId, order.orderNumber());
        return orderService.findById(orderId).orElseThrow();
    }

    @Auditable(action = AuditAction.REJECT, resourceType = "order-cancellation-request", resourceId = "#requestId")
    public CancellationRequest reject(UUID orderId, UUID requestId, String note, UUID by) {
        CancellationRequest request = load(orderId, requestId);
        request.reject(by, note, clock.instant());
        log.info("Cancellation request {} rejected", requestId);
        // The order is not changed by a refusal, but what the coordinator reads on it is: the request is answered.
        orderTouch.touch(java.util.List.of(orderId));
        CancellationRequest saved = requests.save(request);
        orders.cancellationDecided(saved);
        return saved;
    }

    private CancellationRequest load(UUID orderId, UUID requestId) {
        return requests.findById(requestId)
                .filter(request -> request.orderId().equals(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.CANCELLATION_REQUEST_NOT_FOUND,
                        "No cancellation request " + requestId + " on order " + orderId));
    }
}
