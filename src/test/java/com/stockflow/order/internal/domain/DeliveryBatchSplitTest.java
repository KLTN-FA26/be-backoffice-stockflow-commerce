package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** VC-10, HOP-DONG-API §1.2: the even split and the three rules a split keeps. */
class DeliveryBatchSplitTest {

    @Test
    @DisplayName("the even split gives the first batches the remainder: 7 over 3 is [3, 2, 2], 300 over 2 [150, 150]")
    void evenSplit() {
        assertThat(DeliveryBatchSplit.even(7, 3)).containsExactly(3, 2, 2);
        assertThat(DeliveryBatchSplit.even(300, 2)).containsExactly(150, 150);
        assertThat(DeliveryBatchSplit.even(1, 3)).containsExactly(1, 0, 0);
        assertThat(DeliveryBatchSplit.even(5, 1)).containsExactly(5);
        assertThatThrownBy(() -> DeliveryBatchSplit.even(5, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeliveryBatchSplit.even(5, 21)).isInstanceOf(IllegalArgumentException.class);
    }

    private static List<String> fields(List<DeliveryBatchSplit.LineSplit> lines, int batches) {
        return DeliveryBatchSplit.problems(lines, batches).stream().map(FieldError::field).toList();
    }

    @Test
    @DisplayName("rule 1: one figure per planned batch on every line")
    void oneFigurePerBatch() {
        assertThat(fields(List.of(new DeliveryBatchSplit.LineSplit(0, 1, 6, List.of(3, 3)),
                new DeliveryBatchSplit.LineSplit(1, 2, 6, List.of(6))), 2))
                .containsExactly("lines[1].batchCartons");
        assertThat(fields(List.of(new DeliveryBatchSplit.LineSplit(0, 1, 6, null)), 1))
                .containsExactly("lines[0].batchCartons");
    }

    @Test
    @DisplayName("rule 2: none negative, and they add up to the line's cartons")
    void addsUpToTheCartons() {
        assertThat(fields(List.of(new DeliveryBatchSplit.LineSplit(0, 1, 6, List.of(3, 2))), 2))
                .containsExactly("lines[0].batchCartons");
        assertThat(fields(List.of(new DeliveryBatchSplit.LineSplit(0, 1, 6, List.of(7, -1))), 2))
                .containsExactly("lines[0].batchCartons");
        assertThat(fields(List.of(new DeliveryBatchSplit.LineSplit(0, 1, 6, Arrays.asList(6, null))), 2))
                .containsExactly("lines[0].batchCartons");
        assertThat(fields(List.of(new DeliveryBatchSplit.LineSplit(0, 1, 6, List.of(6, 0)),
                new DeliveryBatchSplit.LineSplit(1, 2, 4, List.of(0, 4))), 2)).isEmpty();
    }

    @Test
    @DisplayName("rule 3: no batch is empty over the quote - two lines of 1 carton over 3 batches leave two empty")
    void noEmptyBatch() {
        List<DeliveryBatchSplit.LineSplit> lines = List.of(
                new DeliveryBatchSplit.LineSplit(0, 1, 1, DeliveryBatchSplit.even(1, 3)),
                new DeliveryBatchSplit.LineSplit(1, 2, 1, DeliveryBatchSplit.even(1, 3)));
        assertThat(fields(lines, 3)).containsExactly("batches[1]", "batches[2]");
        assertThatThrownBy(() -> DeliveryBatchSplit.require(lines, 3))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.messageKey()).isEqualTo("refusal.quote.batchEmpty");
                });
    }

    @Test
    @DisplayName("the offer states rules 1 and 3; a line states rule 2 on its own (ck_quote_line_batch_cartons)")
    void theAggregateStatesTheRules() {
        assertThatThrownBy(() -> QuoteLine.carton(java.util.UUID.randomUUID(), 1,
                new com.stockflow.common.domain.Sku("LY12-ACME-01"), java.util.UUID.randomUUID(), 50, 6, List.of(),
                null, null, null, null, List.of(3, 2), null, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.messageKey()).isEqualTo("refusal.quote.batchCartonsSum"));
    }
}
