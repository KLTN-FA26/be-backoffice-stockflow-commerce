package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a shipping fee policy refuses (pricing plan 2026-12-03 section 2.3), field by field. */
class FreightDistancePolicyTest {

    private static FreightDistancePolicy.BandSpec band(String code, String toKm, String extraKm) {
        return new FreightDistancePolicy.BandSpec(code, toKm == null ? null : new BigDecimal(toKm),
                new BigDecimal("30000"), new BigDecimal("120000"), extraKm == null ? null : new BigDecimal(extraKm));
    }

    private static void refused(List<FreightDistancePolicy.BandSpec> bands, String minimum, String step,
                                String field) {
        assertThatThrownBy(() -> FreightDistancePolicy.of(bands, new BigDecimal(minimum), new BigDecimal(step)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly(field);
                });
    }

    @Test
    @DisplayName("Bands are given by their end: each starts where the previous ended, the first at 0, the last open")
    void contiguousByConstruction() {
        FreightDistancePolicy policy = FreightDistancePolicy.of(List.of(band("A", "10", null), band("B", "20.5", null),
                band("C", null, "4000")), new BigDecimal("50000"), new BigDecimal("1000"));

        assertThat(policy.bands()).extracting(FreightDistancePolicy.Band::fromKm)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(BigDecimal.ZERO, BigDecimal.TEN, new BigDecimal("20.5"));
        assertThat(policy.bands().getLast().toKm()).isNull();
        // One band only, open from 0: every distance is in it.
        assertThat(FreightDistancePolicy.of(List.of(band("X", null, null)), BigDecimal.ZERO, BigDecimal.ONE)
                .bandFor(new BigDecimal("999")).code()).isEqualTo("X");
    }

    @Test
    @DisplayName("Ends that do not rise, an open band before the last, a closed last band, > 2,000 km, 2 decimals: 400")
    void bandEnds() {
        refused(List.of(band("A", "10", null), band("B", "10", null), band("C", null, null)), "0", "1",
                "bands[1].toKm");
        refused(List.of(band("A", "10", null), band("B", "5", null), band("C", null, null)), "0", "1",
                "bands[1].toKm");
        refused(List.of(band("A", null, null), band("B", null, null)), "0", "1", "bands[0].toKm");
        refused(List.of(band("A", "10", null), band("B", "20", null)), "0", "1", "bands[1].toKm");
        refused(List.of(band("A", "2000.1", null), band("B", null, null)), "0", "1", "bands[0].toKm");
        refused(List.of(band("A", "10.25", null), band("B", null, null)), "0", "1", "bands[0].toKm");
        refused(List.of(band("A", "0", null), band("B", null, null)), "0", "1", "bands[0].toKm");
    }

    @Test
    @DisplayName("Codes are 1-10 capital letters or digits, each once; 1 to 10 bands")
    void codesAndCount() {
        refused(List.of(band("a", "10", null), band("B", null, null)), "0", "1", "bands[0].code");
        refused(List.of(band("", "10", null), band("B", null, null)), "0", "1", "bands[0].code");
        refused(List.of(band("A", "10", null), band("A", null, null)), "0", "1", "bands[1].code");
        refused(List.of(), "0", "1", "bands");
        List<FreightDistancePolicy.BandSpec> eleven = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            eleven.add(band("B" + i, String.valueOf(i * 10), null));
        }
        eleven.add(band("LAST", null, null));
        refused(eleven, "0", "1", "bands");
        // " B " is trimmed to "B".
        assertThat(FreightDistancePolicy.of(List.of(band(" B ", null, null)), BigDecimal.ZERO, BigDecimal.ONE)
                .band("B")).isPresent();
    }

    @Test
    @DisplayName("Amounts are whole dong, 0 or more; the per-km rate is on the last band only; step 1..1,000,000")
    void amounts() {
        refused(List.of(new FreightDistancePolicy.BandSpec("A", null, new BigDecimal("-1"), BigDecimal.ONE, null)),
                "0", "1", "bands[0].dropFee");
        refused(List.of(new FreightDistancePolicy.BandSpec("A", null, BigDecimal.ONE, new BigDecimal("1.5"), null)),
                "0", "1", "bands[0].pricePerM3");
        refused(List.of(band("A", "10", "4000"), band("B", null, null)), "0", "1", "bands[0].pricePerExtraKm");
        refused(List.of(band("A", null, null)), "0.5", "1", "minimumFee");
        refused(List.of(band("A", null, null)), "0", "0", "roundingStep");
        refused(List.of(band("A", null, null)), "0", "1000001", "roundingStep");
        assertThat(FreightDistancePolicy.of(List.of(band("A", null, null)), new BigDecimal("50000.00"),
                new BigDecimal("1000")).minimumFee()).isEqualTo(new BigDecimal("50000"));
    }

    @Test
    @DisplayName("A reason is required to save a version (the versions are the change log)")
    void reason() {
        assertThatThrownBy(() -> FreightDistancePolicy.reason("  "))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> FreightDistancePolicy.reason("x".repeat(501)))
                .isInstanceOf(BusinessException.class);
        assertThat(FreightDistancePolicy.reason("  new prices ")).isEqualTo("new prices");
    }

    @Test
    @DisplayName("Same figures (as numbers, versions aside) are no change; any figure moved is one")
    void sameFigures() {
        FreightDistancePolicy one = FreightDistancePricingTest.plan();
        FreightDistancePolicy two = new FreightDistancePolicy(7, one.bands(), new BigDecimal("50000.0000"),
                new BigDecimal("1000.0"));
        assertThat(one.sameFiguresAs(two)).isTrue();

        List<FreightDistancePolicy.Band> moved = new ArrayList<>(one.bands());
        FreightDistancePolicy.Band c = moved.removeLast();
        moved.add(new FreightDistancePolicy.Band(c.code(), c.fromKm(), c.toKm(), c.dropFee(), c.pricePerM3(), null));
        assertThat(one.sameFiguresAs(new FreightDistancePolicy(1, moved, one.minimumFee(), one.roundingStep())))
                .isFalse();
        assertThat(one.sameFiguresAs(new FreightDistancePolicy(1, one.bands(), BigDecimal.ZERO, one.roundingStep())))
                .isFalse();
    }
}
