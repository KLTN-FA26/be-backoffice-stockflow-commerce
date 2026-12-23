package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which price of the list a plate set takes, and what a price may be (owner decision 23/12/2026). */
class PlatePriceListTest {

    private static final UUID CUP = UUID.randomUUID();
    private static final UUID BAG = UUID.randomUUID();
    private static final PlatePrice GENERAL = price(null, "500000");
    private static final PlatePrice OF_BAGS = price(BAG, "700000");

    private static PlatePrice price(UUID type, String unitPrice) {
        return new PlatePrice(UUID.randomUUID(), "FLEXO", type, new BigDecimal(unitPrice));
    }

    @Test
    @DisplayName("the price of the product type wins over the general one; a type without its own, or no type, takes the "
            + "general one; nothing listed, no price")
    void theTypeWins() {
        PlatePriceList list = new PlatePriceList(List.of(OF_BAGS, GENERAL));
        assertThat(list.unitPriceOf(BAG)).isEqualByComparingTo("700000");
        assertThat(list.unitPriceOf(CUP)).isEqualByComparingTo("500000");
        assertThat(list.unitPriceOf(null)).isEqualByComparingTo("500000");
        assertThat(new PlatePriceList(List.of(OF_BAGS)).unitPriceOf(CUP)).as("only bags have a price").isNull();
        assertThat(new PlatePriceList(List.of()).unitPriceOf(null)).isNull();
    }

    @Test
    @DisplayName("a price saved is the business of the sets taking that very row: a type's leaves the others alone, the "
            + "general one leaves alone a type with its own")
    void whoseBusinessASaveIs() {
        PlatePriceList list = new PlatePriceList(List.of(GENERAL, OF_BAGS));
        assertThat(list.takesRowOf(null, CUP)).isTrue();
        assertThat(list.takesRowOf(null, null)).isTrue();
        assertThat(list.takesRowOf(null, BAG)).isFalse();
        assertThat(list.takesRowOf(BAG, BAG)).isTrue();
        assertThat(list.takesRowOf(BAG, CUP)).isFalse();
        assertThat(new PlatePriceList(List.of()).takesRowOf(null, CUP)).as("removed meanwhile").isFalse();
        assertThat(new PlatePriceList(List.of(GENERAL)).takesRowOf(BAG, BAG)).as("the bags' price removed meanwhile")
                .isFalse();
    }

    @Test
    @DisplayName("the amount is the price times the plates; no price or no plate is no amount, never 0")
    void amount() {
        assertThat(PlatePrice.amount(new BigDecimal("500000"), 4)).isEqualByComparingTo("2000000");
        assertThat(PlatePrice.amount(null, 4)).isNull();
        assertThat(PlatePrice.amount(new BigDecimal("500000"), 0)).isNull();
    }

    @Test
    @DisplayName("a price is whole, above 0 and within what the column holds for 99 plates")
    void whatAPriceMayBe() {
        assertThat(PlatePrice.requireUnitPrice(new BigDecimal("500000.00"))).isEqualTo(new BigDecimal("500000"));
        assertThat(PlatePrice.requireUnitPrice(PlatePrice.MAX)).isEqualByComparingTo(PlatePrice.MAX);
        for (BigDecimal refused : new BigDecimal[] {null, BigDecimal.ZERO, new BigDecimal("-1"), new BigDecimal("0.5"),
                PlatePrice.MAX.add(BigDecimal.ONE)}) {
            assertThatThrownBy(() -> PlatePrice.requireUnitPrice(refused)).satisfies(e -> {
                assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.PLATE_PRICE_INVALID);
                assertThat(((BusinessException) e).fieldErrors()).singleElement()
                        .satisfies(field -> assertThat(field.field()).isEqualTo("unitPrice"));
            });
        }
    }
}
