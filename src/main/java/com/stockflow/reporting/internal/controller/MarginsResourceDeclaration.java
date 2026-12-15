package com.stockflow.reporting.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code reporting-margins} (V20270420000400, ADR-0021): the margin report - the costs and
 * bands quotes were sent on against the prices accepted, and the approvals below the floor; the Sales Manager's, the
 * Accountant's and the administrator's.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}. The
 * resource is seeded before B4.x builds its controller, so the role screen shows it from the start. That controller
 * guards its handlers with {@code ReportingResources.MARGINS} and either keeps this declaration or moves the
 * annotation onto itself and deletes this class - never both, as the catalog refuses a code declared twice.</p>
 */
@PermissionResource(
        code = ReportingResources.MARGINS,
        group = "Reports",
        label = "Margin report",
        route = "/reports/margins",
        apiPath = "/api/v1/reports/margins",
        actions = {Action.VIEW_PAGE, Action.READ})
final class MarginsResourceDeclaration {

    private MarginsResourceDeclaration() {
    }
}
