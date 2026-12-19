package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.DrawnQuotes;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0022 over HTTP, security on: a quote is drawn from a COSTED pricing request (201, then 200 with the same quote),
 * Sales change one price per line and nothing the request fixed, a newer costed revision is taken by a rebase - the
 * quote is refused at sending while its request is SUPERSEDED - and Sales read neither the cost nor the producer.
 */
@SecuredIntegrationTest
class QuoteFromPricingRequestIntegrationTest {

    private static final long UNIT_COST = 1_000;
    private static final int UNITS_PER_CARTON = 50;

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired DrawnQuotes drawnQuotes;

    private SecuredMvc http;
    private UUID salesId;
    private UUID customer;
    private UUID address;
    private String sku;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        salesId = people.staff("SALES_STAFF");
        UUID account = people.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        new SalesOwners(context).own(customer, salesId);
        address = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, province,
                                              country, is_default, ward_code, province_code, version, created_at,
                                              created_by)
                VALUES (?, ?, 'SHIPPING', 'Nguyen Van Nhan', '0901234567', '12 Nguyen Hue', 'Phuong Ben Nghe',
                        'Thanh pho Ho Chi Minh', 'VN', TRUE, '26734', '79', 0, NOW(), 'test')""", address, customer));
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, customer, account));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer,
                UNITS_PER_CARTON);
        UUID design = CustomerSkuRows.designOf(jdbc, issued);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ?, owner_user_id = ? "
                + "WHERE id = ?", project, account, design));
        sku = issued.sku();
    }

    @Test
    @DisplayName("Drawn from a COSTED request: 201 with its lines, cartons and a suggested price, the request QUOTED; "
            + "drawn again: 200 with the same quote")
    void drawnOnceThenTheSameQuote() throws Exception {
        PricingRequest costed = costed(10);
        JsonNode first = data(draw(costed.id()).andExpect(status().isCreated()));
        UUID quoteId = UUID.fromString(first.path("id").asText());
        assertThat(first.at("/status").asText()).isEqualTo("DRAFT");
        assertThat(first.at("/pricingRequest/id").asText()).isEqualTo(costed.id().toString());
        assertThat(first.at("/lines")).singleElement().satisfies(line -> {
            assertThat(line.path("sku").asText()).isEqualTo(sku);
            assertThat(line.path("cartons").asInt()).as("the request's cartons").isEqualTo(10);
            assertThat(line.path("proposedUnitPrice").decimalValue()).as("suggested from the request's cost")
                    .isGreaterThan(BigDecimal.valueOf(UNIT_COST));
        });
        assertThat(requestStatus(costed.id())).isEqualTo("QUOTED");

        data(draw(costed.id()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(quoteId.toString())));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote WHERE pricing_request_id = ?", Long.class,
                costed.id())).isEqualTo(1L);
    }

    @Test
    @DisplayName("6.2: Sales set one carton price per line; a line not of the request, or one left out, is refused - "
            + "the cartons and the lines are the request's")
    void onePricePerLineAndNothingFrozen() throws Exception {
        JsonNode drawn = data(draw(costed(10).id()).andExpect(status().isCreated()));
        UUID quoteId = UUID.fromString(drawn.path("id").asText());
        UUID lineId = UUID.fromString(drawn.at("/lines/0/id").asText());
        BigDecimal cartonPrice = BigDecimal.valueOf(1_500L * UNITS_PER_CARTON);

        JsonNode priced = data(edit(quoteId, drawn.path("version").asLong(), List.of(line(lineId, cartonPrice)))
                .andExpect(status().isOk()));
        assertThat(priced.at("/lines/0/cartonPrice").decimalValue()).isEqualByComparingTo(cartonPrice);
        assertThat(priced.at("/lines/0/cartons").asInt()).isEqualTo(10);
        long version = priced.path("version").asLong();

        edit(quoteId, version, List.of(line(UUID.randomUUID(), cartonPrice)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_LINE_FROM_PRICING_REQUEST"));
        edit(quoteId, version, List.of(line(lineId, cartonPrice), line(lineId, cartonPrice)))
                .andExpect(status().is4xxClientError());
        assertThat(jdbc.queryForObject("SELECT cartons FROM ordering.quote_line WHERE quote_id = ?", Integer.class,
                quoteId)).as("nothing moved").isEqualTo(10);
    }

    @Test
    @DisplayName("6.3: Sales revise the request; the quote is refused at sending while its request is SUPERSEDED, "
            + "rebased on the costed revision it takes its cartons, and is then sent")
    void rebasedOnTheCostedRevisionThenSent() throws Exception {
        PricingRequest costed = costed(10);
        JsonNode drawn = data(draw(costed.id()).andExpect(status().isCreated()));
        UUID quoteId = UUID.fromString(drawn.path("id").asText());
        long requestVersion = jdbc.queryForObject("SELECT version FROM ordering.pricing_request WHERE id = ?",
                Long.class, costed.id());

        JsonNode revision = data(http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/pricing-requests/" + costed.id()
                        + "/revisions").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("version", requestVersion, "revisionReason", "Khach tang so thung",
                                "batchCount", 1, "deliveryAddressId", address,
                                "lines", List.of(Map.of("sku", sku, "cartons", 20, "batchCartons", List.of(20)))))))
                .andExpect(status().isCreated()));
        UUID revisionId = UUID.fromString(revision.path("id").asText());
        assertThat(requestStatus(costed.id())).isEqualTo("SUPERSEDED");

        long version = quoteVersion(quoteId);
        http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + quoteId + "/sending")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("version", version))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_PRICING_REQUEST_SUPERSEDED"));

        drawnQuotes.cost(revisionId, DemoData.WAREHOUSE_HCM, Map.of(sku, UNIT_COST));
        JsonNode rebased = data(http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + quoteId
                        + "/pricing-request").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("version", quoteVersion(quoteId), "pricingRequestId", revisionId))))
                .andExpect(status().isOk()));
        assertThat(rebased.at("/pricingRequest/id").asText()).isEqualTo(revisionId.toString());
        assertThat(rebased.at("/lines/0/cartons").asInt()).as("the revision's cartons").isEqualTo(20);
        assertThat(requestStatus(revisionId)).isEqualTo("QUOTED");

        UUID lineId = UUID.fromString(rebased.at("/lines/0/id").asText());
        JsonNode priced = data(edit(quoteId, rebased.path("version").asLong(),
                List.of(line(lineId, BigDecimal.valueOf(1_500L * UNITS_PER_CARTON)))).andExpect(status().isOk()));
        http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + quoteId + "/sending")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("version", priced.path("version").asLong()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"));
    }

    @Test
    @DisplayName("D10, BR-Q10: Sales read the request and the quote drawn from it with no cost and no producer; the "
            + "request's costs are refused them")
    void salesReadNoCostNorProducer() throws Exception {
        PricingRequest costed = costed(10);
        JsonNode drawn = data(draw(costed.id()).andExpect(status().isCreated()));
        String producerName = jdbc.queryForObject("""
                SELECT p.name FROM ordering.pricing_request_route_line l
                  JOIN ordering.producer p ON p.id = l.producer_id
                  JOIN ordering.pricing_request r ON r.current_route_id = l.route_id
                 WHERE r.id = ? LIMIT 1""", String.class, costed.id());

        String request = body(http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/pricing-requests/" + costed.id()))
                .andExpect(status().isOk()));
        String quote = body(http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/quotes/" + drawn.path("id").asText()))
                .andExpect(status().isOk()));
        for (String read : List.of(request, quote)) {
            assertThat(read).doesNotContain(producerName, "unitCost", "markup", "marginAmount");
        }
        http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/pricing-requests/" + costed.id() + "/costs"))
                .andExpect(status().isForbidden());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private PricingRequest costed(int cartons) {
        Quotes.Draft asked = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(sku, cartons, List.of(new Quotes.Tier(1, BigDecimal.valueOf(1_500))))));
        return drawnQuotes.costedRequest(customer, asked, Map.of(sku, UNIT_COST));
    }

    private ResultActions draw(UUID requestId) throws Exception {
        return http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/pricing-requests/" + requestId + "/quote")
                .contentType(MediaType.APPLICATION_JSON).content("{}"));
    }

    private ResultActions edit(UUID quoteId, long version, List<Map<String, Object>> lines) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("validUntil", Instant.now().plus(Duration.ofDays(7)).toString());
        body.put("lines", lines);
        return http.asRole(Role.SALES_STAFF, salesId, put("/api/v1/quotes/" + quoteId)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private static Map<String, Object> line(UUID lineId, BigDecimal cartonPrice) {
        return Map.of("lineId", lineId, "cartonPrice", cartonPrice);
    }

    private String requestStatus(UUID requestId) {
        return jdbc.queryForObject("SELECT status FROM ordering.pricing_request WHERE id = ?", String.class,
                requestId);
    }

    private long quoteVersion(UUID quoteId) {
        return jdbc.queryForObject("SELECT version FROM ordering.quote WHERE id = ?", Long.class, quoteId);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(body(result)).path("data");
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
