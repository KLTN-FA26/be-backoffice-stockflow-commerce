package com.stockflow.design.internal.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What a design project asks of the printing, design by design, for the Production Coordinator (design-3d-print task
 * 3.8): which method and layout each design chose, how many colours the machine counted and how many were confirmed,
 * how much is flagged and which files are there - and the same summed by print method, so the coordinator sees at a
 * glance which print methods the project will need. Read-only and descriptive: nothing is priced or refused on it.
 *
 * <p>Where a design stands is told in the coordinator's terms ({@link Stage}), not as the raw status: a design in
 * {@code SALES_REVIEW} is waiting for Sales, not for the coordinator, and must not be counted as review work yet
 * (plan §11).</p>
 *
 * <p>Only what reached the coordinator is shown in detail ({@link #detailed}): a design waiting for them or approved.
 * A design the customer is still drawing, or Sales still hold, is not the coordinator's to read (BR-03: their single
 * design reads refuse it), so the summary counts it and names nothing of it - no name, method or file.</p>
 */
public final class ProjectPrintSummary {

    private ProjectPrintSummary() {
    }

    /** Where a design stands, as the coordinator plans by it. */
    public enum Stage {
        /** {@code DRAFT}: the customer is still designing it. */
        WITH_CUSTOMER,
        /** {@code SALES_REVIEW}: submitted, waiting for Sales to forward it or send it back. */
        WAITING_FOR_SALES,
        /** {@code PENDING_REVIEW}: waiting for the coordinator's decision. */
        WAITING_FOR_REVIEW,
        /** {@code APPROVED}: snapshot and SKU issued; its confirmed colours are final. */
        APPROVED
    }

    /** Whether the coordinator reads a design of {@code status} in detail: waiting for their review, or approved. */
    public static boolean detailed(DesignStatus status) {
        return status == DesignStatus.PENDING_REVIEW || status == DesignStatus.APPROVED;
    }

    /** The stage of a design of {@code status}; an archived design is in no project summary, so it has none. */
    public static Stage stageOf(DesignStatus status) {
        return switch (status) {
            case DRAFT -> Stage.WITH_CUSTOMER;
            case SALES_REVIEW -> Stage.WAITING_FOR_SALES;
            case PENDING_REVIEW -> Stage.WAITING_FOR_REVIEW;
            case APPROVED -> Stage.APPROVED;
            case ARCHIVED -> throw new IllegalArgumentException("an archived design is in no project summary");
        };
    }

    /**
     * One design of the project.
     *
     * @param modelKind        the kind of product it is on ({@code parametric-box}), which decides the faces its layout
     *                         prints; null for a design without a template
     * @param machineColours   the colours the submission counted over the whole design; null until counted
     * @param confirmedColours the colours the coordinator confirmed at approval; null unless approved
     * @param confirmedPlates  the plates those colours take; null unless approved
     * @param reviewFlags      how many review flags the submission left for the coordinator
     * @param fileRoles        the roles of the files the design has now ({@code current_artifacts}), sorted
     * @param sourceFiles      how many source files (AI, PDF, CDR, ...) the customer attached
     */
    public record Design(UUID designId, String name, DesignStatus status, Stage stage, String methodCode,
                         String methodName, String layout, String modelKind, Integer machineColours,
                         Integer confirmedColours, Integer confirmedPlates, int reviewFlags, List<String> fileRoles,
                         int sourceFiles) {

        public Design {
            fileRoles = fileRoles == null ? List.of() : List.copyOf(fileRoles);
        }
    }

    /**
     * The designs of one print method; {@code methodCode} null for the designs that chose none yet.
     *
     * @param byStage how many designs of the method are at each stage, every stage present
     */
    public record MethodTotal(String methodCode, String methodName, int designs, Map<Stage, Integer> byStage,
                              int reviewFlags, int sourceFiles) {
    }

    /** The designs summed by method, in the order the methods first appear among {@code designs}. */
    public static List<MethodTotal> totals(List<Design> designs) {
        Map<String, List<Design>> byMethod = new LinkedHashMap<>();
        for (Design design : designs) {
            byMethod.computeIfAbsent(design.methodCode(), code -> new ArrayList<>()).add(design);
        }
        List<MethodTotal> totals = new ArrayList<>();
        byMethod.forEach((code, of) -> {
            Map<Stage, Integer> byStage = new LinkedHashMap<>();
            for (Stage stage : Stage.values()) {
                byStage.put(stage, (int) of.stream().filter(d -> d.stage() == stage).count());
            }
            totals.add(new MethodTotal(code, of.getFirst().methodName(), of.size(), byStage,
                    of.stream().mapToInt(Design::reviewFlags).sum(), of.stream().mapToInt(Design::sourceFiles).sum()));
        });
        return totals;
    }
}
