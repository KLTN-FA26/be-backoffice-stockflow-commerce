package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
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

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The pricing settings over HTTP with security on (pricing plan 2026-12-03 section 3; B2.3): the floor and suggested
 * price check of the breaks being typed, and the default plate fees and their log. The price-approval threshold and its
 * tests went with B2.3: a price is measured against its margin band (ADR-0021), pinned here and in
 * {@code QuotePriceApprovalIntegrationTest}.
 */
@SecuredIntegrationTest
class PricingSettingIntegrationTest {

    private static final String PLATE_FEES = "/api/v1/pricing-settings/plate-fees";
    private static final String PRICE_CHECK = "/api/v1/quotes/price-check";
    private static final int PER_CARTON = 10;

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc http;
    private StaffFixtures staff;
    private UUID manager;
    private UUID sales;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
    }

    // ---- the floor and suggested price check (B2.3) ---------------------------------------------------------------------

    @Test
    @DisplayName("B2.3: floor, suggested price and verdict per break, per carton; never a cost, margin or BELOW_COST")
    void priceCheck() throws Exception {
        Customer customer = customer();
        com.stockflow.support.CostSheetRows.cover(jdbc, tx, entityManager, customer.sku(), 1000);

        String raw = as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(customer.id(), customer.sku(), 3, null))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode unpriced = mapper.readTree(raw).at("/data");
        JsonNode tier = unpriced.at("/tiers/0");
        assertThat(tier.at("/lineNo").asInt()).isEqualTo(1);
        assertThat(tier.at("/cartons").asInt()).isEqualTo(3);
        assertThat(tier.at("/verdict").asText()).isEqualTo("NOT_PRICED");
        assertThat(tier.at("/costValidUntil").asText()).isNotBlank();
        assertThat(unpriced.at("/ready").asBoolean()).isTrue();
        BigDecimal floor = tier.at("/floorCartonPrice").decimalValue();
        BigDecimal suggested = tier.at("/suggestedCartonPrice").decimalValue();
        assertThat(floor).as("above the cost of a carton").isGreaterThan(BigDecimal.valueOf(1000L * PER_CARTON));
        assertThat(suggested).isGreaterThan(floor);

        assertThat(verdict(customer, suggested.toPlainString())).isEqualTo("AT_OR_ABOVE_SUGGESTED");
        assertThat(verdict(customer, floor.toPlainString())).isEqualTo("DISCRETION");
        assertThat(verdict(customer, floor.subtract(BigDecimal.TEN).toPlainString())).isEqualTo("BELOW_FLOOR");
        String belowCost = as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(customer.id(), customer.sku(), 3,
                "5000")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(belowCost).at("/data/tiers/0/verdict").asText()).as("below cost reads BELOW_FLOOR")
                .isEqualTo("BELOW_FLOOR");
        assertThat(mapper.readTree(belowCost).at("/data/needsApproval").asBoolean()).isTrue();
        for (String body : List.of(raw, belowCost)) {
            assertThat(body).doesNotContain("unitCost", "BELOW_COST", "Percent", "margin", "reference");
        }

        // Several breaks of one line, each read at its own cartons.
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("sku", customer.sku());
        line.put("cartons", 3);
        line.put("tiers", List.of(Map.of("cartons", 3, "cartonPrice", suggested),
                Map.of("cartons", 10, "cartonPrice", floor.subtract(BigDecimal.TEN))));
        JsonNode tiers = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                Map.of("customerId", customer.id(), "lines", List.of(line))).andExpect(status().isOk()));
        assertThat(tiers.at("/tiers/0/verdict").asText()).isEqualTo("AT_OR_ABOVE_SUGGESTED");
        assertThat(tiers.at("/tiers/1/cartons").asInt()).isEqualTo(10);
        assertThat(tiers.at("/tiers/1/verdict").asText()).isEqualTo("BELOW_FLOOR");
    }

    @Test
    @DisplayName("B2.3: no cost is NO_COST and not ready; a customer may not ask (403); an unknown customer is 404")
    void priceCheckRefusals() throws Exception {
        Customer customer = customer();

        JsonNode none = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                check(customer.id(), customer.sku(), 3, "9000")).andExpect(status().isOk()));
        assertThat(none.at("/ready").asBoolean()).isFalse();
        assertThat(none.at("/tiers/0/verdict").asText()).isEqualTo("NO_COST");
        assertThat(none.at("/tiers/0/floorCartonPrice").isNull()
                || none.at("/tiers/0/floorCartonPrice").isMissingNode()).isTrue();

        http.asCustomer(customer.user(), post(PRICE_CHECK).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(check(customer.id(), customer.sku(), 3, "9000"))))
                .andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(Identifiers.newId(), customer.sku(), 3, "9000"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(customer.id(), customer.sku(), 0, "9000"))
                .andExpect(status().isBadRequest());
    }

    private String verdict(Customer customer, String cartonPrice) throws Exception {
        return data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(customer.id(), customer.sku(), 3,
                cartonPrice)).andExpect(status().isOk())).at("/tiers/0/verdict").asText();
    }

    // ---- the default plate fees (section 3) ---------------------------------------------------------------------------

    @Test
    @DisplayName("Section 3: the Sales Manager adds, changes and removes defaults, each logged; Sales only read them")
    void plateFees() throws Exception {
        Customer customer = customer();
        long logged = count("ordering.plate_fee_default_change");

        Map<String, Object> forProduct = plateFee(customer.productId(), 2, "800000", "10", "two-colour plate");
        as(Role.SALES_STAFF, sales, post(PLATE_FEES), forProduct).andExpect(status().isForbidden());
        JsonNode created = data(as(Role.SALES_MANAGER, manager, post(PLATE_FEES), forProduct)
                .andExpect(status().isOk()));
        assertThat(created.at("/productId").asText()).isEqualTo(customer.productId().toString());
        assertThat(created.at("/productCode").asText()).isNotBlank();
        assertThat(created.at("/amount").decimalValue()).isEqualByComparingTo("800000");
        assertThat(created.at("/taxRatePercent").decimalValue()).isEqualByComparingTo("10");
        UUID id = UUID.fromString(created.at("/id").asText());
        long version = created.at("/version").asLong();

        as(Role.SALES_MANAGER, manager, post(PLATE_FEES), plateFee(customer.productId(), 2, "1", null, null))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PLATE_FEE_DEFAULT_DUPLICATE"));
        as(Role.SALES_MANAGER, manager, post(PLATE_FEES), plateFee(Identifiers.newId(), 1, "1", null, null))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("PRODUCT_NOT_FOUND"));
        as(Role.SALES_MANAGER, manager, post(PLATE_FEES), plateFee(customer.productId(), 13, "1", null, null))
                .andExpect(status().isBadRequest());

        // The lookup: this SKU in 2 colours takes the product's row and its own rate.
        JsonNode found = data(as(Role.SALES_STAFF, sales, get(PLATE_FEES + "/lookup").param("sku", customer.sku())
                .param("colours", "2"), null).andExpect(status().isOk()));
        assertThat(found.at("/defaultId").asText()).isEqualTo(id.toString());
        assertThat(found.at("/amount").decimalValue()).isEqualByComparingTo("800000");
        assertThat(found.at("/taxRateFromDefault").asBoolean()).isTrue();
        // In 3 colours no row of this product applies; the rate is then the STANDARD rate of the day.
        JsonNode other = data(as(Role.SALES_STAFF, sales, get(PLATE_FEES + "/lookup").param("sku", customer.sku())
                .param("colours", "3"), null).andExpect(status().isOk()));
        assertThat(other.at("/defaultId").asText()).isNotEqualTo(id.toString());
        assertThat(other.at("/taxRateFromDefault").asBoolean()).isFalse();
        assertThat(other.at("/taxRatePercent").isNumber()).isTrue();

        // A change, then a stale one, then the removal.
        JsonNode changed = data(as(Role.SALES_MANAGER, manager, put(PLATE_FEES + "/" + id),
                plateFeeUpdate(version, "750000", null, "cheaper plates")).andExpect(status().isOk()));
        assertThat(changed.at("/amount").decimalValue()).isEqualByComparingTo("750000");
        assertThat(changed.at("/taxRatePercent").isNull() || changed.at("/taxRatePercent").isMissingNode()).isTrue();
        as(Role.SALES_MANAGER, manager, put(PLATE_FEES + "/" + id), plateFeeUpdate(version, "700000", null, null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        as(Role.SALES_MANAGER, manager, delete(PLATE_FEES + "/" + id)
                .param("version", String.valueOf(changed.at("/version").asLong())).param("note", "not used"), null)
                .andExpect(status().isOk());
        as(Role.SALES_MANAGER, manager, delete(PLATE_FEES + "/" + id).param("version", "0"), null)
                .andExpect(status().isNotFound());

        assertThat(count("ordering.plate_fee_default_change")).isEqualTo(logged + 3);
        JsonNode log = data(as(Role.SALES_STAFF, sales, get(PLATE_FEES + "/changes").param("size", "3"), null)
                .andExpect(status().isOk()));
        assertThat(log.at("/items/0/action").asText()).isEqualTo("DELETE");
        assertThat(log.at("/items/0/amountBefore").decimalValue()).isEqualByComparingTo("750000");
        assertThat(log.at("/items/1/action").asText()).isEqualTo("UPDATE");
        assertThat(log.at("/items/1/amountBefore").decimalValue()).isEqualByComparingTo("800000");
        assertThat(log.at("/items/1/taxRateBefore").decimalValue()).isEqualByComparingTo("10");
        assertThat(log.at("/items/1/note").asText()).isEqualTo("cheaper plates");
        assertThat(log.at("/items/2/action").asText()).isEqualTo("CREATE");
        assertThat(log.at("/items/2/changedByName").asText()).isNotBlank();
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private record Customer(UUID id, UUID user, String sku, String variant, UUID productId) {
    }

    private Customer customer() {
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Gia San', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "floor-" + customerId + "@example.com"));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON);
        String variant = jdbc.queryForObject("""
                SELECT s.sku FROM product.customer_skus c JOIN product.variants s ON s.id = c.variant_id
                 WHERE c.sku = ?""", String.class, issued.sku());
        return new Customer(customerId, portalUser, issued.sku(), variant, issued.productId());
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static Map<String, Object> check(UUID customerId, String sku, int cartons, String cartonPrice) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("sku", sku);
        line.put("cartons", cartons);
        line.put("cartonPrice", cartonPrice == null ? null : new BigDecimal(cartonPrice));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("customerId", customerId);
        body.put("lines", List.of(line));
        return body;
    }

    private static Map<String, Object> plateFee(UUID productId, Integer colours, String amount, String rate,
                                                String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("productId", productId);
        body.put("colourCount", colours);
        body.put("amount", new BigDecimal(amount));
        body.put("taxRatePercent", rate == null ? null : new BigDecimal(rate));
        body.put("note", note);
        return body;
    }

    private static Map<String, Object> plateFeeUpdate(long version, String amount, String rate, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("amount", new BigDecimal(amount));
        body.put("taxRatePercent", rate == null ? null : new BigDecimal(rate));
        body.put("note", note);
        return body;
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request, Object body)
            throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        return http.asRole(role, user, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString()).at("/data");
    }
}
