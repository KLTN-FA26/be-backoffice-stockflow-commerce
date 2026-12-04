package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>design</b> module when a customer's ask to merge designs into a quote is decided (flow audit
 * 2026-12-03 §4.4-§4.6, §9): Sales absorbed or declined it, the customer withdrew it, or the system declined it because
 * the quote was cancelled or expired. The chat updates the request's card; the customer is told of a decline, Sales of
 * a withdrawal. Facts only: the decline reason Sales typed stays with the request
 * ({@code merge_decline_reason}), where the card reads it.
 *
 * @param quoteId     the quote the customer asked to merge into
 * @param intoQuoteId the quote that took the lines (the quote, or its order's supplementary quote); null unless ABSORBED
 * @param outcome     ABSORBED, DECLINED or WITHDRAWN
 * @param by          who decided; null when the system did
 * @param reopened    whether the request is now an ordinary open request of its project and address
 */
public record QuoteMergeAskDecided(UUID requestId, UUID projectId, UUID customerId, UUID quoteId, UUID intoQuoteId,
                                   String outcome, UUID by, boolean reopened, Instant at) {
}
