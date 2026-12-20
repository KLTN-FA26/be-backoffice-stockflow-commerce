package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaxRatePeriodTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 21);
    private static final Set<String> CLASSES = Set.of("STANDARD", "REDUCED", "EXEMPT");

    private static TaxRatePeriod draw(String rate, LocalDate from, LocalDate to) {
        return TaxRatePeriod.draw(UUID.randomUUID(), "STANDARD", new BigDecimal(rate), from, to, null, CLASSES, TODAY);
    }

    @Test
    @DisplayName("a period starting tomorrow at 8% is drawn")
    void drawsAnUpcomingPeriod() {
        TaxRatePeriod period = draw("8", TODAY.plusDays(1), TODAY.plusDays(30));
        assertThat(period.startedBy(TODAY)).isFalse();
        assertThat(period.startedBy(TODAY.plusDays(1))).isTrue();
    }

    @Test
    @DisplayName("a first day today or earlier, a last day before the first, a rate of 100 or more, an unknown class "
            + "are each refused with their field")
    void refusesWhatIsNotValid() {
        assertThatThrownBy(() -> draw("8", TODAY, TODAY.plusDays(3)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.TAX_RATE_PERIOD_INVALID);
                    assertThat(e.fieldErrors()).extracting("field").containsExactly("validFrom");
                });
        assertThatThrownBy(() -> draw("8", TODAY.plusDays(5), TODAY.plusDays(4)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.fieldErrors()).extracting("field").containsExactly("validTo"));
        assertThatThrownBy(() -> draw("100", TODAY.plusDays(1), TODAY.plusDays(4)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.fieldErrors()).extracting("field").containsExactly("rate"));
        assertThatThrownBy(() -> draw("-1", TODAY.plusDays(1), TODAY.plusDays(4)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> draw("8.125", TODAY.plusDays(1), TODAY.plusDays(4)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> TaxRatePeriod.draw(UUID.randomUUID(), "LUXURY", BigDecimal.TEN, TODAY.plusDays(1),
                TODAY.plusDays(2), null, CLASSES, TODAY))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.fieldErrors()).extracting("field").containsExactly("taxClass"));
    }

    @Test
    @DisplayName("a started period is read-only")
    void aStartedPeriodIsReadOnly() {
        TaxRatePeriod running = new TaxRatePeriod(UUID.randomUUID(), "STANDARD", new BigDecimal("8"),
                LocalDate.of(2025, 7, 1), LocalDate.of(2026, 12, 31), null);
        assertThatThrownBy(() -> running.requireNotStarted(TODAY))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.TAX_RATE_PERIOD_STARTED));
    }

    @Test
    @DisplayName("a period sharing a day with another of its class is refused; the next day or another class is fine")
    void overlap() {
        TaxRatePeriod running = new TaxRatePeriod(UUID.randomUUID(), "STANDARD", new BigDecimal("8"),
                LocalDate.of(2025, 7, 1), LocalDate.of(2026, 12, 31), null);
        TaxRatePeriod sharesTheLastDay = draw("8", TODAY.plusDays(1), LocalDate.of(2027, 6, 30));
        assertThatThrownBy(() -> sharesTheLastDay.requireNoOverlap(List.of(running)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.TAX_RATE_PERIOD_OVERLAP));

        draw("8", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 6, 30)).requireNoOverlap(List.of(running));
        TaxRatePeriod reduced = TaxRatePeriod.draw(UUID.randomUUID(), "REDUCED", new BigDecimal("3"), TODAY.plusDays(1),
                LocalDate.of(2027, 6, 30), null, CLASSES, TODAY);
        reduced.requireNoOverlap(List.of(running));
        // An edit is checked against the others, not against itself.
        sharesTheLastDay.requireNoOverlap(List.of(sharesTheLastDay));
    }
}
