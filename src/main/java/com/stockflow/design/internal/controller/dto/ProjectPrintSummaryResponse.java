package com.stockflow.design.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Production Coordinator's print summary of a design project (design-3d-print task 3.8): every design's print
 * facts and the same summed by print method. Descriptive only - nothing here is a price or a decision.
 */
@Schema(name = "ProjectPrintSummary")
public record ProjectPrintSummaryResponse(UUID projectId, String projectName, UUID customerId,
                                          List<Design> designs, List<MethodTotal> byMethod) {

    @Schema(name = "ProjectPrintSummaryDesign")
    public record Design(
            UUID designId,
            String name,
            @Schema(allowableValues = {"DRAFT", "SALES_REVIEW", "PENDING_REVIEW", "APPROVED"}) String status,
            @Schema(description = "Where it stands for the coordinator: SALES_REVIEW is waiting for Sales, not for "
                    + "review", allowableValues = {"WITH_CUSTOMER", "WAITING_FOR_SALES", "WAITING_FOR_REVIEW",
                    "APPROVED"}) String stage,
            @Schema(description = "Null while the design chose no print method") String methodCode,
            String methodName,
            @Schema(allowableValues = {"ONE_SIDE", "TWO_SIDES", "FULL_WRAP"}) String layout,
            @Schema(description = "Colours the submission counted over the whole design; null until counted")
            Integer machineColourCount,
            @Schema(description = "Colours the coordinator confirmed at approval; null unless APPROVED")
            Integer confirmedColourCount,
            @Schema(description = "Plates those colours take; null unless APPROVED") Integer confirmedPlateCount,
            int reviewFlagCount,
            @Schema(description = "Roles of the files the design has now, sorted") List<String> fileRoles,
            int sourceFileCount) {
    }

    @Schema(name = "ProjectPrintSummaryMethodTotal")
    public record MethodTotal(
            @Schema(description = "Null for the designs that chose no method yet") String methodCode,
            String methodName,
            int designs,
            @Schema(description = "Designs of the method at each stage; every stage present")
            Map<String, Integer> byStage,
            int reviewFlags,
            int sourceFiles) {
    }
}
