package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.api.OrderSettlementResult;
import com.stockflow.payment.api.RefundProgress;
import com.stockflow.payment.api.SettleCancellationCommand;
import com.stockflow.payment.api.SettleRemainderClosureCommand;
import com.stockflow.payment.api.SettleReturnCommand;
import com.stockflow.payment.api.SettleShipmentReturnCommand;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.OrderSettlement;
import com.stockflow.payment.internal.domain.RefundRecord;
import com.stockflow.payment.internal.domain.RefundStanding;
import com.stockflow.payment.internal.domain.SettlementBook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Settles a contract order's money when it is cancelled or its rest closed (4B-9; kltn-docs 15 §4.6 steps 18-19,
 * BR-14..BR-16; 17 §4.8 steps 30 and 33), and when goods that came back on a return are refunded (4D-3; 17 §4.10
 * step 40), and when the units of a shipment the carrier brought back or lost were closed (WF-05 Q-2). The arithmetic
 * is {@link OrderSettlement}'s; this class locks, saves and replays.
 *
 * <p><b>Synchronous, in the order's transaction</b> ({@code MANDATORY}). The order module calls it right after it
 * cancelled or closed the order and still holds the order's row lock, so the lock order every money movement keeps -
 * orders, then installments ({@link PaymentReceiptService}) - holds here too, and no receipt can pay an installment
 * between the cancellation and its settlement. Settled after commit instead, a receipt recorded in that gap would have
 * been taken on an installment the cancellation had already ruled out, and the refund worked out without it.</p>
 *
 * <p>Idempotent per cancellation (the order), per closure (its id), per return (its id) and per shipment brought back
 * (its closure, and the shipment): a replay returns the settlement already made.</p>
 */
@Service("paymentOrderSettlementService")
@Transactional(propagation = Propagation.MANDATORY)
public class OrderSettlementService {

    private static final Logger log = LoggerFactory.getLogger(OrderSettlementService.class);

    private InstallmentOrders dueOrders;
    private org.springframework.context.ApplicationEventPublisher dueEvents = event -> { };

    @org.springframework.beans.factory.annotation.Autowired
    public void dueEvents(org.springframework.context.ApplicationEventPublisher events,
                          InstallmentOrders orders) {
        this.dueOrders = orders;
        this.dueEvents = events;
    }

    private final InstallmentBook installments;
    private final SettlementBook settlements;

    /** P8 (15 §4.5 step 15, BR-36): every settlement that makes money refundable makes a payable of it. */
    private CustomerPayableService payables;

    @org.springframework.beans.factory.annotation.Autowired
    void payables(CustomerPayableService payables) {
        this.payables = payables;
    }

    OrderSettlementService(InstallmentBook installments, SettlementBook settlements) {
        this.installments = installments;
        this.settlements = settlements;
    }

    /** {@link com.stockflow.payment.api.PaymentService#settleCancellation}. */
    public Optional<OrderSettlementResult> settleCancellation(SettleCancellationCommand command) {
        Optional<OrderSettlement> done = settlements.find(OrderSettlement.Kind.ORDER_CANCELLED, command.orderId());
        if (done.isPresent()) {
            return done.map(OrderSettlementService::toResult);
        }
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        if (ofOrder.isEmpty()) {
            return Optional.empty();
        }
        OrderSettlement.Fee fee = new OrderSettlement.Fee(command.feePercent(), command.feeAmount(),
                command.feeReason(), command.feeDetail(), command.feeBearer());
        OrderSettlement.Outcome outcome = OrderSettlement.cancel(ofOrder, fee, command.cancelledBy(),
                command.cancelledAt(), day(command.cancelledAt()));
        OrderSettlement settlement = save(outcome);
        log.info("Order {} cancelled: {} installment(s) cancelled; {} {} collected, fee {} ({} of it owed, {} borne by the "
                        + "company), {} to refund", settlement.orderNumber(), outcome.changed().size(),
                settlement.collected(), settlement.currency(), settlement.fee(), settlement.feeOwed(),
                settlement.companyFee(), settlement.refundable());
        return Optional.of(toResult(settlement));
    }

    /**
     * {@link com.stockflow.payment.api.PaymentService#settleRemainderClosure}. A closure that leaves an order whose
     * shipments came back with nothing delivered waives what they left of the shipping fee (Q-19 edge, owner
     * 2026-11-23; {@link OrderSettlement#shippingFeeShare}, the one rule for every waiver); so does one that closes the
     * goods of shipments brought back whose trip the order module says waives its share ({@code broughtBackGoods},
     * redelivery spec A1): the same share a shipment return would have waived, by the same rule. Any other waives
     * nothing. What the installments before delivery of the batches it closed whole still owe is carried onto its fee
     * item (audit r3 LM-3, {@code deliveringBatches}).
     */
    public Optional<OrderSettlementResult> settleRemainderClosure(SettleRemainderClosureCommand command) {
        Optional<OrderSettlement> done = settlements.find(OrderSettlement.Kind.REMAINDER_CLOSED, command.closureId());
        if (done.isPresent()) {
            return done.map(OrderSettlementService::toResult);
        }
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        if (ofOrder.isEmpty()) {
            return Optional.empty();
        }
        OrderSettlement.Fee fee = command.feeAmount() == null ? OrderSettlement.Fee.none()
                : new OrderSettlement.Fee(null, command.feeAmount(), command.feeReason(), command.feeDetail(),
                        command.feeBearer());
        // Read under the installments' lock, as for a shipment brought back: the earlier waivers cannot move under it.
        java.math.BigDecimal waived = OrderSettlement.shippingFeeShare(command.shippingFee().fee(),
                command.shippingFee().orderGoodsValue(), command.shippingFee().endsWithNothingDelivered(),
                settlements.ofOrder(command.orderId()), command.broughtBackGoods());
        OrderSettlement.Outcome outcome = OrderSettlement.closeRemainder(ofOrder, command.closureId(),
                command.closedAmount(), fee, command.closedBy(), command.closedAt(), day(command.closedAt()),
                command.handedOverBatches(), waived, command.deliveringBatches());
        if (command.broughtBackGoods() != null && waived.signum() > 0) {
            // Money m1: the goods whose share this closure waived count as brought back for every later share.
            outcome.settlement().withReturnedGoods(command.broughtBackGoods());
        }
        OrderSettlement settlement = save(outcome);
        log.info("Order {}: rest closed, {} {} worth, shipping fee waived {}; {} taken off {} installment(s), {} of it "
                        + "carried onto the fee item from the batches closed; fee {} ({} of it owed), {} to refund",
                settlement.orderNumber(), settlement.closed(), settlement.currency(), settlement.shippingFeeWaived(),
                settlement.reduced(), settlement.reductions().size(), settlement.carriedToFee(), settlement.fee(),
                settlement.feeOwed(), settlement.refundable());
        return Optional.of(toResult(settlement));
    }

    /** {@link com.stockflow.payment.api.PaymentService#settleReturn}. */
    public Optional<OrderSettlementResult> settleReturn(SettleReturnCommand command) {
        Optional<OrderSettlement> done = settlements.find(OrderSettlement.Kind.GOODS_RETURNED,
                command.returnRequestId());
        if (done.isPresent()) {
            return done.map(OrderSettlementService::toResult);
        }
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        if (ofOrder.isEmpty()) {
            return Optional.empty();
        }
        // WF-05 TT-5: what earlier settlements made refundable is not refundable again (15 BR-14).
        java.math.BigDecimal refundableBefore = refundableBefore(command.orderId(),
                settlements.ofOrder(command.orderId()));
        OrderSettlement.Outcome outcome = OrderSettlement.returned(ofOrder, command.returnRequestId(),
                command.deliveryBatchId(), command.returnedAmount(), command.handedOverBatches(), refundableBefore,
                command.settledBy(), command.settledAt(), day(command.settledAt()));
        OrderSettlement settlement = save(outcome);
        log.info("Order {}: goods returned worth {} {}; {} taken off {} installment(s), {} to refund",
                settlement.orderNumber(), settlement.closed(), settlement.currency(), settlement.reduced(),
                settlement.reductions().size(), settlement.refundable());
        return Optional.of(toResult(settlement));
    }

    /**
     * {@link com.stockflow.payment.api.PaymentService#settleShipmentReturn}: the return's rule
     * ({@link OrderSettlement#shipmentReturned}). Once per closure and once per shipment: a replay of the closure, or a
     * second closure of a shipment already settled (a second return receipt of the same shipment), returns the first
     * settlement - a shipment's units close once, so its money settles once ({@code uk_order_settlement_shipment}
     * says it again). The part of the shipping fee waived with it is worked out here, from the order's earlier
     * settlements ({@link OrderSettlement#shippingFeeShare}, Q-19), never taken from the caller: its share, or - when
     * the caller says the order ends with nothing delivered - all that is left of the fee.
     */
    public Optional<OrderSettlementResult> settleShipmentReturn(SettleShipmentReturnCommand command) {
        Optional<OrderSettlement> done = settlements.find(OrderSettlement.Kind.SHIPMENT_RETURNED, command.sourceId())
                .or(() -> settlements.findOfShipment(command.shipmentId()));
        if (done.isPresent()) {
            if (!done.get().sourceId().equals(command.sourceId())) {
                log.warn("Order {}: shipment {} was settled by closure {} already; closure {} settles nothing more",
                        done.get().orderNumber(), command.shipmentId(), done.get().sourceId(), command.sourceId());
            }
            return done.map(OrderSettlementService::toResult);
        }
        // Goods worth nothing waive no share either (Q-19); only the order's end with nothing delivered can still
        // waive what is left of the fee with them.
        if (command.goodsValue().signum() == 0 && !command.shippingFee().endsWithNothingDelivered()) {
            return Optional.empty();
        }
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        if (ofOrder.isEmpty()) {
            return Optional.empty();
        }
        // Read under the installments' lock, which every settlement of the order takes: the earlier waivers the part
        // waived here is worked out against cannot change underneath it.
        List<OrderSettlement> earlier = settlements.ofOrder(command.orderId());
        java.math.BigDecimal waived = OrderSettlement.shippingFeeShare(command.shippingFee().fee(),
                command.shippingFee().orderGoodsValue(), command.shippingFee().endsWithNothingDelivered(), earlier,
                command.goodsValue());
        if (command.goodsValue().add(waived).signum() == 0) {
            return Optional.empty();
        }
        // As a return (TT-5): what earlier settlements made refundable is not refundable again (15 BR-14).
        java.math.BigDecimal refundableBefore = refundableBefore(command.orderId(), earlier);
        OrderSettlement.Outcome outcome = OrderSettlement.shipmentReturned(ofOrder, command.sourceId(),
                command.shipmentId(), command.deliveryBatchId(), command.goodsValue(), waived,
                command.handedOverBatches(), refundableBefore, command.settledBy(), command.settledAt(),
                day(command.settledAt()));
        OrderSettlement settlement = save(outcome);
        log.info("Order {}: shipment {} {} - goods worth {} {}, shipping fee waived {}; {} taken off {} installment(s), "
                        + "{} to refund", settlement.orderNumber(), command.shipmentId(), command.cause(),
                command.goodsValue(), settlement.currency(), settlement.shippingFeeWaived(), settlement.reduced(),
                settlement.reductions().size(), settlement.refundable());
        return Optional.of(toResult(settlement));
    }

    /** {@link com.stockflow.payment.api.PaymentService#refundProgress}, read in the caller's transaction. */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public RefundProgress refundProgress(java.util.UUID orderId) {
        if (payables != null) {
            // P8 (15 §5.2, BR-39): payable less what was kept as a credit is what is to refund in money.
            var figures = payables.figures(orderId);
            return RefundProgress.of(figures.payable(), figures.refunded(), figures.credited());
        }
        RefundStanding standing = RefundStanding.of(orderId, settlements.ofOrder(orderId),
                settlements.recordsOf(orderId));
        return new RefundProgress(standing.refundable(), standing.refunded());
    }

    /**
     * What earlier settlements - and, since P8, reductions (15 BR-37) - made payable to the customer out of the money
     * collected: not payable again (15 BR-14). A cancelled reduction's payable no longer counts.
     */
    private java.math.BigDecimal refundableBefore(java.util.UUID orderId, List<OrderSettlement> earlier) {
        java.math.BigDecimal settled = earlier.stream().map(OrderSettlement::refundable)
                .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
        return payables == null ? settled : settled.max(payables.figures(orderId).payable());
    }

    /** {@link com.stockflow.payment.api.PaymentService#refundVoidReason}, read in the caller's transaction. */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public Optional<String> refundVoidReason(java.util.UUID recordId) {
        return settlements.findRecord(recordId)
                .filter(record -> record.status() == RefundRecord.Status.VOIDED)
                .map(RefundRecord::voidReason);
    }

    /** The installments changed, the fee item (before the settlement that names it), then the settlement. */
    private OrderSettlement save(OrderSettlement.Outcome outcome) {
        outcome.changed().forEach(installments::save);
        if (outcome.feeItem() != null) {
            installments.save(outcome.feeItem());
            InstallmentDuePublisher.publish(dueEvents, dueOrders, outcome.feeItem());
        }
        settlements.save(outcome.settlement());
        if (payables != null) {
            payables.openForSettlement(outcome.settlement());
        }
        return outcome.settlement();
    }

    private static LocalDate day(java.time.Instant at) {
        return LocalDate.ofInstant(at, InstallmentService.BUSINESS_ZONE);
    }

    static OrderSettlementResult toResult(OrderSettlement s) {
        return new OrderSettlementResult(s.id(), s.kind().name(), s.collected(), s.reduced(), s.surplus(), s.fee(),
                s.feeCovered(), s.refundable(), s.feeOwed(), s.feeItemId(), s.currency(), s.shippingFeeWaived(),
                s.feeBearer(), s.companyFee());
    }
}
