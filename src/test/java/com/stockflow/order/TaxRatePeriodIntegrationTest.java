package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.TestTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The VAT rate periods screen through the real filter chain and permission aspect (owner 21/12/2026): the Accountant
 * adds, changes and removes a period that has not started, and {@link TaxRates#onDay} - what a quote and an invoice
 * read - follows at once; a started period is read-only; two periods of a class never share a day; Sales hold none of
 * it. Periods are dated in 2099 so no other test's day is touched, and removed afterwards.
 */
@SecuredIntegrationTest
class TaxRatePeriodIntegrationTest {

    private static final String BASE = "/api/v1/tax-rate-periods";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired TaxRates taxRates;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @AfterEach
    void removeTheFuturePeriods() {
        jdbc.update("DELETE FROM ordering.tax_rate_period WHERE valid_from >= DATE '2099-01-01'");
    }

    private String accountant() {
        return TestTokens.bearer(decoder, UUID.randomUUID(), Role.ACCOUNTANT);
    }

    private static String body(String rate, String from, String to) {
        return "{\"taxClass\":\"STANDARD\",\"rate\":" + rate + ",\"validFrom\":\"" + from + "\",\"validTo\":\"" + to
                + "\",\"note\":\"test\"}";
    }

    private BigDecimal standard(String day) {
        return taxRates.onDay(LocalDate.parse(day)).get("STANDARD");
    }

    @Test
    @DisplayName("an upcoming period is added, changed and removed, and the rate of its days follows each step")
    void theAccountantKeepsAnUpcomingPeriod() throws Exception {
        String token = accountant();
        String created = mvc.perform(post(BASE).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(body("7", "2099-01-01", "2099-12-31")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.state").value("UPCOMING"))
                .andReturn().getResponse().getContentAsString();
        String id = json.readTree(created).path("data").path("id").asText();
        assertThat(standard("2099-01-01")).isEqualByComparingTo("7");
        assertThat(standard("2098-12-31")).isEqualByComparingTo("10");

        mvc.perform(post(BASE).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(body("6", "2099-06-01", "2100-01-31")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAX_RATE_PERIOD_OVERLAP"));

        mvc.perform(put(BASE + "/{id}", id).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(body("6", "2099-01-01", "2099-03-31")))
                .andExpect(status().isOk());
        assertThat(standard("2099-02-01")).isEqualByComparingTo("6");
        assertThat(standard("2099-04-01")).isEqualByComparingTo("10");

        JsonNode list = json.readTree(mvc.perform(get(BASE).header("Authorization", token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(list.path("data").path("classes").findValuesAsText("taxClass"))
                .contains("STANDARD", "REDUCED", "EXEMPT");
        assertThat(list.path("data").path("periods").findValuesAsText("id")).contains(id);

        mvc.perform(delete(BASE + "/{id}", id).header("Authorization", token)).andExpect(status().isNoContent());
        assertThat(standard("2099-02-01")).isEqualByComparingTo("10");
    }

    @Test
    @DisplayName("the running 8% period is neither changed nor removed, and a period starting today is refused")
    void aStartedPeriodIsReadOnly() throws Exception {
        UUID running = jdbc.queryForObject("SELECT id FROM ordering.tax_rate_period WHERE tax_class = 'STANDARD' "
                + "AND valid_from = DATE '2025-07-01'", UUID.class);
        String token = accountant();
        mvc.perform(put(BASE + "/{id}", running).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(body("8", "2099-01-01", "2099-12-31")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAX_RATE_PERIOD_STARTED"));
        mvc.perform(delete(BASE + "/{id}", running).header("Authorization", token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAX_RATE_PERIOD_STARTED"));
        mvc.perform(post(BASE).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(body("8", "2020-01-01", "2020-01-31")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("TAX_RATE_PERIOD_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("validFrom"));
        assertThat(standard("2026-11-18")).isEqualByComparingTo("8");
        assertThat(jdbc.queryForObject("SELECT note FROM ordering.tax_rate_period WHERE id = ?", String.class, running))
                .as("the seeded note, in Vietnamese (V20270421009900)")
                .isEqualTo("Nghị định 174/2025/NĐ-CP: giảm thuế GTGT từ 10% xuống 8%, từ 01/07/2025 đến hết 31/12/2026");
    }

    @Test
    @DisplayName("Sales neither read nor write the periods")
    void salesAreRefused() throws Exception {
        String sales = TestTokens.bearer(decoder, UUID.randomUUID(), Role.SALES_STAFF);
        mvc.perform(get(BASE).header("Authorization", sales)).andExpect(status().isForbidden());
        mvc.perform(post(BASE).header("Authorization", sales).contentType(MediaType.APPLICATION_JSON)
                .content(body("7", "2099-01-01", "2099-12-31"))).andExpect(status().isForbidden());
    }
}
