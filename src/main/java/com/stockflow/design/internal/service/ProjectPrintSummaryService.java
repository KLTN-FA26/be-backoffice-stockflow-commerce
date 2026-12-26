package com.stockflow.design.internal.service;

import com.stockflow.common.error.NotFoundException;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.ProjectPrintSummary;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.repository.DesignProjectJpaRepository;
import com.stockflow.design.internal.repository.ProjectPrintSummaryQuery;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Production Coordinator's print summary of a design project (design-3d-print task 3.8): read-only, a fixed number
 * of statements whatever the number of designs - the project, the designs, their snapshots, their source files - plus
 * one per distinct print method for its name, as {@code SnapshotPrintsService} names them, and one per distinct template
 * for the kind of product it is on.
 */
@Service
@Transactional(readOnly = true)
public class ProjectPrintSummaryService {

    private final DesignProjectJpaRepository projects;
    private final ProjectPrintSummaryQuery query;
    private final PrintMethods printMethods;
    private final PrintConfigs printConfigs;

    ProjectPrintSummaryService(DesignProjectJpaRepository projects, ProjectPrintSummaryQuery query,
                               PrintMethods printMethods, PrintConfigs printConfigs) {
        this.projects = projects;
        this.query = query;
        this.printMethods = printMethods;
        this.printConfigs = printConfigs;
    }

    /**
     * The project's designs that reached the coordinator with their print facts, the same summed by print method, and
     * how many others the customer ({@code withCustomer}) or Sales ({@code waitingForSales}) still hold - counted only
     * ({@link ProjectPrintSummary#detailed}).
     */
    public record View(UUID projectId, String projectName, UUID customerId, List<ProjectPrintSummary.Design> designs,
                       List<ProjectPrintSummary.MethodTotal> byMethod, int withCustomer, int waitingForSales) {
    }

    /** 404 {@code NOT_FOUND} for an unknown project. */
    public View summary(UUID projectId) {
        DesignProjectJpaEntity project = projects.findById(projectId)
                .orElseThrow(() -> new NotFoundException("design-project", projectId));
        List<ProjectPrintSummaryQuery.DesignRow> rows = query.designs(projectId);
        int withCustomer = (int) rows.stream().filter(r -> DesignStatus.DRAFT.name().equals(r.status())).count();
        int waitingForSales = (int) rows.stream()
                .filter(r -> DesignStatus.SALES_REVIEW.name().equals(r.status())).count();
        rows = rows.stream().filter(r -> ProjectPrintSummary.detailed(DesignStatus.valueOf(r.status()))).toList();
        if (rows.isEmpty()) {
            return new View(projectId, project.getName(), project.getCustomerId(), List.of(), List.of(), withCustomer,
                    waitingForSales);
        }
        Map<UUID, ProjectPrintSummaryQuery.SnapshotRow> snapshots = query.latestSnapshots(projectId);
        Map<UUID, Integer> sourceFiles = query.sourceFileCounts(projectId);
        Map<String, String> names = new HashMap<>();
        Map<UUID, Optional<String>> kinds = new HashMap<>();
        List<ProjectPrintSummary.Design> designs = rows.stream().map(row -> {
            DesignStatus status = DesignStatus.valueOf(row.status());
            // An approved design is printed as its snapshot froze it - method, layout and the confirmed counts - which
            // is also the only print choice a design approved before the studio has; any other shows its own choice.
            ProjectPrintSummaryQuery.SnapshotRow snapshot = status == DesignStatus.APPROVED
                    ? snapshots.get(row.id()) : null;
            String method = snapshot != null ? snapshot.methodCode() : row.methodCode();
            String layout = snapshot != null ? snapshot.layout() : row.layout();
            String name = method == null ? null : names.computeIfAbsent(method,
                    code -> printMethods.methodByCode(code).map(PrintMethodSummary::name).orElse(code));
            String kind = row.templateId() == null ? null : kinds.computeIfAbsent(row.templateId(),
                    id -> printConfigs.byId(id).map(template -> template.model().kind())).orElse(null);
            return new ProjectPrintSummary.Design(row.id(), row.name(), status, ProjectPrintSummary.stageOf(status),
                    method, name, layout, kind, row.countedColours(),
                    snapshot == null ? null : snapshot.colourCount(), snapshot == null ? null : snapshot.plateCount(),
                    row.reviewFlags(), row.fileRoles(), sourceFiles.getOrDefault(row.id(), 0));
        }).toList();
        return new View(projectId, project.getName(), project.getCustomerId(), designs,
                ProjectPrintSummary.totals(designs), withCustomer, waitingForSales);
    }
}
