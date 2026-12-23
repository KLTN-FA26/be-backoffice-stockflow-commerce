package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code production-plate-sets} (V20270420000400, ADR-0021): the plate sets of customers' SKUs,
 * their costs, keepers and history - kept by the Production Coordinator, read by the Sales Manager and the Accountant. The
 * cost itself is the Sales Manager's: correcting it takes {@code OrderResources.PLATE_PRICES}.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}. The
 * resource is seeded before B2.0 builds its controller, so the role screen shows it from the start. That controller
 * guards its handlers with {@code OrderResources.PLATE_SETS} and either keeps this declaration or moves the annotation
 * onto itself and deletes this class - never both, as the catalog refuses a code declared twice.</p>
 */
@PermissionResource(
        code = OrderResources.PLATE_SETS,
        group = "Production",
        label = "Plate sets",
        route = "/admin/plate-sets",
        apiPath = "/api/v1/plate-sets",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
final class PlateSetsResourceDeclaration {

    private PlateSetsResourceDeclaration() {
    }
}
