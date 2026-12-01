package com.stockflow.inventory.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Which cartons an LPN list names: every live carton at one location, or cartons chosen by LPN. At most one is chosen;
 * neither is answered by the service with {@code STOCK_PACKAGE_LABELS_EMPTY}. The count of LPNs is not capped here so
 * that an oversized list gets {@code STOCK_PACKAGE_LABELS_TOO_MANY}, the same 422 an oversized location gets.
 */
@Schema(description = "Print an LPN list. One of location (every RECEIVING or IN_STOCK carton at that location) and "
        + "lpns (these cartons). At most 500 cartons")
public record StockPackageListRequest(
        @Schema(description = "One exact location code, a bin or an area; case does not matter", example = "RCV01")
        @Size(max = 50) String location,
        @Schema(description = "Cartons by LPN; case does not matter", example = "[\"LPN-20261111-000001\"]")
        List<@NotBlank @Size(max = 30) String> lpns
) {

    /** An empty {@code lpns} or a blank location names nothing, so a form may always send both fields. */
    @JsonIgnore
    @AssertTrue(message = "Send location or lpns, not both")
    public boolean isOneSelector() {
        return location == null || location.isBlank() || lpns == null || lpns.isEmpty();
    }
}
