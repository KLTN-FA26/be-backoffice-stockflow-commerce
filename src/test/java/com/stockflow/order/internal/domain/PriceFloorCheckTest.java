package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The reference, the floor and the verdict of a line being priced (pricing plan 2026-12-03 section 1; 14 BR-10, D111),
 * and the threshold they are measured at (Q6).
 */
class PriceFloorCheckTest {

    private static final PriceApprovalSetting TEN = new PriceApprovalSetting(BigDecimal.TEN);

    private static QuotePriceCheck.Reference ref(QuotePriceCheck.Source source, int from, String price) {
        return new QuotePriceCheck.Reference(source, List.of(new QuotePriceCheck.Break(from, new BigDecimal(price))));
    }

    @Test
    @DisplayName("Floor = reference x (1 - 10 %): a price at the floor passes, one dong under it waits for approval")
    void atAndUnderTheFloor() {
        QuotePriceCheck.Reference standard = ref(QuotePriceCheck.Source.STANDARD_PRICE, 1, "1000");

        PriceFloorCheck.Line at = PriceFloorCheck.of("SKU", 5, 50, null, standard, new BigDecimal("900"), TEN);
        assertThat(at.referenceUnitPrice()).isEqualByComparingTo("1000");
        assertThat(at.floorUnitPrice()).isEqualByComparingTo("900");
        assertThat(at.verdict()).isEqualTo(PriceFloorCheck.Verdict.WITHIN);
        assertThat(at.discountPercent()).isEqualByComparingTo("10.00");
        assertThat(at.needsApproval()).isFalse();

        PriceFloorCheck.Line under = PriceFloorCheck.of("SKU", 5, 50, null, standard, new BigDecimal("899"), TEN);
        assertThat(under.verdict()).isEqualTo(PriceFloorCheck.Verdict.BELOW_FLOOR);
        assertThat(under.needsApproval()).isTrue();

        PriceFloorCheck.Line above = PriceFloorCheck.of("SKU", 5, 50, null, standard, new BigDecimal("1200"), TEN);
        assertThat(above.verdict()).isEqualTo(PriceFloorCheck.Verdict.WITHIN);
        assertThat(above.discountPercent()).isEqualByComparingTo("-20.00");
    }

    @Test
    @DisplayName("A floor that is not whole dong is rounded up: the lowest whole price that passes (1,001 x 0.9 = 900.9)")
    void floorRoundsUp() {
        QuotePriceCheck.Reference standard = ref(QuotePriceCheck.Source.STANDARD_PRICE, 1, "1001");

        PriceFloorCheck.Line line = PriceFloorCheck.of("SKU", 1, 10, null, standard, new BigDecimal("900"), TEN);
        assertThat(line.floorUnitPrice()).isEqualByComparingTo("901");
        assertThat(line.verdict()).isEqualTo(PriceFloorCheck.Verdict.BELOW_FLOOR);
        assertThat(PriceFloorCheck.of("SKU", 1, 10, null, standard, new BigDecimal("901"), TEN).verdict())
                .isEqualTo(PriceFloorCheck.Verdict.WITHIN);
    }

    @Test
    @DisplayName("D111: the reference is read at the line's cartons - the customer's own price once its break has started")
    void readAtTheLinesCartons() {
        QuotePriceCheck.Reference own = new QuotePriceCheck.Reference(QuotePriceCheck.Source.CUSTOMER_PRICE, List.of(
                new QuotePriceCheck.Break(10, new BigDecimal("950")), new QuotePriceCheck.Break(50,
                        new BigDecimal("900"))));
        QuotePriceCheck.Reference standard = ref(QuotePriceCheck.Source.STANDARD_PRICE, 1, "1000");

        assertThat(PriceFloorCheck.of("SKU", 60, 50, own, standard, null, TEN).referenceUnitPrice())
                .isEqualByComparingTo("900");
        assertThat(PriceFloorCheck.of("SKU", 50, 50, own, standard, null, TEN).referenceUnitPrice())
                .isEqualByComparingTo("900");
        PriceFloorCheck.Line between = PriceFloorCheck.of("SKU", 49, 50, own, standard, null, TEN);
        assertThat(between.referenceUnitPrice()).isEqualByComparingTo("950");
        assertThat(between.source()).isEqualTo(QuotePriceCheck.Source.CUSTOMER_PRICE);
        // Below the customer's first break: the standard price is the reference there.
        PriceFloorCheck.Line before = PriceFloorCheck.of("SKU", 5, 50, own, standard, null, TEN);
        assertThat(before.referenceUnitPrice()).isEqualByComparingTo("1000");
        assertThat(before.source()).isEqualTo(QuotePriceCheck.Source.STANDARD_PRICE);
        assertThat(before.verdict()).isEqualTo(PriceFloorCheck.Verdict.NOT_PRICED);
        assertThat(before.needsApproval()).isFalse();
    }

    @Test
    @DisplayName("No reference at the line's cartons: any price waits for approval, and there is no floor")
    void noReference() {
        PriceFloorCheck.Line none = PriceFloorCheck.of("SKU", 3, 50, null, null, new BigDecimal("5000"), TEN);
        assertThat(none.verdict()).isEqualTo(PriceFloorCheck.Verdict.NO_REFERENCE);
        assertThat(none.floorUnitPrice()).isNull();
        assertThat(none.needsApproval()).isTrue();

        QuotePriceCheck.Reference late = ref(QuotePriceCheck.Source.STANDARD_PRICE, 10, "1000");
        assertThat(PriceFloorCheck.of("SKU", 9, 50, null, late, null, TEN).verdict())
                .isEqualTo(PriceFloorCheck.Verdict.NO_REFERENCE);
    }

    @Test
    @DisplayName("It decides as the send does (QuotePriceCheck), exactly, for prices around the floor")
    void agreesWithTheSend() {
        QuotePriceCheck.Reference standard = ref(QuotePriceCheck.Source.STANDARD_PRICE, 1, "1234");
        PriceApprovalSetting threshold = new PriceApprovalSetting(new BigDecimal("12.5"));
        for (int price = 1070; price <= 1090; price++) {
            boolean floorSays = PriceFloorCheck.of("SKU", 1, 1, null, standard, BigDecimal.valueOf(price), threshold)
                    .needsApproval();
            boolean exact = BigDecimal.valueOf(1234 - price).multiply(BigDecimal.valueOf(100))
                    .compareTo(new BigDecimal("12.5").multiply(BigDecimal.valueOf(1234))) > 0;
            assertThat(floorSays).as("price %d", price).isEqualTo(exact);
            assertThat(BigDecimal.valueOf(price).compareTo(threshold.floorOf(new BigDecimal("1234"))) < 0)
                    .as("floor at price %d", price).isEqualTo(exact);
        }
    }

    @Test
    @DisplayName("Q6: the threshold is [0, 100) with two decimals; a save that does not move it is no change")
    void thresholdBounds() {
        for (String bad : List.of("100", "-0.01", "10.125")) {
            assertThatThrownBy(() -> new PriceApprovalSetting(new BigDecimal(bad)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        }
        assertThatThrownBy(() -> new PriceApprovalSetting(null)).isInstanceOf(BusinessException.class);
        assertThat(new PriceApprovalSetting(new BigDecimal("99.99")).thresholdPercent()).isEqualByComparingTo("99.99");
        assertThat(new PriceApprovalSetting(BigDecimal.ZERO).floorOf(new BigDecimal("1000")))
                .isEqualByComparingTo("1000");

        assertThat(TEN.change(new BigDecimal("10.00"), "same")).isEmpty();
        PriceApprovalSetting.Change change = TEN.change(new BigDecimal("12"), "  margins  ").orElseThrow();
        assertThat(change.before().thresholdPercent()).isEqualByComparingTo("10");
        assertThat(change.after().thresholdPercent()).isEqualByComparingTo("12");
        assertThat(change.note()).isEqualTo("margins");
        assertThatThrownBy(() -> TEN.change(new BigDecimal("12"), "x".repeat(501)))
                .isInstanceOf(BusinessException.class);
    }
}
