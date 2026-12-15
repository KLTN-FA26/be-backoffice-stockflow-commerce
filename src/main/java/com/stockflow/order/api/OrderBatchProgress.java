package com.stockflow.order.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The first four steps of an order's progress by delivery batch - contract, payment, production, receiving - as the
 * order module knows them (quote rework plan §8.2; LUONG-NGHIEP-VU §7.2: Sales and the customer see which step each
 * batch is at and who holds it). Fulfillment joins its own steps (picking, carton check, vehicle, journey, delivery)
 * and serves the whole: the order module may not read fulfillment, fulfillment reads this.
 *
 * <p>Facts, not judgements: when each thing happened, what is still open, the order's hold and the batch's open delay
 * alerts. Which step is "current" and who holds it is decided where the steps are joined. Never an amount: the customer
 * reads the same progress. A fixed number of statements whatever the number of batches.</p>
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
     * @param holdReason the reason the order is ON_HOLD for ({@link HoldReason} name); null when it is not held
     * @param contract   the live contract; null while the order has none
     * @param batches    the delivery batches of the live contract by number; empty while it has none
     */
    record Progress(UUID orderId, String orderNumber, UUID customerId, String orderStatus, String holdReason,
                    Contract contract, List<Batch> batches) {

        public Progress {
            batches = List.copyOf(batches);
        }
    }

    /**
     * @param status   {@code DRAFT}, {@code SENT}, {@code CUSTOMER_SIGNED}, {@code SIGNED}, {@code COMPLETED} or
     *                 {@code LIQUIDATED}
     * @param sentAt   when it was sent to the customer; null while it is a draft
     * @param signedAt when it was recorded signed; null while it is not
     */
    record Contract(String contractNumber, String status, Instant sentAt, Instant signedAt) {
    }

    /**
     * @param state       {@code AWAITING_STOCK}, {@code READY}, {@code IN_DELIVERY}, {@code DELIVERED} or
     *                    {@code CLOSED} once the contract is signed; null before
     * @param late        DELIVERY_LATE: its window ended and not all of it was handed over
     * @param cartons     what the batch carries
     * @param heldCartons what of it is held (picked cartons counted); 0 before signing
     * @param releasedAt  when the warehouse released it; null while it is not
     * @param deliveredAt when it was delivered in full (received, reduced or made up); null while it is not
     * @param openAlerts  the types of its open delay alerts, oldest first
     */
    record Batch(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, String state, boolean late,
                 int cartons, int heldCartons, Instant releasedAt, Instant deliveredAt, Payment payment,
                 Production production, List<String> openAlerts) {

        public Batch {
            openAlerts = List.copyOf(openAlerts);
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
     * The production orders made for the batch (standard and replacement; not a shortfall's make-up), summed.
     *
     * @param productionOrders how many, cancelled ones left out; 0 when none was made
     * @param drafts           how many of them are not sent yet
     * @param sentAt           when the first was sent to its producer; null while none is
     * @param expectedCompletionDate the latest day a producer expects to finish one still open; null when none said
     * @param firstReceiptAt   when goods of the first of them came to be received; null while none did
     * @param receivedInFullAt when the last of them was received in full or closed; null while one is open
     */
    record Production(int productionOrders, int drafts, String latestCode, Instant sentAt, LocalDate needByDate,
                      LocalDate expectedCompletionDate, int cartons, int receivedCartons, Instant firstReceiptAt,
                      Instant receivedInFullAt) {
    }
}
