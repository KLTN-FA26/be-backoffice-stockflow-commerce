package com.stockflow.design.internal.domain;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProjectPrintSummaryTest {

    private static ProjectPrintSummary.Design design(DesignStatus status, String method, int flags, int sources) {
        return new ProjectPrintSummary.Design(UUID.randomUUID(), "d", status, ProjectPrintSummary.stageOf(status),
                method, method == null ? null : method + " name", "ONE_SIDE", "parametric-cup", 3, null, null, flags,
                List.of(), sources);
    }

    @Test
    @DisplayName("SALES_REVIEW is waiting for Sales, not review work for the coordinator")
    void salesReviewIsWaitingForSales() {
        assertThat(ProjectPrintSummary.stageOf(DesignStatus.SALES_REVIEW))
                .isEqualTo(ProjectPrintSummary.Stage.WAITING_FOR_SALES);
        assertThat(ProjectPrintSummary.stageOf(DesignStatus.PENDING_REVIEW))
                .isEqualTo(ProjectPrintSummary.Stage.WAITING_FOR_REVIEW);
        assertThat(ProjectPrintSummary.stageOf(DesignStatus.DRAFT)).isEqualTo(ProjectPrintSummary.Stage.WITH_CUSTOMER);
        assertThat(ProjectPrintSummary.stageOf(DesignStatus.APPROVED)).isEqualTo(ProjectPrintSummary.Stage.APPROVED);
        assertThatThrownBy(() -> ProjectPrintSummary.stageOf(DesignStatus.ARCHIVED))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("totals group by method in first-seen order, every stage present, flags and source files summed")
    void totalsByMethod() {
        var totals = ProjectPrintSummary.totals(List.of(
                design(DesignStatus.SALES_REVIEW, "SCREEN", 2, 1),
                design(DesignStatus.APPROVED, "PAD", 0, 0),
                design(DesignStatus.PENDING_REVIEW, "SCREEN", 1, 3),
                design(DesignStatus.DRAFT, null, 0, 0)));

        assertThat(totals).extracting(ProjectPrintSummary.MethodTotal::methodCode)
                .containsExactly("SCREEN", "PAD", null);
        ProjectPrintSummary.MethodTotal screen = totals.getFirst();
        assertThat(screen.methodName()).isEqualTo("SCREEN name");
        assertThat(screen.designs()).isEqualTo(2);
        assertThat(screen.reviewFlags()).isEqualTo(3);
        assertThat(screen.sourceFiles()).isEqualTo(4);
        assertThat(screen.byStage()).containsOnlyKeys(ProjectPrintSummary.Stage.values());
        assertThat(screen.byStage().get(ProjectPrintSummary.Stage.WAITING_FOR_SALES)).isEqualTo(1);
        assertThat(screen.byStage().get(ProjectPrintSummary.Stage.WAITING_FOR_REVIEW)).isEqualTo(1);
        assertThat(screen.byStage().get(ProjectPrintSummary.Stage.APPROVED)).isZero();
        assertThat(totals.get(2).byStage().get(ProjectPrintSummary.Stage.WITH_CUSTOMER)).isEqualTo(1);
    }

    @Test
    void noDesignsNoTotals() {
        assertThat(ProjectPrintSummary.totals(List.of())).isEmpty();
    }
}
