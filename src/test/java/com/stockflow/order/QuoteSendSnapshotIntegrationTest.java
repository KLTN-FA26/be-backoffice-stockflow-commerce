package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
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
 * Sending a quote keeps its shipping estimate (shipping fee plan 2026-12-01, VC-14, HOP-DONG-API §1.8, §3.3 Q3 - Q5;
 * since 2026-12-05 the fee by distance, no vehicle budget): through the real {@code POST /quotes/{id}/sending}, the
 * send writes exactly one SENT snapshot of the revision, copied from the estimate made for exactly the offer sent - not
 * from a later run on other batches - with the fee and the surcharges sent; and nothing of it reaches the customer:
 * neither the quote the portal reads nor the offer JSON kept for the customer, which carries the delivery address only.
 *
 * <p>Replaces the vehicle snapshot of role screens wave 2, which kept the vehicles of a matching run or none and never
 * refused a send: a quote is now sent only with a matching estimate.</p>
 */
@SecuredIntegrationTest
class QuoteSendSnapshotIntegrationTest {

    private static final String QUOTES = "/api/v1/quotes";
    private static final String BUDGET = "/api/v1/quote-shipping-estimates/budget";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired CustomerService customers;

    private SecuredMvc http;
    private UUID sales;
    private UUID portal;
    private UUID customer;
    private UUID address;
    private String sku;

    @BeforeEach
    void aCustomerWithItsSkuAndAddress() {
        http = new SecuredMvc(mvc, decoder);
        sales = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = tx.execute(s -> ReferenceRows.user(entityManager));
        customer = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Snapshot customer', ?, 'ACTIVE', 0, NOW())""", customer, portal,
                "snapshot-" + customer + "@example.com"));
        address = customers.addAddress(customer, sales, true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "12 Le Loi", null, "26734", "Phuong Ben Nghe", "79", "Thanh pho Ho Chi Minh", "VN", null,
                false, null)).addressId();
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        sku = issued.sku();
        // B2.3: a cost to price the quote from, below every price these tests type.
        com.stockflow.support.CostSheetRows.requestSheet(jdbc, tx, entityManager, sku);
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

    private JsonNode budget(UUID quote, List<Integer> batches) throws Exception {
        return data(asSales(post(BUDGET), Map.of("quoteId", quote, "originWarehouseId", DemoData.WAREHOUSE_HCM,
                "deliveryAddressId", address, "plannedDeliveryBatches", 2,
                "lines", List.of(Map.of("sku", sku, "cartons", 6, "batchCartons", batches))))
                .andExpect(status().isOk()));
    }

    @Test
    @DisplayName("the send keeps one SENT snapshot copied from the estimate of exactly the offer sent, with the fee and "
            + "surcharges; the customer's quote and the offer it was sent with carry the address and nothing else")
    void sendKeepsTheMatchingEstimateForStaffOnly() throws Exception {
        JsonNode draft = data(asSales(post(QUOTES), Map.of("requestId", UUID.randomUUID(), "customerId", customer,
                "projectId", com.stockflow.support.QuoteProjects.ofSku(jdbc, customer, sku), "validUntil", Instant.now().plus(Duration.ofDays(7)).toString(), "plannedDeliveryBatches", 2,
                "deliveryAddressId", address, "originWarehouseId", DemoData.WAREHOUSE_HCM,
                "lines", List.of(Map.of("sku", sku, "cartons", 6, "shippingSurchargePerCarton", 25000,
                        "tiers", List.of(Map.of("minQuantity", 2, "unitPrice", 3000))))))
                .andExpect(status().isCreated()));
        UUID quote = UUID.fromString(draft.path("id").asText());
        assertThat(draft.path("lines").get(0).path("batchCartons").toString()).isEqualTo("[3,3]");

        JsonNode matching = budget(quote, List.of(3, 3));
        // A later run on other batches: the latest estimate, but not of what is sent.
        JsonNode other = budget(quote, List.of(5, 1));
        assertThat(other.path("fingerprint").asText()).isNotEqualTo(matching.path("fingerprint").asText());

        JsonNode sent = data(asSales(post(QUOTES + "/" + quote + "/sending"),
                Map.of("version", draft.path("version").asLong())).andExpect(status().isOk()));
        assertThat(sent.path("status").asText()).isEqualTo("SENT");

        List<Map<String, Object>> snapshots = jdbc.queryForList("""
                SELECT revision, method, planned_delivery_batches, cartons, lines_fingerprint, computed_by,
                       shipping_fee, line_budgets::text AS lines, surcharges::text AS surcharges
                  FROM ordering.quote_shipping_estimate WHERE quote_id = ? AND kind = 'SENT'""", quote);
        assertThat(snapshots).as("exactly one SENT snapshot").hasSize(1);
        Map<String, Object> snapshot = snapshots.getFirst();
        assertThat(snapshot.get("method")).isEqualTo("DISTANCE");
        assertThat(snapshot.get("revision")).isEqualTo(sent.path("revision").asInt());
        assertThat(((Number) snapshot.get("planned_delivery_batches")).intValue()).isEqualTo(2);
        assertThat(snapshot.get("cartons")).isEqualTo(6);
        assertThat(snapshot.get("computed_by")).isEqualTo(sales);
        assertThat(snapshot.get("lines_fingerprint")).isEqualTo(matching.path("fingerprint").asText());
        assertThat(((java.math.BigDecimal) snapshot.get("shipping_fee")).intValue()).isEqualTo(150_000);
        assertThat((String) snapshot.get("lines")).contains("[3, 3]");

        // Staff read it back: the sent snapshot of the matching estimate, the latest estimate the other run.
        JsonNode estimates = data(http.asRole(Role.SALES_STAFF, sales,
                get(QUOTES + "/" + quote + "/shipping-estimates")).andExpect(status().isOk()));
        assertThat(estimates.path("sent")).hasSize(1);
        assertThat(estimates.path("sent").get(0).path("method").asText()).isEqualTo("DISTANCE");
        assertThat(estimates.path("sent").get(0).has("budget")).as("no vehicle budget").isFalse();
        assertThat(estimates.path("sent").get(0).path("shippingFee").asInt()).isEqualTo(150_000);
        assertThat(estimates.path("latestBudget").path("estimateId").asText())
                .isEqualTo(other.path("estimateId").asText());
        JsonNode staffQuote = data(http.asRole(Role.SALES_STAFF, sales, get(QUOTES + "/" + quote))
                .andExpect(status().isOk()));
        assertThat(staffQuote.path("freight").path("matchesOffer").asBoolean()).as("the latest run is not of the offer")
                .isFalse();

        // The customer: the address, one fee line - nothing of the estimate, the surcharges or the vehicles.
        String portalQuote = http.asCustomer(portal, get(QUOTES + "/" + quote)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(portalQuote).path("data").path("deliveryAddress").path("line1").asText())
                .isEqualTo("12 Le Loi");
        String offer = jdbc.queryForObject("SELECT offer::text FROM ordering.quote_status_history WHERE quote_id = ? "
                + "AND to_status = 'SENT'", String.class, quote);
        assertThat(offer).contains("12 Le Loi");
        for (String leak : List.of("25000", "budgetPerCarton", "suggested", "estimateId", "vehicleTypeId",
                "rentalPrice", matching.path("estimateId").asText(), DemoData.WAREHOUSE_HCM.toString(),
                address.toString())) {
            assertThat(offer).as("the offer sent names no %s", leak).doesNotContain(leak);
        }
        for (String leak : List.of("budgetPerCarton", "suggested", "estimateId", "vehicleTypeId", "rentalPrice",
                matching.path("estimateId").asText(), DemoData.WAREHOUSE_HCM.toString(), address.toString())) {
            assertThat(portalQuote).as("the portal's quote names no %s", leak).doesNotContain(leak);
        }
        JsonNode portalLine = json.readTree(portalQuote).path("data").path("lines").get(0);
        // Null on the customer's copy: written as null, or left out.
        for (JsonNode hidden : List.of(portalLine.path("shippingSurchargePerCarton"), portalLine.path("batchCartons"),
                json.readTree(portalQuote).path("data").path("freight"),
                json.readTree(portalQuote).path("data").path("originWarehouseId"))) {
            assertThat(hidden.isNull() || hidden.isMissingNode()).isTrue();
        }
        http.asCustomer(portal, get(QUOTES + "/" + quote + "/shipping-estimates")).andExpect(status().isForbidden());
    }
}
