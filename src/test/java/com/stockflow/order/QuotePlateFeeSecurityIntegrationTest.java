package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B2.5 over HTTP with security ON (the configuration of {@code QuoteSecurityIntegrationTest}): Sales read a plate fee's
 * floor and prefill - the plates' cost, accepted (R5) - but never a field labelled a cost.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false"})
class QuotePlateFeeSecurityIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private String token(UUID userId, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(userId.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;

    @Test
    @DisplayName("Sales read the plate fee as required, with its floor and prefill, and no cost field")
    void salesNeverReadAPlateCost() throws Exception {
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID customer = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Portal customer', ?, 'ACTIVE', 0, NOW())""", customer, portalUser,
                "pf-" + customer + "@example.com"));
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "STANDARD", false).sku();
        tx.executeWithoutResult(s -> PlateSetRows.notMade(jdbc, sku));
        String sales = token(tx.execute(s -> ReferenceRows.user(entityManager)), "SALES_STAFF");

        // ADR-0022: the quote is drawn from a costed pricing request of the SKU.
        java.util.UUID request = drawnQuotes.costedRequest(customer, new com.stockflow.order.internal.service.Quotes
                .Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new com.stockflow.order.internal.service
                .Quotes.Line(sku, 3, List.of(new com.stockflow.order.internal.service.Quotes.Tier(3,
                java.math.BigDecimal.valueOf(3000))))))).id();
        String created = mvc.perform(post("/api/v1/pricing-requests/" + request + "/quote")
                        .header("Authorization", sales).contentType("application/json").content("{}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(created).path("data").path("id").asText();
        String body = mvc.perform(get("/api/v1/quotes/" + id).header("Authorization", sales))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode plate = json.readTree(body).path("data").path("priceCheck").path("plateFees").path(0);

        assertThat(plate.path("decision").asText()).isEqualTo("REQUIRED");
        assertThat(plate.path("floorAmount").decimalValue()).isEqualByComparingTo("1500000");
        assertThat(plate.path("prefillAmount").decimalValue()).isEqualByComparingTo("1500000");
        assertThat(body).as("no field labelled a cost").doesNotContainIgnoringCase("plateCost")
                .doesNotContainIgnoringCase("unitCost").doesNotContainIgnoringCase("plate_cost");
    }
}
