package com.stockflow.order.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What orders charged their customers for shipping, for the freight P&L (VC-15; HOP-DONG-API §1.12, §4.1): the fee the
 * customer pays set against what the vehicles cost. Only the SHIPPING_FEE line counts; an address change's surcharge and
 * a redelivery or failed trip's fee are left out (O-16). The report spreads the fee over the order's cartons, weighted by
 * each line's budget per carton when every line has one, so the lines carry what that needs.
 */
public interface FreightCharges {

    /**
     * One line of an order.
     *
     * @param perCartonBudget the line's shipping budget per carton (VC-11), or null
     * @param netCartons      cartons ordered less those closed out of the line ({@code (quantity - cancelled_quantity)
     *                        / units_per_carton}); 0 for a line not ordered in cartons, which has no carton to weigh
     */
    record Line(UUID orderLineId, BigDecimal perCartonBudget, int netCartons) { }

    /**
     * What one order charged for shipping, excluding VAT: what the report counts as revenue is {@code
     * shippingFeeExclVat - waived}.
     *
     * @param shippingFeeExclVat the order's SHIPPING_FEE line, excluding VAT; zero when it has none
     * @param waived             the part of that fee waived because goods did not reach the customer (WF-05 Q-19),
     *                           excluding VAT: {@link ShippingFeeWaivers#waivedOf} keeps it with VAT, so it is scaled
     *                           by the fee's own net-to-gross ratio, 4 decimals. Zero when nothing was waived
     * @param lines              every line of the order
     */
    record Charge(UUID orderId, String orderNumber, UUID customerId, BigDecimal shippingFeeExclVat, BigDecimal waived,
                  List<Line> lines) { }

    /**
     * The charges of {@code orderIds}; an id naming no order is absent. Set-based and read-only: a fixed number of
     * statements whatever the number of orders.
     */
    Map<UUID, Charge> of(Collection<UUID> orderIds);
}
