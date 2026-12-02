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
 * Sending a quote through the real {@code POST /quotes/{id}/sending}: what the customer reads of the shipping Sales set
 * up. The quote the portal reads and the offer JSON kept for the customer carry the delivery address and the fee only
 * - never the surcharges per carton, the batch split, the origin warehouse or the book entry's id (shipping fee plan
 * 2026-12-01, VC-8, VC-14).
 *
 * <p>The send used to keep a shipping-budget snapshot and refused a quote with no matching budget estimate; both went
 * with the carrier integration (decision 2026-12-02), and a quote is sent without any estimate.</p>
 */
@SecuredIntegrationTest
class QuoteSendSnapshotIntegrationTest {

    private static final String QUOTES = "/api/v1/quotes";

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

    @Test
    @DisplayName("a quote is sent with no shipping estimate; the customer's quote and the offer it was sent with carry "
            + "the address and nothing of the surcharges, batches or warehouse; the staff's estimate endpoints are gone")
    void sendKeepsTheShippingForStaffOnly() throws Exception {
        JsonNode draft = data(asSales(post(QUOTES), Map.of("requestId", UUID.randomUUID(), "customerId", customer,
                "validUntil", Instant.now().plus(Duration.ofDays(7)).toString(), "plannedDeliveryBatches", 2,
                "deliveryAddressId", address, "originWarehouseId", DemoData.WAREHOUSE_HCM,
                "lines", List.of(Map.of("sku", sku, "cartons", 6, "shippingSurchargePerCarton", 25000,
                        "tiers", List.of(Map.of("minQuantity", 2, "unitPrice", 3000))))))
                .andExpect(status().isCreated()));
        UUID quote = UUID.fromString(draft.path("id").asText());
        assertThat(draft.path("lines").get(0).path("batchCartons").toString()).isEqualTo("[3,3]");
        assertThat(draft.path("lines").get(0).has("freightBudgetPerCarton")).isFalse();
        assertThat(draft.has("freight")).isFalse();

        JsonNode sent = data(asSales(post(QUOTES + "/" + quote + "/sending"),
                Map.of("version", draft.path("version").asLong())).andExpect(status().isOk()));
        assertThat(sent.path("status").asText()).isEqualTo("SENT");

        // Staff still read their own shipping: the surcharge and the batches, and no budget beside them.
        JsonNode staffQuote = data(http.asRole(Role.SALES_STAFF, sales, get(QUOTES + "/" + quote))
                .andExpect(status().isOk()));
        assertThat(staffQuote.path("lines").get(0).path("shippingSurchargePerCarton").asInt()).isEqualTo(25000);
        assertThat(staffQuote.path("lines").get(0).path("batchCartons").toString()).isEqualTo("[3,3]");
        assertThat(staffQuote.has("freight")).isFalse();
        assertThat(staffQuote.path("lines").get(0).has("freightBudgetPerCarton")).isFalse();
        assertThat(staffQuote.path("deliveryAddress").has("latitude")).isFalse();
        assertThat(staffQuote.path("deliveryAddress").has("geoSource")).isFalse();

        // The removed endpoints answer 404.
        http.asRole(Role.SALES_STAFF, sales, get(QUOTES + "/" + quote + "/shipping-estimates"))
                .andExpect(status().isNotFound());
        asSales(post("/api/v1/quote-shipping-estimates/budget"), Map.of("quoteId", quote))
                .andExpect(status().isNotFound());

        // The customer: the address, one fee line - nothing of the surcharges, the batches or the warehouse.
        String portalQuote = http.asCustomer(portal, get(QUOTES + "/" + quote)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(portalQuote).path("data").path("deliveryAddress").path("line1").asText())
                .isEqualTo("12 Le Loi");
        String offer = jdbc.queryForObject("SELECT offer::text FROM ordering.quote_status_history WHERE quote_id = ? "
                + "AND to_status = 'SENT'", String.class, quote);
        assertThat(offer).contains("12 Le Loi");
        for (String leak : List.of("25000", "batchCartons", "freightBudget", DemoData.WAREHOUSE_HCM.toString(),
                address.toString())) {
            assertThat(offer).as("the offer sent names no %s", leak).doesNotContain(leak);
        }
        for (String leak : List.of("freightBudget", DemoData.WAREHOUSE_HCM.toString(), address.toString())) {
            assertThat(portalQuote).as("the portal's quote names no %s", leak).doesNotContain(leak);
        }
        JsonNode portalLine = json.readTree(portalQuote).path("data").path("lines").get(0);
        // Null on the customer's copy: written as null, or left out.
        for (JsonNode hidden : List.of(portalLine.path("shippingSurchargePerCarton"), portalLine.path("batchCartons"),
                json.readTree(portalQuote).path("data").path("originWarehouseId"))) {
            assertThat(hidden.isNull() || hidden.isMissingNode()).isTrue();
        }
    }
}
