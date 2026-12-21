package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.QuoteShippingEstimateService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Sales shipping estimate of a quote over HTTP (HOP-DONG-API-2 SE1-SE3), through the real filter chain, permission
 * aspect, catalogue, planner and database: Sales get the instant figures and the vehicles of the first active types and
 * read what was kept for a quote; the customer and the warehouse - who hold no {@code sales-quote-shipping-estimates}
 * code - are refused, an unknown quote is 404, and a quote of a customer another salesperson looks after is 409 on SE2
 * and SE3 (14 BR-25).
 */
@SecuredIntegrationTest
class QuoteShippingEstimateHttpTest {

    private static final String TOTALS = "/api/v1/quote-shipping-estimates/totals";
    private static final String VEHICLES = "/api/v1/quote-shipping-estimates/vehicles";
    private static final String BUDGET = "/api/v1/quote-shipping-estimates/budget";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired jakarta.persistence.EntityManagerFactory entityManagerFactory;
    @Autowired QuoteShippingEstimateService snapshots;
    @Autowired com.stockflow.customer.api.SalesOwnership ownership;
    @Autowired com.stockflow.customer.api.CustomerService customers;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    private SecuredMvc http;
    private UUID sales;
    private UUID customer;
    private String sku;
    private UUID quote;

    @BeforeEach
    void aSkuWithItsCarton() throws Exception {
        http = new SecuredMvc(mvc, decoder);
        sales = tx.execute(s -> ReferenceRows.user(entityManager));
        // A customer nobody looks after yet: every salesperson may act for it (14 BR-25).
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50);
        sku = issued.sku();
        // B2.3: a cost to price the quote from, below every price these tests type.
        com.stockflow.support.CostSheetRows.cover(jdbc, tx, entityManager, sku);
        // 50 x 40 x 30 cm, 6.5 kg: 0.06 m³ a carton.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, "
                + "height_cm = 30, weight_kg = 6.5 WHERE id = ?", issued.uomConversionId()));
        quote = UUID.fromString(data(as(Role.SALES_STAFF, sales, posted("/api/v1/quotes", json.writeValueAsString(
                Map.of("requestId", UUID.randomUUID(), "customerId", customer,
                        "projectId", com.stockflow.support.QuoteProjects.ofSku(jdbc, customer, sku), "validUntil", java.time.Instant.now().plus(java.time.Duration.ofDays(7)).toString(),
                        "lines", List.of(Map.of("sku", sku, "cartons", 6,
                                "tiers", List.of(Map.of("minQuantity", 2, "unitPrice", 3000)))))))))
                .path("id").asText());
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, user, request);
    }

    private static MockHttpServletRequestBuilder posted(String path, String body) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    @Test
    @DisplayName("guards: the customer and the warehouse manager are refused all three (403), Sales are answered "
            + "(200)")
    void onlySalesEstimate() throws Exception {
        String lines = "{\"lines\":[{\"sku\":\"%s\",\"cartons\":2}]}".formatted(sku);
        String vehicles = "{\"lines\":[{\"sku\":\"%s\",\"cartons\":2}]}".formatted(sku);
        String read = "/api/v1/quotes/" + quote + "/shipping-estimates";
        for (Role refused : List.of(Role.CUSTOMER, Role.WAREHOUSE_MANAGER)) {
            UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
            as(refused, user, posted(TOTALS, lines)).andExpect(status().isForbidden());
            as(refused, user, posted(VEHICLES, vehicles)).andExpect(status().isForbidden());
            as(refused, user, posted(BUDGET, ("{\"originWarehouseId\":\"%s\",\"deliveryProvinceCode\":\"79\","
                    + "\"plannedDeliveryBatches\":1,\"lines\":[{\"sku\":\"%s\",\"cartons\":2}]}")
                    .formatted(com.stockflow.support.DemoData.WAREHOUSE_HCM, sku))).andExpect(status().isForbidden());
            as(refused, user, get(read)).andExpect(status().isForbidden());
        }
        http.anonymous(posted(TOTALS, lines)).andExpect(status().isUnauthorized());

        as(Role.SALES_STAFF, sales, posted(TOTALS, lines)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cartons").value(2))
                .andExpect(jsonPath("$.data.volumeM3").value(0.12))
                .andExpect(jsonPath("$.data.weightKg").value(13.0))
                .andExpect(jsonPath("$.data.missing.length()").value(0));
        as(Role.SALES_STAFF, sales, get(read)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("SE1: a SKU nobody has is listed as UNKNOWN_SKU and left out of the figures")
    void unknownSku() throws Exception {
        as(Role.SALES_STAFF, sales, posted(TOTALS,
                "{\"lines\":[{\"sku\":\"%s\",\"cartons\":1},{\"sku\":\"NO-SUCH-SKU-%d\",\"cartons\":4}]}"
                        .formatted(sku, System.nanoTime())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cartons").value(1))
                .andExpect(jsonPath("$.data.missing[0].reason").value("UNKNOWN_SKU"))
                .andExpect(jsonPath("$.data.lines[1].estimable").value(false));
    }

    @Test
    @DisplayName("SE2 on a quote: the vehicles of the first active types, the whole quote and one even batch, stored "
            + "as its on-demand estimate; SE3 reads it back; an unknown quote is 404 on both")
    void vehiclesStoredAndReadBack() throws Exception {
        JsonNode vehicles = data(as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"quoteId\":\"%s\",\"plannedDeliveryBatches\":2,\"lines\":[{\"sku\":\"%s\",\"cartons\":6}]}"
                        .formatted(quote, sku))).andExpect(status().isOk()));

        assertThat(vehicles.path("estimateId").isTextual()).isTrue();
        assertThat(vehicles.path("plannedDeliveryBatches").asInt()).isEqualTo(2);
        assertThat(vehicles.path("whole").size()).isBetween(1, 4);
        assertThat(vehicles.path("perBatch").size()).isEqualTo(vehicles.path("whole").size());
        assertThat(vehicles.path("perBatchTotals").path("cartons").asInt()).isEqualTo(3);
        JsonNode first = vehicles.path("whole").get(0);
        assertThat(first.path("vehicles").asInt()).isPositive();
        assertThat(first.path("unplacedCartons").asInt()).isZero();
        assertThat(first.path("lastVehicleFillPercent").asInt()).isBetween(0, 100);
        assertThat(jdbc.queryForObject("SELECT kind FROM ordering.quote_shipping_estimate WHERE id = ?::uuid",
                String.class, vehicles.path("estimateId").asText())).isEqualTo("ON_DEMAND");

        JsonNode read = data(as(Role.SALES_STAFF, sales, get("/api/v1/quotes/" + quote + "/shipping-estimates"))
                .andExpect(status().isOk()));
        assertThat(read.path("latestOnDemand").path("estimateId").asText())
                .isEqualTo(vehicles.path("estimateId").asText());
        assertThat(read.path("latestOnDemand").path("whole")).isEqualTo(vehicles.path("whole"));
        assertThat(read.path("latestOnDemand").path("perBatchTotals")).isEqualTo(vehicles.path("perBatchTotals"));

        UUID unknown = UUID.randomUUID();
        as(Role.SALES_STAFF, sales, get("/api/v1/quotes/" + unknown + "/shipping-estimates"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
        as(Role.SALES_STAFF, sales, posted(VEHICLES, "{\"quoteId\":\"%s\",\"lines\":[{\"sku\":\"%s\",\"cartons\":1}]}"
                .formatted(unknown, sku))).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("SE2 refusals: nothing measurable 422, more than 3000 cartons in all 422, a line above 3000 cartons "
            + "400 - two lines of 1,500,000,000 included, whose int sum would wrap under the cap - and a batch count "
            + "outside 1..20 400")
    void vehiclesRefusals() throws Exception {
        as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"lines\":[{\"sku\":\"NO-SUCH-SKU-%d\",\"cartons\":1}]}".formatted(System.nanoTime())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_SHIPPING_ESTIMATE_NOTHING_ESTIMABLE"));
        as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"lines\":[{\"sku\":\"%s\",\"cartons\":1600},{\"sku\":\"%s\",\"cartons\":1401}]}"
                        .formatted(sku, sku)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS"));
        as(Role.SALES_STAFF, sales, posted(VEHICLES, "{\"lines\":[{\"sku\":\"%s\",\"cartons\":3001}]}".formatted(sku)))
                .andExpect(status().isBadRequest());
        as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"lines\":[{\"sku\":\"%s\",\"cartons\":1500000000},{\"sku\":\"%s\",\"cartons\":1500000000}]}"
                        .formatted(sku, sku)))
                .andExpect(status().isBadRequest());
        as(Role.SALES_STAFF, sales, posted(TOTALS,
                "{\"lines\":[{\"sku\":\"%s\",\"cartons\":1500000000},{\"sku\":\"%s\",\"cartons\":1500000000}]}"
                        .formatted(sku, sku)))
                .andExpect(status().isBadRequest());
        as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"plannedDeliveryBatches\":21,\"lines\":[{\"sku\":\"%s\",\"cartons\":1}]}".formatted(sku)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("SE3 reads a quote's estimates in a fixed number of statements, however many snapshots it holds and "
            + "whoever sent them (jpa-orm-review: count the queries)")
    void theEstimatesReadInAFixedNumberOfStatements() throws InterruptedException {
        var stats = entityManagerFactory.unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            sentSnapshot(sales, 2);
            com.stockflow.common.security.CurrentUser reader = new com.stockflow.common.security.CurrentUser(sales,
                    "sales", java.util.Set.of(Role.SALES_STAFF), java.util.Set.of(),
                    com.stockflow.common.security.DataScope.ALL, java.util.Set.of(), java.util.Set.of());
            long withOne = quietestRead(stats, reader);
            for (int i = 0; i < 4; i++) {
                UUID sender = tx.execute(s -> ReferenceRows.user(entityManager));
                sentSnapshot(sender, 3 + i);
            }
            assertThat(snapshots.estimates(reader, quote).sent().size()).isGreaterThanOrEqualTo(5);
            assertThat(quietestRead(stats, reader)).as("flat: no statement per snapshot or sender").isEqualTo(withOne);
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }

    @Autowired com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository estimateRows;

    /**
     * A snapshot kept at a send, as the table holds it: a DISTANCE row (the fee by distance, since 2026-12-05), its fee
     * and surcharges, named by whoever sent it; not priced (no departure point) under the demo policy in force.
     */
    private void sentSnapshot(UUID sender, int cartons) {
        UUID policy = jdbc.queryForObject("SELECT id FROM ordering.freight_distance_policy WHERE version_no = 1",
                UUID.class);
        tx.executeWithoutResult(s -> estimateRows.saveAndFlush(new com.stockflow.order.internal.entity
                .QuoteShippingEstimateJpaEntity(com.stockflow.common.id.Identifiers.newId(), quote, 1, "SENT",
                "a".repeat(64), 1, cartons, new java.math.BigDecimal("0.120"), new java.math.BigDecimal("13.0"),
                json.valueToTree(List.of()), null, null, sender, java.time.Instant.now())
                .distance(com.stockflow.support.DemoData.WAREHOUSE_HCM, "79", json.valueToTree(List.of()),
                        java.math.BigDecimal.ZERO, json.valueToTree(List.of()))
                .freight(policy, 1, "NO_ORIGIN", null, null, null, null)));
    }

    /**
     * Hibernate's statistics are global to the session factory, so a statement another thread runs meanwhile (an event
     * publication retried, an after-commit listener of an earlier test class in the same context) is counted too: one
     * read could come out higher or lower than the other depending on which test ran before. Background noise only
     * ever adds statements, so the fewest over a few reads is the read's own count. The reads are spread over a second
     * or so: the quote this class drafts over HTTP before each test sets off after-commit listeners of its own, whose
     * statements land in the first reads.
     */
    private long quietestRead(org.hibernate.stat.Statistics stats, com.stockflow.common.security.CurrentUser reader)
            throws InterruptedException {
        long fewest = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 8; attempt++) {
            if (attempt > 0) {
                Thread.sleep(150);
            }
            stats.clear();
            snapshots.estimates(reader, quote);
            fewest = Math.min(fewest, stats.getPrepareStatementCount());
        }
        return fewest;
    }

    @Test
    @DisplayName("SE2 on a quote and SE3 of a customer another active salesperson looks after: 409 "
            + "CUSTOMER_OWNED_BY_OTHER_SALES, nothing stored; the owner is answered (14 BR-25, BE-2 review S2-3)")
    void anotherSalespersonsQuoteIsRefused() throws Exception {
        com.stockflow.support.StaffFixtures staff = new com.stockflow.support.StaffFixtures(jdbc, tx, entityManager);
        UUID owner = staff.staff("SALES_STAFF");
        UUID other = staff.staff("SALES_STAFF");
        tx.executeWithoutResult(s -> ownership.assign(new com.stockflow.customer.api.AssignSalesOwnerCommand(customer,
                owner, com.stockflow.contracts.SalesOwnerChangeReason.OTHER, "test owner", false,
                ownership.ownerOf(customer).orElseThrow().version(), null)));
        String body = "{\"quoteId\":\"%s\",\"lines\":[{\"sku\":\"%s\",\"cartons\":2}]}".formatted(quote, sku);
        String read = "/api/v1/quotes/" + quote + "/shipping-estimates";

        as(Role.SALES_STAFF, other, posted(VEHICLES, body)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        as(Role.SALES_STAFF, other, get(read)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        // Q3, 14 BR-25: the budget of a quote, or of the customer's goods by its address book, is the owner's too.
        String budget = ("{\"quoteId\":\"%s\",\"originWarehouseId\":\"%s\",\"deliveryProvinceCode\":\"79\","
                + "\"plannedDeliveryBatches\":1,\"lines\":[{\"sku\":\"%s\",\"cartons\":2}]}")
                .formatted(quote, com.stockflow.support.DemoData.WAREHOUSE_HCM, sku);
        as(Role.SALES_STAFF, other, posted(BUDGET, budget)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        as(Role.SALES_STAFF, other, posted(BUDGET, ("{\"customerId\":\"%s\",\"originWarehouseId\":\"%s\","
                + "\"deliveryAddressId\":\"%s\",\"plannedDeliveryBatches\":1,\"lines\":[{\"sku\":\"%s\","
                + "\"cartons\":2}]}").formatted(customer, com.stockflow.support.DemoData.WAREHOUSE_HCM,
                UUID.randomUUID(), sku))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_shipping_estimate WHERE quote_id = ?",
                Long.class, quote)).as("nothing stored for the refused caller").isZero();

        as(Role.SALES_STAFF, owner, posted(VEHICLES, body)).andExpect(status().isOk());
        as(Role.SALES_STAFF, owner, posted(BUDGET, budget)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deliveryProvinceCode").value("79"))
                .andExpect(jsonPath("$.data.routeKind").doesNotExist())
                .andExpect(jsonPath("$.data.estimateId").isNotEmpty());
        as(Role.SALES_STAFF, owner, get(read)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestOnDemand.estimateId").isNotEmpty());
    }

    /** Copied from {@code PermissionMatrixTest#theDeliveryBatchEndpointsNeedTheirPermissions}, for these endpoints. */
    @Test
    @DisplayName("each endpoint is guarded by its sales-quote-shipping-estimates code")
    void theShippingEstimateEndpointsNeedTheirPermissions() {
        Map<String, RequiresPermission> byKey = new HashMap<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            if (!handler.getBeanType().getName().startsWith("com.stockflow")) {
                return;
            }
            String method = info.getMethodsCondition().getMethods().stream().findFirst().map(RequestMethod::name)
                    .orElse("GET");
            RequiresPermission rp = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(),
                    RequiresPermission.class);
            info.getPathPatternsCondition().getPatternValues().forEach(p -> byKey.put(method + " " + p, rp));
        });
        Map<String, String> expected = Map.of(
                "POST /api/v1/quote-shipping-estimates/totals", "sales-quote-shipping-estimates:CREATE",
                "POST /api/v1/quote-shipping-estimates/vehicles", "sales-quote-shipping-estimates:CREATE",
                "POST /api/v1/quote-shipping-estimates/budget", "sales-quote-shipping-estimates:CREATE",
                "GET /api/v1/quotes/{quoteId}/shipping-estimates", "sales-quote-shipping-estimates:READ");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key);
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });
    }

    /** A PUT of the draft with one line, asking for Vietnamese, with what else {@code extra} says. */
    private ResultActions editInVietnamese(Map<String, Object> line, Map<String, Object> extra) throws Exception {
        long version = data(as(Role.SALES_STAFF, sales, get("/api/v1/quotes/" + quote))).path("version").asLong();
        Map<String, Object> body = new HashMap<>(Map.of("version", version,
                "validUntil", java.time.Instant.now().plus(java.time.Duration.ofDays(7)).toString(),
                "lines", List.of(line)));
        body.putAll(extra);
        return as(Role.SALES_STAFF, sales, org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .put("/api/v1/quotes/" + quote).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)).header("Accept-Language", "vi"));
    }

    private Map<String, Object> line(Map<String, Object> extra) {
        Map<String, Object> line = new HashMap<>(Map.of("sku", sku, "cartons", 6,
                "tiers", List.of(Map.of("minQuantity", 2, "unitPrice", 3000))));
        line.putAll(extra);
        return line;
    }

    @Test
    @DisplayName("review fix 2026-12-01 (L-1, L-2): the shipping refusals answer in the caller's language - a typed "
            + "shipping fee beside surcharges, a quote sent without its origin warehouse - and a split that does not add "
            + "up names its field")
    void refusalsInVietnamese() throws Exception {
        editInVietnamese(line(Map.of("shippingSurchargePerCarton", 1000)), Map.of("fees",
                List.of(Map.of("kind", "SHIPPING_FEE", "amount", 6000))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_SHIPPING_FEE_DERIVED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("không nhập tay")));

        editInVietnamese(line(Map.of("batchCartons", List.of(2, 2))), Map.of("plannedDeliveryBatches", 2))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("tổng thùng các đợt là 4")))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("lines[0].batchCartons"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(org.hamcrest.Matchers.containsString(
                        "không bằng 6")));

        UUID address = customers.addAddress(customer, sales, true, new com.stockflow.customer.api.SaveAddressCommand(
                "SHIPPING", "Nguyen Van A", "0901234567", "12 Le Loi", null, "26734", "Phuong Ben Nghe", "79",
                "Thanh pho Ho Chi Minh", "VN", null, false, null)).addressId();
        editInVietnamese(line(Map.of("shippingSurchargePerCarton", 0)), Map.of("deliveryAddressId", address))
                .andExpect(status().isOk());
        long version = data(as(Role.SALES_STAFF, sales, get("/api/v1/quotes/" + quote))).path("version").asLong();
        as(Role.SALES_STAFF, sales, posted("/api/v1/quotes/" + quote + "/sending", "{\"version\":" + version + "}")
                .header("Accept-Language", "vi"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_ORIGIN_WAREHOUSE_REQUIRED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("chưa có kho dự kiến xuất")));
    }
}
