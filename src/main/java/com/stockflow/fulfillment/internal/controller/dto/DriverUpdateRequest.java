package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Changes a driver profile as a full replace: a note left out is cleared. Neither the account nor the warehouse is
 * changed here (the warehouse only by a transfer).
 *
 * @param version required: the version read (optimistic lock)
 */
public record DriverUpdateRequest(@NotBlank @Size(max = 4) String licenseClass,
                                  @NotBlank @Size(max = 32) String phone,
                                  @Size(max = 500) String note,
                                  @NotNull Long version) {
}
