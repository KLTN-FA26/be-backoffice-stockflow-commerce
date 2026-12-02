package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;

/**
 * A milestone of a vehicle's journey the carrier told the warehouse about outside the system (kltn-docs 09 §4.5,
 * decision 2026-12-02), typed by the warehouse manager.
 *
 * @param milestone  PICKED_UP (đã lấy hàng) or IN_TRANSIT (đang giao)
 * @param reportedAt when the carrier said it happened: not before the vehicle left, not in the future
 */
public record TrackingMilestoneRequest(@NotBlank @Pattern(regexp = "^(PICKED_UP|IN_TRANSIT)$") String milestone,
                                       @NotNull Instant reportedAt) {
}
