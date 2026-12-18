package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code production-route-changes} (V20270421000700) until the route change controller exists: a marker, not
 * a bean, as {@link FreightSettingsResourceDeclaration}. Lane L3 moves the declaration onto its controller and deletes
 * this class.
 */
@PermissionResource(
        code = OrderResources.ROUTE_CHANGES,
        group = "Production",
        label = "Route change requests",
        route = "/production/route-changes",
        apiPath = "/api/v1/route-change-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE, Action.APPROVE})
final class RouteChangesResourceDeclaration {

    private RouteChangesResourceDeclaration() {
    }
}
