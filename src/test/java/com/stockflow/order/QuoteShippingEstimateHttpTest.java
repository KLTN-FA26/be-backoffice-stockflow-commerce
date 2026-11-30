package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.QuoteShippingEstimateService;
import com.stockflow.order.internal.service.QuoteShippingSnapshots;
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
 * code - are refused, and an unknown quote is 404.
 */
@SecuredIntegrationTest
class QuoteShippingEstimateHttpTest {

    private static final String TOTALS = "/api/v1/quote-shipping-estimates/totals";
    private static final String VEHICLES = "/api/v1/quote-shipping-estimates/vehicles";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired jakarta.persistence.EntityManagerFactory entityManagerFactory;
    @Autowired QuoteShippingEstimateService snapshots;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    private SecuredMvc http;
    private UUID sales;
    private String sku;
    private UUID quote;

    @BeforeEach
    void aSkuWithItsCarton() {
        http = new SecuredMvc(mvc, decoder);
        sales = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50);
        sku = issued.sku();
        // 50 x 40 x 30 cm, 6.5 kg: 0.06 m³ a carton.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, "
                + "height_cm = 30, weight_kg = 6.5 WHERE id = ?", issued.uomConversionId()));
        quote = jdbc.queryForObject("SELECT id FROM ordering.quote ORDER BY created_at, id LIMIT 1", UUID.class);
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
    @DisplayName("SE2 refusals: nothing measurable 422, more than 3000 cartons 422, a batch count outside 1..20 400")
    void vehiclesRefusals() throws Exception {
        as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"lines\":[{\"sku\":\"NO-SUCH-SKU-%d\",\"cartons\":1}]}".formatted(System.nanoTime())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_SHIPPING_ESTIMATE_NOTHING_ESTIMABLE"));
        as(Role.SALES_STAFF, sales, posted(VEHICLES, "{\"lines\":[{\"sku\":\"%s\",\"cartons\":3001}]}".formatted(sku)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS"));
        as(Role.SALES_STAFF, sales, posted(VEHICLES,
                "{\"plannedDeliveryBatches\":21,\"lines\":[{\"sku\":\"%s\",\"cartons\":1}]}".formatted(sku)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("SE3 reads a quote's estimates in a fixed number of statements, however many snapshots it holds and "
            + "whoever sent them (jpa-orm-review: count the queries)")
    void theEstimatesReadInAFixedNumberOfStatements() {
        var stats = entityManagerFactory.unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            snapshots.recordAtSend(quote, 1, 1, List.of(new QuoteShippingSnapshots.SentLine(sku, 2)), sales,
                    java.time.Instant.now());
            long withOne = quietestRead(stats);
            for (int i = 0; i < 4; i++) {
                UUID sender = tx.execute(s -> ReferenceRows.user(entityManager));
                snapshots.recordAtSend(quote, 1, 1, List.of(new QuoteShippingSnapshots.SentLine(sku, 3 + i)), sender,
                        java.time.Instant.now());
            }
            assertThat(snapshots.estimates(quote).sent().size()).isGreaterThanOrEqualTo(5);
            assertThat(quietestRead(stats)).as("flat: no statement per snapshot or sender").isEqualTo(withOne);
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }

    /**
     * Hibernate's statistics are global to the session factory, so a statement another thread runs meanwhile (an event
     * publication retried, an after-commit listener of an earlier test class in the same context) is counted too: one
     * read could come out higher or lower than the other depending on which test ran before. Background noise only
     * ever adds statements, so the fewest over a few reads is the read's own count.
     */
    private long quietestRead(org.hibernate.stat.Statistics stats) {
        long fewest = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 3; attempt++) {
            stats.clear();
            snapshots.estimates(quote);
            fewest = Math.min(fewest, stats.getPrepareStatementCount());
        }
        return fewest;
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
                "GET /api/v1/quotes/{quoteId}/shipping-estimates", "sales-quote-shipping-estimates:READ");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key);
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });
    }
}
