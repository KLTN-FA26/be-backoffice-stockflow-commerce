package com.stockflow.invoicing.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code einvoice-mails} (V20270130000100; QUYET-DINH F1): sending an issued e-invoice's e-mail
 * to its buyer again, {@code POST /api/v1/einvoices/{id}/email}. Declared apart because EInvoiceController declares
 * {@code einvoices}, and resending is not one of its actions: Sales resend without reading every invoice.
 * {@link InvoicingResources#EINVOICE_MAILS} says who holds it.
 */
@PermissionResource(code = InvoicingResources.EINVOICE_MAILS, group = "Invoicing", label = "Resend an e-invoice e-mail",
        route = "/invoicing/einvoices", apiPath = "/api/v1/einvoices/{id}/email", actions = {Action.UPDATE})
final class EInvoiceMailsResourceDeclaration {
    private EInvoiceMailsResourceDeclaration() { }
}
