package com.stockflow.procurement.internal.controller.dto;

import jakarta.validation.constraints.Size;

/**
 * WF-05 redelivery (team decision 2026-12-03): where one carton of a carrier's return for a reason Sales decide goes -
 * the QUARANTINE area of the receipt's warehouse the warehouse chose for a carton it found damaged, or none (blank or
 * null) for back to the dispatch area it left from.
 */
public record QuarantineReturnCartonRequest(@Size(max = 64) String quarantineLocationCode) {
}
