package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * Gives an account of the role DRIVER a profile at a warehouse (kltn-docs 09 BR-48; owner decisions 11/12/2026).
 *
 * @param userId        an ACTIVE account holding DRIVER, assigned to {@code warehouseId}, without a profile yet
 * @param warehouseId   one of the caller's warehouses
 * @param licenseClass  B, C1, C, D1, D2, D, BE, C1E, CE, D1E, D2E or DE
 * @param phone         8 to 15 digits, a leading + allowed
 */
public record DriverProfileRequest(@NotNull UUID userId,
                                   @NotNull UUID warehouseId,
                                   @NotBlank @Size(max = 4) String licenseClass,
                                   @NotBlank @Size(max = 32) String phone,
                                   @Size(max = 500) String note) {
}
