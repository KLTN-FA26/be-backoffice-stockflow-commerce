package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The number of deliveries a customer would like, beside their dates (HOP-DONG-API §10). */
class DesiredDeliveryTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 18);

    @Test
    @DisplayName("a count with no date, or one date, is kept; with several dates it is their count, filled when absent")
    void countKeptOrFilled() {
        assertThat(DesiredDelivery.asked(null, null, 3, TODAY, "").batchCount()).isEqualTo(3);
        assertThat(DesiredDelivery.asked(TODAY.plusDays(5), null, 4, TODAY, "").batchCount()).isEqualTo(4);
        DesiredDelivery dates = DesiredDelivery.asked(null, List.of(TODAY.plusDays(9), TODAY.plusDays(5)), null,
                TODAY, "");
        assertThat(dates.batchCount()).isEqualTo(2);
        assertThat(dates.date()).isEqualTo(TODAY.plusDays(5));
        assertThat(DesiredDelivery.asked(null, null, null, TODAY, "").given()).isFalse();
        assertThat(DesiredDelivery.asked(null, null, 2, TODAY, "").given()).isTrue();
    }

    @Test
    @DisplayName("a count out of 1..20, or other than the count of several dates: 400 on desiredBatchCount")
    void countRefused() {
        assertThatThrownBy(() -> DesiredDelivery.asked(null, null, 0, TODAY, ""))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.fieldErrors())
                        .extracting(f -> f.field()).containsExactly("desiredBatchCount"));
        assertThatThrownBy(() -> DesiredDelivery.asked(null, null, 21, TODAY, "quoteRequest."))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.fieldErrors())
                        .extracting(f -> f.field()).containsExactly("quoteRequest.desiredBatchCount"));
        assertThatThrownBy(() -> DesiredDelivery.asked(null, List.of(TODAY.plusDays(5), TODAY.plusDays(9)), 3,
                TODAY, "")).isInstanceOf(BusinessException.class);
    }
}
