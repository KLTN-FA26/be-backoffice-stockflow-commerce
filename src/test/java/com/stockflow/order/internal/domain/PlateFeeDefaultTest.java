package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which default plate fee applies, and what a row refuses (pricing plan 2026-12-03 section 3). */
class PlateFeeDefaultTest {

    private static final UUID CUP = Identifiers.newId();
    private static final UUID BOX = Identifiers.newId();

    private static PlateFeeDefault row(UUID product, Integer colours, String amount) {
        return new PlateFeeDefault(Identifiers.newId(), product, colours, new BigDecimal(amount), null, 0);
    }

    @Test
    @DisplayName("The most specific row wins: (product, colours), (product, any), (every, colours), (every, any)")
    void mostSpecificWins() {
        PlateFeeDefault everyAny = row(null, null, "500000");
        PlateFeeDefault everyTwo = row(null, 2, "600000");
        PlateFeeDefault cupAny = row(CUP, null, "700000");
        PlateFeeDefault cupTwo = row(CUP, 2, "800000");
        List<PlateFeeDefault> all = List.of(everyAny, everyTwo, cupAny, cupTwo);

        assertThat(PlateFeeDefault.lookup(all, CUP, 2)).contains(cupTwo);
        assertThat(PlateFeeDefault.lookup(all, CUP, 3)).contains(cupAny);
        assertThat(PlateFeeDefault.lookup(all, CUP, null)).contains(cupAny);
        assertThat(PlateFeeDefault.lookup(all, BOX, 2)).contains(everyTwo);
        assertThat(PlateFeeDefault.lookup(all, BOX, 4)).contains(everyAny);
        assertThat(PlateFeeDefault.lookup(all, null, null)).contains(everyAny);
        assertThat(PlateFeeDefault.lookup(List.of(cupTwo), BOX, 2)).isEmpty();
    }

    @Test
    @DisplayName("Whole dong, 0 or more; 1..12 colours or any; a VAT rate in [0, 100) with 2 decimals, or none")
    void bounds() {
        assertThatThrownBy(() -> row(null, null, "-1")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> row(null, null, "10.5")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> row(null, 0, "1")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> row(null, 13, "1")).isInstanceOf(BusinessException.class);
        for (String rate : List.of("100", "-1", "8.125")) {
            assertThatThrownBy(() -> new PlateFeeDefault(Identifiers.newId(), null, null, BigDecimal.ONE,
                    new BigDecimal(rate), 0)).isInstanceOf(BusinessException.class);
        }
        PlateFeeDefault ok = new PlateFeeDefault(Identifiers.newId(), null, 12, new BigDecimal("0.00"),
                new BigDecimal("8"), 0);
        assertThat(ok.amount()).isEqualTo(BigDecimal.ZERO);
        assertThat(ok.taxRatePercent()).isEqualTo(new BigDecimal("8.00"));
        assertThat(row(null, null, "1").taxRatePercent()).isNull();
    }
}
