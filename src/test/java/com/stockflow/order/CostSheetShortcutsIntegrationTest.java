package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.Role;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Accountant's read-only shortcuts around the cost sheet form (ADR-0021; KE-HOACH 3.2c T3, T3b; B2.8): "Chép từ mã
 * khác" offers the SKU's own sheet in force, the sheets of the SKUs drawn on the same variant and of the SKU revised,
 * and saves nothing. (The by-quote-request screen went with the per-SKU cost requests, quote rework §4.4.)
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

    private SecuredMvc http;
    private UUID accountant;
    private UUID account;
    private UUID customer;
    private LocalDate today;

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
    }

    @Test
    @DisplayName("Copy candidates: the SKU's own sheet in force, then those of the SKUs drawn on the same variant, the "
            + "same customer's first, and the revised SKU's even expired; superseded sheets not offered; nothing saved")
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
        assertThat(ids).as("the SKU's own sheet first (a pricing request may reuse it, §4.4), then the same customer's, "
                + "though the other ends later; superseded and unrelated left out")
                .containsExactly(own.toString(), siblingSheet.toString(), strangerSheet.toString());
        assertThat(list.at("/1/sameCustomer").asBoolean()).isTrue();
        assertThat(list.at("/1/revisedBy").asBoolean()).isFalse();
        assertThat(list.at("/1/breaks")).hasSize(2);
        assertThat(list.at("/1/breaks/1/unitCost").decimalValue()).isEqualByComparingTo("1100");
        assertThat(list.at("/2/sameCustomer").asBoolean()).isFalse();
        assertThat(list.at("/2/customerName").asText()).isNotBlank();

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
}
