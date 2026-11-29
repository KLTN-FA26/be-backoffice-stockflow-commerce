package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code fulfillment-load-estimates} (V20261022001200): CREATE and READ for the warehouse manager
 * (SYSTEM_ADMIN holds all). Sales held both from V20261115000200 (the order coordinator's grant) until V20270130000100:
 * an estimate is the warehouse's trucks and stock, so it is the warehouse manager's work (role screens §5). No page of
 * its own: the estimate opens from an order.
 */
@PermissionResource(code = FulfillmentResources.LOAD_ESTIMATES, group = "Fulfillment", label = "Load estimates",
        apiPath = "/api/v1/fulfillment/load-estimates", actions = {Action.CREATE, Action.READ})
final class FulfillmentLoadEstimateResourceDeclaration {
    private FulfillmentLoadEstimateResourceDeclaration() { }
}
