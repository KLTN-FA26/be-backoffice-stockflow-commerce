package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

/**
 * What the coordinator confirms at approval (design-3d-print plan §4.3, §10.1 V6), as {@code ck_design_snapshot_colours}
 * and {@code ck_design_snapshot_over_limit} check it again: never fewer colours than the machine counted, plates from
 * the colours to two more, and a reason exactly when over the limit - only under a REVIEW rule.
 */
class DesignSnapshotPrintTest {

    private static DesignSnapshotPrint confirm(Integer colours, Integer plates, int extra, String reason, int max,
                                               String policy) {
        return DesignSnapshotPrint.confirmed("SCREEN", "ONE_SIDE", 2, colours, plates, extra, reason, max, policy,
                "{}");
    }

    private static String field(Throwable refused) {
        return ((BusinessException) refused).fieldErrors().getFirst().field();
    }

    @Test
    void onABlackOnlyTemplateOneColourIsTheLimitAndNoReasonApprovesMoreEvenUnderReview() {
        assertThat(DesignSnapshotPrint.confirmedOn(true, "SCREEN", "ONE_SIDE", 1, null, null, 0, null, 3, "REVIEW", "{}")
                .colourCount()).isEqualTo(1);
        assertThatThrownBy(() -> DesignSnapshotPrint.confirmedOn(true, "SCREEN", "ONE_SIDE", 1, 2, null, 0,
                "Khách muốn thêm màu", 3, "REVIEW", "{}"))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.DESIGN_COLOUR_COUNT_EXCEEDED);
        // Not black-only: the method's limit and policy as they are.
        assertThat(DesignSnapshotPrint.confirmedOn(false, "SCREEN", "ONE_SIDE", 1, 2, null, 0, null, 3, "BLOCK", "{}")
                .colourCount()).isEqualTo(2);
    }

    @Test
    void nothingTypedTakesTheMachinesCountAndTheDerivedPlates() {
        DesignSnapshotPrint print = confirm(null, null, 1, null, 4, "REVIEW");
        assertThat(print.colourCount()).isEqualTo(2);
        assertThat(print.plateCount()).as("one more for the white underbase").isEqualTo(3);
        assertThat(print.overLimitReason()).isNull();
    }

    @Test
    void theColoursAreNeverFewerThanCountedAndThePlatesStayInTheirRange() {
        assertThatThrownBy(() -> confirm(1, null, 0, null, 4, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("colourCount"));
        assertThatThrownBy(() -> confirm(13, null, 0, null, 14, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("colourCount"));
        assertThatThrownBy(() -> confirm(3, 2, 0, null, 4, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("plateCount"));
        assertThatThrownBy(() -> confirm(3, 6, 0, null, 4, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("plateCount"));
        assertThat(confirm(3, 5, 0, null, 4, "REVIEW").plateCount()).isEqualTo(5);
    }

    @Test
    void overTheLimitNeedsAReasonUnderReviewAndIsRefusedUnderBlock() {
        assertThatThrownBy(() -> confirm(5, null, 0, null, 4, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("overLimitReason"));
        assertThat(confirm(5, null, 0, " Khách chấp nhận phí bản ", 4, "REVIEW").overLimitReason())
                .isEqualTo("Khách chấp nhận phí bản");
        assertThatThrownBy(() -> confirm(5, null, 0, "x", 4, "BLOCK")).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.DESIGN_COLOUR_COUNT_EXCEEDED);
        assertThatThrownBy(() -> confirm(3, null, 0, "not over", 4, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("overLimitReason"));
        assertThatThrownBy(() -> confirm(5, null, 0, "x".repeat(501), 4, "REVIEW")).satisfies(e ->
                assertThat(field(e)).isEqualTo("overLimitReason"));
    }
}
