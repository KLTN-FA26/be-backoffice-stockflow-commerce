package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.ProjectPrintSummaryResponse;
import com.stockflow.design.internal.domain.ProjectPrintSummary;
import com.stockflow.design.internal.service.ProjectPrintSummaryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Production Coordinator's print summary of a design project (design-3d-print task 3.8), read beside the review
 * rounds: guarded like the review queue ({@code design-designs:APPROVE}), because it is the coordinator's planning view
 * of the same designs. Read-only. The handler is public so the permission proxy advises it.
 */
@RestController
@Tag(name = "Design review rounds", description = "Designs of a project submitted together, waiting for review")
class DesignProjectPrintSummaryController {

    private final ProjectPrintSummaryService summaries;

    DesignProjectPrintSummaryController(ProjectPrintSummaryService summaries) {
        this.summaries = summaries;
    }

    @GetMapping("/api/v1/design-projects/{projectId}/print-summary")
    @Operation(summary = "A project's designs with their print method, layout, counted and confirmed colours, review "
            + "flags and files, and the same summed by print method",
            description = "404 NOT_FOUND for an unknown project. Archived designs are left out; designs the customer "
                    + "or Sales still hold are only counted (withCustomer, waitingForSales).")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<ProjectPrintSummaryResponse> summary(@PathVariable UUID projectId) {
        ProjectPrintSummaryService.View view = summaries.summary(projectId);
        return ApiResponse.ok(new ProjectPrintSummaryResponse(view.projectId(), view.projectName(), view.customerId(),
                view.designs().stream().map(d -> new ProjectPrintSummaryResponse.Design(d.designId(), d.name(),
                        d.status().name(), d.stage().name(), d.methodCode(), d.methodName(), d.layout(),
                        d.modelKind(), d.machineColours(), d.confirmedColours(), d.confirmedPlates(),
                        d.reviewFlags(), d.fileRoles(), d.sourceFiles())).toList(),
                view.byMethod().stream().map(t -> new ProjectPrintSummaryResponse.MethodTotal(t.methodCode(),
                        t.methodName(), t.designs(), byStage(t.byStage()), t.reviewFlags(), t.sourceFiles()))
                        .toList(), view.withCustomer(), view.waitingForSales()));
    }

    private static Map<String, Integer> byStage(Map<ProjectPrintSummary.Stage, Integer> counts) {
        Map<String, Integer> named = new LinkedHashMap<>();
        counts.forEach((stage, count) -> named.put(stage.name(), count));
        return named;
    }
}
