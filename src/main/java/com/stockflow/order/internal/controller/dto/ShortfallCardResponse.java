package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A "Giao thiếu N thùng" card (P7b; kltn-docs 17 §4.16, §5.8; contract {@code ShortfallCardResponse}). The customer's
 * copy carries no staff names (16 BR-07); neither carries an LPN or an incident.
 */
@Schema(name = "ShortfallCard")
public record ShortfallCardResponse(
        UUID cardId, String code, UUID orderId, String orderNumber, UUID shipmentId,
        @Schema(nullable = true) String shipmentCode, @Schema(nullable = true) UUID deliveryBatchId,
        @Schema(nullable = true) Integer deliveryBatchSeq,
        @Schema(description = "The trip's code; not tracked on the card", nullable = true) String tripCode,
        LocalDate deliveredOn,
        @Schema(allowableValues = {"SENT", "ANSWERED", "EXECUTED", "SUPERSEDED", "EXPIRED"}) String status,
        int missingCartons,
        @Schema(description = "The contract's quantity tolerance (the small-shortfall threshold); null for a contract "
                + "from before the rule (GT-27)", nullable = true) Integer thresholdPercent,
        @Schema(description = "The threshold in cartons of this shipment, rounded down", nullable = true)
        Integer thresholdCartons,
        boolean aboveThreshold, boolean legacyContract, List<Line> lines, List<Option> options,
        @Schema(nullable = true, allowableValues = {"MAKE_UP_WITH_NEXT_BATCH", "MAKE_UP_SEPARATE", "REDUCE"})
        String choice,
        @Schema(nullable = true, allowableValues = {"UNDER_THRESHOLD", "EXPIRED", "SALES", "CUSTOMER"},
                description = "Who chose: the threshold, the day passing (REDUCE pre-selected), or Sales; the "
                        + "customer's own choice only on cards chosen before 14/12/2026 (GT-43)") String choiceSource,
        @Schema(nullable = true) Instant chosenAt, @Schema(nullable = true) String chosenByName, LocalDate chooseDueOn,
        @Schema(nullable = true) Instant executedAt, @Schema(nullable = true) String executedByName,
        @Schema(nullable = true) UUID makeUpShipmentId, @Schema(nullable = true) String makeUpShipmentCode,
        @Schema(nullable = true) UUID reductionId,
        @Schema(description = "When the reduction was reversed - only a reduction reversed before 14/12/2026; a "
                + "reduction is final since (GT-43)", nullable = true) Instant reductionReversedAt,
        long version,
        @Schema(description = "P7c: the batch a make-up is released with (MAKE_UP_WITH_NEXT_BATCH - the one chosen, or "
                + "the next still unreleased when it was released meanwhile)", nullable = true)
        Integer makeUpTravelsWithBatchSeq,
        @Schema(description = "P7c: when the warehouse released the make-up delivery; null while it waits for its "
                + "stock or its batch", nullable = true) Instant makeUpReleasedAt,
        @Schema(description = "P7c (owner 12/12/2026): chosen with the next batch, carried out on its own - no batch was "
                + "left unreleased") boolean makeUpSwitchedToSeparate) {

    /** One order line's shortfall. */
    public record Line(UUID orderLineId, String sku, @Schema(nullable = true) String productName, int shipmentCartons,
                       int receivedCartons, int missingCartons,
                       @Schema(description = "WET, TORN, CRUSHED, WRONG_ITEM, MISSING") List<String> reasons) {
    }

    /** A direction open to Sales: available only on a SENT card (GT-43). */
    public record Option(String choice, boolean available, @Schema(nullable = true) Integer targetBatchSeq,
                         @Schema(nullable = true) String note,
                         @Schema(nullable = true, description = "MAKE_UP_WITH_NEXT_BATCH: the batch to send as "
                                 + "targetBatchId") java.util.UUID targetBatchId) {
    }
}
