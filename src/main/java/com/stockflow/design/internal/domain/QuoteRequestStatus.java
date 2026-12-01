package com.stockflow.design.internal.domain;

/**
 * Whether the sales staff still have a customer's quote request over a design project to answer (kltn-docs 12 BR-25,
 * 16 §4.2, B40). Mapped {@code EnumType.STRING}; {@code ck_design_project_quote_request_status} lists the same two.
 *
 * <ul>
 *   <li>{@code OPEN} - asked and not yet answered; at most one per project. Asking again changes what it asks. A design
 *       returned after it was asked stays on it, and is quoted once approved again;</li>
 *   <li>{@code CLOSED} - the sales staff answered it (quoted it), closed it with a reason, or the customer emptied it
 *       (dropped its last line, or deleted the last design on it). The project asks again, for its next order, with a
 *       new request.</li>
 * </ul>
 */
public enum QuoteRequestStatus { OPEN, CLOSED }
