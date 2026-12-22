package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when a sent quote comes within its reminder lead of the end of its validity
 * (quote follow-up A1, {@code stockflow.order.quote-follow-up.expiry-lead}): the customer is reminded to answer before
 * it lapses, and whoever looks after the customer hears of it too. Once per revision sent - the order module writes that
 * it was told in the same transaction - so a listener may key what it sends on {@code quoteId} and {@code revision}.
 *
 * <p>Facts only: the number, the revision and the validity. Consumers receive it after commit; see
 * {@code package-info.java} for the rules on changing this contract.</p>
 *
 * @param revision   the revision as sent, the one whose validity ends at {@code validUntil}
 * @param validUntil the moment the quote stops being valid (it is read as EXPIRED from then on)
 */
public record QuoteExpiringSoon(UUID quoteId, String quoteNumber, UUID customerId, int revision, Instant validUntil,
                                Instant occurredAt) {
}
