package com.stockflow.order.internal.service;

import com.stockflow.order.api.AfterSalesCards;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.CancellationRequestStatus;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.domain.ReturnRequestRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * {@link AfterSalesCards} over the order module's own repositories (CHAT-HOP-DONG D11.1-D11.3): plain reads, never a lock - the chat's card listeners lock only their conversation, and an order row is never
 * locked by the chat (lock order, {@code chat/package-info.java}).
 */
@Component
@Transactional(readOnly = true)
class AfterSalesCardsAdapter implements AfterSalesCards {

    private static final String VND = "VND";

    private final CancellationRequestRepository cancellations;
    private final ReturnRequestRepository returns;
    private final DeliveryFailureCases failures;
    private final OrderRepository orders;
    private final DeliveryBatchService batches;
    private FailedDeliveryReplyDays replyDays;

    AfterSalesCardsAdapter(CancellationRequestRepository cancellations, ReturnRequestRepository returns,
                           DeliveryFailureCases failures, OrderRepository orders, DeliveryBatchService batches) {
        this.cancellations = cancellations;
        this.returns = returns;
        this.failures = failures;
        this.orders = orders;
        this.batches = batches;
    }

    @Override
    public Optional<CancellationCard> cancellation(UUID requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        return cancellations.findById(requestId).flatMap(request -> order(request.orderId()).map(order -> {
            BigDecimal retained = request.status() == CancellationRequestStatus.APPROVED
                    ? order.cancellationRetainedAmount() : null;
            return new CancellationCard(request.id(), order.id().value(), order.orderNumber().value(),
                    order.customerId(), request.status().name(), String.valueOf(request.reasonCode()),
                    request.requestedAt(), request.decidedAt(), request.decisionNote(),
                    retained != null && retained.signum() > 0 ? retained : null, VND);
        }));
    }

    @Override
    public Optional<ReturnCard> returnRequest(UUID returnRequestId) {
        if (returnRequestId == null) {
            return Optional.empty();
        }
        return returns.findById(returnRequestId).map(r -> new ReturnCard(r.id(), r.rmaNumber(), r.orderId(),
                r.orderNumber(), r.customerId(), r.status().name(), r.returnDeadline(),
                r.lines().stream().map(line -> new ReturnLine(line.sku(), line.requestedQuantity(),
                        line.approvedQuantity())).toList(),
                r.settledAt() == null ? null : r.settlementAmount(), r.currency() == null ? VND : r.currency(),
                latest(r.closedAt(), r.settledAt(), r.receivedAt(), r.decidedAt(), r.requestedAt())));
    }

    @Override
    public Optional<DeliveryFailureCard> deliveryFailure(UUID caseId) {
        if (caseId == null) {
            return Optional.empty();
        }
        return failures.find(caseId).flatMap(failure -> order(failure.orderId()).map(order -> {
            DeliveryFailureCase.Redelivery redelivery = failure.redelivery();
            Integer rides = redelivery == null || redelivery.travelsWithBatchId() == null ? null
                    : batches.batch(order, redelivery.travelsWithBatchId()).map(DeliveryBatch::seq).orElse(null);
            return new DeliveryFailureCard(failure.id(), order.id().value(), order.orderNumber().value(),
                    order.customerId(), failure.shipmentId(), failure.status().name(),
                    failure.failureReason() == null ? null : failure.failureReason().name(),
                    redelivery == null ? null : redelivery.mode() == RedeliveryMode.OWN_TRIP ? "ALONE" : "WITH_BATCH",
                    rides, feeGross(failure), VND, failure.redeliveryShipmentId(),
                    latest(failure.closedAt(), failure.redeliveredAt(), failure.decidedAt(), failure.goodsBackAt(),
                            failure.openedAt()),
                    !failure.status().isClosed() && failure.awaitingReceipt(), dueAt(order, failure),
                    order.shipments().stream().filter(s -> s.id().equals(failure.failedShipmentId())).findFirst()
                            .map(s -> s.carriage() == null ? null : s.carriage().shipmentCode()).orElse(null),
                    batches.batch(order, failure.deliveryBatchId()).map(DeliveryBatch::seq).orElse(null),
                    failure.decisionInForce().map(d -> d.kind().name()).orElse(null), failure.replyDueOn());
        }));
    }

    /**
     * The redelivery fee with VAT the card shows. A GT case's is the one the Accountant entered on its redelivery
     * decision (owner decision 18/12/2026; its own terms keep 0): null until entered, for a fee of 0 and once Sales'
     * withdrawal cancelled it. A legacy case keeps its own terms, as before.
     */
    private static BigDecimal feeGross(DeliveryFailureCase failure) {
        if (!failure.legacy()) {
            return failure.owedRedeliveryFee().map(com.stockflow.order.internal.domain.DeliveryFailureDecision::feeGross)
                    .orElse(null);
        }
        return failure.redelivery() == null ? null : failure.redelivery().feeGross();
    }

    /** Audit D3: the end of the answer period, as the case view computes it ({@code DeliveryFailureService.view}). */
    private Instant dueAt(Order order, DeliveryFailureCase failure) {
        if (!failure.legacy()) {
            // P7a (GT-4): the end of the day the answer period ends, while the case waits for Sales.
            return failure.status() == DeliveryFailureCase.Status.OPEN && failure.replyDueOn() != null
                    ? failure.replyDueOn().plusDays(1).atStartOfDay(com.stockflow.common.domain.BusinessCalendar.ZONE)
                    .toInstant() : null;
        }
        if (replyDays == null || failure.replyPeriodFrom() == null
                || !DeliveryFailureService.awaitingDecision(order, failure)) {
            return null;
        }
        return replyDays.of(order.id().value()).dueAt(failure.replyPeriodFrom());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void replyDays(FailedDeliveryReplyDays replyDays) {
        this.replyDays = replyDays;
    }

    @Override
    public Optional<ShortfallCardView> shortfall(UUID cardId) {
        if (cardId == null || shortfalls == null) {
            return Optional.empty();
        }
        // The customer's view: who chose or carried it out is staff detail (16 BR-07).
        return shortfalls.find(cardId).map(v -> new ShortfallCardView(v.cardId(), v.code(), v.orderId(),
                v.orderNumber(), v.customerId(), v.shipmentId(), v.shipmentCode(), v.deliveryBatchId(),
                v.deliveryBatchSeq(), v.deliveredOn(), v.status(), v.missingCartons(), v.thresholdPercent(),
                v.thresholdCartons(), v.aboveThreshold(), v.legacyContract(), v.lines(), v.options(), v.choice(),
                v.choiceSource(), v.chosenAt(), null, v.chooseDueOn(), v.executedAt(), null, v.makeUpShipmentId(),
                v.reductionId(), v.reductionReversedAt(), v.version(), v.updatedAt(), v.makeUpShipmentCode(),
                v.makeUpTravelsWithBatchSeq(), v.makeUpReleasedAt(), v.makeUpSwitchedToSeparate()));
    }

    private ShortfallCardService shortfalls;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void shortfalls(ShortfallCardService shortfalls) {
        this.shortfalls = shortfalls;
    }

    private Optional<Order> order(UUID orderId) {
        return orderId == null ? Optional.empty() : orders.findById(new OrderId(orderId));
    }

    private static Instant latest(Instant... moments) {
        return Stream.of(moments).filter(Objects::nonNull).max(Instant::compareTo).orElse(null);
    }
}
