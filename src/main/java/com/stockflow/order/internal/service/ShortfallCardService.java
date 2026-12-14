package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.OrderReduced;
import com.stockflow.contracts.ShortfallCardChanged;
import com.stockflow.order.api.AfterSalesCards;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.domain.ShortfallCards;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The "Giao thiếu N thùng" cards and the reductions that carry them out (P7b; kltn-docs 17 §4.16, §5.8, BR-40 - BR-43;
 * 15 BR-37; GT-43).
 *
 * <pre>
 *   ShipmentDeliveredWithExceptions / DeliveryOutcomeCorrected ─▶ {@link #redraw}: one card per shipment's shortfall -
 *        SENT (waiting for Sales), or ANSWERED (REDUCE) at or under the contract's threshold; a changed shortfall
 *        supersedes the live card, none left expires it
 *   the day passes ({@link #expireOverdue}) ─▶ ANSWERED, REDUCE pre-selected
 *   Sales choose and carry it out in one step ({@link #execute}) ─▶ EXECUTED: REDUCE makes an order_reduction and
 *        OrderReduced (P8 lowers the money) and settles the cartons on the delivery (P7c: Order.reduceShortfall - the
 *        order may be DELIVERED); a make-up owes them again (Order.makeUpShortfall), holds their stock and waits for the
 *        warehouse's release - with the next batch or on its own - then goes the way goods delivered again go (pick,
 *        check, plan, handover; the card names the shipment)
 *   a correction would give back cartons reduced or made up ─▶ refused (SHORTFALL_REDUCTION_IN_PLACE): the choice is
 *        final (GT-43, 14/12/2026 - the customer no longer chooses, and a reduction is no longer reversed)
 * </pre>
 *
 * <p>Locks: the order's row first, every time; a card and a reduction are written only under it.</p>
 */
@Service
@Transactional
public class ShortfallCardService {

    private static final Logger log = LoggerFactory.getLogger(ShortfallCardService.class);
    /** GT-19: the days to choose when the contract states none (a contract from before the rule). */
    static final int DEFAULT_CHOOSE_DAYS = 7;
    private static final int LIST_LIMIT = 200;

    private final OrderRepository orders;
    private final ShortfallCards cards;
    private final SalesContractRepository contracts;
    private final ContractProperties terms;
    private final DeliveryBatchService batches;
    private final OrderEventPublisher events;
    private final ObjectMapper json;
    private final Clock clock;

    ShortfallCardService(OrderRepository orders, ShortfallCards cards, SalesContractRepository contracts,
                         ContractProperties terms, DeliveryBatchService batches, OrderEventPublisher events,
                         ObjectMapper json, Clock clock) {
        this.orders = orders;
        this.cards = cards;
        this.contracts = contracts;
        this.terms = terms;
        this.batches = batches;
        this.events = events;
        this.json = json;
        this.clock = clock;
    }

    /** P7c: holds a make-up's stock; set by setter, as the services this one is built beside. */
    private ShippingWarehouseService shippingWarehouses;

    /** P8 (15 BR-37): the money of a reduction, settled in the reduction's own transaction. */
    private com.stockflow.payment.api.OrderReductions reductionMoney;

    @org.springframework.beans.factory.annotation.Autowired
    void reductionMoney(com.stockflow.payment.api.OrderReductions reductionMoney) {
        this.reductionMoney = reductionMoney;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void shippingWarehouses(ShippingWarehouseService shippingWarehouses) {
        this.shippingWarehouses = shippingWarehouses;
    }

    // ------------------------------------------------------------------ drawing up

    /**
     * The shipment's shortfall as it stands now, put on a card (GT-28): drawn up when there is one and no card states
     * it; a live card stating another shortfall is SUPERSEDED by the new one; a shortfall gone (delivered in full,
     * failed, corrected) expires the live card. Idempotent: the same shortfall again changes nothing.
     *
     * @param reasons per order line, why its cartons are missing (WET, TORN, CRUSHED, WRONG_ITEM, MISSING); empty when a
     *                correction redraws it (the reasons are fulfillment's per carton)
     */
    public void redraw(UUID orderId, UUID shipmentId, Map<UUID, List<String>> reasons) {
        Order order = orders.findByIdForUpdate(new OrderId(orderId)).orElse(null);
        if (order == null) {
            return;
        }
        OrderShipment shipment = order.shipments().stream().filter(s -> s.id().equals(shipmentId)).findFirst()
                .orElse(null);
        Instant now = now();
        Optional<ShortfallCard> live = cards.liveOfShipment(shipmentId);
        List<ShortfallCard.Line> lines = shipment == null
                || shipment.status() != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS
                ? List.of() : shortfall(order, shipment, reasons);
        if (lines.isEmpty()) {
            live.ifPresent(card -> {
                card.expire(now);
                changed(cards.save(card), order);
                log.info("Order {}: shipment {} has nothing missing any more; shortfall card {} expired",
                        order.orderNumber(), shipmentId, card.code());
            });
            return;
        }
        if (live.isPresent() && live.get().sameShortfall(lines)) {
            return;
        }
        // P7c: what a card carried out settled - reduced or made up - is no longer in {@code lines} (shortfall() nets
        // it), so a card carried out never comes back, and only a shortfall found beyond it draws a new one.
        Optional<SalesContract> contract = contracts.findLiveByOrderId(orderId);
        Integer threshold = contract.map(c -> c.shortfallThresholdPercent(terms.quantityTolerancePercent()))
                .orElse(null);
        int days = contract.map(SalesContract::shortfallChoiceDays).orElse(null) == null ? DEFAULT_CHOOSE_DAYS
                : contract.get().shortfallChoiceDays();
        int shipped = shipment.quantities().keySet().stream().mapToInt(shipment::carriedCartons).sum();
        UUID id = Identifiers.newId();
        live.ifPresent(card -> {
            card.supersede(id, now);
            cards.save(card);
        });
        ShortfallCard card = ShortfallCard.drawUp(id, cards.nextCode(orderId, order.orderNumber().value()), orderId,
                shipmentId, shipment.deliveryBatchId(), shipment.deliveredOn() == null
                        ? BusinessCalendar.date(now) : shipment.deliveredOn(), shipped, lines, threshold, days, now);
        changed(cards.save(card), order);
        live.ifPresent(previous -> changed(cards.find(previous.id()).orElseThrow(), order));
        log.info("Order {}: shipment {} left {} carton(s) missing; shortfall card {} {}", order.orderNumber(),
                shipmentId, card.missingCartons(), card.code(), card.status());
    }

    /**
     * The order lines of the shipment with cartons still missing: carried less received, and - P7c - less what a
     * reduction in force or a make-up carried out settled already (a later correction finding more missing draws a
     * card for the rest only, never the settled cartons again). A line's card counts what is still open of it.
     */
    private static List<ShortfallCard.Line> shortfall(Order order, OrderShipment shipment,
                                                      Map<UUID, List<String>> reasons) {
        Map<UUID, Integer> received = order.receivedCartonsOf(shipment.id());
        List<ShortfallCard.Line> lines = new ArrayList<>();
        for (UUID lineId : shipment.quantities().keySet()) {
            OrderLine line = order.lines().stream().filter(l -> l.id().equals(lineId)).findFirst().orElse(null);
            if (line == null) {
                continue;
            }
            int open = shipment.openShortfall(lineId);
            if (open > 0) {
                int got = Math.min(shipment.carriedCartons(lineId), received.getOrDefault(lineId, 0));
                lines.add(new ShortfallCard.Line(lineId, line.sku().code(), got + open, got, open,
                        reasons == null ? List.of() : reasons.getOrDefault(lineId, List.of())));
            }
        }
        return lines;
    }

    /**
     * A correction of {@code shipmentId}'s delivery may not give back cartons whose shortfall was reduced off the order -
     * a reduction is final (GT-43). Called inside the correction's transaction, under the order's lock, with the cartons
     * received per line afterwards.
     */
    @Transactional(readOnly = true)
    public void requireNoReductionUndone(UUID shipmentId, Map<UUID, Integer> receivedAfter) {
        for (ShortfallCard card : cards.reducedOfShipment(shipmentId)) {
            for (ShortfallCard.Line line : card.lines()) {
                if (receivedAfter.getOrDefault(line.orderLineId(), 0) > line.receivedCartons()) {
                    throw new BusinessException(ErrorCode.SHORTFALL_REDUCTION_IN_PLACE, ("Shortfall card %s reduced "
                            + "%d carton(s) of %s off the order; a reduction is final, so the delivery is not "
                            + "corrected to say they were received").formatted(card.code(), line.missingCartons(),
                            line.sku()), List.of(), Map.of("cardId", card.id(), "reductionId", card.reductionId()));
                }
            }
        }
    }

    // ------------------------------------------------------------------ choosing and carrying out

    /**
     * Sales choose and carry the card out in one step (17 §4.16 steps 72-74 as GT-43 changed them, 14/12/2026).
     *
     * <ul>
     *   <li>A SENT card (waiting for Sales): {@code choice} is required - one of the options the card shows,
     *       MAKE_UP_WITH_NEXT_BATCH naming in {@code targetBatchId} the next batch still unreleased (the one the option
     *       shows). It is recorded as Sales' (choice source SALES, who and when, what was shown kept as evidence) and
     *       carried out at once.</li>
     *   <li>An ANSWERED card - REDUCE chosen by the threshold (UNDER_THRESHOLD) or pre-selected past the day to choose
     *       (EXPIRED) - is carried out as it is: {@code choice}, when given, must be that choice.</li>
     * </ul>
     *
     * <p>REDUCE makes the reduction - per line, the missing cartons at the line's unit price with VAT - tells payment
     * ({@code OrderReduced}, P8) and settles the cartons on the delivery with exceptions, so the order is delivered once
     * nothing else is missing (P7c, BR-40); a make-up becomes a make-up delivery of the card's batch
     * ({@link #executeMakeUp}). Either is final.</p>
     *
     * @throws BusinessException {@code NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code SHORTFALL_CARD_NOT_ACTIONABLE} (a
     *         card not live, a direction not open, another choice on an ANSWERED card); {@code DELIVERY_BATCH_NOT_NEXT}
     *         (the batch named is not the next unreleased); {@code VALIDATION_FAILED} (no choice on a SENT card, a
     *         batch named for another direction or none for the next batch)
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "shortfall-card", resourceId = "#cardId",
            details = "{to: 'EXECUTED', choice: #choice}")
    public AfterSalesCards.ShortfallCardView execute(UUID orderId, UUID cardId, long version,
                                                     ShortfallCard.Choice choice, UUID targetBatchId, UUID by,
                                                     boolean onBehalf) {
        Order order = lock(orderId);
        ShortfallCard card = load(orderId, cardId, version);
        Instant now = now();
        if (card.status() == ShortfallCard.Status.SENT) {
            card = chooseForSales(order, card, choice, targetBatchId, by, now);
        } else if (card.status() == ShortfallCard.Status.ANSWERED) {
            if ((choice != null && choice != card.choice()) || targetBatchId != null) {
                throw new BusinessException(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE, ("Shortfall card %s has %s "
                        + "chosen (%s); it is carried out as it is").formatted(card.code(), card.choice(),
                        card.choiceSource()));
            }
        } else {
            throw new BusinessException(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE, "Shortfall card %s is %s; only a "
                    .formatted(card.code(), card.status()) + "card waiting for Sales is carried out");
        }
        UUID reductionId = null;
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        card.lines().forEach(line -> cartons.put(line.orderLineId(), line.missingCartons()));
        if (card.makeUp()) {
            return executeMakeUp(order, card, cartons, by, onBehalf, now);
        }
        if (card.choice() == ShortfallCard.Choice.REDUCE) {
            reductionId = reduce(order, card, by, now);
        }
        card.execute(reductionId, by, onBehalf, now);
        ShortfallCard saved = cards.save(card);
        // P7c (BR-40): the cartons reduced are owed to nobody - the delivery counts them as received; the order may be
        // delivered now. tg_order_shipment_line_settled checks them against the reduction at commit.
        order.reduceShortfall(card.shipmentId(), cartons, now, by);
        orders.save(order);
        events.publishEventsOf(order);
        changed(saved, order);
        log.info("Order {}: shortfall card {} carried out ({}, {}), order {}", order.orderNumber(), card.code(),
                card.choice(), card.choiceSource(), order.status());
        return view(saved, order);
    }

    /**
     * GT-43: Sales' choice on a SENT card, written before it is carried out - the card is ANSWERED in the database when
     * the reduction is inserted ({@code check_order_reduction}) and SENT never jumps to EXECUTED
     * ({@code check_delivery_shortfall_card}). The saved card is returned, at its new version.
     */
    private ShortfallCard chooseForSales(Order order, ShortfallCard card, ShortfallCard.Choice choice,
                                         UUID targetBatchId, UUID by, Instant now) {
        if (choice == null) {
            throw fieldError("choice", "Choose how the missing cartons are put right");
        }
        if ((choice == ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH) != (targetBatchId != null)) {
            throw fieldError("targetBatchId", "A make-up with the next batch, and only that, names the batch");
        }
        Optional<DeliveryBatch> next = batches.nextUnreleasedAfter(order, card.deliveryBatchId());
        if (choice == ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH) {
            if (next.isEmpty()) {
                throw new BusinessException(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE, ("Shortfall card %s: no batch is "
                        + "left unreleased to take the cartons along; make them up separately").formatted(card.code()));
            }
            if (!next.get().id().equals(targetBatchId)) {
                throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s: the cartons ride with "
                        + "delivery batch %d, the next not released").formatted(order.orderNumber(), next.get().seq()));
            }
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("choice", choice.name());
        snapshot.put("chosenAt", now.toString());
        snapshot.put("missingCartons", card.missingCartons());
        snapshot.put("chooseDueOn", card.chooseDueOn().toString());
        snapshot.put("options", card.options(next.map(DeliveryBatch::seq).orElse(null)).stream()
                .map(o -> Map.of("choice", o.choice().name(), "available", o.available())).toList());
        card.chooseForSales(choice, by, next.map(DeliveryBatch::id).orElse(null), write(snapshot), now);
        return cards.save(card);
    }

    private static BusinessException fieldError(String field, String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(new com.stockflow.common.api.FieldError(field, message, "Invalid")));
    }

    /**
     * P7c (17 §4.16 step 74, GT-12, GT-20): a make-up carried out. The missing cartons are owed again on the order
     * ({@code Order.makeUpShortfall}) and become a make-up delivery of the card's batch from the order's shipping
     * warehouse - with the batch chosen, or, when that one was released meanwhile, the next still unreleased (step 72);
     * when none is left it is carried out on its own and the card says it was switched (owner 12/12/2026). Its stock
     * is held at once
     * from the SKU's stock there, the rest as goods arrive ({@code ShippingWarehouseService.holdMakeUps}); the
     * warehouse manager then releases it - with that batch, or on its own as soon as it is held - and it is picked,
     * checked, planned and handed over as goods delivered again are.
     */
    private AfterSalesCards.ShortfallCardView executeMakeUp(Order order, ShortfallCard card, Map<UUID, Integer> cartons,
                                                            UUID by, boolean onBehalf, Instant now) {
        UUID warehouseId = order.shippingWarehouseId();
        if (warehouseId == null) {
            throw new BusinessException(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE, ("Order %s has no shipping warehouse "
                    + "to deliver the missing cartons of card %s from").formatted(order.orderNumber(), card.code()));
        }
        UUID travelsWith = null;
        if (card.choice() == ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH) {
            java.util.Set<UUID> released = new java.util.HashSet<>();
            batches.releasedBatchIds(order).forEach(released::add);
            travelsWith = released.contains(card.targetBatchId())
                    ? batches.nextUnreleasedAfter(order, card.deliveryBatchId()).map(DeliveryBatch::id).orElse(null)
                    : card.targetBatchId();
        }
        card.executeMakeUp(warehouseId, travelsWith, by, onBehalf, now);
        ShortfallCard saved = cards.save(card);
        order.makeUpShortfall(card.shipmentId(), cartons, now, by);
        if (shippingWarehouses != null) {
            shippingWarehouses.holdMakeUps(order);
        }
        orders.save(order);
        events.publishEventsOf(order);
        changed(saved, order);
        log.info("Order {}: shortfall card {} carried out as a make-up ({}), order {}", order.orderNumber(),
                card.code(), card.choice(), order.status());
        return view(saved, order);
    }

    /**
     * Owner decision 12/12/2026 (17 §5.8: a card's direction ends with the order's rest closed or terminated): before
     * the rest of {@code order} is closed, every make-up carried out and not handed over is cancelled - its holds given
     * back, its task cancelled ({@code RedeliveryWithdrawn}), its production order stopped with the order's others
     * (the closure's own listener) - and its cartons are reduced off the order instead ({@code OrderReduced}, as any
     * reduction). One handed over refuses the closure until its result is known (a failure opens its own case, a
     * delivery settles it). On the order the caller locked; in its transaction, before it closes anything.
     *
     * @throws BusinessException {@code SHORTFALL_MAKE_UP_ON_ITS_WAY}
     */
    public void cancelMakeUpsForClosure(Order order, UUID by, Instant at) {
        UUID orderId = order.id().value();
        for (ShortfallCard card : cards.makeUpsOf(orderId)) {
            if (card.makeUpCancelledAt() != null) {
                continue;
            }
            if (card.makeUpShipmentId() != null) {
                OrderShipment shipment = order.shipments().stream()
                        .filter(s -> s.id().equals(card.makeUpShipmentId())).findFirst().orElse(null);
                if (shipment != null && shipment.status() == OrderShipmentStatus.HANDED_OVER) {
                    throw new BusinessException(ErrorCode.SHORTFALL_MAKE_UP_ON_ITS_WAY, ("Order %s: the make-up of "
                            + "shortfall card %s left on shipment %s and its result is not known; close the rest once "
                            + "it is").formatted(order.orderNumber(), card.code(), card.makeUpShipmentId()));
                }
                continue;
            }
            boolean released = card.makeUpReleasedAt() != null;
            if (shippingWarehouses != null) {
                shippingWarehouses.releaseMakeUpHolds(card);
            }
            card.cancelMakeUp(at);
            ShortfallCard saved = cards.save(card);
            Map<UUID, Integer> cartons = new LinkedHashMap<>();
            card.lines().forEach(line -> cartons.put(line.orderLineId(), line.missingCartons()));
            order.cancelMakeUp(card.shipmentId(), cartons, at, by);
            reduce(order, card, by, at);
            if (released) {
                events.publish(new com.stockflow.contracts.RedeliveryWithdrawn(orderId, order.orderNumber().value(),
                        card.id(), by, at));
            }
            changed(saved, order);
            log.info("Order {}: the make-up of shortfall card {} cancelled with the rest of the order; its {} "
                    + "carton(s) reduced instead", order.orderNumber(), card.code(), card.missingCartons());
        }
    }

    /** A reduction of the card's missing cartons, written and announced ({@code OrderReduced}); its id. */
    private UUID reduce(Order order, ShortfallCard card, UUID by, Instant now) {
        List<ShortfallCards.ReductionLine> lines = card.lines().stream().map(line -> {
            OrderLine ordered = order.lines().stream().filter(l -> l.id().equals(line.orderLineId())).findFirst()
                    .orElseThrow();
            BigDecimal gross = grossPerCarton(ordered);
            return new ShortfallCards.ReductionLine(line.orderLineId(), card.deliveryBatchId(),
                    line.missingCartons(), gross, gross.multiply(BigDecimal.valueOf(line.missingCartons()))
                    .setScale(0, RoundingMode.HALF_UP));
        }).toList();
        ShortfallCards.Reduction reduction = new ShortfallCards.Reduction(Identifiers.newId(), order.id().value(),
                "SHORTFALL_CARD", card.id(), by, now, null, null, null, lines);
        cards.saveReduction(reduction);
        if (reductionMoney != null) {
            // P8 (15 BR-37): what the cartons were worth comes off the installments in this transaction - the
            // remainder of the batch first - and what was paid above that is payable to the customer.
            java.util.Set<UUID> batchIds = new java.util.HashSet<>();
            lines.forEach(l -> {
                if (l.deliveryBatchId() != null) {
                    batchIds.add(l.deliveryBatchId());
                }
            });
            reductionMoney.settle(new com.stockflow.payment.api.OrderReductions.SettleReductionCommand(
                    order.id().value(), reduction.id(), batchIds, reduction.amount(), by, now));
        }
        events.publish(new OrderReduced(Identifiers.newId(), reduction.id(), order.id().value(),
                order.orderNumber().value(), order.customerId(), reduction.source(), card.id(),
                lines.stream().map(l -> new OrderReduced.Line(l.orderLineId(), l.deliveryBatchId(), l.cartons(),
                        l.unitPriceGross(), l.amount())).toList(), reduction.amount(), by, now));
        return reduction.id();
    }

    /** One carton of the line at its unit price with its VAT rate, 4 decimals (the reduction line's unit price). */
    static BigDecimal grossPerCarton(OrderLine line) {
        int perCarton = line.unitsPerCarton() == null ? 1 : line.unitsPerCarton();
        BigDecimal rate = line.taxRate() == null ? BigDecimal.ZERO : line.taxRate();
        return line.unitPrice().amount().multiply(BigDecimal.valueOf(perCarton))
                .multiply(BigDecimal.valueOf(100).add(rate)).divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP);
    }

    /**
     * The daily pass (GT-19, GT-27): a SENT card under the rule past its day to choose has REDUCE pre-selected
     * (EXPIRED) - Sales then carry it out; one under a contract from before the rule is left for Sales to choose, who
     * are reminded ({@link ShortfallCardJob}).
     *
     * @return the cards a contract from before the rule leaves overdue
     */
    public List<ShortfallCard> expireOverdue() {
        LocalDate today = BusinessCalendar.date(clock.instant());
        List<ShortfallCard> remind = new ArrayList<>();
        for (ShortfallCard due : cards.sentDueBefore(today, LIST_LIMIT)) {
            if (due.legacyContract()) {
                remind.add(due);
                continue;
            }
            Order order = lock(due.orderId());
            ShortfallCard card = cards.find(due.id()).orElseThrow();
            if (!card.expiresToReduce(today)) {
                continue;
            }
            card.expireToReduce(now());
            changed(cards.save(card), order);
            log.info("Order {}: shortfall card {} not chosen by {}; REDUCE pre-selected for Sales to carry out", order.orderNumber(),
                    card.code(), card.chooseDueOn());
        }
        return remind;
    }

    // ------------------------------------------------------------------ reading

    /** The order's cards, oldest first, as staff read them. */
    @Transactional(readOnly = true)
    public List<AfterSalesCards.ShortfallCardView> ofOrder(UUID orderId) {
        Order order = orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        return cards.ofOrder(orderId).stream().map(card -> view(card, order)).toList();
    }

    /** The customer's own order's cards; not found for another customer's. */
    @Transactional(readOnly = true)
    public List<AfterSalesCards.ShortfallCardView> ofOwnOrder(UUID customerId, UUID orderId) {
        Order order = orders.findById(new OrderId(orderId)).filter(o -> o.customerId().equals(customerId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        return cards.ofOrder(orderId).stream().map(card -> view(card, order)).toList();
    }

    /** Sales' work list: the cards in {@code status} of the customers given (all when null), changed last first. */
    @Transactional(readOnly = true)
    public List<AfterSalesCards.ShortfallCardView> list(ShortfallCard.Status status, Collection<UUID> customers,
                                                        int limit) {
        Map<UUID, Order> read = new java.util.HashMap<>();
        return cards.list(status, customers, Math.min(Math.max(limit, 1), LIST_LIMIT)).stream()
                .map(card -> view(card, read.computeIfAbsent(card.orderId(), id -> orders.findById(new OrderId(id))
                        .orElseThrow()))).toList();
    }

    /** One card, the customer's view (the chat card - information only since GT-43). */
    @Transactional(readOnly = true)
    public Optional<AfterSalesCards.ShortfallCardView> find(UUID cardId) {
        return cards.find(cardId).flatMap(card -> orders.findById(new OrderId(card.orderId()))
                .map(order -> view(card, order)));
    }

    AfterSalesCards.ShortfallCardView view(ShortfallCard card, Order order) {
        OrderShipment shipment = order.shipments().stream().filter(s -> s.id().equals(card.shipmentId())).findFirst()
                .orElse(null);
        DeliveryBatch target = card.status() == ShortfallCard.Status.SENT
                ? batches.nextUnreleasedAfter(order, card.deliveryBatchId()).orElse(null)
                : card.targetBatchId() == null ? null : batches.batch(order, card.targetBatchId()).orElse(null);
        Integer nextSeq = target == null ? null : target.seq();
        Instant reversed = card.reductionId() == null ? null
                : cards.findReduction(card.reductionId()).map(ShortfallCards.Reduction::revertedAt).orElse(null);
        return new AfterSalesCards.ShortfallCardView(card.id(), card.code(), order.id().value(),
                order.orderNumber().value(), order.customerId(), card.shipmentId(),
                shipment == null || shipment.carriage() == null ? null : shipment.carriage().shipmentCode(),
                card.deliveryBatchId(), batches.batch(order, card.deliveryBatchId()).map(DeliveryBatch::seq)
                .orElse(null), card.deliveredOn(), card.status().name(), card.missingCartons(),
                card.thresholdPercent(), card.thresholdCartons(), card.aboveThreshold(), card.legacyContract(),
                card.lines().stream().map(l -> new AfterSalesCards.ShortfallLine(l.orderLineId(), l.sku(), null,
                        l.shipmentCartons(), l.receivedCartons(), l.missingCartons(), l.reasons())).toList(),
                card.options(nextSeq).stream().map(o -> new AfterSalesCards.ShortfallOption(o.choice().name(),
                        o.available() && card.status() == ShortfallCard.Status.SENT, o.targetBatchSeq(),
                        o.targetBatchSeq() == null ? null : target.id())).toList(),
                card.choice() == null ? null : card.choice().name(),
                card.choiceSource() == null ? null : card.choiceSource().name(), card.chosenAt(), card.chosenBy(),
                card.chooseDueOn(), card.executedAt(), card.executedBy(), card.makeUpShipmentId(), card.reductionId(),
                reversed, card.version(), card.closedAt() != null ? card.closedAt()
                : card.executedAt() != null ? card.executedAt() : card.chosenAt(),
                card.makeUpShipmentId() == null ? null : order.shipments().stream()
                        .filter(s -> s.id().equals(card.makeUpShipmentId())).findFirst()
                        .map(s -> s.carriage() == null ? null : s.carriage().shipmentCode()).orElse(null),
                card.makeUpTravelsWithBatchId() == null ? null : batches.batch(order, card.makeUpTravelsWithBatchId())
                        .map(DeliveryBatch::seq).orElse(null), card.makeUpReleasedAt(),
                card.makeUpSwitchedToSeparate());
    }

    private void changed(ShortfallCard card, Order order) {
        events.publish(new ShortfallCardChanged(Identifiers.newId(), card.id(), order.id().value(),
                order.orderNumber().value(), order.customerId(), card.shipmentId(), card.status().name(),
                card.choice() == null ? null : card.choice().name(), clock.instant()));
    }

    private Order lock(UUID orderId) {
        return orders.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
    }

    private ShortfallCard load(UUID orderId, UUID cardId, long version) {
        ShortfallCard card = cards.find(cardId).filter(c -> c.orderId().equals(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No shortfall card " + cardId
                        + " on order " + orderId));
        if (card.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Shortfall card %s changed since it was read "
                    + "(version %d, now %d)").formatted(card.code(), version, card.version()));
        }
        return card;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("A choice's snapshot is plain values", e);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
