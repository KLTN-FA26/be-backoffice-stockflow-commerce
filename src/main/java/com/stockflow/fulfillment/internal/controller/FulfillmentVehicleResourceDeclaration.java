package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code fulfillment-vehicles} (V20270327000200): VIEW_PAGE and READ for every role that reads
 * vehicle types; UPDATE for every role that keeps them (the warehouse manager; SYSTEM_ADMIN holds all). A
 * warehouse-bound role sees and changes the vehicles of its own warehouses only.
 */
@PermissionResource(code = FulfillmentResources.VEHICLES, group = "Fulfillment", label = "Vehicles",
        route = "/fulfillment/vehicles", apiPath = "/api/v1/fulfillment/vehicles",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
final class FulfillmentVehicleResourceDeclaration {
    private FulfillmentVehicleResourceDeclaration() { }
}
