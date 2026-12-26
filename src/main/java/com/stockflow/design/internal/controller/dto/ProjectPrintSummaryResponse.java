package com.stockflow.design.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Production Coordinator's print summary of a design project (design-3d-print task 3.8): the print facts of every
 * design that reached the coordinator (waiting for review or approved) and the same summed by print method; designs
 * the customer or Sales still hold are only counted. Descriptive only - nothing here is a price or a decision.
 */
@Schema(name = "ProjectPrintSummary")
public record ProjectPrintSummaryResponse(UUID projectId, String projectName, UUID customerId,
                                          List<Design> designs, List<MethodTotal> byMethod,
                                          @Schema(description = "Designs the customer is still drawing (DRAFT), "
                                                  + "counted only") int withCustomer,
                                          @Schema(description = "Designs submitted and waiting for Sales "
                                                  + "(SALES_REVIEW), counted only") int waitingForSales) {

    @Schema(name = "ProjectPrintSummaryDesign")
    public record Design(
            UUID designId,
            String name,
            @Schema(allowableValues = {"PENDING_REVIEW", "APPROVED"}) String status,
            @Schema(description = "Where it stands for the coordinator",
                    allowableValues = {"WAITING_FOR_REVIEW", "APPROVED"}) String stage,
            @Schema(description = "Null while the design chose no print method") String methodCode,
            String methodName,
            @Schema(allowableValues = {"ONE_SIDE", "TWO_SIDES", "FULL_WRAP"}) String layout,
            @Schema(description = "The kind of product the design is on, which decides the faces a layout prints; null "
                    + "for a design without a template", example = "parametric-box") String modelKind,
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
            @Schema(description = "Detailed designs of the method at each stage; every stage present (the customer's "
                    + "and Sales' stages are always 0 here: those designs are only counted, on the summary)")
            Map<String, Integer> byStage,
            int reviewFlags,
            int sourceFiles) {
    }
}
