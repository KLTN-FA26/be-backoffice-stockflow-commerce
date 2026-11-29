package com.stockflow.contracts;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Published by <b>identity</b> when a cover was cancelled by hand (sales-owner plan BR-S07): from then on the stand-in
 * no longer acts for the absent person's customers, before the cover's own last day. A cover that simply reaches its
 * last day announces nothing - that is the date; the chat judges its live subscriptions again at each business-day
 * rollover. {@code chat} closes the sockets that were following conversations the stand-in no longer reads (role
 * screens §C-7, QUYET-DINH A5). Published inside the transaction that cancels it, delivered after commit; key
 * {@code (coverId, at)}.
 *
 * @param coverId     the cover
 * @param userId      the absent person
 * @param coverUserId the stand-in, who loses the customers
 * @param at          when
 */
public record StaffCoverCancelled(UUID coverId, UUID userId, UUID coverUserId, Instant at) {

    public StaffCoverCancelled {
        Objects.requireNonNull(coverId, "coverId");
        Objects.requireNonNull(at, "at");
    }
}
