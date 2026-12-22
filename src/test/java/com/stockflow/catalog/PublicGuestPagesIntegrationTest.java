package com.stockflow.catalog;

import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The storefront's guest pages read the seller and the print facts with no account: the seller as the test profile's
 * {@code stockflow.seller.*} names it (the papers' source), no bank account, blank support fields absent; the print
 * facts of the migrated configuration, with the print areas in millimetres the demo templates store and no ids. Both
 * cacheable by a shared cache.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class})
class PublicGuestPagesIntegrationTest {

    @Autowired MockMvc mvc;

    @Test
    void theSellerAsThePapersNameItWithoutTheBankAccount() throws Exception {
        mvc.perform(get("/api/v1/public/seller").with(r -> { r.setRemoteAddr("198.51.100.21"); return r; }))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("public")))
                .andExpect(jsonPath("$.data.legalName").isNotEmpty())
                .andExpect(jsonPath("$.data.taxCode").isNotEmpty())
                .andExpect(jsonPath("$.data.representativeTitle").isNotEmpty())
                .andExpect(jsonPath("$.data.bankAccountNumber").doesNotExist())
                .andExpect(jsonPath("$.data.supportZalo").doesNotExist());
    }

    @Test
    void thePrintFactsOfTheActiveMethods() throws Exception {
        mvc.perform(get("/api/v1/public/print-facts").with(r -> { r.setRemoteAddr("198.51.100.22"); return r; }))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("public")))
                .andExpect(jsonPath("$.data.productTypes.length()").value(greaterThan(0)))
                .andExpect(jsonPath("$.data.methods.length()").value(greaterThan(0)))
                .andExpect(jsonPath("$.data.methods[0].maxColours").isNumber())
                .andExpect(jsonPath("$.data.methods[0].plateLifeUnits").doesNotExist())
                // the print areas the system stores: a cup cell's frame, and real published templates' areas
                .andExpect(jsonPath("$.data.methods[*].offers[?(@.layout == 'ONE_SIDE')].frameWidthMm",
                        hasItem(notNullValue())))
                .andExpect(jsonPath("$.data.productTypes[*].templates[*].printAreas[*].widthMm",
                        hasItem(notNullValue())))
                .andExpect(jsonPath("$.data.productTypes[*].templates[*].printAreas[*].heightMm",
                        hasItem(notNullValue())))
                .andExpect(jsonPath("$.data.productTypes[*].templates[*].templateId").isEmpty())
                .andExpect(jsonPath("$.data.productTypes[*].templates[*].variantId").isEmpty());
    }
}
