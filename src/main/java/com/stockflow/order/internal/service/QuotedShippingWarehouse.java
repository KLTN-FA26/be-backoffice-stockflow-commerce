package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.repository.QuoteSearch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * The warehouse an order's own quote priced its freight from, and the order shipping from it (owner decision
 * 2026-12-06). Before it the quote's "Kho dự kiến xuất" only priced the route and Sales chose the shipping warehouse again
 * once the order was CONFIRMED: two choices that could disagree, the fee charged for one route and the goods leaving by
 * another. Now the order ships from the quote's warehouse unless Sales change it, and Sales are shown which warehouse
 * the fee was priced from when they do.
 *
 * <p>The quote is the standard quote converted into the order ({@code converted_order_id}); a supplementary quote never
 * decides the warehouse - it amends lines of an order already placed.</p>
 */
@Service
public class QuotedShippingWarehouse {

    private static final Logger log = LoggerFactory.getLogger(QuotedShippingWarehouse.class);

    private final QuoteSearch quotes;
    private final WarehouseDirectory warehouses;
    private final ShippingWarehouseService shippingWarehouses;

    QuotedShippingWarehouse(QuoteSearch quotes, WarehouseDirectory warehouses,
                            ShippingWarehouseService shippingWarehouses) {
        this.quotes = quotes;
        this.warehouses = warehouses;
        this.shippingWarehouses = shippingWarehouses;
    }

    /**
     * The warehouse the order's quote priced its freight from, named (active or not: the fee was priced on it all the
     * same); empty for an order no quote became, or a quote without one (sent before VC-9).
     */
    @Transactional(readOnly = true)
    public Optional<WarehouseDirectory.Warehouse> quotedWarehouseOf(UUID orderId) {
        return quotes.quoteOfOrder(orderId).map(QuoteSearch.QuoteOfOrder::originWarehouseId)
                .flatMap(warehouses::find);
    }

    /**
     * The order has just become CONFIRMED: it ships from its quote's warehouse, chosen by the system in the name of the
     * quote's salesperson ({@link ShippingWarehouseService#chooseFirst}) - its stock held there as a choice by hand holds
     * it, even when another warehouse has more, since the fee was priced on that route.
     *
     * <p>Nothing is chosen - and the Production Coordinator chooses by hand (V20270421003000) - for an order no quote became, a quote without a
     * warehouse or whose warehouse is no longer active, or a quote nobody can be named as the chooser of
     * ({@code shipping_warehouse_chosen_by} is a user). The chooser is the customer's Sales owner when the quote was drawn
     * up, else whoever drew it up, else whoever sent it.</p>
     *
     * <p>A transaction of its own ({@code REQUIRES_NEW}): the caller is the listener of the confirmation, after its commit,
     * and a refusal here rolls back this choice only - never the confirmation, the receipt that made it, or the
     * listener's own notice. Every read is made in here, so the caller reads the order afresh afterwards.</p>
     *
     * @return whether a warehouse was chosen now
     * @throws RuntimeException a refusal of the choice ({@code BusinessException}) or a failure to hold; nothing of the
     *         choice is kept, and the caller treats it as no choice
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean chooseForConfirmed(UUID orderId) {
        QuoteSearch.QuoteOfOrder quote = quotes.quoteOfOrder(orderId).orElse(null);
        if (quote == null) {
            log.debug("Order {} was not converted from a quote: the coordinator chooses its shipping warehouse", orderId);
            return false;
        }
        if (quote.originWarehouseId() == null) {
            log.info("Quote {} names no warehouse: the coordinator chooses the shipping warehouse of order {}", quote.quoteNumber(),
                    orderId);
            return false;
        }
        boolean active = warehouses.active().stream().anyMatch(w -> w.id().equals(quote.originWarehouseId()));
        if (!active) {
            log.warn("Quote {}: its warehouse {} is no longer active; the coordinator chooses the shipping warehouse of order {}",
                    quote.quoteNumber(), quote.originWarehouseId(), orderId);
            return false;
        }
        UUID by = quote.salesOwnerId() != null ? quote.salesOwnerId()
                : quote.draftedBy() != null ? quote.draftedBy() : quote.sentBy();
        if (by == null) {
            log.warn("Quote {} names nobody who drew it up; the coordinator chooses the shipping warehouse of order {}",
                    quote.quoteNumber(), orderId);
            return false;
        }
        boolean chosen = shippingWarehouses.chooseFirst(orderId, quote.originWarehouseId(), by).isPresent();
        if (chosen) {
            log.info("Order {} ships from {}, the warehouse of quote {}", orderId, quote.originWarehouseId(),
                    quote.quoteNumber());
        }
        return chosen;
    }
}
