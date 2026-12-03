package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.order.internal.domain.PriceTier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F3 (owner decision 2026-12-03, option B): Sales price a quote line by the carton; it is stored as one tier from the
 * line's cartons at the price of one piece, which the carton's price must divide into - else the two nearest prices that
 * do are suggested.
 */
class QuoteCartonPriceTest {

    private static final String CUP = "LY12OZ-0312345678-01";
    private static final String LID = "NAP90-0312345678-01";
    private static final Map<String, UomConversion> CARTONS = Map.of(
            CUP, carton(CUP, 1000),
            LID, carton(LID, 500));

    private static UomConversion carton(String sku, int factor) {
        return new UomConversion(UUID.randomUUID(), sku, "CARTON", factor, null, null, null, null, true, 0);
    }

    private static Quotes.Line byCarton(String sku, int cartons, String price) {
        return new Quotes.Line(sku, cartons, null, false, null, null, new BigDecimal(price));
    }

    @Test
    @DisplayName("a carton price that divides: one tier from the line's cartons at the price of a piece")
    void storedAsOneTier() {
        Map<Integer, PriceTier> tiers = QuoteService.cartonPriced(List.of(byCarton(CUP, 20, "2500000")), CARTONS);

        assertThat(tiers).containsOnlyKeys(0);
        assertThat(tiers.get(0).minQuantity()).isEqualTo(20);
        assertThat(tiers.get(0).unitPrice().amount()).isEqualByComparingTo("2500");
    }

    @Test
    @DisplayName("lines priced by tiers are left to the tiers")
    void tiersUntouched() {
        Quotes.Line tiered = new Quotes.Line(CUP, 20, List.of(new Quotes.Tier(1, new BigDecimal("2400"))));

        assertThat(QuoteService.cartonPriced(List.of(tiered), CARTONS)).isEmpty();
    }

    @Test
    @DisplayName("not divisible: 400 QUOTE_CARTON_PRICE_NOT_DIVISIBLE, a field error per line at fault and the two "
            + "nearest prices that divide in details.lines")
    void notDivisibleSuggestsTheNearest() {
        List<Quotes.Line> lines = List.of(byCarton(CUP, 20, "2500000"), byCarton(LID, 10, "1234567"),
                byCarton(CUP, 5, "999"));

        assertThatThrownBy(() -> QuoteService.cartonPriced(lines, CARTONS))
                .isInstanceOfSatisfying(BusinessException.class, refusal -> {
                    assertThat(refusal.errorCode()).isEqualTo(ErrorCode.QUOTE_CARTON_PRICE_NOT_DIVISIBLE);
                    assertThat(refusal.errorCode().httpStatus()).isEqualTo(400);
                    assertThat(refusal.fieldErrors()).extracting(FieldError::field, FieldError::code)
                            .containsExactly(org.assertj.core.groups.Tuple.tuple("lines[1].cartonPrice",
                                            "CartonPriceNotDivisible"),
                                    org.assertj.core.groups.Tuple.tuple("lines[2].cartonPrice",
                                            "CartonPriceNotDivisible"));
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> suggested = (List<Map<String, Object>>) refusal.details().get("lines");
                    assertThat(suggested).hasSize(2);
                    assertThat(suggested.get(0)).containsEntry("index", 1).containsEntry("sku", LID)
                            .containsEntry("unitsPerCarton", 500)
                            .containsEntry("lower", new BigDecimal("1234500"))
                            .containsEntry("higher", new BigDecimal("1235000"));
                    assertThat(suggested.get(1)).as("below one piece's dong: no lower price")
                            .containsEntry("index", 2).containsEntry("lower", null)
                            .containsEntry("higher", new BigDecimal("1000"));
                });
    }

    @Test
    @DisplayName("a carton price beside tiers is refused for that line: one or the other")
    void notBoth() {
        Quotes.Line both = new Quotes.Line(CUP, 20, List.of(new Quotes.Tier(1, new BigDecimal("2400"))), false, null,
                null, new BigDecimal("2500000"));

        assertThatThrownBy(() -> QuoteService.cartonPriced(List.of(both), CARTONS))
                .isInstanceOfSatisfying(BusinessException.class, refusal -> {
                    assertThat(refusal.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(refusal.fieldErrors()).singleElement().satisfies(f -> {
                        assertThat(f.field()).isEqualTo("lines[0].cartonPrice");
                        assertThat(f.code()).isEqualTo("CartonPriceWithTiers");
                    });
                });
    }
}
