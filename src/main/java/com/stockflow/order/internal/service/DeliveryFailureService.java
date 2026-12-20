package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.RedeliveryWithdrawn;
import com.stockflow.contracts.ReturnedGoodsReceived;
import com.stockflow.order.api.CancellationFee;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.DeliveryFailureDecision;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.payment.api.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Delivery failure cases (WF-05 fix plan, sections 2-3; kltn-docs 09 §4.3, 03 §4.2, 17 §4.8, 15 §4.6): what happens to
 * an order after the carrier brought one of its shipments back.
 *
 * <pre>
 *   carrier reports it back ─▶ shipment RETURNED, the order RETURNED or (others delivered) PARTIALLY_FULFILLED;
 *                              nothing closed, nothing settled yet (Q-7); for a reason Sales decide no later batch
 *                              is released meanwhile (G1)                                 (OrderServiceImpl)
 *   return receipt confirmed, LOST / DAMAGED (the carrier's):
 *                           ─▶ the shipment's units closed and settled by payment, ShipmentReturnSettled; a case
 *                              records what came back, CANCELLED at once (RECORDED_ON_RETURN)
 *   return receipt confirmed, any other reason or none (redelivery spec R1):
 *                           ─▶ the units owed again, nothing settled; the order ON_HOLD (DELIVERY_FAILED); the case
 *                              OPEN - Sales have the contract's days to get the customer's answer (R3, R4)
 *                                                                                       ({@link #goodsReceived})
 *                 └─▶ terminate: the cause Sales found recorded, the rest closed with its fee,
 *                      what was collected above goods delivered + fee refundable          ({@link #cancelUndelivered})
 *                 └─▶ deliver again (own trip, or with the next batch), the cause and the fee entered; the hold
 *                      lifted once nothing else waits; released, picked, handed over: the fee item opened ({@link #redeliver})
 *   refund recorded ─▶ REFUNDED / PARTIALLY_REFUNDED                                      ({@link #followRefunds})
 *   no receipt yet (goods lost, or not received) ─▶ cancel without a case                 ({@link #cancelWithoutCase})
 * </pre>
 *
 * <p>The order's status follows the shipment's outcome (RTM-RETURNED); its units and its money follow the receipt
 * (WF-05 Q-7, L-I8): the carrier's report is a word, the confirmed receipt is the goods seen. A load-level report, a
 * wrong report or a lost parcel therefore never closes units or makes money refundable by itself.</p>
 *
 * <p>Locks: the order's row first, every time, then what payment and inventory lock inside their own calls (orders,
 * then installments; SKU advisory locks, sorted). A case is written only under its order's lock.</p>
 */
@Service
@Transactional
public class DeliveryFailureService {

    private static final Logger log = LoggerFactory.getLogger(DeliveryFailureService.class);

    /**
     * The decision note of a case the system closed: nothing of its shipment was owed when its goods came back, so the
     * case only records them (ck_delivery_failure_case_decided wants a note). Never shown as it is: the API answers
     * the closure {@code RECORDED_ON_RETURN} instead (F-4, BE-42).
     */
    static final String CLOSED_BEFORE_RECEIVED = "Closed when the shipment came back; the goods are a record of the return";

    /** {@link #CLOSED_BEFORE_RECEIVED}, for the controller to tell a system closure from Sales' (F-4). */
    public static String systemClosureNote() {
        return CLOSED_BEFORE_RECEIVED;
    }

    /**
     * What Sales send to cancel what was not delivered: why, the fee agreed for the goods already made, and the cause
     * they found (redelivery spec r2) - required for every OPEN case the cancellation decides.
     */
    public record Cancel(String note, CancellationFee agreedFee, DeliveryFailureReason cause,
                         DeliveryFailureCase.TerminationBasis basis, Map<UUID, DeliveryFailureReason> otherCauses) {

        public Cancel {
            otherCauses = otherCauses == null ? Map.of() : Map.copyOf(otherCauses);
        }

        /** Without a cause: decides no OPEN case (a redelivery withdrawn, or nothing undecided but REDELIVERY). */
        public Cancel(String note, CancellationFee agreedFee) {
            this(note, agreedFee, null, null, null);
        }

        /** One cause, for the case named; on what footing. */
        public Cancel(String note, CancellationFee agreedFee, DeliveryFailureReason cause,
                      DeliveryFailureCase.TerminationBasis basis) {
            this(note, agreedFee, cause, basis, null);
        }

        /**
         * Review lifecycle m1 / money m3: the cause Sales found for {@code failure} - the case named takes
         * {@link #cause}, another OPEN case its own entry of {@link #otherCauses}. Never one cause for every case.
         */
        DeliveryFailureReason causeOf(DeliveryFailureCase failure, UUID named) {
            return failure.id().equals(named) ? cause : otherCauses.get(failure.id());
        }
    }

    /**
     * A case as Sales and the warehouse read it.
     *
     * @param heldUnits        the units of each line held for it again at the warehouse - what a redelivery is released
     *                         with once it equals the case's units
     * @param readyForRelease  decided to deliver again, every unit held, not released yet
     * @param awaitingDecision OPEN while the order owes the shipment's units: Sales must decide
     * @param replyDays        the days the customer has to answer (the contract's, or the configured default); null
     *                         when not {@code awaitingDecision}
     * @param decisionDueAt    when those days end - the start of the day after the last one; null with them
     * @param overdue          {@code awaitingDecision} and the days are over
     * @param contractHasFailedDeliveryClause the order's contract prints the failed-delivery clause (R4)
     * @param nextBatch        what a redelivery {@link RedeliveryMode#WITH_NEXT_BATCH} would ride with now; null when
     *                         not {@code awaitingDecision}, or no later batch is left to release
     * @param travelsWithBatchSeq the seq of the batch a decided redelivery rides with; null otherwise
     * @param decisionOptions  what Sales may decide now: {@code OWN_TRIP}, {@code WITH_NEXT_BATCH}, {@code TERMINATE}
     * @param noticeAllowed    review A1 (17 §4.15 step 66): Sales may terminate it by notice - the goods are back and the
     *                         customer's answer period is over; an agreed termination needs neither
     * @param terminationFee   review A7: the cancellation fee kept when Sales terminated it (the order's closure); null
     *                         otherwise
     * @param terminationFeeBearer who bears that fee (D50); null with it
     */
    public record CaseView(DeliveryFailureCase failure, String orderNumber, UUID customerId, OrderStatus orderStatus,
                           Map<UUID, Integer> heldUnits, boolean readyForRelease, boolean awaitingDecision,
                           Integer replyDays, Instant decisionDueAt, boolean overdue,
                           boolean contractHasFailedDeliveryClause, NextBatch nextBatch, Integer travelsWithBatchSeq,
                           List<String> decisionOptions, boolean noticeAllowed,
                           java.math.BigDecimal terminationFee,
                           com.stockflow.order.api.CancellationFeeBearer terminationFeeBearer,
                           boolean straightToCheck, Map<UUID, String> shipmentCodes, Integer deliveryBatchSeq,
                           List<AddressAmendment> addressAmendments) {

        public CaseView {
            decisionOptions = decisionOptions == null ? List.of() : List.copyOf(decisionOptions);
            shipmentCodes = shipmentCodes == null ? Map.of() : Map.copyOf(shipmentCodes);
            addressAmendments = addressAmendments == null ? List.of() : List.copyOf(addressAmendments);
        }

        /** Before P7a named the shipments and the batch's seq. */
        public CaseView(DeliveryFailureCase failure, String orderNumber, UUID customerId, OrderStatus orderStatus,
                        Map<UUID, Integer> heldUnits, boolean readyForRelease, boolean awaitingDecision,
                        Integer replyDays, Instant decisionDueAt, boolean overdue,
                        boolean contractHasFailedDeliveryClause, NextBatch nextBatch, Integer travelsWithBatchSeq,
                        List<String> decisionOptions, boolean noticeAllowed, java.math.BigDecimal terminationFee,
                        com.stockflow.order.api.CancellationFeeBearer terminationFeeBearer, boolean straightToCheck) {
            this(failure, orderNumber, customerId, orderStatus, heldUnits, readyForRelease, awaitingDecision,
                    replyDays, decisionDueAt, overdue, contractHasFailedDeliveryClause, nextBatch, travelsWithBatchSeq,
                    decisionOptions, noticeAllowed, terminationFee, terminationFeeBearer, straightToCheck, null, null,
                    null);
        }

        /** P7a: the code of a shipment of the case's order, or null. */
        public String shipmentCode(UUID shipmentId) {
            return shipmentId == null ? null : shipmentCodes.get(shipmentId);
        }

        /** Before redeliveries skipped picking (2026-12-03): not straight at the carton check. */
        public CaseView(DeliveryFailureCase failure, String orderNumber, UUID customerId, OrderStatus orderStatus,
                        Map<UUID, Integer> heldUnits, boolean readyForRelease, boolean awaitingDecision,
                        Integer replyDays, Instant decisionDueAt, boolean overdue,
                        boolean contractHasFailedDeliveryClause, NextBatch nextBatch, Integer travelsWithBatchSeq,
                        List<String> decisionOptions, boolean noticeAllowed, java.math.BigDecimal terminationFee,
                        com.stockflow.order.api.CancellationFeeBearer terminationFeeBearer) {
            this(failure, orderNumber, customerId, orderStatus, heldUnits, readyForRelease, awaitingDecision,
                    replyDays, decisionDueAt, overdue, contractHasFailedDeliveryClause, nextBatch, travelsWithBatchSeq,
                    decisionOptions, noticeAllowed, terminationFee, terminationFeeBearer, false);
        }

        /** Before the termination's footing and fee were shown. */
        public CaseView(DeliveryFailureCase failure, String orderNumber, UUID customerId, OrderStatus orderStatus,
                        Map<UUID, Integer> heldUnits, boolean readyForRelease, boolean awaitingDecision,
                        Integer replyDays, Instant decisionDueAt, boolean overdue,
                        boolean contractHasFailedDeliveryClause, NextBatch nextBatch, Integer travelsWithBatchSeq,
                        List<String> decisionOptions) {
            this(failure, orderNumber, customerId, orderStatus, heldUnits, readyForRelease, awaitingDecision,
                    replyDays, decisionDueAt, overdue, contractHasFailedDeliveryClause, nextBatch, travelsWithBatchSeq,
                    decisionOptions, false, null, null);
        }

        /** Before PR 2: no redelivery to decide. */
        public CaseView(DeliveryFailureCase failure, String orderNumber, UUID customerId, OrderStatus orderStatus,
                        Map<UUID, Integer> heldUnits, boolean readyForRelease, boolean awaitingDecision,
                        Integer replyDays, Instant decisionDueAt, boolean overdue,
                        boolean contractHasFailedDeliveryClause) {
            this(failure, orderNumber, customerId, orderStatus, heldUnits, readyForRelease, awaitingDecision,
                    replyDays, decisionDueAt, overdue, contractHasFailedDeliveryClause, null, null, List.of());
        }

        /** Read before the answer period existed: nothing awaits a decision. */
        public CaseView(DeliveryFailureCase failure, String orderNumber, UUID customerId, OrderStatus orderStatus,
                        Map<UUID, Integer> heldUnits, boolean readyForRelease) {
            this(failure, orderNumber, customerId, orderStatus, heldUnits, readyForRelease, false, null, null, false,
                    false);
        }
    }

    /**
     * P7a: an address change of the order in force - what REDELIVER_NEW_ADDRESS names ({@code addressAmendmentId}).
     *
     * @param address the new address, one line, as the delivery note prints it
     */
    public record AddressAmendment(UUID amendmentId, String address, Instant effectiveAt) {
    }

    /** A delivery batch of the order as the decision dialog shows it: the one a redelivery would ride with. */
    public record NextBatch(UUID id, int seq, java.time.LocalDate windowStart, java.time.LocalDate windowEnd) {
    }

    /**
     * What Sales send to deliver again (redelivery spec R2a / R2b, r2): how, with which batch, the cause they found, the
     * fee before VAT (required, 0 allowed), and why.
     */
    public record Redeliver(RedeliveryMode mode, UUID travelsWithBatchId, DeliveryFailureReason cause,
                            java.math.BigDecimal feeNet, String note) {
    }

    /** The decision options {@link CaseView#decisionOptions} names. */
    static final String OWN_TRIP = RedeliveryMode.OWN_TRIP.name();
    static final String WITH_NEXT_BATCH = RedeliveryMode.WITH_NEXT_BATCH.name();
    static final String TERMINATE = "TERMINATE";
    /** Round 2 N7: a decision to deliver again not released yet may be withdrawn (POST .../redelivery-withdrawal). */
    static final String WITHDRAW = "WITHDRAW";

    private final OrderRepository orders;
    private final DeliveryFailureCases cases;
    private final OrderServiceImpl orderService;
    private final ShippingWarehouseService shippingWarehouses;
    private final PaymentService payments;
    private final OrderEventPublisher events;
    private final ApplicationEventPublisher publisher;
    private final com.stockflow.order.internal.domain.SettlementCandidates candidates;
    private final FailedDeliveryReplyDays replyDays;
    private final DeliveryBatchService batches;
    private final TaxRates taxRates;
    private final Clock clock;

    DeliveryFailureService(OrderRepository orders, DeliveryFailureCases cases, OrderServiceImpl orderService,
                           ShippingWarehouseService shippingWarehouses, PaymentService payments,
                           OrderEventPublisher events, ApplicationEventPublisher publisher,
                           com.stockflow.order.internal.domain.SettlementCandidates candidates,
                           FailedDeliveryReplyDays replyDays, DeliveryBatchService batches, TaxRates taxRates,
                           Clock clock) {
        this.batches = batches;
        this.taxRates = taxRates;
        this.replyDays = replyDays;
        this.candidates = candidates;
        this.events = events;
        this.publisher = publisher;
        this.orders = orders;
        this.cases = cases;
        this.orderService = orderService;
        this.shippingWarehouses = shippingWarehouses;
        this.payments = payments;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ opening

    /**
     * The goods of a shipment the carrier brought back were received on a confirmed return receipt (03 §4.2 step 12).
     * Called through {@link ReturnRequestService#goodsReceived} after the receipt committed, in a transaction of its own.
     *
     * <p><b>Nothing moves at the carrier's report; at the receipt the shipment's reason chooses the path</b> (WF-05 Q-7,
     * BE-14, L-I8; redelivery spec R1, r2). The reason is locked from here on (G2); since the report it could not move
     * across LOST / DAMAGED any more (review m6).</p>
     *
     * <p><b>Any reason but LOST and DAMAGED, or none, waits for Sales</b> ({@link DeliveryFailureReason#waitsForSalesDecision}):
     * the customer was absent, refused, gave a wrong address, or a load-level report said OTHER. Its case was opened at
     * the carrier's report (17 §4.15 step 62, {@code OrderServiceImpl.recordShipmentReturned}); the receipt records on
     * it what came back and when ({@code DeliveryFailureCase.attachReceipt} - the day the customer's answer period counts
     * from). The shipment's units are owed again on the order ({@code Order.awaitDecisionOnReturn}) - not closed,
     * nothing settled, no {@code ShipmentReturnSettled} - and the order is held for {@code DELIVERY_FAILED} until Sales
     * terminate ({@link #cancelUndelivered}) or deliver again. A case Sales terminated while the goods were on their way
     * is only completed here: the termination closed the units already, and the goods come back as the customer's free
     * stock (step 65; review C1). An order that cannot wait - its status owned by a customer's claim (A2), or its rest
     * closed already (C1) - settles at once, as below, and its case is a record.</p>
     *
     * <p><b>LOST and DAMAGED are the carrier's</b> and settle here. The shipment's units are closed on their lines
     * ({@code Order.closeReturnedShipment}) and payment settles them in this transaction - the shipment's batch first,
     * then older debt, the rest refundable (Q-2, {@link OrderServiceImpl#settleShipmentClosure}) - dated by this
     * transaction's clock (BE-32), the goods back as of the receipt's confirmation (Q-3). {@code ShipmentReturnSettled}
     * tells payment and invoicing after the commit. A case records what came back - each carton with the units counted
     * inside it, not its label (Q-18, BE-20) - and is CANCELLED at once: nothing of the shipment is owed, so there is
     * nothing for Sales to decide (closure {@code RECORDED_ON_RETURN}).</p>
     *
     * <p><b>Once per shipment</b> (L-I8). A shipment may come back in several receipts (BE-13): the first decides its
     * units; each later one adds its cartons to the shipment's case and changes nothing. A receipt seen again - a
     * replayed publication - adds nothing.</p>
     *
     * <p><b>An order from before RTM-RETURNED</b> (WF-05 Q-13 = a, BE-16) that still owes the shipment's units - held for
     * the failed delivery, its units owed again - gets an OPEN case: the decision path ({@link #cancelUndelivered}) is
     * its way out. Closing them here would decide for Sales.</p>
     *
     * @throws IllegalStateException when the order knows the shipment but not as RETURNED - the publication stays
     *         incomplete in the registry and is replayed at the next start, so a defect here is seen rather than lost
     */
    public void goodsReceived(ReturnedGoodsReceived event) {
        receive(event);
        // Round 3: the receipt may settle a redelivery trip's fee - LOST/DAMAGED, the order no longer waiting, its
        // follow-up case closed by the system - re-evaluated from the facts once everything above is written.
        reevaluateFees(event.orderId(), event.receivedBy(), event.receivedAt().truncatedTo(ChronoUnit.MICROS));
    }

    /**
     * The case was opened or moved: {@link com.stockflow.contracts.DeliveryFailureCaseChanged} (CHAT-HOP-DONG D11.3,
     * F14), inside this transaction, after the order's lock - the lock order is unchanged.
     */
    private void caseChanged(DeliveryFailureCase failure, Order order) {
        publisher.publishEvent(new com.stockflow.contracts.DeliveryFailureCaseChanged(Identifiers.newId(),
                failure.id(), order.id().value(), order.orderNumber().value(), order.customerId(),
                failure.status().name(), now()));
    }

    /** The order's redelivery fees where the facts of their trips put them now ({@code reevaluateTripFees}). */
    private void reevaluateFees(UUID orderId, UUID by, Instant at) {
        orders.findById(new OrderId(orderId)).ifPresent(order -> orderService.reevaluateTripFees(order, by, at));
    }

    private void receive(ReturnedGoodsReceived event) {
        if (event.shipmentId() == null) {
            throw new IllegalArgumentException("Return receipt %s is against no shipment".formatted(event.receiptNumber()));
        }
        Order order = orders.findByIdForUpdate(new OrderId(event.orderId())).orElseThrow(() ->
                new IllegalStateException("Return receipt %s names no order %s".formatted(event.receiptNumber(),
                        event.orderId())));
        List<DeliveryFailureCase.Carton> cartons = event.cartons().stream()
                .map(c -> new DeliveryFailureCase.Carton(c.lpn(), c.sku(), c.lotNumber(), c.unitsInside(),
                        cartonCondition(c))).toList();
        var existing = cases.findByShipment(event.shipmentId());
        // P7a (GT-30): a GT case reopened about a redelivery that failed again waits for that shipment's receipt; a late
        // receipt of a shipment it no longer answers only adds its cartons.
        if (existing.isPresent() && (!existing.get().awaitingReceipt()
                || (!existing.get().legacy() && !existing.get().awaitsReceiptOf(event.shipmentId())))) {
            // BE-13: a later receipt of the same shipment - or this one seen again. Its cartons join the case (each
            // LPN once); the shipment's units were dealt with at its first receipt.
            int added = cases.appendCartons(existing.get().id(), cartons);
            log.info("Order {}: return receipt {} of shipment {} adds {} carton(s) to its delivery failure case",
                    order.orderNumber(), event.receiptNumber(), event.shipmentId(), added);
            return;
        }
        OrderShipment shipment = order.shipments().stream().filter(s -> s.id().equals(event.shipmentId())).findFirst()
                .orElse(null);
        if (shipment == null) {
            // An order handed over whole, before shipments were recorded on the order (G4-Q3): its outcome is the
            // order's own (recordReturnedToOrigin) and there is no shipment of it for a case to be about. Historical
            // data only (WF-05 review F13): a shipment leaves whole only when its parcels record no contents, which
            // nothing packed since #136 does, so no current flow comes here. Such an order goes RETURNED with no
            // case, as it did before WF-05.
            log.warn("Order {}: return receipt {} is against shipment {}, which the order does not know; no delivery "
                    + "failure case is opened", order.orderNumber(), event.receiptNumber(), event.shipmentId());
            return;
        }
        if (shipment.status() == com.stockflow.order.api.OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            // P7a (03 §4.2, D5): the refused cartons of a delivery with exceptions came back into quarantine. The
            // shipment was delivered; nothing of it is owed again here - its shortfall is a card (P7b).
            log.info("Order {}: return receipt {} took back the refused cartons of shipment {}", order.orderNumber(),
                    event.receiptNumber(), event.shipmentId());
            return;
        }
        if (!shipment.isReturned()) {
            throw new IllegalStateException("Return receipt %s: shipment %s of order %s is %s, not RETURNED".formatted(
                    event.receiptNumber(), event.shipmentId(), order.orderNumber(), shipment.status()));
        }
        Instant goodsBackAt = event.receivedAt().truncatedTo(ChronoUnit.MICROS);
        DeliveryFailureCase failure = null;
        if (existing.isPresent()) {
            // Opened at the carrier's report (17 §4.15 step 62): the receipt completes it, whatever Sales decided since.
            failure = existing.get();
            failure.attachReceipt(event.receiptId(), event.receiptNumber(), event.warehouseId(), goodsBackAt);
            failure = cases.save(failure);
            cases.appendCartons(failure.id(), cartons);
        }
        // P7a: a GT case waiting for the customer still wants its goods (GT-6).
        boolean stillOpen = failure == null || failure.status() == DeliveryFailureCase.Status.OPEN
                || failure.status() == DeliveryFailureCase.Status.AWAITING_CUSTOMER;
        // BE-16: an order from before RTM-RETURNED still owes the shipment's units (they were owed again when it came
        // back, and Sales were to decide). Its case stays OPEN for that decision; nothing is closed here.
        boolean owedForDecision = order.owesUnitsOf(shipment.id());
        boolean awaitsSales = false;
        DeliveryFailureReason reason = shipment.failureReason();
        if (!owedForDecision && shipment.holdsUnits() && (reason == null || reason.waitsForSalesDecision())) {
            if (stillOpen && order.canAwaitDecision()) {
                // Redelivery spec R1: the units are owed again, the order held for Sales; nothing is settled.
                Order.HoldForDecision hold = order.awaitDecisionOnReturn(shipment.id(), goodsBackAt,
                        event.receivedBy());
                orderService.recordDeliveryFailureHold(order, hold, event.receivedBy(), goodsBackAt);
                owedForDecision = true;
                awaitsSales = true;
            } else {
                // Spec A2: a customer's claim owns the order's status; review C1: its rest was closed already - in both
                // the goods come back owed to nobody, as a record.
                log.warn("Order {} is {}: shipment {} came back ({}) but the order cannot wait for Sales' decision; "
                        + "its goods are settled at the receipt", order.orderNumber(), order.status(), shipment.id(),
                        reason == null ? "no reason" : reason);
            }
        }
        if (!owedForDecision) {
            Instant now = now();
            var closure = order.closeReturnedShipment(shipment.id(), goodsBackAt, now, event.receivedBy());
            if (closure.isPresent()) {
                orderService.settleShipmentClosure(order, closure.get(),
                        com.stockflow.payment.api.SettleShipmentReturnCommand.Cause.CARRIER_RETURN,
                        OrderServiceImpl.returnedShipmentNote(), event.receivedBy(), now);
                orderService.saveClosed(order);
            }
        }
        if (failure == null) {
            failure = cases.save(DeliveryFailureCase.open(Identifiers.newId(), event.orderId(), shipment.id(),
                    shipment.deliveryBatchId(), event.receiptId(), event.receiptNumber(), event.warehouseId(),
                    reason == null ? DeliveryFailureReason.OTHER : reason, shipment.failureNote(),
                    shipment.quantities(), cartons, goodsBackAt));
            caseChanged(failure, order);
        }
        if (awaitsSales) {
            Map<UUID, Integer> perCarton = new java.util.HashMap<>();
            order.lines().forEach(line -> perCarton.put(line.id(),
                    line.unitsPerCarton() == null ? 1 : line.unitsPerCarton()));
            if (!failure.inWholeCartons(perCarton)) {
                // Review stock M3: a defect upstream (a shipment leaves and comes back as whole cartons). Holding the
                // goods for the case never throws on it (ShippingWarehouseService.holdReturnedGoods); it is said here.
                log.warn("Order {}: shipment {} came back with units that are not whole cartons; only whole cartons are "
                        + "held for its case", order.orderNumber(), shipment.id());
            }
            log.info("Order {}: the goods of shipment {} came back on receipt {} ({}); its units are owed again and its "
                    + "delivery failure case waits for Sales", order.orderNumber(), shipment.id(),
                    event.receiptNumber(), reason == null ? "no reason" : reason);
            return;
        }
        if (owedForDecision) {
            log.warn("Order {}: shipment {} came back on receipt {} while its units are still owed (an order from "
                    + "before RTM-RETURNED); its delivery failure case waits for Sales", order.orderNumber(),
                    shipment.id(), event.receiptNumber());
            return;
        }
        // Nothing of the shipment is owed: its case is a record of what came back, closed at once by the system
        // (closure RECORDED_ON_RETURN) - or terminated by Sales already, which this receipt only completes.
        if (failure.status() == DeliveryFailureCase.Status.OPEN) {
            failure.cancel(CLOSED_BEFORE_RECEIVED, event.receivedBy(), goodsBackAt);
            cases.save(failure);
            caseChanged(failure, order);
        }
        // P7c (fixing P7a): the case opened at the failure held the order; with nothing left for Sales, the hold goes.
        orderService.followFailureHoldAfterReceipt(order.id().value(), event.receivedBy(), goodsBackAt);
        // WF-05 (team decision 2026-12-03): nobody delivers these goods again - what came back to the dispatch area
        // goes into quarantine (LOST / DAMAGED came back into quarantine already: nothing waits at dispatch).
        shippingWarehouses.quarantineReturnedAtDispatch(order.id().value(), List.of(failure), event.receivedBy());
        log.info("Order {}: the goods of shipment {} came back on receipt {}; its case records them, {}",
                order.orderNumber(), shipment.id(), event.receiptNumber(), failure.status());
        // Refunds made already: no refund record will come to move it on. Nothing made refundable: it does not move
        // (BE-45) and the nightly settlement closes it from where it is.
        followRefunds(order.id().value(), event.receivedBy());
    }

    /**
     * What a case keeps of a carton's state: what the warehouse noted, and - Q-18 - that it came back opened and was
     * not put into stock, or - 2026-12-03 - that the warehouse sent it into quarantine. Cut to the column's 500.
     */
    private static String cartonCondition(ReturnedGoodsReceived.Carton carton) {
        String condition = carton.condition() == null || carton.condition().isBlank() ? null : carton.condition().strip();
        if (!carton.enteredStock()) {
            condition = condition == null ? "NOT_STOCKED" : "NOT_STOCKED: " + condition;
        } else if (carton.sentToQuarantine()) {
            // WF-05 2026-12-03: in stock, but quarantined by the warehouse - not waiting at the dispatch area.
            condition = condition == null ? "QUARANTINED" : "QUARANTINED: " + condition;
        }
        return condition == null || condition.length() <= 500 ? condition : condition.substring(0, 500);
    }

    // ------------------------------------------------------------------ deciding

    /**
     * (a) Sales decide to deliver the goods again (redelivery spec R2a / R2b; 17 §4.15 step 64-65, D58 (3)-(4)): the
     * case is REDELIVERY with the cause Sales found, the mode, and the fee they entered - before VAT, required, 0
     * allowed - taxed at the STANDARD rate of today, fixed on the case. Nothing is charged now: the fee item is opened
     * when the goods are handed over again (spec A7, {@code OrderServiceImpl.recordHandover}), so a decision withdrawn
     * before the trip charges nothing.
     *
     * <p><b>A fee above 0</b> needs a cause of the customer's (G10, the domain refuses it otherwise) and a contract
     * that prints the failed-delivery clause (A6, owner-confirmed): a contract sent before the clause takes 0, and
     * anything more is an appendix signed outside the system.</p>
     *
     * <p><b>With the next batch</b> rides with the earliest batch of the order after the case's not released yet - the
     * one the dialog showed ({@link CaseView#nextBatch}); another means the schedule moved meanwhile. The warehouse
     * manager then releases both in one step ({@code OrderReleaseService}).</p>
     *
     * <p>The order leaves its DELIVERY_FAILED hold for PARTIALLY_FULFILLED once nothing else of it waits for a decision
     * ({@link #decisionsWait}, A12), and what of the goods is stock already is held for the case at once - the rest as
     * it is put away (the cases keep wanting it until released).</p>
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code DELIVERY_FAILURE_INVALID_TRANSITION}
     *         (not OPEN, or the order owes nothing of its shipment); {@code DELIVERY_FAILURE_NO_NEXT_BATCH};
     *         {@code DELIVERY_BATCH_NOT_NEXT}; {@code DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT}; {@code VALIDATION_FAILED}
     *         on {@code cause}, {@code redeliveryFee} or the note
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{to: 'REDELIVERY'}")
    public CaseView redeliver(UUID orderId, UUID caseId, Redeliver command, UUID by) {
        java.util.Objects.requireNonNull(command, "command");
        Order order = lock(orderId);
        DeliveryFailureCase failure = load(orderId, caseId);
        if (failure.status() == DeliveryFailureCase.Status.OPEN && failure.awaitingReceipt()) {
            // PR 1 opens the case at the carrier's report; delivering again waits for the goods to be seen and stocked
            // (ck_delivery_failure_case_receipt allows no REDELIVERY without a receipt). Terminating does not wait.
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_GOODS_NOT_RECEIVED, ("Order %s: the goods of the "
                    + "shipment are still on their way back; they are delivered again once received")
                    .formatted(order.orderNumber()));
        }
        if (failure.status() != DeliveryFailureCase.Status.OPEN || !order.owesUnitsOf(failure.shipmentId())) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s is %s%s: only a case waiting for Sales is delivered again").formatted(
                    failure.receiptNumber(), failure.status(), failure.status() == DeliveryFailureCase.Status.OPEN
                            ? " and order " + order.orderNumber() + " owes nothing of its shipment" : ""));
        }
        if (command.mode() == null) {
            throw fieldError("mode", "Say how the goods are delivered again: OWN_TRIP or WITH_NEXT_BATCH");
        }
        if (command.cause() == null) {
            throw fieldError("cause", "Deciding a delivery failure case records the cause Sales found");
        }
        java.math.BigDecimal fee = command.feeNet();
        if (fee == null || fee.signum() < 0 || fee.stripTrailingZeros().scale() > 0) {
            throw fieldError("redeliveryFee", "The redelivery fee is required: whole dong before VAT, 0 or more");
        }
        if (fee.signum() > 0 && command.cause().customerAttributable() && !replyDays.of(orderId).printed()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT, ("The contract of order %s was "
                    + "sent before the failed-delivery clause; its redelivery fee is 0 (an appendix signed outside the "
                    + "system charges more)").formatted(order.orderNumber()));
        }
        UUID travelsWith = null;
        if (command.mode() == RedeliveryMode.WITH_NEXT_BATCH) {
            if (command.travelsWithBatchId() == null) {
                throw fieldError("travelsWithBatchId", "A redelivery with the next batch names the batch it rides with");
            }
            // Review M1 / S2 (owner decision 2): only a batch that is not released, may be released now (nothing of the
            // order on its way out) and ships from the warehouse the goods came back to - else a trip of their own.
            com.stockflow.order.internal.domain.DeliveryBatch next = batches
                    .rideableAfter(order, failure.deliveryBatchId(), failure.warehouseId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_FAILURE_NO_NEXT_BATCH, ("Order %s has "
                            + "no delivery batch the goods of receipt %s can ride with now - none left to release, the "
                            + "one before it still on its way out, or it ships from another warehouse; deliver them on "
                            + "a trip of their own").formatted(order.orderNumber(), failure.receiptNumber())));
            if (!next.id().equals(command.travelsWithBatchId())) {
                throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s: the goods of receipt %s ride "
                        + "with delivery batch %d, the next not released").formatted(order.orderNumber(),
                        failure.receiptNumber(), next.seq()));
            }
            travelsWith = next.id();
        } else if (command.travelsWithBatchId() != null) {
            throw fieldError("travelsWithBatchId", "Only a redelivery with the next batch names the batch it rides with");
        }
        Instant now = now();
        java.math.BigDecimal rate = CarriageTax.rateOn(taxRates, now);
        java.math.BigDecimal net = fee.setScale(0, java.math.RoundingMode.UNNECESSARY);
        java.math.BigDecimal tax = net.signum() > 0 ? CarriageTax.taxOf(net, rate) : java.math.BigDecimal.ZERO;
        failure.redeliver(new DeliveryFailureCase.Redelivery(command.mode(), travelsWith, net, rate, tax),
                command.cause(), command.note(), by, now);
        cases.save(failure);
        caseChanged(failure, order);
        if (order.heldForDeliveryFailure() && !decisionsWait(order, cases.ofOrder(orderId))) {
            orderService.resumeAfterDeliveryFailure(orderId, command.note(), by, now);
        }
        shippingWarehouses.holdReturnedGoods(orderId);
        tellWarehouse(order, failure, travelsWith == null ? null
                : batches.batch(order, travelsWith).map(com.stockflow.order.internal.domain.DeliveryBatch::seq)
                .orElse(null), now);
        log.info("Order {}: the goods of receipt {} are delivered again ({}{}), cause {}, fee {} before VAT",
                order.orderNumber(), failure.receiptNumber(), command.mode(),
                travelsWith == null ? "" : " with batch " + travelsWith, command.cause(), net.toPlainString());
        return view(cases.find(caseId).orElseThrow());
    }

    // ------------------------------------------------------------------ deciding a GT case (P7a)

    /**
     * What Sales send to decide a GT case (contract {@code DecisionRequest}; 17 §4.15 step 64; GT-1 ... GT-7).
     *
     * @param version          the case's version as Sales read it. No redelivery fee (owner decision 18/12/2026):
     *                         the Accountant enters it afterwards ({@link #enterRedeliveryFee})
     */
    public record Decide(long version, DeliveryFailureDecision.FaultGroup faultGroup, String basisNote,
                         DeliveryFailureDecision.Kind decision, UUID travelsWithBatchId, UUID addressAmendmentId,
                         DeliveryFailureCase.TerminationBasis terminationBasis,
                         java.math.BigDecimal cancellationFee, com.stockflow.order.api.CancellationFeeBearer
                                 cancellationFeeBearer) {
    }

    private com.stockflow.payment.api.RedeliveryFees redeliveryFees;
    private com.stockflow.order.internal.repository.OrderAddressChangeJpaRepository addressChanges;

    private com.stockflow.order.internal.domain.SalesContractRepository contracts;

    @org.springframework.beans.factory.annotation.Autowired
    void contracts(com.stockflow.order.internal.domain.SalesContractRepository contracts) {
        this.contracts = contracts;
    }

    /**
     * P7b (14 BR-50): whether the order's contract lets a redelivery fee be charged - its fee clause, or for a contract
     * from before the term, whether it states the reply days (as {@code ordering.contract_charges_failed_delivery}).
     */
    private boolean chargesFailedDelivery(UUID orderId) {
        Boolean clause = contracts == null ? null : contracts.findLiveByOrderId(orderId)
                .map(com.stockflow.order.internal.domain.SalesContract::failedDeliveryFeeClause).orElse(null);
        return clause != null ? clause : replyDays.of(orderId).printed();
    }

    @org.springframework.beans.factory.annotation.Autowired
    void gtCollaborators(com.stockflow.payment.api.RedeliveryFees redeliveryFees,
                         com.stockflow.order.internal.repository.OrderAddressChangeJpaRepository addressChanges) {
        this.redeliveryFees = redeliveryFees;
        this.addressChanges = addressChanges;
    }

    /**
     * Sales decide a GT delivery failure case (P7a; 17 §4.15 step 64, §5.7): whose fault it was, on what basis, and one
     * of the five directions - under the order's lock, the case's version checked.
     *
     * <ul>
     *   <li>deliver again (separately, with the next batch, or to the address of an amendment in force) - once the goods
     *       are back (GT-3). For the customer's fault under a contract that prints the clause the decision expects a fee
     *       the Accountant enters later ({@link #enterRedeliveryFee}, owner decision 18/12/2026; Accounting hear of it
     *       after the commit); nothing waits for it. The warehouse then carries it out as any redelivery: a new
     *       shipment of the same order and batch.</li>
     *   <li>hold for the customer (customer's fault only, GT-6): AWAITING_CUSTOMER, no deadline;
     *       {@code HoldForCustomerDecided} tells payment the batch's installments fall due from today (TT-6, P8).</li>
     *   <li>terminate (customer's fault only, GT-7): AGREED at any time, NOTICE once the answer period passed; the rest of
     *       the order is closed as a closure of the rest - nothing delivered: RETURNED - and
     *       {@code FailedDeliveryTerminated} carries the cancellation fee for P8.</li>
     * </ul>
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code OPTIMISTIC_LOCK};
     *         {@code DELIVERY_FAILURE_INVALID_TRANSITION} (a legacy case, or one not waiting for a decision);
     *         {@code DELIVERY_FAILURE_GOODS_NOT_RECEIVED}; {@code DELIVERY_FAILURE_DECISION_NOT_ALLOWED};
     *         {@code DELIVERY_FAILURE_NOTICE_TOO_EARLY}; {@code DELIVERY_BATCH_NOT_NEXT}; {@code VALIDATION_FAILED} on a
     *         field
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{decision: #command.decision(), fault: #command.faultGroup()}")
    public CaseView decide(UUID orderId, UUID caseId, Decide command, UUID by, boolean onBehalf) {
        java.util.Objects.requireNonNull(command, "command");
        if (command.faultGroup() == null) {
            throw fieldError("faultGroup", "Say whose fault the failure was: the customer's or the seller's");
        }
        if (command.decision() == null) {
            throw fieldError("decision", "Choose what is done with the goods");
        }
        if (command.basisNote() == null || command.basisNote().isBlank() || command.basisNote().strip().length() > 1000) {
            throw fieldError("basisNote", "The basis of the decision is required, at most 1000 characters");
        }
        Order order = lock(orderId);
        DeliveryFailureCase failure = load(orderId, caseId);
        if (failure.version() != command.version()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Delivery failure case %s changed since it was read "
                    + "(version %d, now %d)").formatted(caseId, command.version(), failure.version()));
        }
        if (failure.legacy() || !failure.undecided()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is "
                    + "%s%s: only a case waiting for Sales or for the customer takes a decision").formatted(caseId,
                    failure.status(), failure.legacy() ? " (earlier design, read only)" : ""));
        }
        DeliveryFailureDecision.Kind kind = command.decision();
        Instant now = now();
        UUID travelsWith = null;
        boolean nextBatch = false;
        if (failure.goodsBack()) {
            nextBatch = batches.rideableAfter(order, failure.deliveryBatchId(), failure.warehouseId()).isPresent();
        }
        DeliveryFailureDecision.requireAllowed(kind, command.faultGroup(), failure.goodsBack(), nextBatch);
        if (kind == DeliveryFailureDecision.Kind.REDELIVER_WITH_NEXT_BATCH) {
            if (command.travelsWithBatchId() == null) {
                throw fieldError("travelsWithBatchId", "A redelivery with the next batch names the batch it rides with");
            }
            com.stockflow.order.internal.domain.DeliveryBatch next = batches
                    .rideableAfter(order, failure.deliveryBatchId(), failure.warehouseId()).orElseThrow();
            if (!next.id().equals(command.travelsWithBatchId())) {
                throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s: the goods ride with "
                        + "delivery batch %d, the next not released").formatted(order.orderNumber(), next.seq()));
            }
            travelsWith = next.id();
        } else if (command.travelsWithBatchId() != null) {
            throw fieldError("travelsWithBatchId", "Only a redelivery with the next batch names a batch");
        }
        if (kind == DeliveryFailureDecision.Kind.REDELIVER_NEW_ADDRESS) {
            if (command.addressAmendmentId() == null) {
                throw fieldError("addressAmendmentId", "A redelivery to a new address names the address amendment");
            }
            boolean ofOrder = addressChanges != null && addressChanges.findById(command.addressAmendmentId())
                    .filter(change -> change.getOrderId().equals(orderId)).isPresent();
            if (!ofOrder) {
                throw fieldError("addressAmendmentId", "No address amendment of this order in force with that id");
            }
        } else if (command.addressAmendmentId() != null) {
            throw fieldError("addressAmendmentId", "Only a redelivery to a new address names an amendment");
        }
        if ((kind == DeliveryFailureDecision.Kind.TERMINATE) != (command.terminationBasis() != null)) {
            throw fieldError("terminationBasis", "A termination, and only a termination, says AGREED or NOTICE");
        }
        if (kind != DeliveryFailureDecision.Kind.TERMINATE
                && (command.cancellationFee() != null || command.cancellationFeeBearer() != null)) {
            throw fieldError("cancellationFee", "Only a termination carries a cancellation fee");
        }
        if (command.cancellationFee() != null && (command.cancellationFee().signum() < 0
                || command.cancellationFee().stripTrailingZeros().scale() > 0)) {
            throw fieldError("cancellationFee", "The cancellation fee is whole dong, 0 or more");
        }
        if (command.cancellationFee() != null && command.cancellationFee().signum() > 0
                && command.cancellationFeeBearer() == null) {
            throw fieldError("cancellationFeeBearer", "A cancellation fee says who bears it");
        }
        java.math.BigDecimal rate = kind.redelivers() ? CarriageTax.rateOn(taxRates, now) : null;
        java.math.BigDecimal net = java.math.BigDecimal.ZERO;
        java.math.BigDecimal tax = java.math.BigDecimal.ZERO;
        // Owner decision 18/12/2026: Sales decide, the Accountant enters the fee - expected only for a redelivery of the
        // customer's fault under the clause (14 BR-50); the fee item opens at that entry, never here.
        boolean feeExpected = DeliveryFailureDecision.expectsFee(kind, command.faultGroup(),
                kind.redelivers() && command.faultGroup() == DeliveryFailureDecision.FaultGroup.CUSTOMER
                        && chargesFailedDelivery(orderId));
        DeliveryFailureDecision decision = new DeliveryFailureDecision(Identifiers.newId(),
                failure.nextDecisionSeq(), kind, command.faultGroup(), command.basisNote().strip(),
                command.terminationBasis(), travelsWith, command.addressAmendmentId(), command.cancellationFee(),
                command.cancellationFeeBearer() == null ? null : command.cancellationFeeBearer().name(), net, null,
                tax, null, null, by, now, onBehalf, null, null, null, feeExpected, null, null);
        switch (kind) {
            case REDELIVER_SEPARATE, REDELIVER_WITH_NEXT_BATCH, REDELIVER_NEW_ADDRESS -> {
                // The case's own fee columns stay 0 for a GT case: its decisions carry the fee (V20270421006100).
                failure.decideRedelivery(decision, new DeliveryFailureCase.Redelivery(kind.mode(), travelsWith, net,
                        rate, tax));
                cases.save(failure);
                caseChanged(failure, order);
                if (order.heldForDeliveryFailure() && !decisionsWait(order, cases.ofOrder(orderId))) {
                    orderService.resumeAfterDeliveryFailure(orderId, decision.basisNote(), by, now);
                }
                shippingWarehouses.holdReturnedGoods(orderId);
                tellWarehouse(order, failure, travelsWith == null ? null
                        : batches.batch(order, travelsWith).map(com.stockflow.order.internal.domain.DeliveryBatch::seq)
                        .orElse(null), now);
            }
            case HOLD_FOR_CUSTOMER -> {
                failure.decideHold(decision);
                cases.save(failure);
                caseChanged(failure, order);
                publisher.publishEvent(new com.stockflow.contracts.HoldForCustomerDecided(Identifiers.newId(), caseId,
                        decision.id(), orderId, order.orderNumber().value(), order.customerId(),
                        failure.deliveryBatchId(), com.stockflow.common.domain.BusinessCalendar.date(now), by, now));
            }
            case TERMINATE -> {
                failure.recordTermination(decision);
                cases.save(failure);
                // P7c (fixing P7a; contract A: cancellationFee >= 0): a fee of 0 is no fee - the closure takes none - and
                // the agreed amount's detail is the basis Sales wrote (Order.requireRemainderFee wants one).
                CancellationFee agreed = command.cancellationFee() == null || command.cancellationFee().signum() == 0
                        ? null
                        : new CancellationFee(command.cancellationFee(), "DELIVERY_FAILED", decision.basisNote(),
                        command.cancellationFeeBearer() == null
                                ? com.stockflow.order.api.CancellationFeeBearer.CUSTOMER
                                : command.cancellationFeeBearer());
                closeUndelivered(order, new Cancel(decision.basisNote(), agreed, null, command.terminationBasis()),
                        caseId, by);
                Order after = orders.findById(new OrderId(orderId)).orElseThrow();
                publisher.publishEvent(new com.stockflow.contracts.FailedDeliveryTerminated(Identifiers.newId(), caseId,
                        decision.id(), orderId, order.orderNumber().value(), order.customerId(),
                        command.terminationBasis().name(), command.cancellationFee(),
                        command.cancellationFeeBearer() == null ? null : command.cancellationFeeBearer().name(),
                        !after.deliveredSomething(), by, now));
            }
        }
        DeliveryFailureCase decided = cases.find(caseId).orElseThrow();
        publisher.publishEvent(new com.stockflow.contracts.DeliveryFailureDecided(Identifiers.newId(), caseId,
                decision.id(), decision.seq(), orderId, order.orderNumber().value(), order.customerId(),
                decided.failedShipmentId(), decided.deliveryBatchId(), kind.name(), command.faultGroup().name(), net,
                tax, null, decided.replyDueOn(), by, onBehalf, now));
        if (feeExpected) {
            publisher.publishEvent(new com.stockflow.contracts.CustomerFaultFeeAwaited(Identifiers.newId(),
                    com.stockflow.contracts.CustomerFaultFeeAwaited.Kind.REDELIVERY, orderId,
                    order.orderNumber().value(), caseId, decision.id(), now));
        }
        log.info("Order {}: delivery failure case {} decided {} ({} fault){}", order.orderNumber(), caseId, kind,
                command.faultGroup(), feeExpected ? ", its fee awaited from Accounting" : "");
        return view(decided);
    }

    /** The largest redelivery fee the Accountant may enter, before VAT: the address surcharge's ceiling. */
    private static final java.math.BigDecimal MAX_REDELIVERY_FEE = new java.math.BigDecimal("999999999999");

    /**
     * The Accountant enters the redelivery fee of a decision (owner decision 18/12/2026; 15 BR-35): before VAT, whole
     * dong, 0 allowed - once, on a decision in force that expects one, under the order's lock with the case's version
     * checked. VAT is the STANDARD rate of the entry day ({@code CarriageTax}); a fee above 0 opens its FAILED_TRIP_FEE
     * item now, due from now ({@code RedeliveryFees.charge}), which the decision names. Nothing of the redelivery waited
     * for it: it may be released, handed over or delivered already. Its invoice is the redelivery shipment's when that is
     * drawn after the entry, else the order's next goods invoice or its rest's ({@code DeliveredShipmentsService}).
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code NOT_FOUND} (no such decision);
     *         {@code OPTIMISTIC_LOCK}; {@code DELIVERY_FAILURE_FEE_NOT_EXPECTED}; {@code DELIVERY_FAILURE_FEE_ALREADY_ENTERED};
     *         {@code DELIVERY_FAILURE_INVALID_TRANSITION} (withdrawn, or a legacy case);
     *         {@code DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT}; {@code CONTRACT_FEE_ITEMS_EXHAUSTED};
     *         {@code VALIDATION_FAILED} on amount
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{decision: #decisionId, fee: #amount}")
    public CaseView enterRedeliveryFee(UUID orderId, UUID caseId, UUID decisionId, java.math.BigDecimal amount,
                                       long version, Set<UUID> warehouses, UUID by) {
        if (amount == null || amount.signum() < 0 || amount.stripTrailingZeros().scale() > 0
                || amount.compareTo(MAX_REDELIVERY_FEE) > 0) {
            throw fieldError("amount", "The redelivery fee is whole dong before VAT, 0 to 999 999 999 999");
        }
        Order order = lock(orderId);
        DeliveryFailureCase failure = load(orderId, caseId);
        if (warehouses != null && (failure.warehouseId() == null || !warehouses.contains(failure.warehouseId()))) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_CASE_NOT_FOUND, "No delivery failure case " + caseId
                    + " of order " + orderId);
        }
        requireNotCancelled(order);
        if (failure.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Delivery failure case %s changed since it was read "
                    + "(version %d, now %d)").formatted(caseId, version, failure.version()));
        }
        if (failure.legacy()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is of "
                    + "the earlier design, read only").formatted(caseId));
        }
        DeliveryFailureDecision decision = failure.decisions().stream().filter(d -> d.id().equals(decisionId))
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ("No decision %s on delivery "
                        + "failure case %s").formatted(decisionId, caseId)));
        decision.requireFeeOpen();
        java.math.BigDecimal net = amount.setScale(0, java.math.RoundingMode.UNNECESSARY);
        if (net.signum() > 0 && !chargesFailedDelivery(orderId)) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT, ("Order %s: a redelivery fee is "
                    + "charged only under a contract printing the failed-delivery clause").formatted(order.orderNumber()));
        }
        Instant now = now();
        java.math.BigDecimal rate = null;
        java.math.BigDecimal tax = java.math.BigDecimal.ZERO;
        UUID feeItem = null;
        if (net.signum() > 0) {
            rate = CarriageTax.rateOn(taxRates, now);
            tax = CarriageTax.taxOf(net, rate);
            // 15 BR-35: due when entered - an item of its own, opened now; the decision names it.
            feeItem = redeliveryFees.charge(new com.stockflow.payment.api.RedeliveryFees.ChargeRedelivery(orderId,
                    caseId, net, tax, by, now));
        }
        failure.enterFee(decisionId, net, rate, tax, feeItem, by, now);
        cases.save(failure);
        caseChanged(failure, order);
        log.info("Order {}: redelivery fee of decision {} of case {} entered: {} before VAT", order.orderNumber(),
                decision.seq(), caseId, net.toPlainString());
        return view(cases.find(caseId).orElseThrow());
    }

    /**
     * Decision of 19/12/2026: the Accountant enters no fee on a cancelled order (orders in every other status, completed
     * included, take it as before). Stated again by {@code ordering.check_delivery_failure_decision} and
     * {@code ordering.check_order_address_change_surcharge_entry}.
     *
     * @throws BusinessException 409 {@code ORDER_FEE_ENTRY_ORDER_CANCELLED}
     */
    static void requireNotCancelled(Order order) {
        if (order.status() == OrderStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.ORDER_FEE_ENTRY_ORDER_CANCELLED, ("Order %s is cancelled: no fee is "
                    + "entered on it").formatted(order.orderNumber()));
        }
    }

    /**
     * Accounting's worklist (owner decision 18/12/2026): the GT cases with a redelivery fee still to enter, oldest
     * decision first, at most 200; none of a cancelled order (decision of 19/12/2026).
     *
     * @param warehouses the caller's warehouse limit; null: none
     */
    @Transactional(readOnly = true)
    public List<CaseView> withFeePending(Set<UUID> warehouses, int limit) {
        if (warehouses != null && warehouses.isEmpty()) {
            return List.of();
        }
        Reads reads = new Reads();
        return cases.withFeePending(warehouses, Math.max(1, Math.min(limit, 200))).stream()
                .map(failure -> view(failure, reads)).toList();
    }

    /**
     * Sales withdraw the decision in force on a GT case (17 §5.7; contract {@code .../decisions/{id}/withdrawal}): a
     * redelivery only before its release ({@code DELIVERY_FAILURE_ALREADY_RELEASED}), a hold at any time; the case is
     * OPEN again; the order is not put on hold (17 BR-42, since V20270401001100 the case alone holds later batches
     * back). GT-44 (owner 14/12/2026): the redelivery fee the Accountant entered for the decision is cancelled in the same transaction ({@code RedeliveryFees.cancelWithdrawn}) - unpaid, it is no
     * longer owed; paid, what was paid is payable to the customer (refund or credit, as they choose) - and it is never
     * invoiced ({@code DeliveredShipmentsService}, {@code tg_einvoice_redelivery_fee_once}). Before its release the fee
     * is on no invoice: it is invoiced only with the trip that delivers again, or once that trip will not arrive.
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{withdrawn: #decisionId}")
    public CaseView withdrawDecision(UUID orderId, UUID caseId, UUID decisionId, String reason, long version, UUID by) {
        Order order = lock(orderId);
        DeliveryFailureCase failure = load(orderId, caseId);
        if (failure.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Delivery failure case %s changed since it was read "
                    + "(version %d, now %d)").formatted(caseId, version, failure.version()));
        }
        boolean wasRedelivery = failure.status() == DeliveryFailureCase.Status.REDELIVERY;
        Instant now = now();
        DeliveryFailureDecision withdrawn = failure.withdrawDecision(decisionId, reason, by, now);
        cases.save(failure);
        if (withdrawn.charged() && withdrawn.feeInstallmentId() != null) {
            // GT-44: after the decision's withdrawal is written - the payable of what was paid names it. A fee not
            // entered yet charges nothing, and is never entered afterwards (withdrawn).
            redeliveryFees.cancelWithdrawn(orderId, caseId, withdrawn.feeInstallmentId(), now);
        }
        caseChanged(failure, order);
        if (wasRedelivery) {
            // As D58's withdrawal: an OPEN case wants only its own cartons. The order is not held again
            // (holdAgainForDecision answers NONE since BR-42); the call keeps the hold trail in one place.
            shippingWarehouses.releaseBeyondWanted(order, failure);
            Order.HoldForDecision hold = order.holdAgainForDecision(failure.failedShipmentId(), now, by);
            orderService.recordDeliveryFailureHold(order, hold, by, now);
        }
        log.info("Order {}: decision {} of delivery failure case {} withdrawn", order.orderNumber(), decisionId, caseId);
        return view(cases.find(caseId).orElseThrow());
    }

    /** Audit D1: the warehouse managers hear of the decision to deliver again (in the decision's transaction). */
    private void tellWarehouse(Order order, DeliveryFailureCase failure, Integer batchSeq, Instant at) {
        BatchStockNotices notices = batchNotices == null ? null : batchNotices.getIfAvailable();
        if (notices != null) {
            notices.redeliveryDecided(order, failure.id(), failure.receiptNumber(), failure.warehouseId(), batchSeq,
                    at);
        }
    }

    private org.springframework.beans.factory.ObjectProvider<BatchStockNotices> batchNotices;

    /** The warehouse managers' notices (D1), read lazily: they read the releases, which read the cases. */
    @org.springframework.beans.factory.annotation.Autowired
    void batchNotices(org.springframework.beans.factory.ObjectProvider<BatchStockNotices> notices) {
        this.batchNotices = notices;
    }

    /**
     * Review C1 (owner decision 1): Sales withdraw a decision to deliver again before the warehouse released it -
     * REDELIVERY → OPEN, the decision cleared, nothing charged (the fee falls due only at a trip's outcome). The case
     * waits for Sales again: the order goes back on its DELIVERY_FAILED hold (another hold in force is suspended, as at
     * the receipt), and the goods held for it stay held - an OPEN case wants what came back too.
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code DELIVERY_FAILURE_INVALID_TRANSITION} for
     *         a case not decided to deliver again, released already (terminate it: its pick is withdrawn with the rest),
     *         or decided before PR 2; {@code VALIDATION_FAILED} for a blank note
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{to: 'OPEN', withdrawn: 'REDELIVERY'}")
    public CaseView withdrawRedelivery(UUID orderId, UUID caseId, String note, UUID by) {
        if (note == null || note.isBlank() || note.strip().length() > 1000) {
            throw fieldError("note", "Withdrawing a decision says why, in at most 1000 characters");
        }
        Order order = lock(orderId);
        DeliveryFailureCase failure = load(orderId, caseId);
        failure.withdrawRedelivery(now());
        cases.save(failure);
        caseChanged(failure, order);
        // Review round 2 N6: as OPEN the case wants only its own cartons put away - stock held beyond that for the
        // decision (substitutes first) goes back to the other orders.
        shippingWarehouses.releaseBeyondWanted(order, failure);
        Instant now = now();
        Order.HoldForDecision hold = order.holdAgainForDecision(failure.failedShipmentId(), now, by);
        orderService.recordDeliveryFailureHold(order, hold, by, now);
        log.info("Order {}: the decision to deliver again the goods of receipt {} was withdrawn ({}); the case waits for "
                + "Sales again", order.orderNumber(), failure.receiptNumber(), note.strip());
        return view(cases.find(caseId).orElseThrow());
    }

    private static BusinessException fieldError(String field, String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(new com.stockflow.common.api.FieldError(field, message, "Invalid")));
    }

    /**
     * (b) Sales terminate what was not delivered (17 §4.15 step 64 (c), §4.8 step 33, 15 §4.6 step 19a): the hold is
     * lifted and the rest of the order is closed in the same transaction, through the closure of the rest with its fee
     * (4B-9) - every undelivered unit of the order: the units that came back, those of shipments reported back whose
     * goods are still on their way (review C1: their units are closed now, and their receipt only books the goods in),
     * those never shipped, and the cartons labelled for later batches (review money M3: the warehouse cancels them as a
     * cancelled order's). Shipments still with the carrier are not stopped; one that comes back afterwards is a record
     * of goods owed to nobody, never a second hold or a second fee ({@code Order.canAwaitDecision}). The fee agreed for
     * the goods already made is kept; what was collected above the goods delivered and the fee becomes refundable, and
     * the accountant records the refund ({@code refund_record}). Every case of the order still undecided or not handed
     * over again is CANCELLED with it.
     *
     * <p>A decision may be recorded from the carrier's report on (17 §5.7: {@code Open → Cancelled} from the case's
     * first state, which starts at the report): the goods are then terminated before they are seen.</p>
     *
     * <p>A redelivery released to the warehouse and not handed over is withdrawn with it (WF-05 review F3; owner
     * decision 1, review money m2), picked or labelled already: the closure releases its allocations, keeps nothing
     * labelled, and fulfillment cancels its task, the goods picked going back through the put-back queue
     * ({@code RedeliveryWithdrawn}, {@code OrderRemainderClosed}). Nothing was charged for it.</p>
     *
     * <p>A termination by notice ({@code basis} NOTICE) waits for the goods to be back and the customer's answer period
     * to pass (review A1, {@link CaseView#noticeAllowed}); an agreed one may be made at any time.</p>
     *
     * <p>The order then shows its shipments: PARTIALLY_FULFILLED when some arrived, RETURNED when none did - from where
     * the nightly settlement moves it on once its refunds are made ({@link #followRefunds}).</p>
     *
     * <p>Redelivery spec r2, review lifecycle m1: deciding records, on every OPEN case it closes, the cause Sales found
     * for that case ({@code Cancel.cause} for this one, {@code Cancel.otherCauses} for the others - never one cause for
     * all), and on what footing they terminated ({@code Cancel.basis}, review item 9). The shipment's own reason stays as
     * the carrier gave it. The causes do not change what the fee may be; no shipping fee is waived (owner decision 18/12/2026
     * removed the WF-05 Q-19 waiver and with it open decision A1).</p>
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code DELIVERY_FAILURE_INVALID_TRANSITION}
     *         (the case closed);
     *         {@code DELIVERY_FAILURE_REST_NOT_CLOSABLE} (units still owed, the order on hold for another reason or
     *         packed); {@code VALIDATION_FAILED} for a fee when nothing is left to close, an OPEN case without its cause
     *         (field {@code cause} or {@code otherCauses}), a termination without its basis, or by notice too early
     *         (field {@code basis}); as
     *         {@code OrderService.closeRemainder} for the fee
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{to: 'CANCELLED'}")
    public CaseView cancelUndelivered(UUID orderId, UUID caseId, Cancel command, UUID by) {
        Order order = lock(orderId);
        DeliveryFailureCase failure = load(orderId, caseId);
        if (failure.status().isClosed()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION,
                    "Delivery failure case of receipt %s is %s and is not decided again".formatted(
                            failure.receiptNumber(), failure.status()));
        }
        if (failure.status() == DeliveryFailureCase.Status.OPEN && !awaitingDecision(order, failure)) {
            // Audit r2 lifecycle M-3: an OPEN case whose shipment the order owes nobody - opened before the legacy
            // check looked at the closure's value (a lost shipment found and brought back), or whose units a closure
            // of the rest took since - is a record of goods that came back, not a decision. Cancelling it closes it
            // and nothing else: closing the order's rest here would cancel a later batch still to ship.
            if (command.agreedFee() != null && command.agreedFee().amount().signum() > 0) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Order %s owes nothing of the shipment of "
                        + "receipt %s; no fee is kept on it").formatted(order.orderNumber(), failure.receiptNumber()));
            }
            failure.cancel(command.note(), command.cause(), command.basis(), by, now());
            cases.save(failure);
            caseChanged(failure, order);
            reevaluateFees(orderId, by, now());
            // WF-05 2026-12-03: its goods are owed to nobody - what waits at the dispatch area goes into quarantine.
            shippingWarehouses.quarantineReturnedAtDispatch(orderId, List.of(failure), by);
            log.info("Order {}: the delivery failure case of receipt {} recorded goods owed to nobody; closed",
                    order.orderNumber(), failure.receiptNumber());
            // Review lifecycle m2: the record may have been all that kept the DELIVERY_FAILED hold on.
            if (order.heldForDeliveryFailure() && !decisionsWait(order, cases.ofOrder(orderId))) {
                orderService.resumeAfterDeliveryFailure(orderId, command.note(), by, now());
            }
            followRefunds(orderId, by);
            return view(cases.find(caseId).orElseThrow());
        }
        closeUndelivered(order, command, caseId, by);
        log.info("Order {}: what the failed delivery of shipment {} left undelivered is terminated", order.orderNumber(),
                failure.shipmentId());
        return view(cases.find(caseId).orElseThrow());
    }

    /**
     * (c) Sales terminate what was not delivered while the order is held for a shipment that came back and no case of
     * it exists (WF-05 review F6.1) - a shipment reported back before cases opened at the report, whose goods were lost
     * on the way back or whose receipt the warehouse has not made. The same closure as {@link #cancelUndelivered}, the
     * same money rules, the note and the basis mandatory - it is the only record of why the order closed before its
     * goods were seen. Goods received back afterwards only book the goods in: the order decides nothing more
     * ({@code Order.canAwaitDecision}), and their case is a record ({@link #goodsReceived}).
     *
     * @return the order's cases afterwards, oldest first
     * @throws BusinessException {@code NOT_FOUND}; {@code DELIVERY_FAILURE_INVALID_TRANSITION} when the order is not
     *         held for a failed delivery, or every shipment that came back has its case (decide that case);
     *         {@code VALIDATION_FAILED} without a note; as {@link #cancelUndelivered} otherwise
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "order", resourceId = "#orderId",
            details = "{closed: 'UNDELIVERED_WITHOUT_CASE'}")
    public List<CaseView> cancelWithoutCase(UUID orderId, Cancel command, UUID by) {
        if (command.note() == null || command.note().isBlank() || command.note().strip().length() > 1000) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Cancelling without the goods received back says why, in at most 1000 characters");
        }
        Order order = lock(orderId);
        if (!order.heldForDeliveryFailure()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION,
                    "Order %s is %s, not held for a failed delivery".formatted(order.orderNumber(), order.status()));
        }
        if (uncased(order, cases.ofOrder(orderId)).isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Every shipment of order %s that "
                    + "came back has its delivery failure case; decide the case").formatted(order.orderNumber()));
        }
        closeUndelivered(order, command, null, by);
        log.info("Order {}: what was not delivered is terminated before the goods that came back were received",
                order.orderNumber());
        return cases.ofOrder(orderId).stream().map(this::view).toList();
    }

    /**
     * The termination both decisions share, on the locked order: goods still on their way back are taken in
     * ({@code Order.releaseReturnsOnTheirWay}), every case not closed is CANCELLED with its own cause, the rest of the
     * order is closed with the agreed fee - labelled cartons of later batches included - a released redelivery is
     * withdrawn from the warehouse, and a RETURNED order is offered to {@link #followRefunds}.
     *
     * <p>An order no longer held whose rest was closed already - nothing outstanding - only has its cases closed: there
     * is nothing for a fee to be kept on, so one is refused rather than dropped.</p>
     *
     * <p>An order that still owes units but is neither held for the failed delivery nor partly fulfilled - put on hold
     * for another reason, or packed - is refused (WF-05 review N1). Cancelling only its cases there would leave the units
     * owed with no case to deliver them, and cancelling across the other hold would decide that hold for whoever put it
     * on. The rest of an order is closed from PARTIALLY_FULFILLED only ({@code Order.closeRemainder}): the hold is
     * resolved first, as for any closure, and the cancellation is made then.</p>
     *
     * <p>It closes every undelivered unit of the order, later batches included, not only the failed shipment's (17
     * §4.15 step 64 (c), D58 (3c)).</p>
     *
     * @param named the case Sales decided on, whose cause is {@code Cancel.cause}; null when none is named
     */
    private void closeUndelivered(Order order, Cancel command, UUID named, UUID by) {
        UUID orderId = order.id().value();
        Instant now = now();
        List<DeliveryFailureCase> undecided = cases.ofOrder(orderId).stream()
                .filter(other -> !other.status().isClosed()).toList();
        requireCauses(undecided, command, named);
        if (command.basis() == null) {
            String message = "A termination says whether the customer agreed or the contract was terminated by notice";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new com.stockflow.common.api.FieldError("basis", message, "NotNull")));
        }
        if (command.basis() == DeliveryFailureCase.TerminationBasis.NOTICE && !noticeAllowed(order, undecided)) {
            // Review A1 (17 §4.15 step 66, the R4 clause): by notice only once the goods are back and the customer let
            // the answer period pass; an agreed termination may be made at any time.
            String message = "A termination by notice waits for the goods to be back and the customer's answer period "
                    + "to pass on every case it decides; terminate as agreed with the customer otherwise";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new com.stockflow.common.api.FieldError("basis", message, "NoticeTooEarly")));
        }
        // Owner decision 1 (review money m2): a redelivery released - picked, packed or labelled already - is withdrawn
        // with the termination: the closure keeps nothing labelled and fulfillment cancels its task, the goods picked
        // going to the put-back queue (OrderRemainderClosedListener, RedeliveryWithdrawn). Nothing was charged for it.
        List<DeliveryFailureCase> withdrawn = undecided.stream().filter(DeliveryFailureCase::released).toList();
        // Review C1 / M1: goods reported back and still on their way are terminated with the rest - their units close
        // now, and their receipt only books the goods in.
        if (!order.releaseReturnsOnTheirWay(now, by).isEmpty()) {
            orders.save(order);
        }
        boolean held = order.heldForDeliveryFailure();
        boolean restToClose = held
                || (order.status() == OrderStatus.PARTIALLY_FULFILLED && order.outstandingUnits() > 0);
        if (!restToClose && order.outstandingUnits() > 0) {
            // WF-05 review N1: owed units with no rest to close here - closing only the cases would strand them.
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_REST_NOT_CLOSABLE, ("Order %s is %s%s and still "
                    + "owes %d unit(s); %s before cancelling what was not delivered").formatted(order.orderNumber(),
                    order.status(), order.holdReason() == null ? "" : " (" + order.holdReason() + ")",
                    order.outstandingUnits(), order.status() == OrderStatus.ON_HOLD ? "resolve its hold"
                            : "let what is packed leave"));
        }
        if (!restToClose && command.agreedFee() != null && command.agreedFee().amount().signum() > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Order %s has nothing left to close; no fee is "
                    + "kept on it").formatted(order.orderNumber()));
        }
        for (DeliveryFailureCase each : undecided) {
            each.cancel(command.note(), command.causeOf(each, named), command.basis(), by, now);
            cases.save(each);
            caseChanged(each, order);
        }
        // Round 3: the follow-up cases just closed settle their trips' fees before the closure's money, so what is
        // refundable is worked out with them; what still waited is dropped once the closure leaves nothing to decide.
        orderService.reevaluateTripFees(order, by, now);
        if (held) {
            orderService.closeUndelivered(orderId, command.note(), command.agreedFee(), by, now);
        } else if (restToClose) {
            // Not held - goods terminated before their receipt, or the hold lifted by an earlier decision to deliver
            // again: the order is PARTIALLY_FULFILLED, and its rest is closed as a termination closes it.
            orderService.closeRemainderOfReturn(orderId, command.note(), command.agreedFee(), by, now);
        } else {
            // Nothing outstanding (checked above): its rest was closed before - cases left open by WF-05 review F1
            // before its fix - so only the cases close.
            log.info("Order {} is {} with nothing outstanding; only its delivery failure cases are cancelled",
                    order.orderNumber(), order.status());
        }
        // Round 3: a termination closes trips' follow-up cases for good and leaves no decision to wait for - every
        // redelivery fee of the order is settled from its facts now, after the closure's money.
        reevaluateFees(orderId, by, now);
        // After the closure released the allocations: fulfillment stops the task picking them.
        withdrawn.forEach(released -> publisher.publishEvent(new RedeliveryWithdrawn(orderId,
                order.orderNumber().value(), released.id(), by, now)));
        // WF-05 (team decision 2026-12-03): what came back and still waits at the dispatch area is delivered to nobody
        // now - into quarantine, after the closure let go of every hold on it.
        shippingWarehouses.quarantineReturnedAtDispatch(orderId, undecided, by);
        followRefunds(orderId, by);
    }

    /**
     * Review A1: whether a termination by notice may be made now on the order's cases still undecided - each OPEN, its
     * goods back and its answer period over ({@link CaseView#noticeAllowed}). A decision to deliver again was the
     * customer's answer; goods with no case are not back.
     */
    private boolean noticeAllowed(Order order, List<DeliveryFailureCase> undecided) {
        return noticeAllowed(order, undecided, replyDays.of(order.id().value()));
    }

    /**
     * The same rule the termination applies, so the case's {@code noticeAllowed} never says yes to a refusal (round 2
     * N7). Round 2 N5 (owner): Sales withdrawing a decision does not restart the period - it counts from the receipt;
     * round 5 R5-4 (owner): a ride the warehouse missed does ({@code DeliveryFailureCase.replyPeriodFrom}).
     */
    private boolean noticeAllowed(Order order, List<DeliveryFailureCase> undecided,
                                  FailedDeliveryReplyDays.ReplyDays days) {
        if (undecided.isEmpty() || !uncased(order, undecided).isEmpty()) {
            return false;
        }
        return undecided.stream().allMatch(c -> noticeAllowed(c, days));
    }

    private boolean noticeAllowed(DeliveryFailureCase failure, FailedDeliveryReplyDays.ReplyDays days) {
        if (!failure.legacy()) {
            // P7a (GT-7): by notice once the answer period from the first failure ended - the goods back or not.
            return failure.undecided() && com.stockflow.common.domain.BusinessCalendar.date(clock.instant())
                    .isAfter(failure.replyDueOn());
        }
        // Round 5 R5-4: counted from the receipt, or from a ride the warehouse missed (replyPeriodFrom).
        return failure.status() == DeliveryFailureCase.Status.OPEN && failure.replyPeriodFrom() != null
                && !failure.awaitingReceipt() && !days.dueAt(failure.replyPeriodFrom()).isAfter(clock.instant());
    }

    /**
     * Review lifecycle m1 / money m3: every OPEN case a termination decides has the cause Sales found for it - the case
     * named takes {@code cause}, every other its {@code otherCauses} entry - checked before anything changes.
     */
    private static void requireCauses(List<DeliveryFailureCase> undecided, Cancel command, UUID named) {
        for (DeliveryFailureCase each : undecided) {
            if (each.legacy() && each.status() == DeliveryFailureCase.Status.OPEN
                    && command.causeOf(each, named) == null) {
                String field = each.id().equals(named) ? "cause" : "otherCauses";
                String message = each.id().equals(named)
                        ? "Deciding a delivery failure case records the cause Sales found"
                        : "Order has another open delivery failure case (" + each.id() + "): its cause is recorded too";
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                        List.of(new com.stockflow.common.api.FieldError(field, message, "NotNull")));
            }
        }
    }

    /**
     * Whether Sales must decide {@code failure} (the case's {@code awaitingDecision}; the SQL work queue and reminders
     * read the same, {@code DeliveryFailureCasesAdapter.AWAITING_DECISION}): OPEN, and its goods either on their way back
     * or owed again on the order.
     */
    static boolean awaitingDecision(Order order, DeliveryFailureCase failure) {
        if (!failure.legacy()) {
            // P7a: a GT case waits for Sales from the failure on, its goods back or not.
            return failure.undecided();
        }
        if (failure.status() != DeliveryFailureCase.Status.OPEN) {
            return false;
        }
        OrderShipment shipment = order.shipments().stream().filter(s -> s.id().equals(failure.failedShipmentId()))
                .findFirst().orElse(null);
        return shipment != null && (shipment.awaitingReturnReceipt() || order.owesUnitsOf(shipment.id()));
    }

    /**
     * Sales closed a shipment as lost (Q-12, {@code LostShipmentClosures}) whose case was opened at the carrier's report:
     * its goods never came back, the loss was settled as the carrier's, and the case only records it - closed by the
     * system (closure {@code RECORDED_ON_RETURN}), in the closure's transaction.
     */
    public void closedAsLost(UUID shipmentId, UUID by, Instant at) {
        cases.findByShipment(shipmentId).filter(failure -> failure.status() == DeliveryFailureCase.Status.OPEN)
                .ifPresent(failure -> {
                    failure.cancel(CLOSED_BEFORE_RECEIVED, by, at);
                    cases.save(failure);
                    orders.findById(new OrderId(failure.orderId())).ifPresent(order -> caseChanged(failure, order));
                });
        // Review money M4 (owner decision 6b), round 3: a redelivery trip the carrier lost charges nothing.
        cases.findByRedeliveryShipment(shipmentId).stream().findFirst()
                .ifPresent(trip -> reevaluateFees(trip.orderId(), by, at));
    }

    // ------------------------------------------------------------------ after a cancellation

    /**
     * P9: whether a failed delivery's order still enters the refund branch. False since P8: kept as the one switch, so
     * the rule the branch followed - and its tests - stay readable beside the one that replaced it.
     */
    static final boolean LEGACY_REFUND_BRANCH = false;

    /**
     * <b>P9: no longer moves</b> ({@link #LEGACY_REFUND_BRANCH}; TT-8, TT-14) - what follows is the rule before 11/12/2026.
     * An order the carrier's returns or losses ended ({@code Order.endedByCarrier}) moved on once everything its
     * settlements made refundable is refunded (15 §4.5 step 17): REFUNDED when money went back and it was everything
     * the customer paid, nothing kept and nothing still owed; PARTIALLY_REFUNDED when money went back and a fee was
     * kept or is owed. From here the nightly settlement closes it after {@code close-after-days}, once it no longer owes
     * (a fee item not paid keeps it open). Called after the cancellation, after each refund recorded
     * ({@link ReturnedGoodsListener}), and by the nightly settlement for the orders both missed.
     *
     * <p><b>Nothing made refundable, nothing moves</b> (WF-05 Q-4 / BE-45; audit r2 contract M-6). An order none of whose
     * settlements made money refundable - nothing paid, or what was paid all owed still - was refunded nothing, and
     * "Hoàn một phần" at 0 đồng (review F8's rule) told staff and the order's history a refund that never happened. It
     * stays RETURNED or PARTIALLY_FULFILLED, what its shipments say, and the nightly settlement closes it from there
     * ({@code OrderSettlementService.close}, {@code Order.closeWithoutRefund}).</p>
     *
     * <p>A delivery failure case still OPEN keeps the order waiting only while it is a decision - its shipment's units
     * owed ({@code Order.owesUnitsOf}). One whose shipment the order owes nobody records goods that came back and holds
     * nothing back (audit r2 lifecycle M-3): before, such a case kept the order from settling for good.</p>
     *
     * <p>An order with a shipment DELIVERED is not one of them (WF-05 review F2): it went RETURNED through a return
     * request after a cancelled delivery failure left it DELIVERED, and the return request moves it
     * ({@code ReturnRequestService.followRefunds}) once it is decided - not this, while it may still be open.</p>
     *
     * <p><b>Held, nothing moves</b> (WF-05 Q-17; audit r3 LM-1): whatever the order's status, while Sales hold its
     * completion it waits here, quietly, and the release looks again. Before, only a PARTIALLY_FULFILLED order waited;
     * a RETURNED one went on and met {@code tg_order_completion_hold_respected}, which rolled back the refund listener,
     * the nightly step and the return receipt's own transaction alike.</p>
     *
     * @return whether the order moved
     */
    public boolean followRefunds(UUID orderId, UUID by) {
        Order order = orders.findByIdForUpdate(new OrderId(orderId)).orElse(null);
        if (order == null) {
            return false;
        }
        // RTM-RETURNED (owner 18-19/11): the carrier brought goods back, or lost them - the whole order (RETURNED,
        // nothing of it delivered) or part of it (PARTIALLY_FULFILLED, the other shipments delivered,
        // RTM-RETURNED-PARTIAL). An order RETURNED through a return request (RMA) has a shipment DELIVERED and is
        // ReturnRequestService.followRefunds's. WF-05 Q-7: only once their units are closed and settled - every return
        // receipt confirmed (deliveriesOver); before that nothing was made refundable, and "settled" would be a lie.
        if (!order.endedByCarrier()) {
            return false;
        }
        // WF-05 Q-17 (BE-05, L-I3): Sales hold the completion while a delivery of the order is verified, and a held
        // order goes into the refund branch by no path - from PARTIALLY_FULFILLED or from RETURNED, to REFUNDED or to
        // PARTIALLY_REFUNDED - as a customer's return's path refuses it too (ReturnRequestService.followReturns). The
        // order stays; releasing the hold follows it on (OrderCompletionHolds.release), and so does the nightly run.
        // Audit r3 LM-1: this was asked of PARTIALLY_FULFILLED only, while tg_order_completion_hold_respected refuses
        // RETURNED -> PARTIALLY_REFUNDED as well. A held order the carrier brought back whole - its one delivery
        // corrected to a failure, then returned - came here RETURNED, moved, and every refund event and every night
        // failed on the trigger, the receipt's own transaction included. One rule for both statuses now, the
        // database's (V20261224000100 states it for REFUNDED too). The hold is not lifted here: it is a decision Sales
        // made with a reason (Q-17), and the order shows COMPLETION_HELD among its blockers until they release it.
        if (candidates.completionHeld(orderId)) {
            log.info("Order {}: its completion is held; it stays {} until the hold is released", order.orderNumber(),
                    order.status());
            return false;
        }
        List<DeliveryFailureCase> ofOrder = cases.ofOrder(orderId);
        if (ofOrder.stream().anyMatch(c -> !c.status().isClosed()
                && (c.status() != DeliveryFailureCase.Status.OPEN || !c.legacy()
                    || order.owesUnitsOf(c.failedShipmentId())))) {
            return false;
        }
        var progress = payments.refundProgress(orderId);
        if (progress.refundable().signum() == 0) {
            log.debug("Order {}: its settlements made nothing refundable; it stays {} and closes from there",
                    order.orderNumber(), order.status());
            return false;
        }
        if (!progress.settled()) {
            return false;
        }
        if (!LEGACY_REFUND_BRANCH) {
            // P9 (kltn-docs 15 §4.5 step 17, BR-39; 17 §4.6 step 22; TT-8, TT-14): REFUNDED / PARTIALLY_REFUNDED are no
            // longer written - the refund is information on the order's payment. The order stays RETURNED or
            // PARTIALLY_FULFILLED and the nightly settlement closes it from there once nothing is left to refund
            // (OrderSettlementService.close, Order.closeWithoutRefund).
            log.debug("Order {}: refunded or kept as a credit; it stays {} and closes from there", order.orderNumber(),
                    order.status());
            return false;
        }
        // In full when it was everything the customer paid, with nothing still owed on the installments: a fee kept
        // (refundable below paid) or owed (owed above paid - a closure's fee item) makes it partial.
        var standing = payments.installmentStanding(orderId);
        boolean full = progress.refundable().compareTo(standing.paid()) >= 0
                && standing.total().compareTo(standing.paid()) <= 0;
        if (!order.refunded(full, by, now(), "DELIVERY_FAILED_SETTLED")) {
            return false;
        }
        orders.save(order);
        events.publishEventsOf(order);
        log.info("Order {}: its failed delivery is settled, now {}", order.orderNumber(), order.status());
        return true;
    }

    /**
     * Whether Sales hold the order's completion (WF-05 Q-17 = a, BE-05): the order then does not move into the refund
     * branch, by this path or a customer's return's ({@code ReturnRequestService.followReturns}, audit r2 lifecycle
     * L-1) - after PARTIALLY_REFUNDED a delivery it disputes could no longer be put right - and the release follows it
     * on ({@code OrderCompletionHolds.release}). Read in the caller's transaction, under the order's lock.
     */
    @Transactional(readOnly = true)
    public boolean completionHeld(UUID orderId) {
        return candidates.completionHeld(orderId);
    }

    // ------------------------------------------------------------------ reading

    /** The order's delivery failure cases, oldest first. */
    @Transactional(readOnly = true)
    public List<CaseView> ofOrder(UUID orderId) {
        return ofOrder(orderId, null);
    }

    /**
     * The same, of the cases whose goods came back to one of {@code warehouses} when it is not null - the rule
     * {@link #list(DeliveryFailureCase.Status, Set, int)} reads by, so that a warehouse manager sees the same cases in
     * the list and on the order (WF-05 review N5); empty: none.
     */
    @Transactional(readOnly = true)
    public List<CaseView> ofOrder(UUID orderId, Set<UUID> warehouses) {
        orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        Reads reads = new Reads();
        return cases.ofOrder(orderId).stream()
                .filter(failure -> warehouses == null || warehouses.contains(failure.warehouseId()))
                .map(failure -> view(failure, reads)).toList();
    }

    /**
     * The orders RETURNED by a cancellation of their undelivered goods, oldest first, the first {@code skip} left out:
     * what the nightly settlement offers {@link #followRefunds}.
     */
    @Transactional(readOnly = true)
    public List<UUID> settlementCandidates(int skip, int limit) {
        return cases.ordersReturnedByCancellation(skip, limit);
    }

    /**
     * The cases in {@code status} (any when null), changed last first (WF-05, SORT-COL-0303), at most {@code limit}: since WF-05 most cases are
     * records the system closed, and the newest matter.
     */
    @Transactional(readOnly = true)
    public List<CaseView> list(DeliveryFailureCase.Status status, int limit) {
        return list(status, null, limit);
    }

    /**
     * The same, of the cases whose goods came back to one of {@code warehouses} when it is not null (a warehouse
     * manager's: {@code OrderWarehouseVisibility.limitOf}); empty: none.
     */
    @Transactional(readOnly = true)
    public List<CaseView> list(DeliveryFailureCase.Status status, Set<UUID> warehouses, int limit) {
        return list(status, warehouses, null, limit);
    }

    /**
     * The same, of the cases of orders of one of {@code customers} when it is not null (role screens Q-6: the customers
     * the caller owns or covers today); empty: none, without a read.
     */
    @Transactional(readOnly = true)
    public List<CaseView> list(DeliveryFailureCase.Status status, Set<UUID> warehouses, Set<UUID> customers,
                               int limit) {
        return list(status, warehouses, customers, false, limit);
    }

    /**
     * The same, kept to the cases past their answer day when {@code overdue} (redelivery spec R3: the work queue's
     * "Quá hạn trả lời") - OPEN, the order owing the shipment's units, the contract's days (or the configured default)
     * over. The days are counted as {@link FailedDeliveryReplyDays} counts them for each case's {@code overdue}.
     */
    @Transactional(readOnly = true)
    public List<CaseView> list(DeliveryFailureCase.Status status, Set<UUID> warehouses, Set<UUID> customers,
                               boolean overdue, int limit) {
        if (customers != null && customers.isEmpty()) {
            return List.of();
        }
        Reads reads = new Reads();
        return cases.list(status, warehouses, customers, overdueFilter(overdue), Math.max(1, Math.min(limit, 200)))
                .stream().map(failure -> view(failure, reads)).toList();
    }

    /**
     * How many cases {@link #list(DeliveryFailureCase.Status, Set, Set, int)} keeps under the same filters, without
     * its cap (role screens Q-7): a work-queue tile counts what the capped list cannot.
     */
    @Transactional(readOnly = true)
    public long count(DeliveryFailureCase.Status status, Set<UUID> warehouses, Set<UUID> customers) {
        return count(status, warehouses, customers, false);
    }

    /**
     * WF-05 redelivery review round 3: the cases owing a customer back what was paid on a redelivery fee item cancelled
     * since - the figure is recorded on the case ({@code DeliveryFailureCase.feeRefundOwed}); Accounting refunds it by
     * hand (no settlement makes it refundable on the order's refund) and reads this list to do so.
     */
    @Transactional(readOnly = true)
    public List<CaseView> withRefundOwed(Set<UUID> warehouses, Set<UUID> customers, int limit) {
        if (customers != null && customers.isEmpty() || warehouses != null && warehouses.isEmpty()) {
            return List.of();
        }
        Reads reads = new Reads();
        return cases.withRefundOwed(warehouses, customers, Math.max(1, Math.min(limit, 200))).stream()
                .map(failure -> view(failure, reads)).toList();
    }

    /** Round 4 R4-4: what Accounting send when they refunded what a case owed back. */
    public record FeeRefund(java.math.BigDecimal amount, java.time.LocalDate refundedOn, String reference, String note) {
    }

    /**
     * Round 4 R4-4: Accounting refunded the customer what a case owed back (the redelivery fee paid and then dropped),
     * outside the system - recorded once, for the whole figure, and the case owes nothing more
     * ({@code DeliveryFailureCase.recordFeeRefund}); the worklist no longer lists it. Under the order's lock. The refund
     * row is written before the case: the database lets the figure fall only with such a row of this transaction.
     * Round 5 m5-4: within the caller's warehouses as the worklist, and never dated before the trip whose fee it gives
     * back was handed over.
     *
     * @param warehouses the caller's warehouse limit; null: none
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND} (also another warehouse's case);
     *         {@code VALIDATION_FAILED} on amount (not the whole figure owed, or nothing owed), refundedOn (in the
     *         future, or before the trip) or reference (blank)
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{feeRefund: #refund.amount()}")
    public CaseView recordFeeRefund(UUID orderId, UUID caseId, FeeRefund refund, Set<UUID> warehouses, UUID by) {
        java.util.Objects.requireNonNull(refund, "refund");
        if (refund.reference() == null || refund.reference().isBlank() || refund.reference().strip().length() > 100) {
            throw fieldError("reference", "The refund names its bank reference or voucher, in at most 100 characters");
        }
        if (refund.refundedOn() == null
                || refund.refundedOn().isAfter(com.stockflow.common.domain.BusinessCalendar.date(clock.instant()))) {
            throw fieldError("refundedOn", "The day the refund was made, today or before");
        }
        lock(orderId);
        DeliveryFailureCase failure = loadWithin(orderId, caseId, warehouses);
        if (failure.redeliveredAt() != null && refund.refundedOn()
                .isBefore(com.stockflow.common.domain.BusinessCalendar.date(failure.redeliveredAt()))) {
            throw fieldError("refundedOn", "A refund of this fee is made after the trip it was charged for");
        }
        failure.recordFeeRefund(refund.amount());
        Instant now = now();
        cases.recordFeeRefund(new DeliveryFailureCases.FeeRefund(Identifiers.newId(), caseId, refund.amount(),
                refund.refundedOn(), refund.reference().strip(), refund.note() == null || refund.note().isBlank()
                        ? null : refund.note().strip(), by, now));
        cases.save(failure);
        log.info("Delivery failure case {}: redelivery fee refund {} recorded ({})", caseId,
                refund.amount().toPlainString(), refund.reference().strip());
        return view(cases.find(caseId).orElseThrow());
    }

    /**
     * Round 5 m5-3: Accounting void a redelivery fee refund recorded by mistake - never deleted: a void row with why,
     * and the case owes its amount back again, listed on the worklist. Audited. A refund already voided is not voided
     * twice.
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code NOT_FOUND} for a refund not of this case;
     *         {@code CONFLICT} for one voided already; {@code VALIDATION_FAILED} on reason
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "delivery-failure-case", resourceId = "#caseId",
            details = "{feeRefundVoided: #refundId}")
    public CaseView voidFeeRefund(UUID orderId, UUID caseId, UUID refundId, String reason, Set<UUID> warehouses,
                                  UUID by) {
        if (reason == null || reason.isBlank() || reason.strip().length() > 500) {
            throw fieldError("reason", "Voiding a refund says why, in at most 500 characters");
        }
        lock(orderId);
        DeliveryFailureCase failure = loadWithin(orderId, caseId, warehouses);
        DeliveryFailureCases.FeeRefund refund = cases.feeRefundsOf(caseId).stream()
                .filter(r -> r.id().equals(refundId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No refund " + refundId + " of the case"));
        if (refund.voidedAt() != null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Refund %s was voided on %s".formatted(refundId,
                    refund.voidedAt()));
        }
        failure.voidFeeRefund(refund.amount());
        cases.voidFeeRefund(refundId, reason.strip(), by, now());
        cases.save(failure);
        log.info("Delivery failure case {}: redelivery fee refund {} voided ({})", caseId, refundId, reason.strip());
        return view(cases.find(caseId).orElseThrow());
    }

    /** Round 5 m5-3: the refunds recorded for a case, voided ones included, oldest first. */
    @Transactional(readOnly = true)
    public List<DeliveryFailureCases.FeeRefund> feeRefunds(UUID orderId, UUID caseId, Set<UUID> warehouses) {
        loadWithin(orderId, caseId, warehouses);
        return cases.feeRefundsOf(caseId);
    }

    /** A case of the order within the caller's warehouses (null: no limit); another's is not found. */
    private DeliveryFailureCase loadWithin(UUID orderId, UUID caseId, Set<UUID> warehouses) {
        DeliveryFailureCase failure = load(orderId, caseId);
        if (warehouses != null && !warehouses.contains(failure.warehouseId())) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_CASE_NOT_FOUND,
                    "No delivery failure case " + caseId + " on order " + orderId);
        }
        return failure;
    }

    /** The same, kept to the cases past their answer day when {@code overdue}, as the list keeps them. */
    @Transactional(readOnly = true)
    public long count(DeliveryFailureCase.Status status, Set<UUID> warehouses, Set<UUID> customers,
                      boolean overdue) {
        if (customers != null && customers.isEmpty()) {
            return 0;
        }
        return cases.count(status, warehouses, customers, overdueFilter(overdue));
    }

    private DeliveryFailureCases.Overdue overdueFilter(boolean overdue) {
        return overdue ? new DeliveryFailureCases.Overdue(clock.instant(), replyDays.defaultDays()) : null;
    }

    // ------------------------------------------------------------------ helpers

    private CaseView view(DeliveryFailureCase failure) {
        return view(failure, new Reads());
    }

    /**
     * Review A7: what several cases of one order share - the order and its contract's answer days - read once per order
     * for a list, not once per case.
     */
    private final class Reads {
        private final Map<UUID, Order> orders = new java.util.HashMap<>();
        private final Map<UUID, FailedDeliveryReplyDays.ReplyDays> days = new java.util.HashMap<>();

        Order order(UUID orderId) {
            return orders.computeIfAbsent(orderId, id -> DeliveryFailureService.this.orders.findById(new OrderId(id))
                    .orElseThrow());
        }

        FailedDeliveryReplyDays.ReplyDays days(UUID orderId) {
            return days.computeIfAbsent(orderId, replyDays::of);
        }

        private final Map<UUID, List<DeliveryFailureCase>> undecided = new java.util.HashMap<>();

        /** The order's cases not closed, as a termination would decide them. */
        List<DeliveryFailureCase> undecided(UUID orderId) {
            return undecided.computeIfAbsent(orderId, id -> cases.ofOrder(id).stream()
                    .filter(c -> !c.status().isClosed()).toList());
        }
    }

    private CaseView view(DeliveryFailureCase failure, Reads reads) {
        Order order = reads.order(failure.orderId());
        Map<UUID, Integer> held = failure.status().isClosed() ? Map.of() : shippingWarehouses.heldUnitsOf(failure);
        boolean ready = failure.awaitingRelease() && failure.units().entrySet().stream()
                .allMatch(wanted -> held.getOrDefault(wanted.getKey(), 0) >= wanted.getValue());
        // R3 / R4: the answer period and whether the contract prints it.
        // The answer period counts from the receipt (17 §4.15 step 66): while the goods are on their way it has days but
        // no end yet.
        boolean awaiting = awaitingDecision(order, failure);
        FailedDeliveryReplyDays.ReplyDays days = reads.days(order.id().value());
        Instant due = awaiting && failure.replyPeriodFrom() != null ? days.dueAt(failure.replyPeriodFrom()) : null;
        // Redelivery spec PR 2: what the decision dialog offers, read only for a case that waits for it - the next batch
        // only while the goods could ride with it now (review M1 / S2, owner decision 2).
        NextBatch next = !awaiting || failure.awaitingReceipt() ? null
                : batches.rideableAfter(order, failure.deliveryBatchId(), failure.warehouseId())
                .map(b -> new NextBatch(b.id(), b.seq(), b.windowStart(), b.windowEnd())).orElse(null);
        List<String> options = new java.util.ArrayList<>();
        if (!failure.legacy()) {
            // P7a: the answer period runs from the first failure (GT-4); what may be decided follows the goods and the
            // batches left, for either fault (the dialog narrows it once Sales pick one).
            Instant gtDue = failure.replyDueOn() == null ? null : failure.replyDueOn().plusDays(1)
                    .atStartOfDay(com.stockflow.common.domain.BusinessCalendar.ZONE).toInstant();
            if (awaiting) {
                DeliveryFailureDecision.allowed(null, failure.goodsBack(), next != null).stream().map(Enum::name)
                        .forEach(options::add);
            }
            UUID rides = failure.redelivery() == null ? null : failure.redelivery().travelsWithBatchId();
            boolean overdue = failure.overdue(com.stockflow.common.domain.BusinessCalendar.date(clock.instant()));
            boolean terminated = failure.closedReason() == DeliveryFailureCase.ClosedReason.TERMINATED;
            return new CaseView(failure, order.orderNumber().value(), order.customerId(), order.status(), held, ready,
                    // P7b (14 BR-50): the dialog's "may a fee be charged" is the rule decide() applies.
                    awaiting, days.days(), gtDue, overdue, chargesFailedDelivery(order.id().value()), next,
                    rides == null ? null : batches.batch(order, rides)
                            .map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null),
                    options, awaiting && noticeAllowed(failure, days),
                    terminated ? order.lastClosureFeeAmount() : null, terminated ? order.lastClosureFeeBearer() : null,
                    false, shipmentCodes(order), batches.batch(order, failure.deliveryBatchId())
                            .map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null),
                    amendments(order.id().value()));
        }
        if (awaiting && failure.awaitingReceipt()) {
            // The goods are on their way back: Sales may terminate now; delivering again waits for the receipt.
            options.add(TERMINATE);
        } else if (awaiting) {
            options.add(OWN_TRIP);
            if (next != null) {
                options.add(WITH_NEXT_BATCH);
            }
            options.add(TERMINATE);
        } else if (failure.status() == DeliveryFailureCase.Status.OPEN
                || failure.status() == DeliveryFailureCase.Status.REDELIVERY) {
            // A stray OPEN record, or a redelivery not handed over yet - picked or not (owner decision 1): terminating
            // withdraws it. One not released may also be withdrawn back to OPEN (POST .../redelivery-withdrawal).
            if (failure.awaitingRelease() && failure.redelivery() != null) {
                options.add(WITHDRAW);
            }
            options.add(TERMINATE);
        }
        UUID travelsWith = failure.redelivery() == null ? null : failure.redelivery().travelsWithBatchId();
        Integer travelsWithSeq = travelsWith == null ? null
                : batches.batch(order, travelsWith).map(com.stockflow.order.internal.domain.DeliveryBatch::seq)
                        .orElse(null);
        // Review A7 (17 §1: "phí huỷ kèm bên chịu phí"): a case Sales terminated shows the fee the closure kept.
        boolean terminated = failure.status() == DeliveryFailureCase.Status.CANCELLED
                && failure.terminationBasis() != null;
        return new CaseView(failure, order.orderNumber().value(), order.customerId(), order.status(), held, ready,
                awaiting, awaiting ? days.days() : null, due, due != null && !due.isAfter(clock.instant()),
                days.printed(), next, travelsWithSeq, options,
                awaiting && noticeAllowed(order, reads.undecided(order.id().value()), days),
                terminated ? order.lastClosureFeeAmount() : null, terminated ? order.lastClosureFeeBearer() : null,
                // WF-05 2026-12-03: released straight to the carton check, and not handed over yet.
                failure.released() && cases.straightToCheck(List.of(failure.id())).contains(failure.id()));
    }

    /** P7a: the order's address changes, oldest first - each one in force once recorded. */
    private List<AddressAmendment> amendments(UUID orderId) {
        if (addressChanges == null) {
            return List.of();
        }
        return addressChanges.findByOrderIdOrderByChangedAtAscIdAsc(orderId).stream().map(change -> {
            var a = change.getNewAddress();
            String line = java.util.stream.Stream.of(a.getRecipientName(), a.getLine1(), a.getLine2(), a.getWardName(),
                            a.getProvinceName()).filter(part -> part != null && !part.isBlank())
                    .collect(java.util.stream.Collectors.joining(", "));
            return new AddressAmendment(change.getId(), line, change.getChangedAt());
        }).toList();
    }

    /** The codes of the order's shipments, by id. */
    private static Map<UUID, String> shipmentCodes(Order order) {
        Map<UUID, String> codes = new java.util.HashMap<>();
        order.shipments().forEach(s -> {
            if (s.carriage() != null && s.carriage().shipmentCode() != null) {
                codes.put(s.id(), s.carriage().shipmentCode());
            }
        });
        return codes;
    }

    /**
     * What still waits for Sales on the order (WF-05 review F1): a case OPEN, or a shipment that came back, whose units
     * the order still owes, with no case yet - its return receipt is still to be made. While anything waits the
     * DELIVERY_FAILED hold stays: lifting it would let the order's next batch go before that decision.
     */
    private static boolean decisionsWait(Order order, List<DeliveryFailureCase> ofOrder) {
        return ofOrder.stream().anyMatch(c -> c.status() == DeliveryFailureCase.Status.OPEN || c.undecided())
                || !uncased(order, ofOrder).isEmpty();
    }

    /** The order's shipments that came back, still owed, with no delivery failure case yet. */
    private static List<OrderShipment> uncased(Order order, List<DeliveryFailureCase> ofOrder) {
        Set<UUID> cased = new java.util.HashSet<>();
        ofOrder.forEach(c -> {
            cased.add(c.shipmentId());
            cased.add(c.failedShipmentId());
        });
        return order.shipments().stream()
                .filter(s -> s.isReturned() && !cased.contains(s.id()) && order.owesUnitsOf(s.id())).toList();
    }

    private Order lock(UUID orderId) {
        return orders.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
    }

    private DeliveryFailureCase load(UUID orderId, UUID caseId) {
        return cases.find(caseId).filter(failure -> failure.orderId().equals(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_FAILURE_CASE_NOT_FOUND,
                        "No delivery failure case " + caseId + " on order " + orderId));
    }

    /** Microseconds, as the database keeps them. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
