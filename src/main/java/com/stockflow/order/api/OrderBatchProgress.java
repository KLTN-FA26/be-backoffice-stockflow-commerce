package com.stockflow.order.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The first four steps of an order's progress by delivery batch - contract, payment, production, receiving - and what
 * follows a delivery that did not end it, as the order module knows them (quote rework plan §8.2; LUONG-NGHIEP-VU §7.2:
 * Sales and the customer see which step each batch is at and who holds it). Fulfillment joins its own steps (picking,
 * carton check, vehicle, journey, delivery) and serves the whole: the order module may not read fulfillment, fulfillment
 * reads this.
 *
 * <p>Facts, not judgements: when each thing happened, what is still open, whether a production order may be drawn up
 * at all, the order's hold and the batch's open delay alerts. Which step is "current" and who holds it is decided where
 * the steps are joined. Never an amount: the customer reads the same progress. A fixed number of statements whatever
 * the number of batches.</p>
 */
public interface OrderBatchProgress {

    /**
     * The progress of one order, its batches by number.
     *
     * @param warehouseLimit the warehouses a caller limited to warehouses may read (the warehouse manager); null for a
     *                       caller who is not limited. An order of none of them is answered as unknown
     * @return empty for an unknown order, or one outside {@code warehouseLimit}
     */
    Optional<Progress> of(UUID orderId, Set<UUID> warehouseLimit);

    /**
     * @param holdReason              the reason the order is ON_HOLD for ({@link HoldReason} name); null when it is
     *                                not held
     * @param holdSince               when the hold it stands on was raised; null when it is not held
     * @param productionAllowed       a production order may be drawn up for it now, as the coordinator's own screen
     *                                allows it (an order of a contract, confirmed and not on hold - not one waiting for
     *                                its payment on signing)
     * @param shippingWarehouseChosen Sales chose where it ships from: nothing is held, and so nothing is known to be
     *                                short, before
     * @param contract                the live contract; null while the order has none
     * @param batches                 the delivery batches of the live contract by number; while it has none (a draft
     *                                order, an order of before the schedule) one batch with no id and number 0 stands
     *                                for the whole order
     */
    record Progress(UUID orderId, String orderNumber, UUID customerId, String orderStatus, String holdReason,
                    Instant holdSince, boolean productionAllowed, boolean shippingWarehouseChosen, Contract contract,
                    List<Batch> batches) {

        public Progress {
            batches = List.copyOf(batches);
        }
    }

    /**
     * @param status            {@code DRAFT}, {@code SENT}, {@code CUSTOMER_SIGNED}, {@code SIGNED}, {@code COMPLETED}
     *                          or {@code LIQUIDATED}
     * @param sentAt            when it was sent to the customer; null while it is a draft
     * @param customerSignedAt  when the customer signed it on the portal; null while they have not
     * @param signedAt          when it was recorded signed by both sides; null while it is not
     * @param creditReviewSince a draft waiting for accounting to approve the customer's credit before it is sent (15
     *                          BR-11): since when; null otherwise
     * @param termsReviewSince  a draft waiting for the Sales Manager to approve its non-standard terms: since when; null
     *                          otherwise
     */
    record Contract(String contractNumber, String status, Instant sentAt, Instant customerSignedAt, Instant signedAt,
                    Instant creditReviewSince, Instant termsReviewSince) {
    }

    /**
     * @param batchId     null for the batch standing for a whole order without a schedule
     * @param state       {@code AWAITING_STOCK}, {@code READY}, {@code IN_DELIVERY}, {@code DELIVERED} or
     *                    {@code CLOSED} once the contract is signed; null before, and for a whole order
     * @param late        DELIVERY_LATE: its window ended and not all of it was handed over
     * @param cartons     what the batch carries
     * @param heldCartons what of it is held (picked cartons counted); 0 before signing
     * @param releasedAt  when the warehouse released it; null while it is not
     * @param deliveredAt when it was delivered in full (received, reduced or made up); null while it is not
     * @param openAlerts  the types of its open delay alerts, oldest first
     * @param followUps   what is still open after a delivery of it that did not end it: failure cases not closed, and
     *                    shortfall cards waiting for Sales or for their make-up to be handed over
     */
    record Batch(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, String state, boolean late,
                 int cartons, int heldCartons, Instant releasedAt, Instant deliveredAt, Payment payment,
                 Production production, List<String> openAlerts, List<FollowUp> followUps) {

        public Batch {
            openAlerts = List.copyOf(openAlerts);
            followUps = List.copyOf(followUps);
        }
    }

    /**
     * What the batch's goods wait for in money (15 BR-07, BR-08): the installments on signing and those before delivery
     * tied to this batch or to none.
     *
     * @param installments how many there are; 0 when its goods wait for no payment
     * @param paid         how many are paid in full
     * @param anyDue       one of those not paid is due now
     * @param nextDueDate  the earliest due day of those not paid; null when none is reached
     * @param paidInFullAt when the last of them was paid in full; null while one is not
     */
    record Payment(int installments, int paid, boolean anyDue, LocalDate nextDueDate, Instant paidInFullAt) {
    }

    /**
     * The production orders made for the batch (standard and replacement; not a shortfall's make-up, which follows its
     * card), cancelled ones left out, counted by where each stands. A batch may have several: a producer takes only the
     * lines it prints (task 3.5), and one closed short is followed by another (17 §4.4 step 16).
     *
     * @param productionOrders       how many; 0 when none was made
     * @param drafts                 not sent yet: the coordinator's
     * @param atProducer             sent and still being made, no goods at the dock (one received in part and still
     *                               owing the rest counts here)
     * @param atDock                 open with a receipt being counted: the warehouse's
     * @param finished               received in full, or closed
     * @param closedShort            closed with fewer cartons received than ordered
     * @param sentAt                 when the earliest of those at their producer was sent (else the earliest sent)
     * @param expectedCompletionDate the latest day a producer expects to finish one still at its producer
     * @param arrivedAt              once none is a draft or at its producer: when the last goods came to the dock
     * @param dockSince              when the earliest receipt still being counted was opened; null when none is
     * @param receivedInFullAt       once every one is finished: when the last was received in full or closed
     */
    record Production(int productionOrders, int drafts, int atProducer, int atDock, int finished, int closedShort,
                      String latestCode, Instant sentAt, LocalDate needByDate, LocalDate expectedCompletionDate,
                      int cartons, int receivedCartons, Instant arrivedAt, Instant dockSince,
                      Instant receivedInFullAt) {

        /** No production order. */
        public static Production none() {
            return new Production(0, 0, 0, 0, 0, 0, null, null, null, null, 0, 0, null, null, null);
        }
    }

    /**
     * Something open after a delivery of the batch that did not end it, and where it stands (17 §4.15, §4.16).
     *
     * @param kind  {@code FAILURE_CASE} (a failed delivery) or {@code SHORTFALL_CARD} (a delivery with exceptions)
     * @param stage {@code AWAITING_SALES} (to decide, or to carry the card out), {@code AWAITING_CUSTOMER} (goods kept
     *              until the customer names a day), {@code AWAITING_GOODS_BACK} (a redelivery decided, the goods not
     *              received back yet), {@code AWAITING_RELEASE} (a redelivery or make-up to be released), {@code RELEASED}
     *              (released: picked, checked and carried as fulfillment's redelivery and make-up picks say)
     * @param since when it entered that stage
     */
    record FollowUp(String kind, String stage, Instant since) {
    }
}
