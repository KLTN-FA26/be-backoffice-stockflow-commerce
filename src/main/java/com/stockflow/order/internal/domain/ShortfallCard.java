package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The "Giao thiếu N thùng" card of a delivery with exceptions (P7b; kltn-docs 17 §4.16, §5.8, BR-40 - BR-43; GT-18 ...
 * GT-28 as the owner changed them on 11/12/2026, GT-43 on 14/12/2026). The cartons the customer refused (WET, TORN,
 * CRUSHED, WRONG_ITEM) or that went missing are the seller's to put right: Sales - only Sales, GT-43 - choose to have
 * them delivered again - with the next batch, or separately (always offered, q2) - or reduced off the order, and carry
 * the choice out in the same step; the choice is final (no reversal). At or under the contract's quantity tolerance
 * REDUCE is chosen by the threshold, and past the day to choose it is pre-selected, under a contract of the rule (GT-27);
 * Sales carry those out too. The customer reads the card, as information.
 *
 * <pre>
 *   drawn up ─▶ SENT (above the threshold, or a contract from before the rule): waiting for Sales
 *            ─▶ ANSWERED (at or under the threshold: REDUCE, UNDER_THRESHOLD)
 *   SENT ─past the day (REDUCE, EXPIRED)─▶ ANSWERED ─Sales carry it out─▶ EXECUTED
 *   SENT ─Sales choose and carry it out (SALES), one step─▶ (ANSWERED ─▶) EXECUTED
 *   SENT, ANSWERED ─a correction of the delivery─▶ SUPERSEDED (by the next card) or EXPIRED (nothing missing)
 * </pre>
 *
 * <p>{@code ordering.delivery_shortfall_card}, its CHECKs and {@code check_delivery_shortfall_card} say every rule
 * again.</p>
 */
public final class ShortfallCard {

    public enum Status { SENT, ANSWERED, EXECUTED, SUPERSEDED, EXPIRED;

        /** Waiting for Sales - to choose (SENT) or to carry out (ANSWERED): the shipment's one live card. */
        public boolean live() {
            return this == SENT || this == ANSWERED;
        }
    }

    /** The three directions (17 §4.16 step 72). */
    public enum Choice { MAKE_UP_WITH_NEXT_BATCH, MAKE_UP_SEPARATE, REDUCE }

    /** Who made the choice. CUSTOMER only on cards chosen before GT-43 (14/12/2026): the customer chooses no more. */
    public enum ChoiceSource { CUSTOMER, UNDER_THRESHOLD, EXPIRED, SALES }

    /** One order line's shortfall: what the shipment carried, what the customer kept, what is missing and why. */
    public record Line(UUID orderLineId, String sku, int shipmentCartons, int receivedCartons, int missingCartons,
                       List<String> reasons) {
        public Line {
            Objects.requireNonNull(orderLineId, "orderLineId");
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
            if (missingCartons <= 0 || receivedCartons < 0 || receivedCartons + missingCartons != shipmentCartons) {
                throw new IllegalArgumentException("A shortfall line is missing cartons out of what the shipment carried");
            }
        }
    }

    /** One direction open on the card; {@code targetBatchSeq} for the next batch. */
    public record Option(Choice choice, boolean available, Integer targetBatchSeq) {
    }

    private final UUID id;
    private final String code;
    private final UUID orderId;
    private final UUID shipmentId;
    private final UUID deliveryBatchId;
    private final LocalDate deliveredOn;
    private final int shipmentCartons;
    private final int missingCartons;
    private final Integer thresholdPercent;
    private final Integer thresholdCartons;
    private final boolean aboveThreshold;
    private final boolean legacyContract;
    private final LocalDate chooseDueOn;
    private final List<Line> lines;
    private Status status;
    private Choice choice;
    private ChoiceSource choiceSource;
    private UUID chosenBy;
    private Instant chosenAt;
    private String choiceSnapshot;
    private UUID targetBatchId;
    private UUID reductionId;
    private UUID makeUpShipmentId;
    private UUID executedBy;
    private Instant executedAt;
    private boolean onBehalf;
    private UUID supersededById;
    private Instant closedAt;
    private final long version;
    /** P7c: the make-up delivery carried out - where its cartons ship from, and the batch it rides with, if any. */
    private UUID makeUpWarehouseId;
    private UUID makeUpTravelsWithBatchId;
    /** P7c: when the warehouse manager released the make-up, alone or with its batch; null before. */
    private Instant makeUpReleasedAt;
    private UUID makeUpReleasedBy;
    /** P7c (owner 12/12/2026): chosen with the next batch, carried out on its own - no batch was left unreleased. */
    private boolean makeUpSwitchedToSeparate;
    /** P7c (owner 12/12/2026): a closure of the rest cancelled the make-up before it was handed over; reduced instead. */
    private Instant makeUpCancelledAt;

    /** Restores one as stored. */
    public ShortfallCard(UUID id, String code, UUID orderId, UUID shipmentId, UUID deliveryBatchId,
                         LocalDate deliveredOn, int shipmentCartons, int missingCartons, Integer thresholdPercent,
                         Integer thresholdCartons, boolean aboveThreshold, boolean legacyContract,
                         LocalDate chooseDueOn, List<Line> lines, Status status, Choice choice,
                         ChoiceSource choiceSource, UUID chosenBy, Instant chosenAt, String choiceSnapshot,
                         UUID targetBatchId, UUID reductionId, UUID makeUpShipmentId, UUID executedBy,
                         Instant executedAt, boolean onBehalf, UUID supersededById, Instant closedAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = Objects.requireNonNull(code, "code");
        this.orderId = Objects.requireNonNull(orderId, "orderId");
        this.shipmentId = Objects.requireNonNull(shipmentId, "shipmentId");
        this.deliveryBatchId = deliveryBatchId;
        this.deliveredOn = Objects.requireNonNull(deliveredOn, "deliveredOn");
        this.shipmentCartons = shipmentCartons;
        this.missingCartons = missingCartons;
        this.thresholdPercent = thresholdPercent;
        this.thresholdCartons = thresholdCartons;
        this.aboveThreshold = aboveThreshold;
        this.legacyContract = legacyContract;
        this.chooseDueOn = Objects.requireNonNull(chooseDueOn, "chooseDueOn");
        this.lines = List.copyOf(lines);
        this.status = Objects.requireNonNull(status, "status");
        this.choice = choice;
        this.choiceSource = choiceSource;
        this.chosenBy = chosenBy;
        this.chosenAt = chosenAt;
        this.choiceSnapshot = choiceSnapshot;
        this.targetBatchId = targetBatchId;
        this.reductionId = reductionId;
        this.makeUpShipmentId = makeUpShipmentId;
        this.executedBy = executedBy;
        this.executedAt = executedAt;
        this.onBehalf = onBehalf;
        this.supersededById = supersededById;
        this.closedAt = closedAt;
        this.version = version;
    }

    /**
     * The threshold of a shipment of {@code shipmentCartons} under a tolerance of {@code percent}: rounded down, so a
     * shipment too small for the tolerance to make a whole carton has none (GT-18 as changed by q2).
     */
    public static int thresholdCartons(int shipmentCartons, int percent) {
        return shipmentCartons * percent / 100;
    }

    /**
     * Draws the card of a delivery with exceptions up (GT-28): SENT, or ANSWERED with REDUCE chosen when the missing
     * cartons are at or under the contract's threshold. {@code thresholdPercent} null: a contract from before the rule -
     * no threshold, every card waits for Sales (GT-27).
     *
     * @param chooseDays the contract's days to choose; the day to choose is the delivery day plus them
     */
    public static ShortfallCard drawUp(UUID id, String code, UUID orderId, UUID shipmentId, UUID deliveryBatchId,
                                       LocalDate deliveredOn, int shipmentCartons, List<Line> lines,
                                       Integer thresholdPercent, int chooseDays, Instant at) {
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("A shortfall card is about missing cartons");
        }
        int missing = lines.stream().mapToInt(Line::missingCartons).sum();
        boolean legacy = thresholdPercent == null;
        Integer threshold = legacy ? null : thresholdCartons(shipmentCartons, thresholdPercent);
        boolean above = legacy || missing > threshold;
        ShortfallCard card = new ShortfallCard(id, code, orderId, shipmentId, deliveryBatchId, deliveredOn,
                shipmentCartons, missing, thresholdPercent, threshold, above, legacy,
                deliveredOn.plusDays(chooseDays), lines, Status.SENT, null, null, null, null, null, null, null, null,
                null, null, false, null, null, 0L);
        if (!above) {
            card.chooseFor(Choice.REDUCE, ChoiceSource.UNDER_THRESHOLD, null, null, at);
            card.status = Status.ANSWERED;
        }
        return card;
    }

    /**
     * The directions open (q2): the next batch only while one is left to take the cartons along ({@code nextBatchSeq});
     * separately and reducing always. Sales choose among them on a SENT card (GT-43).
     */
    public List<Option> options(Integer nextBatchSeq) {
        return List.of(new Option(Choice.MAKE_UP_WITH_NEXT_BATCH, nextBatchSeq != null, nextBatchSeq),
                new Option(Choice.MAKE_UP_SEPARATE, true, null), new Option(Choice.REDUCE, true, null));
    }

    /**
     * Sales choose (17 §4.16 step 72 as GT-43 changed it, 14/12/2026): only on a SENT card - by the day to choose or
     * after it while it is still SENT (a contract from before the rule is never reduced by itself); with the next batch
     * naming it. The caller carries the choice out in the same transaction ({@link #execute} / {@link #executeMakeUp}):
     * a choice is never left waiting, and never taken back.
     *
     * @param snapshot what Sales were shown and chose, kept as evidence (JSON)
     */
    public void chooseForSales(Choice chosen, UUID by, UUID nextBatchId, String snapshot, Instant at) {
        if (status != Status.SENT) {
            throw notActionable("is %s; only a card waiting for Sales is chosen".formatted(status));
        }
        if (chosen == Choice.MAKE_UP_WITH_NEXT_BATCH && nextBatchId == null) {
            throw notActionable("has no batch left to take the cartons along");
        }
        chooseFor(chosen, ChoiceSource.SALES, Objects.requireNonNull(by, "by"),
                chosen == Choice.MAKE_UP_WITH_NEXT_BATCH ? nextBatchId : null, at);
        this.choiceSnapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.status = Status.ANSWERED;
    }

    /** GT-19: past the day to choose, a card under the rule has REDUCE pre-selected for Sales; one from before not. */
    public boolean expiresToReduce(LocalDate today) {
        return status == Status.SENT && !legacyContract && today.isAfter(chooseDueOn);
    }

    /** Past the day to choose under a contract from before the rule: Sales are reminded, nothing chosen (GT-27). */
    public boolean overdueForSales(LocalDate today) {
        return status == Status.SENT && legacyContract && today.isAfter(chooseDueOn);
    }

    /** The day passed: REDUCE pre-selected (EXPIRED); Sales still carry it out. */
    public void expireToReduce(Instant at) {
        if (status != Status.SENT || legacyContract) {
            throw new IllegalStateException("Shortfall card " + code + " is not reduced by its due day");
        }
        chooseFor(Choice.REDUCE, ChoiceSource.EXPIRED, null, null, at);
        this.status = Status.ANSWERED;
    }

    private void chooseFor(Choice chosen, ChoiceSource source, UUID by, UUID target, Instant at) {
        this.choice = Objects.requireNonNull(chosen, "choice");
        this.choiceSource = source;
        this.chosenBy = by;
        this.chosenAt = Objects.requireNonNull(at, "at");
        this.targetBatchId = target;
    }

    /**
     * Sales carry the choice out (17 §4.16 step 74): a reduction names the reduction made in the same transaction; a
     * make-up is handed to the warehouse. Final: nothing undoes it (GT-43).
     */
    public void execute(UUID reduction, UUID by, boolean forOwner, Instant at) {
        if (status != Status.ANSWERED) {
            throw notActionable("is %s; only an answered card is carried out".formatted(status));
        }
        if ((choice == Choice.REDUCE) != (reduction != null)) {
            throw new IllegalArgumentException("A reduction carries a card that chose REDUCE out, and nothing else");
        }
        this.reductionId = reduction;
        this.executedBy = Objects.requireNonNull(by, "by");
        this.executedAt = Objects.requireNonNull(at, "at");
        this.onBehalf = forOwner;
        this.status = Status.EXECUTED;
    }

    /** A correction drew the delivery's shortfall up again: this card is replaced by {@code next}. */
    public void supersede(UUID next, Instant at) {
        requireLive();
        this.supersededById = Objects.requireNonNull(next, "next");
        this.status = Status.SUPERSEDED;
        this.closedAt = at;
    }

    /** A correction left nothing missing: the card has nothing to put right. */
    public void expire(Instant at) {
        requireLive();
        this.status = Status.EXPIRED;
        this.closedAt = at;
    }

    /** Rehydration of the make-up delivery's facts (P7c). */
    public ShortfallCard restoreMakeUp(UUID warehouseId, UUID travelsWithBatchId, Instant releasedAt, UUID releasedBy,
                                       boolean switchedToSeparate) {
        this.makeUpSwitchedToSeparate = switchedToSeparate;
        this.makeUpWarehouseId = warehouseId;
        this.makeUpTravelsWithBatchId = travelsWithBatchId;
        this.makeUpReleasedAt = releasedAt;
        this.makeUpReleasedBy = releasedBy;
        return this;
    }

    /** Rehydration of the make-up's cancellation (P7c). */
    public ShortfallCard restoreMakeUpCancelled(Instant at) {
        this.makeUpCancelledAt = at;
        return this;
    }

    /** Whether it chose to have the missing cartons delivered again (either way). */
    public boolean makeUp() {
        return choice == Choice.MAKE_UP_WITH_NEXT_BATCH || choice == Choice.MAKE_UP_SEPARATE;
    }

    /**
     * Sales carry a make-up out (17 §4.16 step 74, GT-12, GT-20): the missing cartons become a make-up delivery of the
     * card's batch, shipped from {@code warehouseId} - with {@code travelsWithBatchId} (the batch chosen, or the next one
     * still unreleased when it was released meanwhile, step 72), or on its own when null. Chosen with the next batch
     * and none left unreleased, it is carried out on its own all the same (owner 12/12/2026) and says it was switched.
     */
    public void executeMakeUp(UUID warehouseId, UUID travelsWithBatchId, UUID by, boolean forOwner, Instant at) {
        if (status == Status.ANSWERED && !makeUp()) {
            throw notActionable("chose %s, not a make-up".formatted(choice));
        }
        execute(null, by, forOwner, at);
        this.makeUpWarehouseId = Objects.requireNonNull(warehouseId, "warehouseId");
        this.makeUpTravelsWithBatchId = choice == Choice.MAKE_UP_WITH_NEXT_BATCH ? travelsWithBatchId : null;
        this.makeUpSwitchedToSeparate = choice == Choice.MAKE_UP_WITH_NEXT_BATCH && travelsWithBatchId == null;
    }

    /** A make-up carried out and not released yet: what the warehouse manager releases next (P7c). */
    public boolean makeUpAwaitingRelease() {
        return status == Status.EXECUTED && makeUp() && makeUpWarehouseId != null && makeUpReleasedAt == null
                && makeUpCancelledAt == null;
    }

    /** A make-up released and not handed over yet: on its way out (P7c). */
    public boolean makeUpReleased() {
        return status == Status.EXECUTED && makeUpReleasedAt != null && makeUpShipmentId == null
                && makeUpCancelledAt == null;
    }

    /** A make-up carried out, not handed over and not cancelled: still owed by the warehouse (P7c). */
    public boolean makeUpToCome() {
        return status == Status.EXECUTED && makeUp() && makeUpWarehouseId != null && makeUpShipmentId == null
                && makeUpCancelledAt == null;
    }

    /**
     * Owner decision 12/12/2026: the rest of the order is closed (or terminated) while this make-up was not handed
     * over - it is cancelled and its cartons are reduced off the order instead. One handed over is not cancelled: the
     * closure waits for its result.
     */
    public void cancelMakeUp(Instant at) {
        if (!makeUpToCome()) {
            throw new IllegalStateException("Shortfall card " + code + " has no make-up to cancel");
        }
        this.makeUpCancelledAt = Objects.requireNonNull(at, "at");
    }

    /** Whether the make-up rides with {@code batchId}'s release (P7c). */
    public boolean makeUpRidesWith(UUID batchId) {
        return makeUpTravelsWithBatchId != null && makeUpTravelsWithBatchId.equals(batchId);
    }

    /** The warehouse manager released the make-up, alone or with the batch it rides with (P7c). */
    public void releaseMakeUp(UUID by, Instant at) {
        if (!makeUpAwaitingRelease()) {
            throw notActionable("has no make-up waiting to be released");
        }
        this.makeUpReleasedBy = Objects.requireNonNull(by, "by");
        this.makeUpReleasedAt = Objects.requireNonNull(at, "at");
    }

    /** The make-up shipment was handed over: the card names it (P7c; makeUpShipmentId / makeUpShipmentCode). */
    public void makeUpHandedOver(UUID shipmentId) {
        if (!makeUpReleased()) {
            throw new IllegalStateException("Shortfall card " + code + " has no make-up released to hand over");
        }
        this.makeUpShipmentId = Objects.requireNonNull(shipmentId, "shipmentId");
    }

    public UUID makeUpWarehouseId() { return makeUpWarehouseId; }
    public UUID makeUpTravelsWithBatchId() { return makeUpTravelsWithBatchId; }
    public Instant makeUpReleasedAt() { return makeUpReleasedAt; }
    public UUID makeUpReleasedBy() { return makeUpReleasedBy; }
    public boolean makeUpSwitchedToSeparate() { return makeUpSwitchedToSeparate; }
    public Instant makeUpCancelledAt() { return makeUpCancelledAt; }

    /** Whether the shortfall it states is the same - line by line - as {@code others}. */
    public boolean sameShortfall(List<Line> others) {
        java.util.Map<UUID, Integer> mine = new java.util.HashMap<>();
        lines.forEach(l -> mine.put(l.orderLineId(), l.missingCartons()));
        java.util.Map<UUID, Integer> theirs = new java.util.HashMap<>();
        others.forEach(l -> theirs.put(l.orderLineId(), l.missingCartons()));
        return mine.equals(theirs);
    }

    private void requireLive() {
        if (!status.live()) {
            throw new IllegalStateException("Shortfall card " + code + " is " + status);
        }
    }

    private BusinessException notActionable(String why) {
        return new BusinessException(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE, "Shortfall card " + code + " " + why);
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public UUID orderId() { return orderId; }
    public UUID shipmentId() { return shipmentId; }
    public UUID deliveryBatchId() { return deliveryBatchId; }
    public LocalDate deliveredOn() { return deliveredOn; }
    public int shipmentCartons() { return shipmentCartons; }
    public int missingCartons() { return missingCartons; }
    public Integer thresholdPercent() { return thresholdPercent; }
    public Integer thresholdCartons() { return thresholdCartons; }
    public boolean aboveThreshold() { return aboveThreshold; }
    public boolean legacyContract() { return legacyContract; }
    public LocalDate chooseDueOn() { return chooseDueOn; }
    public List<Line> lines() { return lines; }
    public Status status() { return status; }
    public Choice choice() { return choice; }
    public ChoiceSource choiceSource() { return choiceSource; }
    public UUID chosenBy() { return chosenBy; }
    public Instant chosenAt() { return chosenAt; }
    public String choiceSnapshot() { return choiceSnapshot; }
    public UUID targetBatchId() { return targetBatchId; }
    public UUID reductionId() { return reductionId; }
    public UUID makeUpShipmentId() { return makeUpShipmentId; }
    public UUID executedBy() { return executedBy; }
    public Instant executedAt() { return executedAt; }
    public boolean onBehalf() { return onBehalf; }
    public UUID supersededById() { return supersededById; }
    public Instant closedAt() { return closedAt; }
    public long version() { return version; }
}
