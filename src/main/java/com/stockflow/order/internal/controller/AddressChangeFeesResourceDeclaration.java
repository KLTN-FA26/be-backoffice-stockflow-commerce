package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code sales-address-change-fees} (owner decision 18/12/2026: there is no shipping fee line, the unit price carries freight):
 * the Accountant enters the surcharge of a delivery address changed after signing - CREATE - and reads what still waits for it - READ. Granted by V20270421006200.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}.</p>
 */
@PermissionResource(
        code = OrderResources.ADDRESS_CHANGE_FEES,
        group = "Accounting",
        label = "Address-change surcharges",
        route = "/admin/payment/address-change-fees",
        apiPath = "/api/v1/orders/{orderId}/address-changes/{changeId}/surcharge",
        actions = {Action.READ, Action.CREATE})
final class AddressChangeFeesResourceDeclaration {

    private AddressChangeFeesResourceDeclaration() {
    }
}
