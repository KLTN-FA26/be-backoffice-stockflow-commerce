package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.LoadStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The rules of a tracking milestone the warehouse manager types (kltn-docs 09 §4.5, decision 2026-12-02): the system
 * no longer hears from carriers, so the journey is what the carrier told the warehouse - picked up, on its way - typed
 * on the load that left. Stated again as {@code ck_tracking_milestone_kind} and {@code uk_tracking_milestone}.
 */
final class TrackingMilestones {

    /** The milestones a person records; "delivered" is the shipment's outcome, never a milestone. */
    static final Set<String> KINDS = Set.of("PICKED_UP", "IN_TRANSIT");

    /** A clock a few minutes ahead of ours is a clock, not a report from the future. */
    static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    private TrackingMilestones() {
    }

    /** {@code raw}, upper-cased, when it names a milestone; otherwise {@code VALIDATION_FAILED}. */
    static String milestone(String raw) {
        String kind = raw == null ? null : raw.strip().toUpperCase(Locale.ROOT);
        if (kind == null || !KINDS.contains(kind)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A milestone is PICKED_UP or IN_TRANSIT",
                    List.of(FieldError.of("milestone", "must be PICKED_UP or IN_TRANSIT")));
        }
        return kind;
    }

    /**
     * A milestone is recorded on a load that left, at a time not before the minute it left and not later than now.
     *
     * @throws BusinessException {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code VALIDATION_FAILED} for the time
     */
    static void requireRecordable(String loadCode, LoadStatus status, Instant dispatchedAt, Instant reportedAt,
                                  Instant now) {
        if (status != LoadStatus.DISPATCHED || dispatchedAt == null) {
            throw new BusinessException(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, ("Load %s is %s: a milestone "
                    + "of its journey is recorded once the vehicle has left").formatted(loadCode, status));
        }
        if (reportedAt == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "When the carrier said it happened is required",
                    List.of(FieldError.of("reportedAt", "must not be null")));
        }
        // A time is typed to the minute: the minute the vehicle left counts as not before it.
        if (reportedAt.isBefore(dispatchedAt.truncatedTo(java.time.temporal.ChronoUnit.MINUTES))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Load %s left at %s: a milestone is not "
                    + "before that").formatted(loadCode, dispatchedAt),
                    List.of(FieldError.of("reportedAt", "must not be before the vehicle left")));
        }
        if (reportedAt.isAfter(now.plus(CLOCK_SKEW))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A milestone is not in the future",
                    List.of(FieldError.of("reportedAt", "must not be in the future")));
        }
    }
}
