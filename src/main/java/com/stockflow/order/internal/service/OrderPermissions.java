package com.stockflow.order.internal.service;

/**
 * Permission resources of the order module that a service checks as well as a controller. The controller layer reads
 * them through {@code OrderResources}; they live here because a service may not depend on the controller package.
 *
 * <p>Every check is a permission, never a role name (ADR-0008, lead's rule 2026-10-22).</p>
 */
public final class OrderPermissions {

    /** Quotes: drawing one up from a quote request, on the inbox or the chat card, is creating one (AUTH-2). */
    public static final String QUOTES = "sales-quotes";

    /**
     * Cost sheets (ADR-0021): whoever reads them reads every pricing request, and the print comparison with the old
     * cost; without it, Sales Staff read the requests of the customers they act for only.
     */
    public static final String COST_SHEETS = "sales-cost-sheets";

    /**
     * The margins card of a customer's sales history: unit price, cost at the time and margin of each sale. READ for the
     * Sales Manager, the Accountant and the administrator (V20270420002410, review SOAT-LUONG-A A1, owner decision
     * 16/12/2026): a unit cost is not a deal's
     * margin, so holding {@link #COST_SHEETS} (the coordinator) does not open it. Its holders read every customer's history.
     */
    public static final String CUSTOMER_HISTORY_MARGINS = "sales-customer-history-margins";

    /** Pricing requests (quote rework 18/12): CREATE confirms and revises one, UPDATE cancels it. */
    public static final String PRICING_REQUESTS = "sales-pricing-requests";

    /**
     * The routes of pricing requests: READ opens the routing view and the costing facts and shows a request's producers
     * (D10); UPDATE locks, corrects and returns a route.
     */
    public static final String PRICING_ROUTES = "production-pricing-routes";

    /** Route changes ({@code RouteChangeController}): CREATE asks or withdraws one. */
    public static final String ROUTE_CHANGES = "production-route-changes";

    /** Production dispatch: its READ holders see which producer prints a customer's goods (D10). */
    public static final String PRODUCTION_DISPATCH = "production-dispatch";

    private OrderPermissions() {
    }
}
