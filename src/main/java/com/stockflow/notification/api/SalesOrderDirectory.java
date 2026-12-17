package com.stockflow.notification.api;

import java.util.Optional;
import java.util.UUID;

/**
 * The number of a sales order, read when a notice about it is written: asked by notification when it tells Sales an
 * order was released ({@code OrderReleased} names the order by id only), <b>implemented by the order module</b> (quote
 * rework B4.3).
 *
 * <p>The dependency is inverted as {@link ProductionOrderDirectory}'s is: order depends on this module (the inbox, the
 * sales audiences), so notification cannot call it. A module test that boots notification without order mocks this
 * interface.</p>
 */
public interface SalesOrderDirectory {

    /** The order's number ({@code SO-...}); empty for an unknown order. */
    Optional<String> orderNumber(UUID orderId);
}
