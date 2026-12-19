package com.stockflow.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SendableQuotes;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B2.3 (BR-Q10): Sales never read a cost, a margin, a markup percent or that a price is below cost - over HTTP, with
 * security on, on every quote endpoint a Sales user is answered by: the quote, the list, the send, the withdrawal of a
 * review and the price check. A quote priced under its cost is the case that would leak it; only the Sales Manager's
 * margins endpoint shows the cost, and Sales are refused it.
 */
@SecuredIntegrationTest
class QuoteResponseNoCostLeakTest {

    private static final long COST = 3_000;
    private static final List<String> NEVER_FOR_SALES = List.of("unitCost", "BELOW_COST", "Percent", "markup",
            "marginOn", "marginAmount", "belowCost");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired Quotes quotes;
    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;
    @Autowired com.stockflow.customer.api.CustomerService customers;

    private SecuredMvc http;
    private UUID salesId;
    private UUID managerId;
    private CurrentUser sales;
    private UUID customer;
    private UUID project;
    private String sku;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        salesId = people.staff("SALES_STAFF");
        managerId = people.staff("SALES_MANAGER");
        sales = new CurrentUser(salesId, "sales-" + salesId, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID account = people.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        new SalesOwners(context).own(customer, salesId);
        project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, customer, account));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID design = CustomerSkuRows.designOf(jdbc, issued);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ?, owner_user_id = ? "
                + "WHERE id = ?", project, account, design));
        sku = issued.sku();
    }

    private Quotes.QuoteView draft(long unitPrice) {
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(sku, 10, List.of(new Quotes.Tier(1, BigDecimal.valueOf(unitPrice))))));
        return drawnQuotes.create(sales, customer, draft, java.util.Map.of(sku, COST));
    }

    @Test
    @DisplayName("BR-Q10: no Sales JSON of a quote priced under cost names a cost, a margin, a percent or BELOW_COST")
    void salesNeverReadTheCost() throws Exception {
        SendableQuotes sendable = new SendableQuotes(quotes);
        Quotes.QuoteView first = draft(COST - 500);
        Quotes.QuoteView waiting = sendable.send(sales, first.id(), first.version());
        Quotes.QuoteView toSend = sendable.prepare(sales, draft(COST - 500));
        List<String> bodies = new ArrayList<>();

        bodies.add(body(http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/quotes/" + waiting.id()))
                .andExpect(status().isOk())));
        bodies.add(body(http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/quotes").param("customerId",
                customer.toString())).andExpect(status().isOk())));
        bodies.add(body(http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + toSend.id() + "/sending")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", toSend.version())))).andExpect(status().isOk())));
        long version = quotes.get(sales, toSend.id()).version();
        bodies.add(body(http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + toSend.id()
                + "/price-review-withdrawal").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", version)))).andExpect(status().isOk())));
        bodies.add(body(http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/price-check")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "pricingRequestId", toSend.pricingRequest().id(), "lines", List.of(Map.of(
                                "lineId", jdbc.queryForObject("SELECT id FROM ordering.pricing_request_line "
                                        + "WHERE pricing_request_id = ?", UUID.class, toSend.pricingRequest().id()),
                                "cartonPrice", BigDecimal.valueOf((COST - 500) * 50)))))))
                .andExpect(status().isOk())));

        assertThat(bodies.get(0)).as("the quote does say it is below the floor").contains("BELOW_FLOOR");
        assertThat(bodies.get(2)).contains("\"priceReviewPending\":true");
        for (String body : bodies) {
            assertThat(body).doesNotContain(NEVER_FOR_SALES.toArray(String[]::new));
        }

        http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/quotes/" + waiting.id() + "/price-review/margins"))
                .andExpect(status().isForbidden());
        String margins = body(http.asRole(Role.SALES_MANAGER, managerId, get("/api/v1/quotes/" + waiting.id()
                + "/price-review/margins")).andExpect(status().isOk()));
        assertThat(margins).contains("unitCost", "submittedUnitCost", "BELOW_COST", "\"belowCost\":true",
                "\"figuresAt\":\"NOW\"");

        // D1: approved below cost on the approval day's figures - the review Sales read is the approval's, still blind.
        CurrentUser manager = new CurrentUser(managerId, "manager-" + managerId, Set.of(Role.SALES_MANAGER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        quotes.approvePrice(manager, waiting.id(), quotes.get(sales, waiting.id()).version(), "Thanh ly hang ton",
                true);
        String approved = body(http.asRole(Role.SALES_STAFF, salesId, get("/api/v1/quotes/" + waiting.id()))
                .andExpect(status().isOk()));
        assertThat(approved).contains("\"outcome\":\"APPROVED\"", "BELOW_FLOOR");
        assertThat(approved).doesNotContain(NEVER_FOR_SALES.toArray(String[]::new));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
