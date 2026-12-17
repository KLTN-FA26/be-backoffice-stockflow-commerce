package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.support.Await;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.RevisionSkus;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Accountant's read-only shortcuts around the cost sheet form (ADR-0021; KE-HOACH 3.2c T3, T3b; B2.8): "Chép từ mã
 * khác" offers the sheets of the SKUs drawn on the same variant and of the SKU revised, and saves nothing; one quote
 * request's SKUs come on one screen, each with its pricing request and the sheets beside it.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class CostSheetShortcutsIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEventPublisher publisher;

    private SecuredMvc http;
    private UUID accountant;
    private UUID account;
    private UUID customer;
    private LocalDate today;
    private Instant started;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        accountant = staff.staff("ACCOUNTANT");
        account = staff.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        today = LocalDate.now(BusinessCalendar.ZONE);
        started = Instant.now();
    }

    @Test
    @DisplayName("Copy candidates: the sheets in force of the SKUs drawn on the same variant, the same customer's first, "
            + "and the revised SKU's even expired; the SKU's own and superseded sheets not offered; nothing is saved")
    void copyCandidatesSaveNothing() throws Exception {
        UUID other = tx.execute(s -> ReferenceRows.customer(entityManager));
        ReferenceRows.ProductRow product = tx.execute(s -> ReferenceRows.publishedProduct(entityManager));
        String target = CustomerSkuRows.issueOn(jdbc, tx, customer, product, 10).sku();
        String sibling = CustomerSkuRows.issueOn(jdbc, tx, customer, product, 10).sku();
        String stranger = CustomerSkuRows.issueOn(jdbc, tx, other, product, 10).sku();
        String unrelated = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        CostSheetRows.sheet(jdbc, tx, sibling, accountant, today, today.plusDays(5), new long[][] {{1, 1300}});
        UUID siblingSheet = CostSheetRows.sheet(jdbc, tx, sibling, accountant, today, today.plusDays(30),
                new long[][] {{1, 1200}, {50, 1100}});
        UUID strangerSheet = CostSheetRows.sheet(jdbc, tx, stranger, accountant, today, today.plusDays(40),
                new long[][] {{1, 1400}});
        CostSheetRows.sheet(jdbc, tx, unrelated, accountant, today, today.plusDays(30), new long[][] {{1, 999}});
        UUID own = CostSheetRows.sheet(jdbc, tx, target, accountant, today, today.plusDays(30),
                new long[][] {{1, 1000}});
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 10);
        CustomerSkuRows.Issued revision = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 2);
        UUID parentSheet = CostSheetRows.sheet(jdbc, tx, parent.sku(), accountant, today.minusDays(40),
                today.minusDays(2), new long[][] {{1, 1500}});
        long sheetsBefore = count("SELECT count(*) FROM ordering.sku_cost_sheet");
        long changesBefore = count("SELECT count(*) FROM ordering.sku_cost_sheet_change");

        JsonNode list = data(as(Role.ACCOUNTANT, get("/api/v1/customer-skus/" + target + "/cost-copy-candidates"))
                .andExpect(status().isOk()));
        List<String> ids = new ArrayList<>();
        list.forEach(n -> ids.add(n.at("/sheetId").asText()));
        assertThat(ids).as("the same customer's first, though the other ends later; superseded, unrelated and the "
                + "SKU's own sheet left out").containsExactly(siblingSheet.toString(), strangerSheet.toString());
        assertThat(ids).doesNotContain(own.toString());
        assertThat(list.at("/0/sameCustomer").asBoolean()).isTrue();
        assertThat(list.at("/0/revisedBy").asBoolean()).isFalse();
        assertThat(list.at("/0/breaks")).hasSize(2);
        assertThat(list.at("/0/breaks/1/unitCost").decimalValue()).isEqualByComparingTo("1100");
        assertThat(list.at("/1/sameCustomer").asBoolean()).isFalse();
        assertThat(list.at("/1/customerName").asText()).isNotBlank();

        JsonNode ofRevision = data(as(Role.ACCOUNTANT, get("/api/v1/customer-skus/" + revision.sku()
                + "/cost-copy-candidates")).andExpect(status().isOk()));
        assertThat(ofRevision).hasSize(1);
        assertThat(ofRevision.at("/0/sheetId").asText()).isEqualTo(parentSheet.toString());
        assertThat(ofRevision.at("/0/revisedBy").asBoolean()).isTrue();
        assertThat(ofRevision.at("/0/state").asText()).as("an expired sheet may still be copied").isEqualTo("EXPIRED");

        assertThat(count("SELECT count(*) FROM ordering.sku_cost_sheet")).isEqualTo(sheetsBefore);
        assertThat(count("SELECT count(*) FROM ordering.sku_cost_sheet_change")).isEqualTo(changesBefore);
        as(Role.ACCOUNTANT, get("/api/v1/customer-skus/NO-SUCH-SKU/cost-copy-candidates"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_NOT_FOUND"));
    }

    @Test
    @DisplayName("By quote request: each SKU with its pricing request, its newest sheet and the revised SKU's; an "
            + "unknown quote request is 404")
    void byQuoteRequest() throws Exception {
        CustomerSkuRows.Issued plain = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued revision = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 2);
        UUID oldPlain = CostSheetRows.sheet(jdbc, tx, plain.sku(), accountant, today.minusDays(40),
                today.minusDays(1), new long[][] {{1, 800}});
        UUID parentSheet = CostSheetRows.sheet(jdbc, tx, parent.sku(), accountant, today, today.plusDays(30),
                new long[][] {{1, 900}});
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        cartons.put(CustomerSkuRows.designOf(jdbc, plain), 10);
        cartons.put(CustomerSkuRows.designOf(jdbc, revision), 20);
        UUID project = Identifiers.newId();
        UUID request = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                    VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, customer, account);
            cartons.keySet().forEach(design -> jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?",
                    project, design));
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by,
                        desired_delivery_date, status, created_at)
                    VALUES (?, ?, ?, ?, 'OPEN', NOW())""", request, project, account, today.plusDays(30));
            cartons.forEach((design, n) -> jdbc.update("INSERT INTO design.design_project_quote_request_line"
                    + " (request_id, draft_id, cartons) VALUES (?, ?, ?)", request, design, n));
        });
        List<DesignProjectQuoteRequested.Line> lines = new ArrayList<>();
        cartons.forEach((design, n) -> lines.add(new DesignProjectQuoteRequested.Line(design, null, n)));
        tx.executeWithoutResult(s -> publisher.publishEvent(new DesignProjectQuoteRequested(request, project, customer,
                lines, today.plusDays(30), Instant.now())));
        Await.until("the pricing requests opened", Duration.ofSeconds(20), () -> count("""
                SELECT count(*) FROM event_publication WHERE completion_date IS NULL
                   AND listener_id LIKE '%CostRequestSourcesListener%' AND publication_date >= ?""",
                Timestamp.from(started)) == 0);

        JsonNode entries = data(as(Role.ACCOUNTANT, get("/api/v1/cost-requests/by-quote-request/" + request))
                .andExpect(status().isOk()));
        assertThat(entries).hasSize(2);
        Map<String, JsonNode> bySku = new LinkedHashMap<>();
        entries.forEach(e -> bySku.put(e.at("/request/sku").asText(), e));
        assertThat(bySku).containsOnlyKeys(plain.sku(), revision.sku());
        JsonNode ofPlain = bySku.get(plain.sku());
        assertThat(ofPlain.at("/request/status").asText()).isEqualTo("OPEN");
        assertThat(ofPlain.at("/currentSheet/id").asText()).isEqualTo(oldPlain.toString());
        assertThat(ofPlain.at("/currentSheet/state").asText()).isEqualTo("EXPIRED");
        assertThat(absent(ofPlain.at("/revisionOfSheet"))).isTrue();
        JsonNode ofRevision = bySku.get(revision.sku());
        assertThat(absent(ofRevision.at("/currentSheet"))).isTrue();
        assertThat(ofRevision.at("/revisionOfSheet/id").asText()).isEqualTo(parentSheet.toString());
        assertThat(ofRevision.at("/revisionOfSheet/breaks/0/unitCost").decimalValue()).isEqualByComparingTo("900");

        http.asRole(Role.SALES_MANAGER, new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER"),
                get("/api/v1/cost-requests/by-quote-request/" + request)).andExpect(status().isOk());
        as(Role.ACCOUNTANT, get("/api/v1/cost-requests/by-quote-request/" + UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }

    private ResultActions as(Role role, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, accountant, request);
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    /** A null field is left out of the response body. */
    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }
}
