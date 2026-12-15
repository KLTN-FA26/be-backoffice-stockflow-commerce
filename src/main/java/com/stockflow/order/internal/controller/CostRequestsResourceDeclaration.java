package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code sales-cost-requests} (V20270420000400, ADR-0021): the pricing requests waiting for a
 * cost sheet - Sales ask for one and cancel theirs (their own customers, checked by the service), the Accountant works
 * the queue.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}. The
 * resource is seeded before B2.2 builds its controller, so the role screen shows it from the start. That controller
 * guards its handlers with {@code OrderResources.COST_REQUESTS} and either keeps this declaration or moves the
 * annotation onto itself and deletes this class - never both, as the catalog refuses a code declared twice.</p>
 */
@PermissionResource(
        code = OrderResources.COST_REQUESTS,
        group = "Sales",
        label = "Pricing requests",
        route = "/admin/cost-requests",
        apiPath = "/api/v1/cost-requests",
        actions = {Action.READ, Action.CREATE, Action.UPDATE})
final class CostRequestsResourceDeclaration {

    private CostRequestsResourceDeclaration() {
    }
}
