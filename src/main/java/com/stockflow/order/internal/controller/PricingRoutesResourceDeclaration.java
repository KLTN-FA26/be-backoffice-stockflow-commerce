package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code production-pricing-routes} (V20270421000700) until the routing controller exists: a marker, not a
 * bean, as {@link FreightSettingsResourceDeclaration}. Lane L1 moves the declaration onto its controller and deletes
 * this class.
 */
@PermissionResource(
        code = OrderResources.PRICING_ROUTES,
        group = "Production",
        label = "Pricing request routes",
        route = "/production/pricing-routes",
        apiPath = "/api/v1/pricing-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
final class PricingRoutesResourceDeclaration {

    private PricingRoutesResourceDeclaration() {
    }
}
