package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sending a quote keeps its Sales shipping estimate (HOP-DONG-API-2 SE3, written after A10's send hook): through the
 * real {@code POST /quotes/{id}/sending}, the send writes exactly one SENT snapshot of the revision, carrying the vehicles
 * Sales asked for on exactly the lines and batches sent - not those of a later run on other cartons - and nothing of the
 * estimate reaches the customer: neither the quote the portal reads nor the offer JSON kept for the customer.
 *
 * <p>The vehicle catalogue is shared with every other test class (they add types of their own), so which types answer,
 * and how they compare, is not this test's to know: the runs are told apart by what is the test's own - the cartons of
 * the even batch each run stored - and options are compared as sets, by vehicle type, never by position.</p>
 */
@SecuredIntegrationTest
class QuoteSendSnapshotIntegrationTest {

    private static final String QUOTES = "/api/v1/quotes";
    private static final String VEHICLES = "/api/v1/quote-shipping-estimates/vehicles";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc http;
    private UUID sales;
    private UUID portal;
    private UUID customer;
    private String sku;

    @BeforeEach
    void aCustomerWithItsSku() {
        http = new SecuredMvc(mvc, decoder);
        sales = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = tx.execute(s -> ReferenceRows.user(entityManager));
        customer = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Snapshot customer', ?, 'ACTIVE', 0, NOW())""", customer, portal,
                "snapshot-" + customer + "@example.com"));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        sku = issued.sku();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, "
                + "height_cm = 30, weight_kg = 6.5 WHERE id = ?", issued.uomConversionId()));
    }

    private ResultActions asSales(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return http.asRole(Role.SALES_STAFF, sales, request.contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private JsonNode vehicles(UUID quote, int cartons) throws Exception {
        return data(asSales(post(VEHICLES), Map.of("quoteId", quote, "plannedDeliveryBatches", 2,
                "lines", List.of(Map.of("sku", sku, "cartons", cartons)))).andExpect(status().isOk()));
    }

    @Test
    @DisplayName("the send keeps one SENT snapshot with the vehicles of the run on exactly the lines and batches sent; "
            + "the customer's quote and the offer it was sent with carry nothing of it")
    void sendKeepsTheMatchingEstimateForStaffOnly() throws Exception {
        JsonNode draft = data(asSales(post(QUOTES), Map.of("requestId", UUID.randomUUID(), "customerId", customer,
                "validUntil", Instant.now().plus(Duration.ofDays(7)).toString(), "plannedDeliveryBatches", 2,
                "lines", List.of(Map.of("sku", sku, "cartons", 6,
                        "tiers", List.of(Map.of("minQuantity", 2, "unitPrice", 3000)))))).andExpect(status().isCreated()));
        UUID quote = UUID.fromString(draft.path("id").asText());

        JsonNode matching = vehicles(quote, 6);
        // A later run on other cartons: the latest on-demand estimate, but not of what is sent. Its even batch is
        // ceil(7 / 2) = 4 cartons against the matching run's ceil(6 / 2) = 3, whatever vehicle types answer.
        JsonNode other = vehicles(quote, 7);
        assertThat(matching.path("perBatchTotals").path("cartons").asInt()).isEqualTo(3);
        assertThat(other.path("perBatchTotals").path("cartons").asInt()).isEqualTo(4);

        JsonNode sent = data(asSales(post(QUOTES + "/" + quote + "/sending"),
                Map.of("version", draft.path("version").asLong())).andExpect(status().isOk()));
        assertThat(sent.path("status").asText()).isEqualTo("SENT");

        List<Map<String, Object>> snapshots = jdbc.queryForList("""
                SELECT revision, planned_delivery_batches, cartons, whole_vehicles::text AS whole,
                       per_batch_vehicles::text AS per_batch, lines_fingerprint, computed_by
                  FROM ordering.quote_shipping_estimate WHERE quote_id = ? AND kind = 'SENT'""", quote);
        assertThat(snapshots).as("exactly one SENT snapshot").hasSize(1);
        Map<String, Object> snapshot = snapshots.getFirst();
        assertThat(snapshot.get("revision")).isEqualTo(sent.path("revision").asInt());
        assertThat(((Number) snapshot.get("planned_delivery_batches")).intValue()).isEqualTo(2);
        assertThat(snapshot.get("cartons")).isEqualTo(6);
        assertThat(snapshot.get("computed_by")).isEqualTo(sales);
        assertThat(snapshot.get("lines_fingerprint")).isEqualTo(jdbc.queryForObject(
                "SELECT lines_fingerprint FROM ordering.quote_shipping_estimate WHERE id = ?::uuid", String.class,
                matching.path("estimateId").asText()));
        assertThat(byType(json.readTree((String) snapshot.get("whole")))).as("the matching run's vehicles")
                .isEqualTo(byType(json.readTree(jdbc.queryForObject("SELECT whole_vehicles::text FROM "
                        + "ordering.quote_shipping_estimate WHERE id = ?::uuid", String.class,
                        matching.path("estimateId").asText()))));
        assertThat(snapshot.get("per_batch")).isNotNull();
        assertThat(json.readTree((String) snapshot.get("per_batch")).path("totals").path("cartons").asInt())
                .as("the even batch of the run on the cartons sent, not of the later run").isEqualTo(3);

        // Staff read it back: the sent snapshot carries the vehicles answered to the matching run.
        JsonNode estimates = data(http.asRole(Role.SALES_STAFF, sales,
                get(QUOTES + "/" + quote + "/shipping-estimates")).andExpect(status().isOk()));
        assertThat(estimates.path("sent")).hasSize(1);
        assertThat(byType(estimates.path("sent").get(0).path("whole"))).isEqualTo(byType(matching.path("whole")));
        assertThat(estimates.path("latestOnDemand").path("estimateId").asText())
                .isEqualTo(other.path("estimateId").asText());

        // The customer: the quote as the portal reads it, and the offer kept for them, hold nothing of the estimate.
        String portalQuote = http.asCustomer(portal, get(QUOTES + "/" + quote)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String offer = jdbc.queryForObject("SELECT offer::text FROM ordering.quote_status_history WHERE quote_id = ? "
                + "AND to_status = 'SENT'", String.class, quote);
        List<String> leaks = new java.util.ArrayList<>(List.of("shippingEstimate", "estimateId", "\"whole\"",
                "perBatch", "lastVehicleFillPercent", "vehicleTypeId", "volumeM3", "rentalPrice"));
        leaks.add(matching.path("estimateId").asText());
        for (String leak : leaks) {
            assertThat(portalQuote).as("the portal's quote names no %s", leak).doesNotContain(leak);
            assertThat(offer).as("the offer sent names no %s", leak).doesNotContain(leak);
        }
        http.asCustomer(portal, get(QUOTES + "/" + quote + "/shipping-estimates")).andExpect(status().isForbidden());
    }

    /** The options by vehicle type: the same set of answers whatever order equal-cost types are listed in. */
    private static Map<String, JsonNode> byType(JsonNode options) {
        Map<String, JsonNode> out = new java.util.TreeMap<>();
        options.forEach(o -> out.put(o.path("vehicleTypeId").asText(), o));
        assertThat(out).as("one option per type").hasSize(options.size());
        return out;
    }
}
