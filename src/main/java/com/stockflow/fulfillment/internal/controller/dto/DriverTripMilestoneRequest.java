package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotNull;

/**
 * A milestone the driver taps on the app (kltn-docs 09 §4.5, BR-51): the trip's version as the app shows it (409
 * OPTIMISTIC_LOCK when it changed; the same milestone again is 409 TRACKING_MILESTONE_ALREADY_RECORDED first).
 */
public record DriverTripMilestoneRequest(@NotNull Long version) {
}
