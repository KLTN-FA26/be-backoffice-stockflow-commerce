package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The second scan at the check station (owner decisions LC-KHOP-0212, LC-Q1): the code on a carton's shipping label,
 * after the carton's LPN.
 *
 * @param lpn       the LPN of the carton just scanned, in any case
 * @param labelCode what the scanner read from the shipping label: {@code <label code>-V<version>}; without the version it
 *                  means the latest one
 */
public record CartonLabelScanRequest(@NotBlank @Size(max = 30) String lpn, @NotBlank @Size(max = 60) String labelCode) {
}
