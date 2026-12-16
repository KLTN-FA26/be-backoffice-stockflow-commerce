package com.stockflow.order.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** D1: what a price review is decided on - the figures of now, matched break by break with those submitted. */
class QuotePriceApprovalTest {

    private static final UUID SHEET = UUID.randomUUID();
    private static final MarginPair PAIR = new MarginPair(new BigDecimal("10"), new BigDecimal("30"));

    private static QuotePriceReviews.Line goods(int minCartons, long price, long cost) {
        PriceBand band = PriceBand.of(BigDecimal.valueOf(cost), PAIR, MarginLayer.DEFAULT, 1);
        return new QuotePriceReviews.Line(QuotePriceReviews.Kind.GOODS, 1, "SKU-1", minCartons,
                BigDecimal.valueOf(price), band.unitCost(), band.floorUnitPrice(), band.suggestedUnitPrice(), PAIR,
                BandSnapshot.Layer.DEFAULT, SHEET, band.zoneOf(BigDecimal.valueOf(price)));
    }

    private static QuotePriceReviews.Line plate(long price, long cost) {
        return QuotePriceReviews.Line.plateFee(1, "SKU-1", BigDecimal.valueOf(price), BigDecimal.valueOf(cost),
                price < cost ? PriceZone.BELOW_FLOOR : PriceZone.AT_OR_ABOVE_SUGGESTED);
    }

    @Test
    @DisplayName("The cost rose above the price: below cost on the approval day, whatever was submitted")
    void costRoseBelowCost() {
        QuotePriceApproval approval = QuotePriceApproval.of(List.of(goods(1, 1_050, 1_000), plate(0, 500)),
                List.of(goods(1, 1_050, 1_051), plate(0, 500)));

        assertThat(approval.belowCost()).isTrue();
        assertThat(approval.stillNeedsApproval()).isTrue();
        assertThat(approval.pairs().getFirst().submitted().zone()).isEqualTo(PriceZone.BELOW_FLOOR);
        assertThat(approval.lines()).extracting(QuotePriceReviews.Line::zone)
                .containsExactly(PriceZone.BELOW_COST, PriceZone.BELOW_FLOOR);
    }

    @Test
    @DisplayName("The cost fell: nothing below its floor or its cost any more - approved all the same")
    void costFellNothingBelow() {
        QuotePriceApproval approval = QuotePriceApproval.of(List.of(goods(1, 999, 1_000)),
                List.of(goods(1, 999, 900)));

        assertThat(approval.belowCost()).isFalse();
        assertThat(approval.stillNeedsApproval()).isFalse();
        assertThat(approval.lines().getFirst().zone()).isEqualTo(PriceZone.DISCRETION);
        assertThat(approval.pairs().getFirst().submitted().zone()).isEqualTo(PriceZone.BELOW_COST);
    }

    @Test
    @DisplayName("Measured breaks that are not the submitted ones: nothing may be decided")
    void otherBreaksRefused() {
        List<QuotePriceReviews.Line> submitted = List.of(goods(1, 1_050, 1_000), goods(10, 1_040, 1_000));

        assertThatThrownBy(() -> QuotePriceApproval.of(submitted, List.of(goods(1, 1_050, 1_000))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> QuotePriceApproval.of(submitted, List.of(goods(1, 1_050, 1_000),
                goods(20, 1_040, 1_000)))).isInstanceOf(IllegalStateException.class);
        assertThat(QuotePriceApproval.sameBreaks(submitted, List.of(goods(10, 1_040, 900), goods(1, 1_050, 900))))
                .as("order does not matter").isTrue();
        assertThat(QuotePriceApproval.sameBreaks(submitted, List.of(goods(1, 1_050, 900), goods(1, 1_050, 900),
                goods(10, 1_040, 900)))).as("a break twice").isFalse();
    }
}
