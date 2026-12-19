package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code sales-redelivery-fees} (owner decision 18/12/2026: there is no shipping fee line, the unit price carries freight):
 * the Accountant enters the redelivery fee of a decision Sales made for the customer's fault - CREATE - and reads what still waits for it - READ. Granted by V20270421006100.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}.</p>
 */
@PermissionResource(
        code = OrderResources.REDELIVERY_FEES,
        group = "Accounting",
        label = "Redelivery fees",
        route = "/admin/payment/redelivery-fees",
        apiPath = "/api/v1/orders/{orderId}/delivery-failures/{caseId}/decisions/{decisionId}/fee",
        actions = {Action.READ, Action.CREATE})
final class RedeliveryFeesResourceDeclaration {

    private RedeliveryFeesResourceDeclaration() {
    }
}
