package com.stockflow.inventory.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * A confirmed return receipt with cartons still in quarantine, and those cartons (WF-05; kltn-docs 20 §4.4 step 3,
 * 17 §4.15 step 63): what the warehouse manager works one return at a time.
 */
public record QuarantinedReturnResponse(ReturnOriginResponse origin,
                                        @Schema(nullable = true) UUID warehouseId,
                                        @Schema(nullable = true) String warehouseCode,
                                        List<Carton> cartons) {

    /**
     * @param state         AWAITING_DECISION, PUTAWAY_PENDING (released, its task open), WRITE_OFF_PENDING or
     *                      REFUND_DECISION_PENDING (its return request's refund is undecided)
     * @param putawayTaskId the open release task while PUTAWAY_PENDING
     */
    public record Carton(String lpn, String sku, @Schema(nullable = true) String lotNumber, int quantity,
                         String locationCode, String state, @Schema(nullable = true) UUID putawayTaskId) {
    }
}
