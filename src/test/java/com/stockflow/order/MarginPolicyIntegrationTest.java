package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.MarginLayer;
import com.stockflow.order.internal.domain.MarginPolicy;
import com.stockflow.order.internal.service.MarginPolicyReader;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The margin policy over HTTP with security on (ADR-0021; B2.1b; THIET-KE k.1b): the three layers, the most specific
 * winning, each change logged; a SKU band tied to its sheet and kept onto the next; the impact preview, which writes
 * nothing; and the policy reader's fixed number of statements. The policy row and the type pairs are shared by the
 * whole database, so every test puts them back.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000", ThreadStatements.PROPERTY})
class MarginPolicyIntegrationTest {

    private static final String MARGINS = "/api/v1/pricing-settings/margins";
    @Autowired
    com.stockflow.support.DrawnQuotes drawnQuotes;


    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired MarginPolicyReader reader;
    @Autowired Quotes quotes;

    private SecuredMvc http;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID customer;
    private String sku;
    private UUID bagType;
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
        bagType = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = 'BAG_KRAFT_WHITE'",
                UUID.class);
        today = LocalDate.now(BusinessCalendar.ZONE);
    }

    @AfterEach
    void policyBack() {
        // In a transaction: the pool does not auto-commit (CLAUDE.md §5), so a bare update would be rolled back.
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    UPDATE ordering.pricing_policy SET min_markup_percent = 10, target_markup_percent = 30,
                        suggested_price_step = 1, cost_validity_days = 30, cost_expiry_notice_days = 7,
                        cost_digest_time = TIME '08:00', cost_request_due_hours = 8, price_review_due_hours = 8,
                        updated_by = NULL WHERE id = 1""");
            jdbc.update("DELETE FROM ordering.margin_policy_product_type WHERE print_product_type_id = ?", bagType);
        });
    }

    @Test
    @DisplayName("The screen: the company's pair and settings, every print product type with its pair or none")
    void view() throws Exception {
        JsonNode view = data(as(Role.ACCOUNTANT, accountant, get(MARGINS), null).andExpect(status().isOk()));
        assertThat(view.at("/defaults/minMarkupPercent").decimalValue()).isEqualByComparingTo("10");
        assertThat(view.at("/defaults/targetMarkupPercent").decimalValue()).isEqualByComparingTo("30");
        assertThat(view.at("/defaults/suggestedPriceStep").asInt()).isEqualTo(1);
        Map<String, JsonNode> types = new LinkedHashMap<>();
        view.at("/productTypes").forEach(t -> types.put(t.at("/code").asText(), t));
        assertThat(types).containsKeys("CUP_PAPER_WHITE", "BAG_KRAFT_WHITE");
        assertThat(types.get("CUP_PAPER_WHITE").at("/pair/minMarkupPercent").decimalValue())
                .isEqualByComparingTo("15");
        assertThat(types.get("BAG_KRAFT_WHITE").hasNonNull("pair")).isFalse();
        as(Role.SALES_STAFF, sales, get(MARGINS), null).andExpect(status().isForbidden());
        as(Role.ACCOUNTANT, accountant, put(MARGINS + "/product-types/" + bagType), pair(null, "5", "10", null))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Layer (a): a save logs one row per field moved; a stale version is 409; a bad step is 400")
    void companyLayer() throws Exception {
        long version = policyVersion();
        long logged = count("SELECT count(*) FROM ordering.margin_policy_change WHERE layer = 'DEFAULT'");
        Map<String, Object> body = defaults(version, "12", "35", 100);

        JsonNode saved = data(as(Role.SALES_MANAGER, manager, put(MARGINS + "/default"), body)
                .andExpect(status().isOk()));
        assertThat(saved.at("/defaults/minMarkupPercent").decimalValue()).isEqualByComparingTo("12");
        assertThat(saved.at("/defaults/version").asLong()).isEqualTo(version + 1);
        assertThat(jdbc.queryForList("SELECT field || ':' || coalesce(value_before, -1) || '>' "
                + "|| coalesce(value_after, -1) FROM ordering.margin_policy_change WHERE layer = 'DEFAULT' "
                + "AND changed_by = ?", String.class, manager))
                .as("the digest hour read back as saved, not moved by a time zone")
                .containsExactlyInAnyOrder("MARKUP:-1>-1", "SUGGESTED_PRICE_STEP:1>100");
        assertThat(count("SELECT count(*) FROM ordering.margin_policy_change WHERE layer = 'DEFAULT'"))
                .as("MARKUP and SUGGESTED_PRICE_STEP").isEqualTo(logged + 2);
        as(Role.SALES_MANAGER, manager, put(MARGINS + "/default"), defaults(version + 1, "12.00", "35", 100))
                .andExpect(status().isOk());
        assertThat(count("SELECT count(*) FROM ordering.margin_policy_change WHERE layer = 'DEFAULT'"))
                .as("nothing moved, nothing logged").isEqualTo(logged + 2);
        as(Role.SALES_MANAGER, manager, put(MARGINS + "/default"), defaults(version, "13", "35", 100))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        as(Role.SALES_MANAGER, manager, put(MARGINS + "/default"), defaults(version + 1, "13", "35", 20))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("MARGIN_POLICY_INVALID"));
        as(Role.SALES_MANAGER, manager, put(MARGINS + "/default"), defaults(version + 1, "40", "35", 1))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("MARGIN_POLICY_INVALID"));

        JsonNode history = data(as(Role.ACCOUNTANT, accountant, get(MARGINS + "/changes").param("layer", "DEFAULT")
                .param("size", "2"), null).andExpect(status().isOk()));
        List<String> fields = new ArrayList<>();
        history.at("/items").forEach(c -> fields.add(c.at("/field").asText()));
        assertThat(fields).containsExactlyInAnyOrder("MARKUP", "SUGGESTED_PRICE_STEP");
        assertThat(history.at("/items/0/changedByName").asText()).isNotBlank();
    }

    @Test
    @DisplayName("Layer (b): a type's first pair, a change, a removal - each logged; versions guard them")
    void productTypeLayer() throws Exception {
        String path = MARGINS + "/product-types/" + bagType;
        JsonNode first = data(as(Role.SALES_MANAGER, manager, put(path), pair(null, "8", "20", "bags"))
                .andExpect(status().isOk()));
        long version = first.at("/pair/version").asLong();
        as(Role.SALES_MANAGER, manager, put(path), pair(null, "9", "20", null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        JsonNode changed = data(as(Role.SALES_MANAGER, manager, put(path), pair(version, "9", "21", null))
                .andExpect(status().isOk()));
        assertThat(changed.at("/pair/minMarkupPercent").decimalValue()).isEqualByComparingTo("9");
        as(Role.SALES_MANAGER, manager, put(MARGINS + "/product-types/" + UUID.randomUUID()),
                pair(null, "1", "2", null)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRINT_PRODUCT_TYPE_NOT_FOUND"));
        as(Role.SALES_MANAGER, manager, delete(path).param("version", String.valueOf(version)), null)
                .andExpect(status().isConflict());
        as(Role.SALES_MANAGER, manager, delete(path).param("version", String.valueOf(changed.at("/pair/version")
                .asLong())).param("note", "back to default"), null).andExpect(status().isNoContent());
        assertThat(count("SELECT count(*) FROM ordering.margin_policy_change WHERE layer = 'PRODUCT_TYPE' AND "
                + "print_product_type_id = '" + bagType + "' AND changed_at > now() - interval '1 minute'"))
                .isEqualTo(3);
    }

    @Test
    @DisplayName("Sales Staff are refused every margin endpoint (SOAT-CODE-1 F5): they never see a margin, a cost or "
            + "what sits below it, and change nothing")
    void salesStaffRefusedEverywhere() throws Exception {
        UUID sheet = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(30),
                new long[][] {{1, 1000}});
        long version = policyVersion();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("layer", "DEFAULT");
        impact.put("minMarkupPercent", "5");
        impact.put("targetMarkupPercent", "20");
        String override = "/api/v1/cost-sheets/" + sheet + "/margin-override";
        Map<MockHttpServletRequestBuilder, Object> calls = new LinkedHashMap<>();
        calls.put(get(MARGINS), null);
        calls.put(get(MARGINS + "/changes"), null);
        calls.put(post(MARGINS + "/impact"), impact);
        calls.put(put(MARGINS + "/default"), defaults(version, "5", "20", 1));
        calls.put(put(MARGINS + "/product-types/" + bagType), pair(null, "5", "10", null));
        calls.put(delete(MARGINS + "/product-types/" + bagType).param("version", "0"), null);
        calls.put(put(override), override(null, "20", "50", List.of(), "big customer", null));
        calls.put(delete(override).param("version", "0").param("note", "not needed"), null);
        for (Map.Entry<MockHttpServletRequestBuilder, Object> call : calls.entrySet()) {
            as(Role.SALES_STAFF, sales, call.getKey(), call.getValue()).andExpect(status().isForbidden());
        }
        assertThat(policyVersion()).isEqualTo(version);
        assertThat(count("SELECT count(*) FROM ordering.margin_policy_product_type WHERE print_product_type_id = '"
                + bagType + "'")).isZero();
        assertThat(count("SELECT count(*) FROM ordering.sku_margin_override WHERE cost_sheet_id = '" + sheet + "'"))
                .isZero();
    }

    @Test
    @DisplayName("Layer (c): a band on the sheet in force wins, per break; the next sheet keeps it on request")
    void skuBand() throws Exception {
        // A request's sheet has one break, at 1 carton (D3): the break's own pair is on that one.
        UUID sheet = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(30),
                new long[][] {{1, 1000}});
        String path = "/api/v1/cost-sheets/" + sheet + "/margin-override";

        as(Role.SALES_MANAGER, manager, put(path), override(null, "20", "50", List.of(), " ", null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("MARGIN_OVERRIDE_REASON_REQUIRED"));
        as(Role.SALES_MANAGER, manager, put(path), override(null, "20", "50",
                List.of(breakPair(10, "1", "2")), "big customer", null)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("MARGIN_POLICY_INVALID"));
        JsonNode banded = data(as(Role.SALES_MANAGER, manager, put(path), override(null, "20", "50",
                List.of(breakPair(1, "5", "15")), "big customer", null)).andExpect(status().isOk()));
        assertThat(banded.at("/breaks/0/band/layer").asText()).isEqualTo("SKU");
        assertThat(banded.at("/breaks/0/band/floorUnitPrice").decimalValue()).as("the break's own pair")
                .isEqualByComparingTo("1050");
        assertThat(banded.at("/breaks/0/band/suggestedUnitPrice").decimalValue()).isEqualByComparingTo("1150");
        assertThat(banded.at("/override/reason").asText()).isEqualTo("big customer");
        assertThat(banded.at("/override/setByName").asText()).isNotBlank();
        UUID band = UUID.fromString(banded.at("/override/id").asText());
        long bandVersion = banded.at("/override/version").asLong();
        assertThat(count("SELECT count(*) FROM ordering.margin_policy_change WHERE cost_sheet_id = '" + sheet + "'"))
                .as("the band's pair and the break's").isEqualTo(2);

        JsonNode changed = data(as(Role.SALES_MANAGER, manager, put(path), override(bandVersion, "20", "50",
                List.of(), "big customer", null)).andExpect(status().isOk()));
        assertThat(changed.at("/breaks/0/band/floorUnitPrice").decimalValue()).as("the break follows the band")
                .isEqualByComparingTo("1200");
        assertThat(changed.at("/breaks/0/band/suggestedUnitPrice").decimalValue()).isEqualByComparingTo("1500");
        assertThat(count("SELECT count(*) FROM ordering.margin_policy_change WHERE cost_sheet_id = '" + sheet + "'"))
                .isEqualTo(3);
        JsonNode detail = data(as(Role.ACCOUNTANT, accountant, get("/api/v1/cost-sheets/" + sheet), null)
                .andExpect(status().isOk()));
        assertThat(detail.at("/history").findValuesAsText("kind")).contains("BAND", "COST");

        // Within a request a sheet is superseded only by its extension (owner 20/12: no re-costing).
        UUID newer = CostSheetRows.extend(jdbc, tx, CostSheetRows.requestOf(jdbc, sheet), sku, accountant, today,
                today.plusDays(400));
        as(Role.SALES_MANAGER, manager, put(path), override(changed.at("/override/version").asLong(), "1", "2",
                List.of(), "late", null)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_SUPERSEDED"));
        JsonNode fresh = data(as(Role.ACCOUNTANT, accountant, get("/api/v1/cost-sheets/" + newer), null)
                .andExpect(status().isOk()));
        assertThat(fresh.hasNonNull("override")).as("a band never carries over by itself").isFalse();
        String newerPath = "/api/v1/cost-sheets/" + newer + "/margin-override";
        JsonNode kept = data(as(Role.SALES_MANAGER, manager, put(newerPath), override(null, null, null, null,
                "Giữ khung bảng trước", band)).andExpect(status().isOk()));
        assertThat(kept.at("/override/keptFromOverrideId").asText()).isEqualTo(band.toString());
        assertThat(kept.at("/breaks/0/band/floorUnitPrice").decimalValue()).isEqualByComparingTo("1200");

        as(Role.SALES_MANAGER, manager, delete(newerPath).param("version",
                kept.at("/override/version").asText()), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("MARGIN_OVERRIDE_REASON_REQUIRED"));
        JsonNode removed = data(as(Role.SALES_MANAGER, manager, delete(newerPath).param("version",
                kept.at("/override/version").asText()).param("note", "back to the policy"), null)
                .andExpect(status().isOk()));
        assertThat(removed.hasNonNull("override")).isFalse();
        assertThat(removed.at("/breaks/0/band/layer").asText()).isNotEqualTo("SKU");
    }

    @Test
    @DisplayName("The impact preview measures the drafts against the change and writes nothing")
    void impact() throws Exception {
        CurrentUser salesUser = new CurrentUser(sales, "sales", Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        // 1,250 per unit on a cost of 1,000: within the band of the company's 10 % / 30 % and of the demo's paper cup
        // pair 15 % / 40 %, whichever the SKU follows; below the floor of a SKU band of 30 % / 40 %.
        // The SKU band is set on the draft's own request sheet (ADR-0022: a quote prices from its request's sheets).
        Quotes.QuoteView draft = drawnQuotes.create(salesUser, customer, new Quotes.Draft(
                Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 5,
                        List.of(new Quotes.Tier(1, new BigDecimal("1250")))))), Map.of(sku, 1_000L));
        UUID sheet = jdbc.queryForObject("SELECT id FROM ordering.sku_cost_sheet WHERE pricing_request_id = ? "
                + "AND status = 'ACTIVE'", UUID.class, draft.pricingRequest().id());
        long policyRows = count("SELECT count(*) FROM ordering.margin_policy_change");
        long version = policyVersion();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("layer", "SKU");
        body.put("key", sheet);
        body.put("minMarkupPercent", "30");
        body.put("targetMarkupPercent", "40");
        JsonNode impact = data(as(Role.SALES_MANAGER, manager, post(MARGINS + "/impact"), body)
                .andExpect(status().isOk()));
        assertThat(impact.at("/draftQuotes").asInt()).isPositive();
        assertThat(impact.at("/tiersNewlyBelowFloor").asInt()).isPositive();
        JsonNode ours = movedTier(impact, sku);
        assertThat(ours.at("/zoneBefore").asText()).isEqualTo("DISCRETION");
        assertThat(ours.at("/zoneAfter").asText()).isEqualTo("BELOW_FLOOR");
        assertThat(ours.at("/floorAfter").decimalValue()).isEqualByComparingTo("1300");

        assertThat(count("SELECT count(*) FROM ordering.margin_policy_change")).isEqualTo(policyRows);
        assertThat(policyVersion()).isEqualTo(version);
        body.put("layer", "NOPE");
        as(Role.SALES_MANAGER, manager, post(MARGINS + "/impact"), body).andExpect(status().isBadRequest());
        as(Role.ACCOUNTANT, accountant, post(MARGINS + "/impact"), body).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("The policy reader reads 20 SKUs in the statements it reads 2 in")
    void readerIsFlat() {
        List<String> skus = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String each = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
            CostSheetRows.requestSheet(jdbc, tx, entityManager, each, 1000 + i);
            skus.add(each);
        }
        long two = read(skus.subList(0, 2));
        long twenty = read(skus);
        assertThat(twenty).isEqualTo(two);
        MarginPolicy policy = tx.execute(s -> reader.bandsOf(skus, today).policy());
        assertThat(policy.resolve(null, 1, null).layer()).isEqualTo(MarginLayer.DEFAULT);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private long read(List<String> skus) {
        tx.execute(s -> reader.bandsOf(skus, today));
        ThreadStatements.reset();
        tx.execute(s -> reader.bandsOf(skus, today));
        return ThreadStatements.count();
    }

    private long policyVersion() {
        return jdbc.queryForObject("SELECT version FROM ordering.pricing_policy WHERE id = 1", Long.class);
    }

    private long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    private static Map<String, Object> defaults(long version, String min, String target, int step) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("minMarkupPercent", min);
        body.put("targetMarkupPercent", target);
        body.put("suggestedPriceStep", step);
        // The seed's settings (V20270420000100): only the pair and the step move.
        body.put("costValidityDays", 30);
        body.put("costExpiryNoticeDays", 7);
        body.put("costDigestTime", "08:00");
        body.put("costRequestDueHours", 8);
        body.put("priceReviewDueHours", 8);
        return body;
    }

    private static Map<String, Object> pair(Long version, String min, String target, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("minMarkupPercent", min);
        body.put("targetMarkupPercent", target);
        body.put("note", note);
        return body;
    }

    private static Map<String, Object> breakPair(int minCartons, String min, String target) {
        return Map.of("minCartons", minCartons, "min", min, "target", target);
    }

    private static Map<String, Object> override(Long version, String min, String target,
                                                List<Map<String, Object>> breaks, String reason, UUID kept) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("minMarkupPercent", min);
        body.put("targetMarkupPercent", target);
        body.put("breaks", breaks);
        body.put("reason", reason);
        body.put("keptFromOverrideId", kept);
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

    /** The tier of {@code sku} among the quotes an impact preview says the change moves (the last one listed). */
    private static JsonNode movedTier(JsonNode impact, String sku) {
        JsonNode found = null;
        for (JsonNode quote : impact.at("/quotes")) {
            for (JsonNode tier : quote.at("/tiers")) {
                if (tier.at("/sku").asText().equals(sku)) {
                    found = tier;
                }
            }
        }
        if (found == null) {
            throw new AssertionError("no tier of " + sku + " among the quotes the change moves");
        }
        return found;
    }
}
