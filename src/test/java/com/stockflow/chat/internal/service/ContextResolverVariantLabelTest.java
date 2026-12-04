package com.stockflow.chat.internal.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ContextResolverVariantLabelTest {

    @Test
    @DisplayName("a variant named after its product is labelled by its name alone: the product is not said twice")
    void namedAfterItsProduct() {
        assertThat(ContextResolver.variantLabel("Hộp giấy đựng bánh in logo", "Hộp giấy đựng bánh in logo - cỡ M"))
                .isEqualTo("Hộp giấy đựng bánh in logo - cỡ M");
    }

    @Test
    @DisplayName("a variant whose name does not start with its product's keeps the product in front")
    void namedOtherwise() {
        assertThat(ContextResolver.variantLabel("Ly giấy 2 lớp", "12 oz")).isEqualTo("Ly giấy 2 lớp · 12 oz");
    }

    @Test
    @DisplayName("without a product name the variant's own name stands")
    void noProduct() {
        assertThat(ContextResolver.variantLabel(null, "12 oz")).isEqualTo("12 oz");
    }
}
