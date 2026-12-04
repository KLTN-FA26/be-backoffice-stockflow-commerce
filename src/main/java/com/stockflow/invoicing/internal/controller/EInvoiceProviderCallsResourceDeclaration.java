package com.stockflow.invoicing.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code einvoice-provider-calls} (V20270130000100): an invoice's calls to and answers from the
 * e-invoice provider, {@code GET /api/v1/einvoices/{id}/provider-calls}. Apart from {@code einvoices:READ} because
 * Sales read invoices but have nothing to do with the provider's error texts.
 * {@link InvoicingResources#EINVOICE_PROVIDER_CALLS} says who holds it.
 */
@PermissionResource(code = InvoicingResources.EINVOICE_PROVIDER_CALLS, group = "Invoicing",
        label = "E-invoice provider calls", route = "/invoicing/einvoices",
        apiPath = "/api/v1/einvoices/{id}/provider-calls", actions = {Action.READ})
final class EInvoiceProviderCallsResourceDeclaration {
    private EInvoiceProviderCallsResourceDeclaration() { }
}
