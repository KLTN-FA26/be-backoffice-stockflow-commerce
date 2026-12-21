package com.stockflow.order.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class QuoteTaxDayTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 21);
    private static final LocalDate DECEMBER = LocalDate.of(2026, 12, 28);
    private static final LocalDate MARCH = LocalDate.of(2027, 3, 10);

    @Test
    @DisplayName("One batch delivered in March 2027: its delivery day")
    void oneBatchTakesItsDeliveryDay() {
        assertThat(QuoteTaxDay.of(List.of(MARCH), MARCH, TODAY)).isEqualTo(MARCH);
    }

    @Test
    @DisplayName("Every batch in December 2026: the last of them")
    void allBatchesInDecember() {
        LocalDate later = LocalDate.of(2026, 12, 30);
        assertThat(QuoteTaxDay.of(List.of(DECEMBER, later), DECEMBER, TODAY)).isEqualTo(later);
    }

    @Test
    @DisplayName("Batches either side of the rate change: the last batch's day")
    void batchesEitherSideTakeTheLast() {
        assertThat(QuoteTaxDay.of(List.of(DECEMBER, MARCH), DECEMBER, TODAY)).isEqualTo(MARCH);
    }

    @Test
    @DisplayName("No list of dates: the requested delivery date")
    void noListTakesTheRequestedDate() {
        assertThat(QuoteTaxDay.of(List.of(), MARCH, TODAY)).isEqualTo(MARCH);
        assertThat(QuoteTaxDay.of(null, MARCH, TODAY)).isEqualTo(MARCH);
    }

    @Test
    @DisplayName("No request, or no date at all: today")
    void noDateTakesToday() {
        assertThat(QuoteTaxDay.of(null, TODAY)).isEqualTo(TODAY);
        assertThat(QuoteTaxDay.of(List.of(), null, TODAY)).isEqualTo(TODAY);
    }

    @Test
    @DisplayName("A delivery day already past never reads a rate earlier than today's")
    void aPastDayTakesToday() {
        assertThat(QuoteTaxDay.of(List.of(LocalDate.of(2026, 12, 1)), LocalDate.of(2026, 12, 1), TODAY))
                .isEqualTo(TODAY);
    }
}
