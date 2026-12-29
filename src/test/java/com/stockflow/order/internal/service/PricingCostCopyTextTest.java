package com.stockflow.order.internal.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Sao chép thông số": the text the Accountant pastes to a carrier. One warehouse prints and ships the whole order
 * (ADR-0023), so the text may only name a warehouse the order can leave from; the facts still carry every active one.
 */
class PricingCostCopyTextTest {

    private static final PricingRequestViews.WarehouseRef SOUTH = warehouse("BDG", "Kho Bình Dương", "KCN Sóng Thần");
    private static final PricingRequestViews.WarehouseRef NORTH = warehouse("HNI", "Kho Hà Nội", "KCN Quang Minh");
    private static final String HEADING = "Kho in được cả yêu cầu:";

    private static PricingRequestViews.WarehouseRef warehouse(String code, String name, String address) {
        return new PricingRequestViews.WarehouseRef(UUID.randomUUID(), code, name, address);
    }

    private static PricingRequestViews.FactLine line(int no, PricingRequestViews.WarehouseRef... printedAt) {
        return new PricingRequestViews.FactLine(UUID.randomUUID(), no, "LY-" + no, "Ly nhựa", null, null, null, null,
                null, null, null, List.of(), null, null, List.of(printedAt), 1000, 10, 10_000, null, null, null,
                List.of(10), null);
    }

    private static PricingRequestViews.CostingFacts copied(PricingRequestViews.FactLine... lines) {
        return PricingCostService.withCopy(new PricingRequestViews.CostingFacts(UUID.randomUUID(), "YCG-1",
                "AWAITING_COST", 1, null, null, 1, null, List.of(), List.of(), null, null, List.of(SOUTH, NORTH),
                List.of(lines), new PricingRequestViews.Totals(10, 10_000, BigDecimal.ONE, BigDecimal.TEN), null));
    }

    @Test
    @DisplayName("an active warehouse that cannot print the request is not in the text; the facts keep it")
    void leavesOutAWarehouseThatCannotPrint() {
        PricingRequestViews.CostingFacts facts = copied(line(1, SOUTH));

        assertThat(facts.copyText()).contains(HEADING + "\n  - Kho Bình Dương (KCN Sóng Thần)\n")
                .doesNotContain("Kho Hà Nội");
        assertThat(facts.warehouses()).containsExactly(SOUTH, NORTH);
    }

    @Test
    @DisplayName("a warehouse printing only some lines is named under those lines, not for the whole request")
    void namesOnlyTheWarehousesPrintingEveryLine() {
        String text = copied(line(1, SOUTH, NORTH), line(2, SOUTH)).copyText();

        assertThat(text).contains(HEADING + "\n  - Kho Bình Dương (KCN Sóng Thần)\n1. LY-1");
        assertThat(text.split("Kho Hà Nội", -1)).as("once, under line 1").hasSize(2);
    }

    @Test
    @DisplayName("no warehouse prints every line: no heading over an empty list")
    void saysNothingWhenNoWarehousePrintsThemAll() {
        assertThat(copied(line(1, SOUTH), line(2, NORTH)).copyText()).doesNotContain(HEADING);
    }
}
