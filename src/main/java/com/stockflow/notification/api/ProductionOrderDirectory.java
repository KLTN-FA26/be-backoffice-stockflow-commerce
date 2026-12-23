package com.stockflow.notification.api;

import java.util.Optional;
import java.util.UUID;

/**
 * What a notice about a production order's goods needs of the order module, read when the notice is written and
 * <b>implemented by the order module</b>: it reads delivery state through {@code notification :: api}, so notification
 * calling it would form a cycle. The dependency is inverted, as {@link CustomerDirectory} is. A module test that boots
 * notification without order mocks this interface.
 */
public interface ProductionOrderDirectory {

    /**
     * The sales order the production order was drawn up for, if it is still open and short of cartons of the production
     * order's SKUs - what the Production Coordinator is told when a carton of the production order's goods is written
     * off as damaged (kltn-docs 17 §4.13 step 51). Empty when there is no such production order, the order is closed or
     * cancelled, or it lacks nothing of them (a surplus carton: no replacement is drawn up, step 54).
     */
    Optional<ShortSalesOrder> shortSalesOrder(UUID productionOrderId);
}
