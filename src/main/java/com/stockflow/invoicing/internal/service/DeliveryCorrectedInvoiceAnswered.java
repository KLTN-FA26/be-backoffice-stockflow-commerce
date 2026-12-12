package com.stockflow.invoicing.internal.service;

import java.util.UUID;

/**
 * The provider answered for an invoice whose delivery's cartons received were corrected while the invoice was at the
 * provider (P6; {@code EInvoiceRepository.markDeliveryCorrected}): it was issued, or refused. Published by
 * {@link EInvoiceIssuanceSteps} in the transaction that records the answer, heard after it commits by
 * {@link DeliveryCorrectionListener}, which follows the correction then ({@link EInvoiceDrafts#followAnswered}).
 *
 * <p>An event of the invoicing module to itself, as {@link DeliveryFailedInvoiceAnswered}: through the event
 * publication registry, so an answer recorded is followed even if the application stops right after.</p>
 */
public record DeliveryCorrectedInvoiceAnswered(UUID einvoiceId) {
}
