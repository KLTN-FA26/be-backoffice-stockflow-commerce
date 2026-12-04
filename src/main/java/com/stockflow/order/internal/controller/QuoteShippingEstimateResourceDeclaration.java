package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code sales-quote-shipping-estimates} (V20270131000100): Sales' estimate of the trucks a quote's cartons
 * take ({@code POST /api/v1/quote-shipping-estimates/totals}, {@code /vehicles}: CREATE) and the estimates kept for a
 * quote ({@code GET /api/v1/quotes/{quoteId}/shipping-estimates}: READ). One of those paths lives on
 * {@link QuoteController}, which already declares {@code sales-quotes}, so the resource is declared here, once: the
 * controller serving the other two guards its handlers with it and declares no {@code @PermissionResource} of its own
 * ({@code PermissionCatalog} refuses a code declared twice).
 *
 * <p>A marker, not a bean, as {@link QuotePriceApprovalsResourceDeclaration}: {@code PermissionCatalogValidator} scans
 * the classpath for {@code @PermissionResource}.</p>
 */
@PermissionResource(
        code = OrderResources.QUOTE_SHIPPING_ESTIMATES,
        group = "Sales",
        label = "Quote shipping estimates",
        route = "/sales/quotes",
        apiPath = "/api/v1/quote-shipping-estimates",
        actions = {Action.CREATE, Action.READ})
final class QuoteShippingEstimateResourceDeclaration {

    private QuoteShippingEstimateResourceDeclaration() {
    }
}
