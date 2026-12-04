package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The shipping fee by distance band x m3 (pricing plan 2026-12-03 section 2.1): the plan's own example, every band edge,
 * the minimum, several batches and the rounding.
 */
class FreightDistancePricingTest {

    /** The plan's example: A [0, 10], B (10, 20], C (20, ...) + 4,000 per km beyond 20; minimum 50,000; step 1,000. */
    static FreightDistancePolicy plan() {
        return FreightDistancePolicy.of(List.of(
                new FreightDistancePolicy.BandSpec("A", new BigDecimal("10"), new BigDecimal("30000"),
                        new BigDecimal("120000"), null),
                new FreightDistancePolicy.BandSpec("B", new BigDecimal("20"), new BigDecimal("50000"),
                        new BigDecimal("150000"), null),
                new FreightDistancePolicy.BandSpec("C", null, new BigDecimal("80000"), new BigDecimal("180000"),
                        new BigDecimal("4000"))), new BigDecimal("50000"), new BigDecimal("1000"));
    }

    private static FreightDistancePricing.Estimate road(String km, String... volumes) {
        return FreightDistancePricing.price(plan(), FreightDistancePricing.Distance.road(new BigDecimal(km)),
                java.util.Arrays.stream(volumes).map(BigDecimal::new).toList());
    }

    @Test
    @DisplayName("2.1 example: 200 cartons of 0.0529 m3, one batch, 14 km (band B) = 50,000 + 150,000 x 10.58 = 1,637,000")
    void thePlansExample() {
        FreightDistancePricing.Estimate estimate = road("14", "10.58");

        assertThat(estimate.bandCode()).isEqualTo("B");
        assertThat(estimate.bandChosenByHand()).isFalse();
        FreightDistancePricing.BatchFee batch = estimate.batches().getFirst();
        assertThat(batch.volumeFee()).isEqualByComparingTo("1587000");
        assertThat(batch.minimumApplied()).isFalse();
        assertThat(batch.fee()).isEqualByComparingTo("1637000");
        assertThat(estimate.total()).isEqualByComparingTo("1637000");
    }

    @ParameterizedTest(name = "{0} km is band {1}")
    @CsvSource({"0, A", "0.1, A", "10, A", "10.0, A", "10.1, B", "15, B", "20, B", "20.1, C", "250, C"})
    @DisplayName("A boundary belongs to the lower band: [0, 10], (10, 20], (20, ...)")
    void bandEdges(String km, String band) {
        assertThat(road(km, "1").bandCode()).isEqualTo(band);
    }

    @Test
    @DisplayName("The last band adds its price per km beyond its start, per batch: 25 km = 5 km x 4,000 more each trip")
    void extraKilometres() {
        FreightDistancePricing.Estimate estimate = road("25", "1", "2");

        assertThat(estimate.batches()).extracting(FreightDistancePricing.BatchFee::extraKmFee)
                .allSatisfy(fee -> assertThat(fee).isEqualByComparingTo("20000"));
        // 80,000 + 180,000 x 1 + 20,000 = 280,000; 80,000 + 360,000 + 20,000 = 460,000.
        assertThat(estimate.batches()).extracting(FreightDistancePricing.BatchFee::fee)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("280000"), new BigDecimal("460000"));
        assertThat(estimate.total()).isEqualByComparingTo("740000");
        // Just past 20 km: 0.1 km x 4,000 = 400 on top.
        assertThat(road("20.1", "1").batches().getFirst().extraKmFee()).isEqualByComparingTo("400");
        assertThat(road("20", "1").batches().getFirst().extraKmFee()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("The minimum replaces a smaller batch fee: 5 km, 0.1 m3 = 42,000, so 50,000; at the minimum it is kept")
    void minimum() {
        FreightDistancePricing.BatchFee small = road("5", "0.1").batches().getFirst();
        assertThat(small.subtotal()).isEqualByComparingTo("42000");
        assertThat(small.minimumApplied()).isTrue();
        assertThat(small.fee()).isEqualByComparingTo("50000");

        // 30,000 + 120,000 x (1/6) = 50,000 exactly is not below the minimum.
        FreightDistancePricing.BatchFee exact = FreightDistancePricing.price(plan(),
                FreightDistancePricing.Distance.road(BigDecimal.ONE), List.of(new BigDecimal("0.16666666666666666667")))
                .batches().getFirst();
        assertThat(exact.minimumApplied()).isFalse();
    }

    @Test
    @DisplayName("Each batch is a trip of its own: three batches each pay the drop fee and the minimum on their own")
    void severalBatches() {
        FreightDistancePricing.Estimate estimate = road("14", "10.58", "0.05", "2");

        assertThat(estimate.batches()).extracting(FreightDistancePricing.BatchFee::batchNo).containsExactly(1, 2, 3);
        // 1,637,000; 50,000 + 7,500 = 57,500; 50,000 + 300,000 = 350,000.
        assertThat(estimate.batches()).extracting(FreightDistancePricing.BatchFee::fee)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("1637000"), new BigDecimal("58000"), new BigDecimal("350000"));
        assertThat(estimate.total()).isEqualByComparingTo("2045000");
    }

    @Test
    @DisplayName("Each batch is rounded up to the step on its own, and the total is their sum (nothing rounded before)")
    void rounding() {
        // 30,000 + 120,000 x 0.2116 = 55,392 -> 56,000; twice -> 112,000 (not round(110,784) = 111,000).
        FreightDistancePricing.Estimate estimate = road("3", "0.2116", "0.2116");
        assertThat(estimate.batches().getFirst().subtotal()).isEqualByComparingTo("55392");
        assertThat(estimate.batches().getFirst().fee()).isEqualByComparingTo("56000");
        assertThat(estimate.total()).isEqualByComparingTo("112000");
        // Already a multiple: unchanged, at scale 0.
        assertThat(FreightDistancePricing.roundUp(new BigDecimal("56000.0000"), new BigDecimal("1000")))
                .isEqualTo(new BigDecimal("56000"));
        assertThat(FreightDistancePricing.roundUp(new BigDecimal("55392"), BigDecimal.ONE)).isEqualTo("55392");
        assertThat(FreightDistancePricing.roundUp(new BigDecimal("55391.2"), BigDecimal.ONE)).isEqualTo("55392");
    }

    @Test
    @DisplayName("2.2: with no distance Sales choose the band; no extra km is charged and the estimate says so; an open "
            + "band that charges per km beyond its start cannot be chosen by hand (pricing round 2 item 6)")
    void bandChosenByHand() {
        FreightDistancePricing.Estimate estimate = FreightDistancePricing.price(plan(),
                FreightDistancePricing.Distance.chosenBand("B"), List.of(BigDecimal.ONE));

        assertThat(estimate.bandChosenByHand()).isTrue();
        assertThat(estimate.km()).isNull();
        assertThat(estimate.batches().getFirst().extraKmFee()).isEqualByComparingTo("0");
        assertThat(estimate.total()).isEqualByComparingTo("200000");

        // Band C would be charged as if at its first km, whatever the real distance: refused.
        assertThatThrownBy(() -> FreightDistancePricing.price(plan(), FreightDistancePricing.Distance.chosenBand("C"),
                List.of(BigDecimal.ONE)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));

        assertThatThrownBy(() -> FreightDistancePricing.price(plan(), FreightDistancePricing.Distance.chosenBand("Z"),
                List.of(BigDecimal.ONE)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }

    @Test
    @DisplayName("A batch has a volume above 0, and there is at least one batch")
    void batchesMustHaveVolume() {
        assertThatThrownBy(() -> road("5")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> road("5", "0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FreightDistancePricing.Distance(BigDecimal.ONE, "A"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FreightDistancePricing.Distance(null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0} m = {1} km")
    @CsvSource({"0, 0.0", "10049, 10.0", "10050, 10.1", "14000, 14.0", "20049, 20.0", "20050, 20.1"})
    @DisplayName("Goong's metres are priced as km to one decimal, half up - so 10,049 m is still band A")
    void kilometres(int metres, String km) {
        assertThat(FreightDistancePricing.kilometres(metres)).isEqualTo(new BigDecimal(km));
    }
}
