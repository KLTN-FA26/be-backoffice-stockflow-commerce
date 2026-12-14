package com.stockflow.order.api;

import com.stockflow.common.api.PageResponse;

import java.util.Optional;
import java.util.UUID;

/**
 * THE public API of the order module.
 *
 * <p>Narrow on purpose. Other modules need to look an order up and move it along; they do not need
 * to add a line, change an address or transition a status, so those are not here. Every method
 * added to this interface is a coupling point that can never be removed without touching every
 * caller.</p>
 */
public interface OrderService {

    Optional<OrderSummary> findById(UUID orderId);

    /**
     * The orders of {@code orderIds} that exist, by id, read together (a page of a driver's stops, 09 §2): one read per
     * chunk of orders, not one per order. An unknown id is left out.
     */
    default java.util.Map<UUID, OrderSummary> findAllById(java.util.Collection<UUID> orderIds) {
        java.util.Map<UUID, OrderSummary> found = new java.util.LinkedHashMap<>();
        new java.util.LinkedHashSet<>(orderIds).forEach(id -> findById(id).ifPresent(o -> found.put(id, o)));
        return found;
    }

    /**
     * Cancel an order and release whatever stock it was holding; {@code OrderCancelled} tells payment,
     * fulfillment and production (SCRUM-460).
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_NOT_CANCELLABLE} from SHIPPED on
     */
    OrderSummary cancel(UUID orderId, CancelOrderCommand command);

    /** {@link #cancel(UUID, CancelOrderCommand)} with a free-text reason, read by {@link CancelOrderCommand#fromText}. */
    void cancel(UUID orderId, String reason);

    /**
     * A customer cancelling their own order: at once while nothing has been released, otherwise as a
     * request Sales decides (kltn-docs 17 §2, §4.4). {@code customerId} is the customer profile id
     * that orders are stored under, not the sign-in id, so the ownership check is made here
     * explicitly rather than through the ambient data scope (which compares against the sign-in id).
     *
     * @param requestedBy the signed-in user, recorded on a request
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED} for a reason that is not the
     *         customer's to give ({@link CancellationReasonCode#customerMayGive}); {@code NOT_FOUND} if the order is not
     *         this customer's, so the existence of another customer's order is not revealed;
     *         {@code ORDER_CANCELLATION_REQUEST_PENDING} when a request is already waiting
     */
    CancellationOutcome cancelOwn(UUID orderId, UUID customerId, CancellationReasonCode reasonCode, String note,
                                  UUID requestedBy);

    // ---- the warehouse and the carrier (G3-2). Every method joins the caller's transaction, takes the order's row
    // lock and is idempotent when the order is already where the call would take it (architecture decision A1).

    /**
     * The warehouse starts picking: READY_TO_FULFILL → PICKING (kltn-docs 17 §4.2 step 6). An order already picking,
     * packed or partly shipped is left alone.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}; {@code ORDER_INVALID_TRANSITION} from
     *         any other status
     */
    OrderSummary startPicking(UUID orderId, UUID by);

    /**
     * Everything still to ship is packed: READY_TO_FULFILL (printed goods only), PICKING or PARTIALLY_FULFILLED with
     * nothing handed over yet → PACKED (kltn-docs 08, 17 §5). Once a part of the order was handed over - an earlier
     * delivery batch, or the part a partial completion shipped - it stays PARTIALLY_FULFILLED until its last handover
     * (17 §4.5; owner decision WF4-PF-NEXT, 2026-11-13). Also records that a package was completed (the cancellation
     * rules read it).
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_CANCELLED}; {@code ORDER_INVALID_TRANSITION},
     *         also while the order is ON_HOLD
     */
    OrderSummary markPacked(UUID orderId, UUID by);

    /**
     * Part of what the order wants now is packed - the check station completed in part, the order allowing it (kltn-docs
     * 08 §4.4 step 8; owner decision WF4-PF-STATUS, 2026-11-12): READY_TO_FULFILL / PICKING → PARTIALLY_FULFILLED at
     * once; an order already PARTIALLY_FULFILLED stays so. Also records that a package was completed (the cancellation
     * rules read it). Joins the caller's transaction and takes the order's row lock. Idempotent.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_CANCELLED}; {@code ORDER_INVALID_TRANSITION},
     *         also while the order is ON_HOLD
     */
    OrderSummary markPartlyPacked(UUID orderId, UUID by);

    /**
     * Everything handed to the carrier at once, no shipment recorded on the order: PACKED → SHIPPED (09 BR-03).
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_BALANCE_NOT_PAID} when money due before the
     *         goods leave has not all arrived (G3-Q4); {@code ORDER_DELIVERY_VIA_SHIPMENT} for an order with shipments
     */
    OrderSummary markShipped(UUID orderId, java.time.Instant handedOverAt, UUID by);

    /**
     * A shipment of the order was handed to the carrier (09 §4.1 step 3; split shipments, G4-Q3): PICKING / PACKED /
     * PARTIALLY_FULFILLED → PARTIALLY_FULFILLED while units are left, → SHIPPED once every unit is shipped or closed.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_BALANCE_NOT_PAID};
     *         {@code ORDER_SHIPMENT_QUANTITY_EXCEEDED}; {@code ORDER_SHIPMENT_CONFLICT} when the same shipment id comes
     *         with other units; {@code ORDER_INVALID_TRANSITION}, also while ON_HOLD; {@code ORDER_CANCELLED}
     */
    OrderSummary recordHandover(UUID orderId, ShipmentHandover handover);

    /**
     * Goods of the order leave on a load plan's vehicle (SCRUM-392), before its shipments on it are recorded: the
     * order's gate and lock as each vehicle carrying it leaves (since BR-56 each shipment on it is handed over right
     * after; on a plan confirmed before, part of a shipment handed over only with its last vehicle, legacy LP-3). The gate of {@link #recordHandover} runs - cancelled, on hold, not picking, money due
     * before the goods leave - and an order that does not allow partial shipments must have in the plan
     * ({@code inPlan}) every unit it must ship together ({@link #unitsDueTogether}). The first time, the order records it ({@code goodsLeftAt}): from then it is no
     * longer cancelled, only its remainder closed or returned. Takes the order's row lock.
     *
     * @param inPlan the units of the order's parcels in the plan not handed over yet; empty when they record no contents
     *               (not checked)
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_BALANCE_NOT_PAID};
     *         {@code ORDER_INVALID_TRANSITION}, also while ON_HOLD; {@code ORDER_CANCELLED};
     *         {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}; {@code NOT_FOUND}
     */
    void recordGoodsLeft(UUID orderId, java.time.Instant at, java.util.List<ShipmentHandover.Line> inPlan);

    /**
     * The partial-shipment check of {@link #recordGoodsLeft} alone, when a vehicle of a load plan is handed over (before
     * 04/12/2026: when it started loading): a plan that would leave part of an order that may not ship in parts is
     * refused before anything leaves, and when shipments are taken off a booked vehicle.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED},
     *         {@code ORDER_CANCELLED}, {@code NOT_FOUND}
     */
    void requirePlanCarriesTheRest(UUID orderId, java.util.List<ShipmentHandover.Line> inPlan);

    /**
     * The status and hold reason of each of {@code orderIds} that exists, in one read (G4-5: the packing queue leaves
     * out orders on hold, and orders packing can no longer work on).
     */
    java.util.List<OrderHoldState> holdStates(java.util.Collection<UUID> orderIds);

    /** The carrier delivered one shipment (09 §4.3 step 1); a credit order bills it ({@code OrderDelivered}). */
    OrderSummary recordShipmentDelivered(UUID orderId, UUID shipmentId, UUID by);

    /** The carrier could not deliver one shipment (09 §4.3 step 2); OTHER needs a note. */
    OrderSummary recordShipmentDeliveryFailed(UUID orderId, UUID shipmentId, DeliveryFailureReason reason, String note,
                                              UUID by);

    /** A failed shipment came back to the warehouse through the returns receipt (09 §4.3 step 3, BR-06). */
    OrderSummary recordShipmentReturned(UUID orderId, UUID shipmentId, UUID by);

    /**
     * As {@link #recordShipmentDelivered(UUID, UUID, UUID)}, at the time the carrier gives (09 §4.5, E25: the delivery's
     * own time, which an after-delivery instalment counts from), as the warehouse manager typed it.
     */
    OrderSummary recordShipmentDelivered(UUID orderId, UUID shipmentId, java.time.Instant at, UUID by);

    /** As {@link #recordShipmentDeliveryFailed(UUID, UUID, DeliveryFailureReason, String, UUID)}, at {@code at}. */
    OrderSummary recordShipmentDeliveryFailed(UUID orderId, UUID shipmentId, DeliveryFailureReason reason, String note,
                                              java.time.Instant at, UUID by);

    /** As {@link #recordShipmentReturned(UUID, UUID, UUID)}, at {@code at}. */
    OrderSummary recordShipmentReturned(UUID orderId, UUID shipmentId, java.time.Instant at, UUID by);

    /**
     * The driver recorded one shipment delivered with exceptions (09 §4.3 step 4, BR-46; P5): the shipment
     * DELIVERED_WITH_EXCEPTIONS with the cartons received per line, the order's status unchanged (SHIPPED) while the shortfall waits
     * (17 §5.1) - never DELIVERED, so nothing comes due and nothing is invoiced yet (P6, P8);
     * {@code ShipmentDeliveredWithExceptions} after commit. The same again changes nothing.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_SHIPMENT_NOT_FOUND};
     *         {@code ORDER_SHIPMENT_INVALID_TRANSITION}; {@code VALIDATION_FAILED} (cartons received beyond what the
     *         shipment carried of a line, none received)
     */
    OrderSummary recordShipmentDeliveredWithExceptions(ShipmentExceptions delivery);

    /**
     * The real reason a shipment's delivery failed, corrected by the warehouse manager (kltn-docs 09 edge "hoàn hàng
     * khi còn Handed Over ... Quản lý kho sửa lý do thất bại nếu biết lý do thật"): the shipment failed or came back,
     * and its returned goods were not received yet - a delivery failure case keeps the reason it was opened with.
     *
     * @throws com.stockflow.common.error.BusinessException {@code SHIPMENT_FAILURE_REASON_LOCKED} once the case is
     *         opened; {@code ORDER_SHIPMENT_INVALID_TRANSITION}; {@code VALIDATION_FAILED} (OTHER without a note)
     * @param by the warehouse manager who corrected it: a hold for the failed delivery the correction undoes is lifted
     *           in their name
     */
    OrderSummary correctShipmentFailureReason(UUID orderId, UUID shipmentId, DeliveryFailureReason reason,
                                              String note, UUID by);

    /**
     * A delivery the carrier reported wrongly, corrected to a failure by the warehouse manager (09 §4.3 step 5, E17):
     * the order follows, while it is not completed and the delivery billed nothing, and while no return request
     * against the shipment is open or resolved. {@code DeliveryOutcomeCorrected} after commit (P6: what the invoice
     * follows), as for {@link #correctShipmentOutcome}.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_DELIVERY_NOT_CORRECTABLE};
     *         {@code ORDER_DELIVERY_HAS_RETURN}; {@code ORDER_SHIPMENT_INVALID_TRANSITION}
     */
    OrderSummary correctShipmentToFailed(UUID orderId, UUID shipmentId, DeliveryFailureReason reason, String note,
                                         java.time.Instant at, UUID by);

    /**
     * The warehouse manager corrected a shipment's delivery result (kltn-docs 09 §4.3 step 10, §5.1; 17 §5.1; E17;
     * delivery round P6): between DELIVERED, DELIVERED_WITH_EXCEPTIONS and DELIVERY_FAILED, or the cartons of a
     * delivery with exceptions. The order follows as it follows a delivery recorded: a delivery with exceptions does
     * not move it (an order DELIVERED goes back to SHIPPED - 17 §5.1 row Delivered), a delivery whole may complete its
     * deliveries ({@code OrderDelivered}), a failure takes today's failure path - the order SHIPPED, or
     * PARTIALLY_FULFILLED if it was, never DELIVERY_FAILED (P9, GT-34). {@code DeliveryOutcomeCorrected}
     * after commit, with the cartons received per line before and after. The same result again changes nothing.
     *
     * @throws com.stockflow.common.error.BusinessException {@code DELIVERY_CORRECTION_ORDER_COMPLETED} once the order
     *         completed or closed; {@code ORDER_DELIVERY_HAS_RETURN} (to a failure, a return against the shipment);
     *         {@code ORDER_SHIPMENT_NOT_FOUND}; {@code ORDER_SHIPMENT_INVALID_TRANSITION}; {@code VALIDATION_FAILED}
     */
    OrderSummary correctShipmentOutcome(ShipmentOutcomeCorrection correction);

    /**
     * The carrier reported the order delivered (kltn-docs 09 §4.3): SHIPPED (or a legacy DELIVERY_FAILED) →
     * DELIVERED, announced as {@code OrderDelivered}. Idempotent for an order already delivered. Only for an order without shipments
     * (G4-Q5): one with shipments is delivered shipment by shipment.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}; {@code ORDER_INVALID_TRANSITION} when it
     *         is not SHIPPED or DELIVERY_FAILED; {@code ORDER_DELIVERY_VIA_SHIPMENT} when it has shipments
     */
    OrderSummary recordDelivery(UUID orderId);

    OrderSummary recordDelivery(UUID orderId, UUID by);

    /**
     * The whole order could not be delivered; only without shipments (G4-Q5). Since P9 (17 §5.1, GT-34) the order stays
     * SHIPPED - a failed delivery is no order status - and this changes nothing on it; before, SHIPPED → DELIVERY_FAILED.
     */
    OrderSummary recordDeliveryFailure(UUID orderId, DeliveryFailureReason reason, String note, UUID by);

    /**
     * The whole order came back (RTO through the returns receipt): SHIPPED (or a legacy DELIVERY_FAILED) → RETURNED;
     * without shipments.
     */
    OrderSummary recordReturnedToOrigin(UUID orderId, UUID by);

    /** As {@link #recordDelivery(UUID, UUID)}, at the time the carrier gave, as the warehouse manager typed it (E25). */
    OrderSummary recordDelivery(UUID orderId, java.time.Instant at, UUID by);

    /** As {@link #recordDeliveryFailure(UUID, DeliveryFailureReason, String, UUID)}, at {@code at}. */
    OrderSummary recordDeliveryFailure(UUID orderId, DeliveryFailureReason reason, String note, java.time.Instant at,
                                       UUID by);

    /** As {@link #recordReturnedToOrigin(UUID, UUID)}, at {@code at}. */
    OrderSummary recordReturnedToOrigin(UUID orderId, java.time.Instant at, UUID by);

    /**
     * Put the order on hold (17 §5; WBS 3.17.6): from CONFIRMED up to PACKED, and a partly shipped order.
     * {@code CREDIT} is placed by the credit check only; OTHER needs a note.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_INVALID_TRANSITION} from any other status,
     *         including ON_HOLD
     */
    OrderSummary putOnHold(UUID orderId, HoldReason reason, String note, UUID by);

    /**
     * Resolve a hold: back to the status it was entered from, then on with what its shipments reported meanwhile.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_NOT_ON_HOLD};
     *         {@code ORDER_CREDIT_HOLD_USE_APPROVAL} for a credit hold
     */
    OrderSummary resolveHold(UUID orderId, String note, UUID by);

    /**
     * Close what is left of a partly fulfilled order (17 edge "short pick"): its units not shipped will not be
     * delivered; their stock holds are released, payment refunds money received above what the order is now worth
     * ({@code OrderRemainderClosed}). Only from PARTIALLY_FULFILLED. Cartons checked and labelled for it and not handed
     * over yet stay on the order and are delivered: only the units neither handed over nor labelled are closed, and only
     * they come off the installments (owner decision WF4-CLOSE-REST, 2026-11-13; 17 §4.8 step 33). The order stays
     * PARTIALLY_FULFILLED until the last of those cartons is handed over, then SHIPPED. Refused when nothing is left to
     * close, and when nothing was handed over and nothing labelled waits.
     */
    default OrderSummary closeRemainder(UUID orderId, CancellationReasonCode reasonCode, String note, UUID by) {
        return closeRemainder(orderId, reasonCode, note, null, by);
    }

    /**
     * The same, keeping {@code fee} - an amount agreed with the customer for print lines closed after printing
     * started, at most their value (review of #150): the money received pays it first, the rest is refunded, what it
     * does not cover is owed.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CANCELLATION_FEE_BEFORE_PRINTING},
     *         {@code VALIDATION_FAILED}, {@code ORDER_INVALID_TRANSITION}
     */
    OrderSummary closeRemainder(UUID orderId, CancellationReasonCode reasonCode, String note, CancellationFee fee,
                                UUID by);

    /**
     * Fulfillment completed a package of the order. Joins the caller's transaction and takes the order's row lock,
     * so a cancellation in flight either came first ({@code ORDER_CANCELLED}: the package is not completed, nothing
     * is deducted) or is refused afterwards: a packed order goes through a return (03 §9). Idempotent.
     */
    void recordPacked(UUID orderId);

    /**
     * The check station labelled a shipping carton of the order (4C-6, kltn-docs 08 §4.3 step 7): the first time, the
     * order is locked - no cancellation, no change of delivery address (08 BR-04, 17 BR-12, BR-16) - and a customer's
     * cancellation request still waiting expires. Joins the caller's transaction, which must exist, and takes the
     * order's row lock, so a cancellation in flight either came first ({@code ORDER_CANCELLED}: nothing is labelled) or
     * is refused afterwards. A hold put on after the station read the order is refused the same way, under the lock.
     * Idempotent.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}; {@code ORDER_CANCELLED};
     *         {@code PACK_STATE_CONFLICT} while the order is on hold or in a status the station does not label in
     */
    void recordFirstLabel(UUID orderId);

    /**
     * The first carton of the order was scanned onto a truck (LC-HUY / LC-SAUXEP): from now the order is not cancelled and
     * its delivery address does not change. In the caller's transaction, under the order's row lock; idempotent. Not
     * called any more (decision 04/12/2026): nobody scans a carton onto a truck, and the order locks when the first
     * vehicle carrying it is handed over ({@link #recordGoodsLeft}). Kept until the scanning endpoints go.
     *
     * @throws com.stockflow.common.error.BusinessException {@code ORDER_CANCELLED}, {@code NOT_FOUND}
     */
    void recordLoadingStarted(UUID orderId);

    /**
     * The order's status read under its row lock, in the caller's transaction: what fulfillment checks before it
     * carries on work for the order, so a cancellation cannot slip in between the check and the work (audit of #109).
     * Empty for an unknown order.
     */
    Optional<OrderStatus> lockedStatus(UUID orderId);

    /**
     * The warehouse the order ships from: the one it was released to, else the one Sales chose while it is CONFIRMED
     * (kltn-docs 17 §4.2). Empty for an unknown order, or one whose shipping warehouse is not chosen yet - which a load
     * estimate refuses (09 §4.0 step 1).
     */
    Optional<UUID> shippingWarehouseId(UUID orderId);

    /**
     * The STAGING area the order's last release - or its pick ahead of release - sent its cartons to (decided
     * 2026-12-04, kltn-docs 07 §4.1): a pick task opened with no destination of its own picks there. Empty: the
     * dispatch area, or an unknown order.
     */
    Optional<String> releaseStagingArea(UUID orderId);

    /**
     * SCRUM-245/WBS 3.17.7. One customer's own order history, newest first, paginated. {@code
     * lines} is empty on every row — see {@code OrderSearchRepository} for why; a single order's
     * lines are available from {@link #findById}.
     */
    PageResponse<OrderSummary> myOrders(UUID customerId, int page, int size);

    /** The back-office list: every order the caller may see, filtered and paged (SCRUM-443). */
    PageResponse<OrderSummary> list(ListOrdersQuery query);

    /**
     * D50: which of these orders had a fee kept with their cancellation or a closure of the rest that the company
     * bears ({@link CancellationFeeBearer#COMPANY}) - the accountant's "Phí do công ty chịu" badge on the list, read for
     * a whole page in one query. Empty input gives an empty set.
     */
    java.util.Set<UUID> ordersWithFeeBorneByCompany(java.util.Collection<UUID> orderIds);

    /**
     * Status history, oldest first. Orders placed before history was recorded start at the first
     * transition after that; an order with no recorded change returns an empty list.
     */
    java.util.List<OrderStatusChange> history(UUID orderId);

    /**
     * Every closure of the rest of the order, oldest first (WF4-CLOSE-HIST-SCHEMA): entries of the order's history that
     * are not status changes - a closure that leaves the order's status where it was is one too.
     */
    java.util.List<RemainderClosure> remainderClosures(UUID orderId);

    /**
     * 4B-8 (kltn-docs 09 BR-18, 15 BR-08, 17 BR-29): the orders among {@code orderIds} whose goods may not leave at
     * {@code at} - an installment still owed before delivery, a delivery window not open yet, a hold - each with why
     * and what it owes. Empty: the vehicle may go. Fulfillment asks before handing a vehicle over, and refuses it whole.
     */
    java.util.List<HandoverBlock> handoverBlocks(java.util.Collection<UUID> orderIds, java.time.Instant at);

    /**
     * 4B-8 (kltn-docs 07 BR-07): the delivery batch of the order released and not picked yet, with the holds it stands
     * for - what fulfillment opens a pick task for. Empty for an order that does not release by batch.
     *
     * @param pickedBatches the batches that have a pick task already
     */
    java.util.Optional<ReleasedBatch> batchToPick(UUID orderId, java.util.Collection<UUID> pickedBatches);

    /** 4B-8: the holds a released delivery batch stands for - its allocations, picked or not. */
    java.util.Set<UUID> holdsOfBatch(UUID orderId, UUID deliveryBatchId);

    /**
     * WF-05 fix plan, section 2 (09 §4.3): the goods of a returned shipment that Sales decided to deliver again and the
     * warehouse manager released, with no pick task yet - what {@code createTask} opens a second pick for. Empty when
     * the order has none, or every one of them is in {@code pickedCases}. Read without locks: its caller takes the
     * order's row lock ({@link #lockedStatus}) and reads it again before opening the task (WF-05 review N4).
     */
    Optional<RedeliveryToPick> redeliveryToPick(UUID orderId, java.util.Collection<UUID> pickedCases);

    /** The redelivery of delivery failure case {@code caseId}: its allocations and units, whatever became of it. */
    Optional<RedeliveryToPick> redelivery(UUID caseId);

    /**
     * 4B-8 (kltn-docs 08 §4.4 step 8.3): the units of each order line a delivery batch carries - its cartons in pieces,
     * as the signed schedule fixes them: what the carton check of that batch's task expects. Once the rest of a line was
     * closed (WF4-CLOSE-REST), no more than the line still has open beyond the other batches' shipments. Empty for a
     * batch not of the order's contract.
     */
    java.util.Map<UUID, Integer> batchUnits(UUID orderId, UUID deliveryBatchId);

    /**
     * PACK-PARTIAL with 4B-8 (kltn-docs 17 BR-15): per order, the units that must leave together for its next shipment
     * not to be a partial shipment - every unit it still wants, less the units of its delivery batches not released
     * yet. A delivery schedule is a plan of whole shipments: shipping exactly the batch released ships nothing "in
     * parts", so it needs no partial-shipment decision from Sales. For an order without a schedule it is everything
     * it still wants. The rule fulfillment applies when it confirms a load plan, as the order applies it at loading
     * start and at handover. Orders not found are left out.
     */
    java.util.Map<UUID, Integer> unitsDueTogether(java.util.Collection<UUID> orderIds);

    /**
     * WF-05 redelivery review M4 / round 2 N2 (owner decision 4; 17 §4.15 step 64 "phải lên cùng một xe"): of these
     * orders, those whose returned goods ride with the batch in flight (WITH_NEXT_BATCH) - they leave with that batch,
     * on a vehicle carrying it, never on a trip of their own. Read without locks, by dispatch and the load planner.
     */
    java.util.Set<UUID> leavingOnOneVehicle(java.util.Collection<UUID> orderIds);

    /**
     * WF-05 redelivery review round 3 R3-4, round 5 R5-1: the load plan carrying the order's batch finished (DISPATCHED,
     * whatever took it there) without the returned goods riding with it, except the cases {@code stillRiding} (placed on
     * a vehicle of it that left). Every other case released to ride with a batch and not handed over has its decision
     * withdrawn: OPEN again, nothing charged, the goods held for it again; Sales decide again. Nothing happens while the
     * batch is not handed over in full. Under the order's lock, in the caller's transaction.
     *
     * @param by who finished the plan; null when the system did
     */
    void withdrawMissedRides(UUID orderId, java.util.Set<UUID> stillRiding, UUID by, java.time.Instant at);
}
