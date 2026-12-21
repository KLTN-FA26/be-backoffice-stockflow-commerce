package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.api.OrderService;
import com.stockflow.support.ConfirmedDesigns;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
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
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SCRUM-448 over HTTP with security ON: the real filter chain and permission aspect, the grants seeded by
 * V20261017000300 (resolved per request from the {@code roles} claim, ADR-0008). Only token decoding is
 * stubbed. The business flow end to end is {@code QuoteIntegrationTest}; this one is who may do what.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false"})
class QuoteSecurityIntegrationTest {

    private static final String QUOTES = "/api/v1/quotes";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired OrderService orders;
    @Autowired com.stockflow.customer.api.CustomerService customers;
    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;
    /** The SHIPPING address added for each customer here (VC-7). */
    private final Map<UUID, UUID> addresses = new java.util.HashMap<>();

    private String token(UUID userId, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(userId.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    private UUID user() {
        return tx.execute(s -> ReferenceRows.user(entityManager));
    }

    private UUID customerOf(UUID portalUser) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Portal customer', ?, 'ACTIVE', 0, NOW())""", id, portalUser, "q-" + id + "@example.com"));
        return id;
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String authorization, Object body) throws Exception {
        request.header("Authorization", authorization);
        if (body != null) {
            request.contentType("application/json").content(json.writeValueAsString(body));
        }
        return mvc.perform(request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    /**
     * ADR-0022: a COSTED pricing request of 3 cartons of the customer's own SKU (4B-2), to the customer's address, at a
     * cost of 2,000 VND a piece; the quote is drawn from it (POST /pricing-requests/{id}/quote).
     */
    private UUID costedRequest(UUID customer, String sku) {
        addressOf(customer);
        return drawnQuotes.costedRequest(customer, new com.stockflow.order.internal.service.Quotes.Draft(
                Instant.now().plus(Duration.ofDays(7)), null, List.of(new com.stockflow.order.internal.service.Quotes
                        .Line(sku, 3, List.of(new com.stockflow.order.internal.service.Quotes.Tier(3,
                        java.math.BigDecimal.valueOf(3000)))))), Map.of(sku, 2_000L)).id();
    }

    private ResultActions draw(String authorization, UUID request) throws Exception {
        return send(post("/api/v1/pricing-requests/" + request + "/quote"), authorization, Map.of());
    }

    /** The drawn quote priced by Sales at 3,000 VND a piece (30,000 a carton of 10): 6.2. */
    private ResultActions price(String sales, JsonNode drawn) throws Exception {
        return send(put(QUOTES + "/" + drawn.path("id").asText()), sales, Map.of(
                "version", drawn.path("version").asLong(),
                "validUntil", Instant.now().plus(Duration.ofDays(7)).toString(),
                "lines", List.of(Map.of("lineId", drawn.at("/lines/0/id").asText(), "cartonPrice", 30_000))));
    }

    /** A DRAFT quote of {@code sku} drawn from its costed request and priced. */
    private JsonNode drafted(String sales, UUID customer, String sku) throws Exception {
        JsonNode drawn = data(draw(sales, costedRequest(customer, sku)).andExpect(status().isCreated()));
        return data(price(sales, drawn).andExpect(status().isOk()));
    }

    private UUID addressOf(UUID customer) {
        return addresses.computeIfAbsent(customer, c -> customers.addAddress(c, null, true,
                new com.stockflow.customer.api.SaveAddressCommand("SHIPPING", "Nguyen Van A", "0901234567", "12 Le Loi",
                        null, "26734", "Phuong Ben Nghe", "79", "Thanh pho Ho Chi Minh", "VN", null, false, null))
                .addressId());
    }

    @Test
    @DisplayName("anonymous 401; roles without the grant 403; Sales drafts and sends; only the customer answers, only their own")
    void whoMayDoWhat() throws Exception {
        mvc.perform(get(QUOTES)).andExpect(status().isUnauthorized());
        send(get(QUOTES), token(user(), "WAREHOUSE_STAFF"), null).andExpect(status().isForbidden());

        UUID userA = user();
        UUID userB = user();
        UUID customerA = customerOf(userA);
        customerOf(userB);
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerA, 10).sku();
        String sales = token(user(), "SALES_STAFF");
        String a = token(userA, "CUSTOMER");
        String b = token(userB, "CUSTOMER");

        UUID request = costedRequest(customerA, sku);
        draw(a, request).andExpect(status().isForbidden());
        // A line without tiers starts from the SKU's suggested price over HTTP (B2.3; it was a 500 once).
        JsonNode drawn = data(draw(sales, request).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.lines[0].tiers.length()").value(1)));
        send(put(QUOTES + "/" + drawn.path("id").asText()), sales, Map.of("version", drawn.path("version").asLong()))
                .andExpect(status().isBadRequest());
        JsonNode draft = data(price(sales, drawn).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].measure").value("CARTON"))
                .andExpect(jsonPath("$.data.lines[0].cartons").value(3))
                .andExpect(jsonPath("$.data.lines[0].units").value(30))
                .andExpect(jsonPath("$.data.lines[0].proposedUnitPrice").value(3000))
                .andExpect(jsonPath("$.data.lines[0].proposedLineTotal").value(90000))
                .andExpect(jsonPath("$.data.lines[0].purchasability").value("PURCHASABLE"))
                .andExpect(jsonPath("$.data.proposedTotal").value(90000)));
        String id = draft.path("id").asText();
        send(get(QUOTES + "/" + id), a, null).andExpect(status().isNotFound());   // a draft is not shown
        JsonNode sent = data(send(post(QUOTES + "/" + id + "/sending"), sales,
                Map.of("version", draft.path("version").asLong())).andExpect(status().isOk()));
        long version = sent.path("version").asLong();

        send(get(QUOTES), a, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1));
        send(get(QUOTES).param("customerId", customerA.toString()), b, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));
        send(get(QUOTES + "/" + id), b, null).andExpect(status().isNotFound());
        send(post(QUOTES + "/" + id + "/acceptance"), b, Map.of("version", version)).andExpect(status().isNotFound());

        // The answer is APPROVE, granted to CUSTOMER only: Sales and the warehouse manager cannot answer.
        send(post(QUOTES + "/" + id + "/acceptance"), sales, Map.of("version", version))
                .andExpect(status().isForbidden());
        send(post(QUOTES + "/" + id + "/acceptance"), token(user(), "WAREHOUSE_MANAGER"), Map.of("version", version))
                .andExpect(status().isForbidden());
        // The customer may answer, but not use Sales' verbs.
        send(post(QUOTES + "/" + id + "/conversion"), a, Map.of("version", version)).andExpect(status().isForbidden());
        send(post(QUOTES + "/" + id + "/change-request"), a, Map.of("version", version, "feedback", "Cheaper at 5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CHANGES_REQUESTED"))
                .andExpect(jsonPath("$.data.respondedBy").value(userA.toString()));

        // The order-coordinator role is retired (V20261115000200): a warehouse manager has no part in quotes at all.
        String manager = token(user(), "WAREHOUSE_MANAGER");
        send(get(QUOTES + "/" + id), manager, null).andExpect(status().isForbidden());
        for (String verb : List.of("conversion", "sending", "cancellation", "revision")) {
            send(post(QUOTES + "/" + id + "/" + verb), manager, Map.of("version", version + 1, "reason", "Not mine"))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("the quote PDF: Sales prints it; the customer prints their own once sent; another customer's and a "
            + "draft are 404 to a customer; a role without quotes:READ 403")
    void theQuoteDocumentIsReadAsTheQuoteIs() throws Exception {
        UUID userA = user();
        UUID userB = user();
        UUID customerA = customerOf(userA);
        customerOf(userB);
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerA, 10).sku();
        String sales = token(user(), "SALES_STAFF");
        String a = token(userA, "CUSTOMER");
        String b = token(userB, "CUSTOMER");
        JsonNode draft = drafted(sales, customerA, sku);
        String document = QUOTES + "/" + draft.path("id").asText() + "/document";

        mvc.perform(get(document)).andExpect(status().isUnauthorized());
        send(get(document), token(user(), "WAREHOUSE_MANAGER"), null).andExpect(status().isForbidden());
        byte[] draftPdf = send(get(document), sales, null).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\""
                        + draft.path("quoteNumber").asText() + ".pdf\""))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(pdfText(draftPdf)).contains("BÁO GIÁ", draft.path("quoteNumber").asText());
        // The draft's watermark is turned across the page: its letters come out of the PDF one by one.
        assertThat(pdfText(draftPdf).replace(" ", "")).contains("BẢNNHÁP");
        send(get(document), a, null).andExpect(status().isNotFound());   // Sales' draft is not shown

        send(post(QUOTES + "/" + draft.path("id").asText() + "/sending"), sales,
                Map.of("version", draft.path("version").asLong())).andExpect(status().isOk());
        byte[] sentPdf = send(get(document), a, null).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(pdfText(sentPdf)).contains(draft.path("quoteNumber").asText(), "Portal customer");
        // VC-7, VC-8 (HOP-DONG-API Q8): the address the customer accepts with the offer is printed on it.
        assertThat(pdfText(sentPdf)).contains("Địa chỉ giao hàng", "12 Le Loi");
        // The SKU is wrapped inside its column of the goods table, so it is looked for with the spaces taken out.
        assertThat(pdfText(sentPdf).replace(" ", "")).contains(sku).doesNotContain("BẢNNHÁP");
        send(get(document), b, null).andExpect(status().isNotFound());
        send(get(QUOTES + "/" + UUID.randomUUID() + "/document"), sales, null).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("flow audit 2026-12-03 §2, §5 over HTTP: the quote names its request's project, PUT never moves it; "
            + "Sales take a sent quote back with a reason the customer reads, the customer cannot take it back nor "
            + "answer it meanwhile")
    void theProjectIsFixedAndSalesTakeASentQuoteBack() throws Exception {
        UUID userA = user();
        UUID customerA = customerOf(userA);
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerA, 10).sku();
        UUID project = com.stockflow.support.QuoteProjects.ofSku(jdbc, customerA, sku);
        UUID otherProject = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Du an khac', 'ACTIVE', NOW())""", otherProject, customerA, userA));
        String sales = token(user(), "SALES_STAFF");
        String a = token(userA, "CUSTOMER");
        // The project is the request's (ADR-0022): a priced edit carries none, so nothing can move it.
        JsonNode edited = drafted(sales, customerA, sku);
        assertThat(edited.path("projectId").asText()).isEqualTo(project.toString());
        assertThat(edited.path("projectName").asText()).isEqualTo("Test project");
        assertThat(edited.path("noProject").asBoolean()).isFalse();
        String id = edited.path("id").asText();
        send(put(QUOTES + "/" + id), a, Map.of("version", edited.path("version").asLong(),
                "validUntil", Instant.now().plus(Duration.ofDays(7)).toString(),
                "lines", List.of(Map.of("lineId", edited.at("/lines/0/id").asText(), "cartonPrice", 30_000))))
                .andExpect(status().isForbidden());
        send(get(QUOTES).param("projectId", otherProject.toString()), sales, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));
        send(get(QUOTES).param("projectId", project.toString()), sales, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].projectName").value("Test project"));

        JsonNode sent = data(send(post(QUOTES + "/" + id + "/sending"), sales,
                Map.of("version", edited.path("version").asLong())).andExpect(status().isOk()));
        long version = sent.path("version").asLong();
        String withdrawal = QUOTES + "/" + id + "/withdrawal";
        send(post(withdrawal), a, Map.of("version", version, "reason", "Not mine")).andExpect(status().isForbidden());
        send(post(withdrawal), sales, Map.of("version", version, "reason", " ")).andExpect(status().isBadRequest());
        send(post(withdrawal), sales, Map.of("version", version, "reason", "Sai đơn giá thùng"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.revision").value(2))
                .andExpect(jsonPath("$.data.revising").value(true))
                .andExpect(jsonPath("$.data.revisionCause").value("SALES_WITHDRAWN"))
                .andExpect(jsonPath("$.data.revisionNote").value("Sai đơn giá thùng"));
        JsonNode seen = data(send(get(QUOTES + "/" + id), a, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revision").value(1))
                .andExpect(jsonPath("$.data.revising").value(true))
                .andExpect(jsonPath("$.data.revisionCause").value("SALES_WITHDRAWN"))
                .andExpect(jsonPath("$.data.revisionNote").value("Sai đơn giá thùng"))
                .andExpect(jsonPath("$.data.customerFeedback").doesNotExist()));
        send(post(QUOTES + "/" + id + "/acceptance"), a, Map.of("version", seen.path("version").asLong()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("QUOTE_BEING_REVISED"));
        send(post(withdrawal), sales, Map.of("version", seen.path("version").asLong(), "reason", "Again"))
                .andExpect(status().isConflict());
    }

    private static String pdfText(byte[] pdf) throws Exception {
        assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (var document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }

    @Test
    @DisplayName("checkout and reorder are gone (team plan 5-2): anonymous 401, every role 403, whoever owns the order")
    void checkoutAndReorderAreRefusedToEveryone() throws Exception {
        UUID userA = user();
        UUID customerA = customerOf(userA);
        UUID orderId = UUID.randomUUID();
        String reorder = "/api/v1/orders/" + orderId + "/reorder";
        Map<String, Object> reorderBody = Map.of("requestId", UUID.randomUUID());
        Map<String, Object> checkoutBody = Map.of("requestId", UUID.randomUUID(), "customerId", customerA,
                "lines", List.of(Map.of("sku", ConfirmedDesigns.BLANK, "quantity", 1, "unitPrice", 3000)));

        mvc.perform(post(reorder).contentType("application/json").content(json.writeValueAsString(reorderBody)))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/orders").contentType("application/json")
                .content(json.writeValueAsString(checkoutBody))).andExpect(status().isUnauthorized());
        for (String role : List.of("CUSTOMER", "SALES_STAFF", "WAREHOUSE_MANAGER", "WAREHOUSE_STAFF", "SYSTEM_ADMIN")) {
            send(post(reorder), token(userA, role), reorderBody).andExpect(status().isForbidden());
            send(post("/api/v1/orders"), token(userA, role), checkoutBody).andExpect(status().isForbidden());
        }
    }
}
