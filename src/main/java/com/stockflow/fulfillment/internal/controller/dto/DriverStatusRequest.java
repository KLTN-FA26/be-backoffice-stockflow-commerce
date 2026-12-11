package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Stops a driver (INACTIVE, Ngưng) or puts them back to work (ACTIVE, Đang làm) (kltn-docs 09 BR-48).
 *
 * @param reason required when stopping, kept in the profile's log
 */
public record DriverStatusRequest(@NotBlank @Pattern(regexp = "^(ACTIVE|INACTIVE)$") String status,
                                  @Size(max = 500) String reason,
                                  @NotNull Long version) {
}
