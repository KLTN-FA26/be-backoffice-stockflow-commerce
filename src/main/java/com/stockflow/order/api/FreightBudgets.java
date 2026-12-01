package com.stockflow.order.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The shipping budget of one carton of order lines (VC-11; HOP-DONG-API §1.9, §4.1), copied onto each line at
 * conversion from the quote line as sent. Fulfillment sums it over the cartons on a vehicle to get the trip's budget -
 * the budget share of the goods on board by volume, for one order or several - and compares the booked price with it.
 */
public interface FreightBudgets {

    /**
     * The budget per carton of each of {@code orderLineIds} that has one, 4 decimals. A line without one - converted
     * before the budget existed, a carton that could not be measured, or not ordered in cartons - is absent, and so is
     * an id that names no line. One statement, read in the caller's transaction when there is one.
     */
    Map<UUID, BigDecimal> perCartonBudgets(Collection<UUID> orderLineIds);
}
