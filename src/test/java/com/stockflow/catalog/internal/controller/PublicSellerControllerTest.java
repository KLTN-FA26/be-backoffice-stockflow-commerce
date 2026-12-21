package com.stockflow.catalog.internal.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PublicSellerControllerTest {

    @Test
    void aFieldNotConfiguredIsAbsentFromTheJson() throws Exception {
        String json = new ObjectMapper().writeValueAsString(new PublicSellerController.SellerProfileResponse(
                "A", "0312345678", "B", "C", "D", null, null, null, "1900 1234", null, null));
        assertThat(json).contains("\"supportHotline\":\"1900 1234\"").doesNotContain("supportZalo")
                .doesNotContain("website").doesNotContain("null");
    }
}
