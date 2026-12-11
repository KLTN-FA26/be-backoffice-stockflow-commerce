package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code fulfillment-drivers} (V20270328000300): VIEW_PAGE and READ for every role that reads
 * the vehicles; UPDATE for every role that keeps them (the warehouse manager; SYSTEM_ADMIN holds all). A
 * warehouse-bound role sees and changes the driver profiles of its own warehouses only.
 */
@PermissionResource(code = FulfillmentResources.DRIVERS, group = "Fulfillment", label = "Drivers",
        route = "/fulfillment/drivers", apiPath = "/api/v1/fulfillment/drivers",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
final class FulfillmentDriverResourceDeclaration {
    private FulfillmentDriverResourceDeclaration() { }
}
