package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PricingRequests;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The cost sheets over HTTP with security on (ADR-0021; B2.1; quote rework §4.4): every reader sees each break's band
 * worked out from the policy in force, Sales Staff read none of it, a pricing request's sheets are listed by its id, and
 * the list costs the same number of statements whatever the page size. Sheets are entered on a pricing request
 * ({@code PricingCostService}), no longer here.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000", ThreadStatements.PROPERTY})
class CostSheetIntegrationTest {

    private static final String SHEETS = "/api/v1/cost-sheets";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PricingRequestRepository requests;
    @Autowired SkuCostSheetJpaRepository sheetRows;

    private SecuredMvc http;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID customer;
    private String sku;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        accountant = staff.staff("ACCOUNTANT");
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        today = LocalDate.now(BusinessCalendar.ZONE);
    }

    @Test
    @DisplayName("Sales Staff read no cost; the Sales Manager reads; nobody enters a sheet here any more (D17)")
    void whoMay() throws Exception {
        UUID sheet = CostSheetRows.requestSheet(jdbc, tx, entityManager, sku);
        for (MockHttpServletRequestBuilder read : List.of(get(SHEETS), get(SHEETS + "/" + sheet),
                get("/api/v1/customer-skus/" + sku + "/cost-sheets"))) {
            as(Role.SALES_STAFF, sales, read, null).andExpect(status().isForbidden());
        }
        as(Role.SALES_STAFF, sales, post(SHEETS), Map.of("sku", sku)).andExpect(status().isMethodNotAllowed());
        as(Role.SALES_MANAGER, manager, get(SHEETS + "/" + sheet), null).andExpect(status().isOk());
    }

    @Test
    @DisplayName("The list's filters: customer, state, ending soon, own band, print product type, layer")
    void filters() throws Exception {
        CostSheetRows.sheet(jdbc, tx, sku, accountant, today.minusDays(30), today.minusDays(1),
                new long[][] {{1, 500}});
        String other = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        CostSheetRows.sheet(jdbc, tx, other, accountant, today, today.plusDays(3), new long[][] {{1, 700}});

        assertThat(skus(Map.of("customerId", customer.toString()))).containsExactlyInAnyOrder(sku, other);
        assertThat(skus(Map.of("customerId", customer.toString(), "state", "EXPIRED"))).containsExactly(sku);
        assertThat(skus(Map.of("customerId", customer.toString(), "state", "VALID"))).containsExactly(other);
        assertThat(skus(Map.of("customerId", customer.toString(), "expiringWithinDays", "3"))).containsExactly(other);
        assertThat(skus(Map.of("customerId", customer.toString(), "expiringWithinDays", "2"))).isEmpty();
        assertThat(skus(Map.of("customerId", customer.toString(), "hasOwnBand", "true"))).isEmpty();
        assertThat(skus(Map.of("sku", other.substring(2), "customerId", customer.toString()))).containsExactly(other);

        // The demo SKUs are paper cups (CUP_PAPER_WHITE), which the demo gives a pair of its own. Their SKU-level
        // sheets are closed (V20270421002000, ADR-0022) and the list shows sheets in force: one is costed in a request.
        UUID demoCustomer = jdbc.queryForObject("SELECT customer_id FROM product.customer_skus WHERE sku = "
                + "'LY-GIAY-DEMO-12OZ-DO'", UUID.class);
        new PricingRequests(requests, sheetRows, tx, jdbc, entityManager).costedForSkus(demoCustomer,
                "LY-GIAY-DEMO-12OZ-DO");
        UUID paperCup = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = "
                + "'CUP_PAPER_WHITE'", UUID.class);
        List<String> paper = skus(Map.of("printProductTypeId", paperCup.toString(), "size", "200"));
        assertThat(paper).contains("LY-GIAY-DEMO-12OZ-DO").doesNotContain(sku, other);
        assertThat(skus(Map.of("layer", "PRODUCT_TYPE", "sku", "LY-GIAY-DEMO-12OZ-DO")))
                .containsExactly("LY-GIAY-DEMO-12OZ-DO");
        assertThat(skus(Map.of("layer", "DEFAULT", "sku", "LY-GIAY-DEMO-12OZ-DO"))).isEmpty();
        JsonNode demo = data(as(Role.ACCOUNTANT, accountant, get(SHEETS).param("sku", "LY-GIAY-DEMO-12OZ-DO"), null)
                .andExpect(status().isOk())).at("/items/0");
        assertThat(demo.at("/productType/code").asText()).isEqualTo("CUP_PAPER_WHITE");
        assertThat(demo.at("/breaks/0/band/layer").asText()).isEqualTo("PRODUCT_TYPE");
        assertThat(demo.at("/breaks/0/band/minMarkupPercent").decimalValue()).isEqualByComparingTo("15");
    }

    @Test
    @DisplayName("A page of 25 costs the statements a page of 5 does: nothing is read one row at a time")
    void flatQueryCount() throws Exception {
        for (int i = 0; i < 26; i++) {
            String each = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
            CostSheetRows.sheet(jdbc, tx, each, accountant, today, today.plusDays(30),
                    new long[][] {{1, 1000 + i}});
        }
        UUID someSheet = jdbc.queryForObject("SELECT id FROM ordering.sku_cost_sheet WHERE customer_id = ? LIMIT 1",
                UUID.class, customer);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent,
                    reason, set_by, set_at, version, created_at)
                VALUES (gen_random_uuid(), ?, 20, 50, 'test band', ?, NOW(), 0, NOW())""", someSheet, manager));

        long five = statements(5);
        long twentyFive = statements(25);
        assertThat(twentyFive).as("page of 25 vs page of 5").isEqualTo(five);
        long typed = statements(Map.of("customerId", customer.toString(), "layer", "SKU", "size", "25"));
        assertThat(typed).as("a filter by layer adds a fixed number, still not per row")
                .isEqualTo(statements(Map.of("customerId", customer.toString(), "layer", "SKU", "size", "5")));
    }

    @Test
    @DisplayName("§4.4: a request's sheets are listed by its id and name it; a closed SKU-level sheet does not")
    void byPricingRequest() throws Exception {
        String asked = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        PricingRequest costed = new PricingRequests(requests, sheetRows, tx, jdbc, entityManager)
                .costedForSkus(customer, asked);
        JsonNode items = data(as(Role.ACCOUNTANT, accountant,
                get(SHEETS).param("pricingRequestId", costed.id().toString()), null).andExpect(status().isOk()))
                .at("/items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).at("/sku").asText()).isEqualTo(asked);
        assertThat(items.get(0).at("/pricingRequestId").asText()).isEqualTo(costed.id().toString());
        assertThat(items.get(0).at("/pricingRequestNumber").asText()).isEqualTo(costed.requestNumber());
        // The SKU-level sheets of before are closed, kept for the quotes sent on them: the demo's are read by id.
        UUID closed = jdbc.queryForObject("SELECT id FROM ordering.sku_cost_sheet WHERE pricing_request_id IS NULL "
                + "LIMIT 1", UUID.class);
        JsonNode legacy = data(as(Role.ACCOUNTANT, accountant, get(SHEETS + "/" + closed), null)
                .andExpect(status().isOk()));
        assertThat(legacy.has("pricingRequestId")).as("a SKU-level sheet names no request").isFalse();
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private long statements(int size) throws Exception {
        return statements(Map.of("customerId", customer.toString(), "size", String.valueOf(size)));
    }

    private long statements(Map<String, String> params) throws Exception {
        list(params);
        ThreadStatements.reset();
        list(params);
        return ThreadStatements.count();
    }

    private JsonNode list(Map<String, String> params) throws Exception {
        MockHttpServletRequestBuilder request = get(SHEETS);
        params.forEach(request::param);
        return data(as(Role.ACCOUNTANT, accountant, request, null).andExpect(status().isOk()));
    }

    private List<String> skus(Map<String, String> params) throws Exception {
        List<String> skus = new ArrayList<>();
        list(params).at("/items").forEach(item -> skus.add(item.at("/sku").asText()));
        return skus;
    }

    private UUID staffOf(String role) {
        return new StaffFixtures(jdbc, tx, entityManager).staff(role);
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
