package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code sales-pricing-requests} (V20270421000700) until the pricing request controller exists: a marker, not
 * a bean, as {@link FreightSettingsResourceDeclaration}; {@code PermissionCatalogValidator} scans the classpath for
 * {@code @PermissionResource}. Lane L1 moves the declaration onto its controller and deletes this class - one resource
 * is declared once.
 */
@PermissionResource(
        code = OrderResources.PRICING_REQUESTS,
        group = "Sales",
        label = "Pricing requests",
        route = "/sales/pricing-requests",
        apiPath = "/api/v1/pricing-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
final class PricingRequestsResourceDeclaration {

    private PricingRequestsResourceDeclaration() {
    }
}
