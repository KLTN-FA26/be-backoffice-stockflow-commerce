package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b> when a pricing request is costed - by the Accountant, or by reusing an earlier request's
 * costs (D13; {@code reusedFromId} set): Sales who confirmed it may draw the quote. Facts only, no cost.
 *
 * @param validUntil                the earliest last day of its sheets: when the costs stop pricing a quote
 * @param skusWithPreviousOverride  the SKUs whose earlier sheet had a band of its own the new cost does not carry -
 *                                  the Sales Manager is told when it is not empty
 */
public record PricingRequestCosted(UUID pricingRequestId, String requestNumber, UUID customerId, UUID confirmedBy,
                                   UUID reusedFromId, LocalDate validUntil, List<String> skusWithPreviousOverride,
                                   Instant at) {

    public PricingRequestCosted {
        skusWithPreviousOverride = skusWithPreviousOverride == null ? List.of() : List.copyOf(skusWithPreviousOverride);
    }
}
