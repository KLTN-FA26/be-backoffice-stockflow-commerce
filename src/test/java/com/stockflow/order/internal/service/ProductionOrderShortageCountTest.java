package com.stockflow.order.internal.service;

import com.stockflow.order.internal.service.ProductionOrderService.LineShortage;
import com.stockflow.order.internal.service.ShippingWarehouseService.BatchCoverage;
import com.stockflow.order.internal.service.ShippingWarehouseService.LineCoverage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a delivery batch's shortage is counted (17 §4.3 step 6, #523): the breakdown the production schedule shows a
 * planner - needed, held, arriving - and what is left, which is what a production order is drawn up for.
 */
class ProductionOrderShortageCountTest {

    private static final UUID LINE = UUID.randomUUID();

    private static BatchCoverage batch(int seq, int needed, int held) {
        return new BatchCoverage(seq, null, null, needed == held,
                List.of(new LineCoverage(LINE, "SKU-1", needed, held, needed - held)));
    }

    @Test
    @DisplayName("lacking = needed - held - arriving, never below zero, on every batch")
    void theInvariant() {
        Map<Integer, Map<UUID, LineShortage>> counted = ProductionOrderService.count(
                List.of(batch(1, 12, 4), batch(2, 8, 0), batch(3, 5, 5)),
                Map.of(1, Map.of(LINE, 3), 2, Map.of(LINE, 20)));

        assertThat(counted.get(1).get(LINE)).isEqualTo(new LineShortage(12, 4, 3, 5));
        assertThat(counted.get(2).get(LINE)).as("arriving counts only what the batch still lacks")
                .isEqualTo(new LineShortage(8, 0, 8, 0));
        assertThat(counted.get(3).get(LINE)).as("held in full: nothing arriving is counted for it")
                .isEqualTo(new LineShortage(5, 5, 0, 0));
        counted.values().forEach(lines -> lines.values().forEach(line -> assertThat(line.lacking())
                .isEqualTo(Math.max(0, line.needed() - line.held() - line.arriving()))));
    }

    @Test
    @DisplayName("what a production order brings beyond its own batch covers the next batch still short")
    void surplusCarriesForward() {
        // Batch 1 got 6 cartons held after its production order of 12 was drawn up: 6 of them are surplus there.
        Map<Integer, Map<UUID, LineShortage>> counted = ProductionOrderService.count(
                List.of(batch(2, 8, 0), batch(1, 12, 6), batch(3, 10, 0)), Map.of(1, Map.of(LINE, 12)));

        assertThat(counted.get(1).get(LINE)).isEqualTo(new LineShortage(12, 6, 6, 0));
        assertThat(counted.get(2).get(LINE)).as("the 6 left over cover batch 2, read in batch order")
                .isEqualTo(new LineShortage(8, 0, 6, 2));
        assertThat(counted.get(3).get(LINE)).as("nothing left for batch 3")
                .isEqualTo(new LineShortage(10, 0, 0, 10));
    }
}
