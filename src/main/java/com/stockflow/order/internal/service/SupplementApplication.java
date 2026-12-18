package com.stockflow.order.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.OrderAmended;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderAmendments;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteFee;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.SupplementRules;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Applies an accepted supplementary quote to its order (flow audit 2026-12-03 §6.4), inside the transaction of the
 * customer's acceptance: the order, its contract and the supplement move together or not at all. Called by
 * {@code QuoteService.accept} after the supplement is ACCEPTED, with the supplement's row locked (L3: supplement, then
 * the order, then its contract).
 *
 * <p>The order of the writes is the point: the contract is made a DRAFT first (a sent contract's batch lines may not
 * change, and a removed order line takes its batch lines with it); the {@code order_amendment} row next, which marks the
 * transaction as the one amending the order ({@code tg_order_line_frozen} lets it write the lines - Hibernate inserts
 * new lines before it moves the order row back to DRAFT); the order then; the contract's schedule and plan last, on the
 * lines as they now are.</p>
 */
@Component
class SupplementApplication {

    private final OrderRepository orders;
    private final SalesContractRepository contracts;
    private final SalesContractService contractSteps;
    private final OrderAmendments amendments;
    private final ApplicationEventPublisher events;
    private final ObjectMapper json;
    private final PlateFees plates;

    SupplementApplication(OrderRepository orders, SalesContractRepository contracts,
                          SalesContractService contractSteps, OrderAmendments amendments,
                          ApplicationEventPublisher events, ObjectMapper json, PlateFees plates) {
        this.orders = orders;
        this.contracts = contracts;
        this.contractSteps = contractSteps;
        this.amendments = amendments;
        this.events = events;
        this.json = json;
        this.plates = plates;
    }

    /**
     * The accepted supplement applied to its order; once - a second call for the same supplement changes nothing.
     *
     * @return the order's number
     * @throws com.stockflow.common.error.BusinessException 409 {@code QUOTE_SUPPLEMENT_NOT_ALLOWED} when the order moved
     *                                                      meanwhile (the customer signed in another tab): nothing moves
     */
    public String apply(Quote supplement, UUID by, Instant at) {
        Quote.Supplement what = supplement.supplement();
        Order order = orders.findByIdForUpdate(new OrderId(what.amendsOrderId()))
                .orElseThrow(() -> new NotFoundException("order", what.amendsOrderId()));
        if (amendments.applied(supplement.id())) {
            return order.orderNumber().value();
        }
        SalesContract live = contracts.findLiveByOrderId(order.id().value()).orElse(null);
        SupplementRules.requireAmendable(order, live == null ? null : live.status());
        BigDecimal before = order.total().amount();
        java.util.Set<String> printedBefore = printed(order);
        Map<UUID, String> charged = new java.util.TreeMap<>();
        java.util.Set<String> added = new java.util.TreeSet<>();
        for (QuoteFee fee : supplement.offer().fees()) {
            if (fee.plate() != null) {
                fee.plate().makings().forEach(m -> charged.put(m.setId(), fee.sku().code()));
            }
        }
        supplement.offer().lines().stream().filter(line -> line.amendment() != null
                        && line.amendment().role() == com.stockflow.order.internal.domain.QuoteLine.LineRole.ADD)
                .forEach(line -> added.add(line.sku().code()));
        // SOAT-CODE-14 M2: every plate lock the application needs, once and sorted, right after the order's - the SKUs
        // of the removed, kept and added lines and plate fees, the sets charged and those the order carries - so that
        // giving makings back and recording the new ones below only take locks already held (a production start takes
        // the same ones in the same order).
        java.util.Set<String> touched = new java.util.TreeSet<>(printedBefore);
        supplement.offer().lines().forEach(line -> touched.add(line.sku().code()));
        supplement.offer().fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null).forEach(fee -> touched.add(fee.sku().code()));
        // SOAT-CODE-15 P5: none of it when no plate making is involved.
        plates.lockForSupplement(order.id().value(), touched, charged.keySet(), supplement.offer().fees().stream()
                .anyMatch(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE));
        SalesContract contract = contractSteps.prepareAmendment(order, supplement.quoteNumber(), by, at);
        order.reopenContractForAmendment(by, at);
        order.amend(lines(order, supplement), fees(supplement));
        BigDecimal after = order.total().amount();
        amendments.record(new OrderAmendments.Amendment(Identifiers.newId(), order.id().value(), supplement.id(), null,
                contract == null ? null : contract.id(), contract == null ? null : contract.revision(), before, after,
                at, by), summary(supplement));
        Order saved = orders.save(order);
        // QUYET-DINH-16-12 C6 (SOAT-CODE-13 N1): a making the order paid for and no longer prints with - a SKU taken off
        // with its plate fee - is given back while its plates are not made (OWED again, as at a cancellation before
        // production); one made meanwhile is the order's for good, and the supplement is refused. Under the plate
        // locks, after the order, against the order as it now is (its lines and plate fee lines).
        java.util.Set<String> printedAfter = printed(saved);
        java.util.Set<String> gone = new java.util.TreeSet<>(printedBefore);
        gone.removeAll(printedAfter);
        // SOAT-CODE-14 M1: a making stays carried only through a SKU the order had and keeps, or through an added SKU's
        // own plate fee charging it again - never silently through an added SKU.
        java.util.Set<String> keptFromBefore = new java.util.TreeSet<>(printedBefore);
        keptFromBefore.retainAll(printedAfter);
        plates.giveBackRemoved(saved.id().value(), gone, keptFromBefore, charged.keySet(), supplement.quoteNumber(),
                by);
        // B2.5 (KE-HOACH 3.11.5): the order now carries the fee of every making an added SKU's plate fee charges, as
        // the supplement was sent with it (SOAT-CODE-12 F2: a revision may pay for its own plates and its base's remake)
        // - after the order's lock, as a conversion records it. A making an added SKU prints with and nobody pays for
        // is told (C5).
        plates.recordFees(saved.id().value(), charged, added, by);
        if (contract != null) {
            contractSteps.redoAfterAmendment(contract, saved, at);
        }
        events.publishEvent(new OrderAmended(saved.id().value(), saved.orderNumber().value(), saved.customerId(),
                supplement.id(), supplement.quoteNumber(), contract == null ? null : contract.id(),
                contract == null ? null : contract.revision(), before, after, by, at));
        return saved.orderNumber().value();
    }

    /**
     * The order's lines after the change, in the supplement's order: a KEEP line is the order line as it is (its split
     * over the batches the supplement planned), a CHANGE line a new line under the same id at what was accepted, an ADD
     * line a new line whose id is derived from the supplement and the line - so the same supplement writes the same
     * rows. A line the supplement removes is simply not there.
     */
    private static List<OrderLine> lines(Order order, Quote supplement) {
        List<OrderLine> lines = new ArrayList<>();
        for (QuoteLine line : supplement.offer().lines()) {
            QuoteLine.Amendment role = line.amendment();
            if (role.role() == QuoteLine.LineRole.KEEP) {
                OrderLine kept = order.findLine(role.orderLineId()).orElseThrow(() -> new IllegalStateException(
                        "Order line " + role.orderLineId() + " of " + supplement.quoteNumber() + " is gone"));
                lines.add(kept.withShippingPlan(line.batchCartons(), kept.shippingSurchargePerCarton()));
                continue;
            }
            OrderLine was = role.role() == QuoteLine.LineRole.CHANGE ? order.findLine(role.orderLineId())
                    .orElseThrow(() -> new IllegalStateException("Order line " + role.orderLineId() + " is gone"))
                    : null;
            UUID id = was != null ? was.id() : UUID.nameUUIDFromBytes(("quote-supplement-line:" + supplement.id() + ":"
                    + line.id()).getBytes(StandardCharsets.UTF_8));
            OrderLine next = Order.line(id, line.sku(), line.acceptedUnits(), line.acceptedUnitPrice(), null)
                    .withCartons(line.uomConversionId(), line.acceptedQuantity(), line.unitsPerCarton())
                    // D8 (ADR-0022): a line drawn from the supplement's pricing request carries no shipping
                    // surcharge, its cost includes the freight - 0 on the order, as placeQuotedOrder writes it, so the
                    // order still has its shipping plan for the next supplement and for invoicing until L6.
                    .withShippingPlan(line.batchCartons(), line.shippingSurchargePerCarton() == null
                            && supplement.pricingRequestId() != null ? java.math.BigDecimal.ZERO
                            : line.shippingSurchargePerCarton())
                    // Pricing plan section 4: the surcharge as the supplement accepted it; its fee comes with the fees.
                    .withCartonSurcharge(line.cartonSurcharge());
            if (line.taxRate() != null) {
                next.withTax(line.taxRate());
            }
            // D6 (quote rework 18/12): the line is the SUPPLEMENT request's line it was drawn from, so its producer is
            // that request's route (RouteProducerQueries); a changed line the request does not name keeps the one it
            // had. Built anew, the line would otherwise lose the link and print with no route producer.
            next.withPricingRequestLine(line.pricingRequestLineId() != null ? line.pricingRequestLineId()
                    : was != null ? was.pricingRequestLineId() : null);
            next.withRequestedDeliveryDate(was != null ? was.requestedDeliveryDate()
                    : supplement.offer().requestedDeliveryDate());
            lines.add(next);
        }
        return lines;
    }

    /** The fee lines as the supplement has them; a fee of the same kind and SKU keeps the order's id (Order#amend). */
    private static List<OrderFee> fees(Quote supplement) {
        List<OrderFee> fees = new ArrayList<>();
        for (QuoteFee fee : supplement.offer().fees()) {
            UUID id = UUID.nameUUIDFromBytes(("quote-supplement-fee:" + supplement.id() + ":" + fee.kind() + ":"
                    + (fee.sku() == null ? "" : fee.sku().code())).getBytes(StandardCharsets.UTF_8));
            fees.add(OrderFee.of(id, fee.kind(), fee.sku(), fee.amount(), fee.taxRate()));
        }
        return fees;
    }

    /**
     * The SKUs an order prints with as far as plates go: its lines' and its plate fee lines' - the SKUs
     * {@code ordering.plate_set_printed_by_order} reads (a plate fee line may stay after its SKU went, SOAT-CODE-13 N1).
     */
    private static java.util.Set<String> printed(Order order) {
        java.util.Set<String> skus = new java.util.TreeSet<>();
        order.lines().forEach(line -> skus.add(line.sku().code()));
        order.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null).forEach(fee -> skus.add(fee.sku().code()));
        return skus;
    }

    /** What changed, kept on the amendment row: the SKUs added, changed (cartons before → after) and removed. */
    private String summary(Quote supplement) {
        Map<String, Object> summary = new LinkedHashMap<>();
        List<String> added = new ArrayList<>();
        List<Map<String, Object>> changed = new ArrayList<>();
        for (QuoteLine line : supplement.offer().lines()) {
            switch (line.amendment().role()) {
                case ADD -> added.add(line.sku().code());
                case CHANGE -> {
                    Map<String, Object> change = new LinkedHashMap<>();
                    change.put("sku", line.sku().code());
                    change.put("cartonsBefore", line.amendment().cartonsBefore());
                    change.put("cartonsAfter", line.acceptedQuantity());
                    change.put("unitPriceBefore", line.amendment().unitPriceBefore());
                    change.put("unitPriceAfter", line.acceptedUnitPrice().amount());
                    changed.add(change);
                }
                default -> { }
            }
        }
        summary.put("added", added);
        summary.put("changed", changed);
        summary.put("removed", supplement.removals().stream().map(r -> r.sku().code()).toList());
        try {
            return json.writeValueAsString(summary);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException("Could not record the amendment", impossible);
        }
    }
}
