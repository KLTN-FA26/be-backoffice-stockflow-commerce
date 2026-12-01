package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code fulfillment-freight-overruns} (VC-12; HOP-DONG-API §3.4 F5-F10; V20270203000130): a
 * booking priced at or above its trip's budget plus the threshold waits for the Sales Manager. READ for whoever books
 * vehicles (every holder of {@code fulfillment-dispatch:UPDATE}), the Sales Manager and the administrator; APPROVE -
 * approve or reject, never one's own request - for the Sales Manager and the administrator.
 *
 * <p>Declared here, apart from the controller that serves the requests, because asking for an approval keeps
 * {@code fulfillment-dispatch:UPDATE}: that controller guards with two resources and declares neither.</p>
 */
@PermissionResource(code = FulfillmentResources.FREIGHT_OVERRUNS, group = "Fulfillment",
        label = "Freight overrun approvals", route = "/admin/freight-overruns",
        apiPath = "/api/v1/fulfillment/freight-overrun-reviews", actions = {Action.READ, Action.APPROVE})
final class FreightOverrunsResourceDeclaration {
    private FreightOverrunsResourceDeclaration() { }
}
