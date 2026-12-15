package com.stockflow.design.internal.domain;

import java.time.Instant;
import java.util.stream.Stream;

/**
 * Since when a design has been in its status (B4.1, KE-HOACH 8.1): what the quote request progress shows as "since"
 * for the step the design waits in. Worked out from the times the design keeps, as there is no status history: the
 * submission ({@code review_requested_at}), Sales' forwarding (the waiting review round's {@code sales_decided_at}),
 * the review decision ({@code reviewed_at}) and the deletion ({@code archived_at}). Nothing decides by it.
 */
public final class DesignStatusSince {

    private DesignStatusSince() {
    }

    /**
     * @param forwardedAt when Sales forwarded the design to the coordinator, from its waiting review round; null when
     *                    it waits in no round (forwarded before rounds were kept): the submission stands in for it
     * @return the moment, or null when the design keeps none for its status
     */
    public static Instant of(DesignStatus status, Instant createdAt, Instant reviewRequestedAt, Instant reviewedAt,
                             Instant archivedAt, Instant forwardedAt) {
        if (status == null) {
            return null;
        }
        return switch (status) {
            case SALES_REVIEW -> reviewRequestedAt;
            case PENDING_REVIEW -> forwardedAt != null ? forwardedAt : reviewRequestedAt;
            case APPROVED -> reviewedAt;
            case ARCHIVED -> archivedAt;
            // Returned (reviewed after its last submission), withdrawn (submitted after its last return) or never
            // submitted: the latest of the three is when it became the draft it is.
            case DRAFT -> Stream.of(createdAt, reviewRequestedAt, reviewedAt).filter(java.util.Objects::nonNull)
                    .max(Instant::compareTo).orElse(null);
        };
    }
}
