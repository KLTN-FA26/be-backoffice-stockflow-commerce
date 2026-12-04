package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.catalog.internal.service.CustomerPriceService;
import com.stockflow.catalog.internal.service.StandardPriceService;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.PriceApprovalThreshold;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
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
 * The pricing settings over HTTP with security on (pricing plan 2026-12-03 sections 1 and 3, Q6): the price-approval
 * threshold the Sales Manager changes on screen, logged, and read by the quote's price check; the reference and floor
 * price check of lines being typed; the default plate fees and their log. The threshold row is shared by the whole
 * database, so every test puts it back.
 */
@SecuredIntegrationTest
class PricingSettingIntegrationTest {

    private static final String THRESHOLD = "/api/v1/pricing-settings/price-approval";
    private static final String PLATE_FEES = "/api/v1/pricing-settings/plate-fees";
    private static final String PRICE_CHECK = "/api/v1/quotes/price-check";
    private static final int PER_CARTON = 10;

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PriceApprovalThreshold threshold;
    @Autowired StandardPriceService standardPrices;
    @Autowired CustomerPriceService customerPrices;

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

    @AfterEach
    void thresholdBack() {
        // In a transaction: the pool does not auto-commit (CLAUDE.md §5), so a bare update would be rolled back.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.price_approval_setting SET threshold_percent = 10,"
                + " updated_by = NULL WHERE id = 1"));
    }

    // ---- the threshold (Q6) -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Q6: Sales read the threshold and its log but may not change it; a warehouse role reads nothing")
    void salesReadTheThreshold() throws Exception {
        long version = thresholdVersion();
        as(Role.SALES_STAFF, sales, get(THRESHOLD), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.thresholdPercent").value(10.0))
                .andExpect(jsonPath("$.data.version").value(version));
        as(Role.SALES_STAFF, sales, get(THRESHOLD + "/changes"), null).andExpect(status().isOk());
        as(Role.SALES_STAFF, sales, put(THRESHOLD), threshold(version, "12", null)).andExpect(status().isForbidden());
        as(Role.WAREHOUSE_STAFF, staff.staff("WAREHOUSE_STAFF"), get(THRESHOLD), null)
                .andExpect(status().isForbidden());
        assertThat(thresholdVersion()).isEqualTo(version);
    }

    @Test
    @DisplayName("Q6: the Sales Manager changes it; one log row - who, when, from, to, why; the price check reads it")
    void managerChangesTheThreshold() throws Exception {
        long version = thresholdVersion();
        long logged = count("ordering.price_approval_setting_change");

        JsonNode saved = data(as(Role.SALES_MANAGER, manager, put(THRESHOLD),
                threshold(version, "12.5", "Margins are thinner this quarter")).andExpect(status().isOk()));
        assertThat(saved.at("/thresholdPercent").decimalValue()).isEqualByComparingTo("12.5");
        assertThat(saved.at("/version").asLong()).isEqualTo(version + 1);
        assertThat(saved.at("/updatedByName").asText()).isNotBlank();
        assertThat(threshold.percent()).isEqualByComparingTo("12.5");

        assertThat(count("ordering.price_approval_setting_change")).isEqualTo(logged + 1);
        JsonNode newest = data(as(Role.SALES_STAFF, sales, get(THRESHOLD + "/changes").param("size", "1"), null)
                .andExpect(status().isOk())).at("/items/0");
        assertThat(newest.at("/changedById").asText()).isEqualTo(manager.toString());
        assertThat(newest.at("/changedByName").asText()).isNotBlank();
        assertThat(newest.at("/changedAt").asText()).isNotBlank();
        assertThat(newest.at("/thresholdBefore").decimalValue()).isEqualByComparingTo("10");
        assertThat(newest.at("/thresholdAfter").decimalValue()).isEqualByComparingTo("12.5");
        assertThat(newest.at("/note").asText()).isEqualTo("Margins are thinner this quarter");

        // The same value again: 200, nothing written.
        as(Role.SALES_MANAGER, manager, put(THRESHOLD), threshold(version + 1, "12.50", "again"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(version + 1));
        assertThat(count("ordering.price_approval_setting_change")).isEqualTo(logged + 1);
    }

    @Test
    @DisplayName("Q6: a stale version is 409 OPTIMISTIC_LOCK; 100, -1, 3 decimals or no version are 400")
    void thresholdRefusals() throws Exception {
        long version = thresholdVersion();
        as(Role.SALES_MANAGER, manager, put(THRESHOLD), threshold(version, "11", null)).andExpect(status().isOk());
        as(Role.SALES_MANAGER, manager, put(THRESHOLD), threshold(version, "13", null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        for (Map<String, Object> bad : List.of(threshold(version + 1, "100", null), threshold(version + 1, "-1", null),
                threshold(version + 1, "10.125", null), threshold(null, "12", null))) {
            as(Role.SALES_MANAGER, manager, put(THRESHOLD), bad).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        }
        assertThat(threshold.percent()).isEqualByComparingTo("11");
    }

    // ---- the reference and floor price check (section 1) -------------------------------------------------------------

    @Test
    @DisplayName("Section 1: reference, floor and verdict per line, per piece and per carton, at the threshold in force")
    void priceCheck() throws Exception {
        Customer customer = customer();
        standardPrice(customer.variant(), 1000);

        JsonNode within = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                check(customer.id(), customer.sku(), 3, "9000")).andExpect(status().isOk()));
        assertThat(within.at("/thresholdPercent").decimalValue()).isEqualByComparingTo("10");
        assertThat(within.at("/needsApproval").asBoolean()).isFalse();
        JsonNode line = within.at("/lines/0");
        assertThat(line.at("/referenceSource").asText()).isEqualTo("STANDARD_PRICE");
        assertThat(line.at("/unitsPerCarton").asInt()).isEqualTo(PER_CARTON);
        assertThat(line.at("/referenceUnitPrice").decimalValue()).isEqualByComparingTo("1000");
        assertThat(line.at("/referenceCartonPrice").decimalValue()).isEqualByComparingTo("10000");
        assertThat(line.at("/floorUnitPrice").decimalValue()).isEqualByComparingTo("900");
        assertThat(line.at("/floorCartonPrice").decimalValue()).isEqualByComparingTo("9000");
        assertThat(line.at("/verdict").asText()).isEqualTo("WITHIN");

        JsonNode below = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                check(customer.id(), customer.sku(), 3, "8990")).andExpect(status().isOk()));
        assertThat(below.at("/needsApproval").asBoolean()).isTrue();
        assertThat(below.at("/lines/0/verdict").asText()).isEqualTo("BELOW_FLOOR");
        assertThat(below.at("/lines/0/discountPercent").decimalValue()).isEqualByComparingTo("10.10");

        // The Sales Manager raises the threshold: the same price is within the new floor.
        as(Role.SALES_MANAGER, manager, put(THRESHOLD), threshold(thresholdVersion(), "15", null))
                .andExpect(status().isOk());
        JsonNode wider = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                check(customer.id(), customer.sku(), 3, "8990")).andExpect(status().isOk()));
        assertThat(wider.at("/lines/0/floorCartonPrice").decimalValue()).isEqualByComparingTo("8500");
        assertThat(wider.at("/lines/0/verdict").asText()).isEqualTo("WITHIN");

        // The customer's own price comes first.
        customerPrices.create(customer.id(), customer.sku(),
                List.of(new CustomerPriceService.TierInput(1, BigDecimal.valueOf(2000))), null);
        JsonNode own = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                check(customer.id(), customer.sku(), 3, null)).andExpect(status().isOk()));
        assertThat(own.at("/lines/0/referenceSource").asText()).isEqualTo("CUSTOMER_PRICE");
        assertThat(own.at("/lines/0/referenceCartonPrice").decimalValue()).isEqualByComparingTo("20000");
        assertThat(own.at("/lines/0/verdict").asText()).isEqualTo("NOT_PRICED");
    }

    @Test
    @DisplayName("Section 1: no reference needs approval; a customer may not ask (403); an unknown customer is 404")
    void priceCheckRefusals() throws Exception {
        Customer customer = customer();
        CustomerSkuRows.withoutStandardPrice(jdbc, tx, customer.sku());

        JsonNode none = data(as(Role.SALES_STAFF, sales, post(PRICE_CHECK),
                check(customer.id(), customer.sku(), 3, "9000")).andExpect(status().isOk()));
        assertThat(none.at("/needsApproval").asBoolean()).isTrue();
        assertThat(none.at("/lines/0/verdict").asText()).isEqualTo("NO_REFERENCE");
        assertThat(none.at("/lines/0/floorCartonPrice").isNull() || none.at("/lines/0/floorCartonPrice").isMissingNode()).isTrue();

        http.asCustomer(customer.user(), post(PRICE_CHECK).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(check(customer.id(), customer.sku(), 3, "9000"))))
                .andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(Identifiers.newId(), customer.sku(), 3, "9000"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        as(Role.SALES_STAFF, sales, post(PRICE_CHECK), check(customer.id(), customer.sku(), 0, "9000"))
                .andExpect(status().isBadRequest());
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

    private void standardPrice(String variant, int unitPrice) {
        long version = standardPrices.get(variant).version();
        standardPrices.replace(variant, List.of(new StandardPriceService.TierInput(1, BigDecimal.valueOf(unitPrice))),
                null, version);
    }

    private long thresholdVersion() {
        return jdbc.queryForObject("SELECT version FROM ordering.price_approval_setting WHERE id = 1", Long.class);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static Map<String, Object> threshold(Long version, String percent, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("thresholdPercent", new BigDecimal(percent));
        body.put("note", note);
        return body;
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
