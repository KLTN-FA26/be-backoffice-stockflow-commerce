package com.stockflow.order.internal.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Flow audit 2026-12-03 round 3, G2: what a line of the chat's quote card is called. */
class QuoteCardLineNameTest {

    private static Quotes.LineView line(String designName, String productName, String variantName) {
        return new Quotes.LineView(UUID.randomUUID(), 1, "CARTON", "ACME-CUP-01", 10, 50, 500, null, null, true, null,
                List.of(), null, null, null, null, null, null, null, null, null, null, null, designName, null,
                productName, variantName);
    }

    @Test
    @DisplayName("the design's name, else \"product (variant)\", else the SKU code")
    void designElseProductAndVariantElseSku() {
        assertThat(QuoteCardsAdapter.name(line("Ly in logo Tet", "Ly giay 12oz", "Logo do"))).isEqualTo("Ly in logo Tet");
        assertThat(QuoteCardsAdapter.name(line(null, "Ly giay 12oz", "Logo do"))).isEqualTo("Ly giay 12oz (Logo do)");
        assertThat(QuoteCardsAdapter.name(line(" ", "Ly giay 12oz", null))).isEqualTo("Ly giay 12oz");
        assertThat(QuoteCardsAdapter.name(line(null, null, null))).isEqualTo("ACME-CUP-01");
    }
}
