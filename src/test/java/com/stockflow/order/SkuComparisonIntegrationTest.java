package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.RevisionSkus;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Compared with the previous version" over HTTP (ADR-0021; B2.2b; KE-HOACH 3.11.4b; BR-Q31): a revised SKU beside
 * the SKU of the design it revises, from a pricing request, a cost sheet and the SKU itself for whoever reads costs -
 * with the previous SKU's last cost sheet - and from a quote line for Sales, with no cost anywhere in the answer.
 */
@SecuredIntegrationTest
class SkuComparisonIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc http;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID customer;
    private CustomerSkuRows.Issued parent;
    private CustomerSkuRows.Issued revision;
    private UUID parentPlates;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        accountant = staff.staff("ACCOUNTANT");
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        revision = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 3);
        parentPlates = tx.execute(s -> PlateSetRows.notMade(jdbc, parent.sku()));
    }

    @Test
    @DisplayName("A revision beside its previous SKU: plates and inks differ, with that SKU's newest cost sheet - from "
            + "the SKU, its pricing request and its cost sheet alike")
    void revisionComparedWithCost() throws Exception {
        CostSheetRows.cover(jdbc, tx, entityManager, parent.sku(), 900);
        UUID newest = CostSheetRows.cover(jdbc, tx, entityManager, parent.sku(), 1200);

        JsonNode ofSku = data(http.asRole(Role.ACCOUNTANT, accountant,
                get("/api/v1/customer-skus/" + revision.sku() + "/comparison")).andExpect(status().isOk()));
        assertThat(ofSku.at("/current/sku").asText()).isEqualTo(revision.sku());
        assertThat(ofSku.at("/parent/sku").asText()).isEqualTo(parent.sku());
        assertThat(ofSku.at("/differences").toString()).isEqualTo("[\"PLATE_COUNT\",\"INKS\"]");
        assertThat(ofSku.at("/current/print/methodCode").asText()).isEqualTo("SCREEN");
        assertThat(ofSku.at("/current/print/plateCount").asInt()).isEqualTo(3);
        assertThat(ofSku.at("/parent/print/plateCount").asInt()).isEqualTo(2);
        assertThat(ofSku.at("/current/print/inks")).hasSize(2);
        assertThat(ofSku.at("/current/print/inks/0/ref").asText()).isEqualTo("PANTONE 186 C");
        assertThat(ofSku.at("/parentLastCostSheet/id").asText()).isEqualTo(newest.toString());
        assertThat(ofSku.at("/parentLastCostSheet/breaks/0/unitCost").decimalValue()).isEqualByComparingTo("1200");
        JsonNode kept = plateSet(ofSku, parentPlates);
        assertThat(kept.at("/status").asText()).isEqualTo("NOT_MADE");
        assertThat(kept.at("/plateReuse").asText()).isEqualTo("REUSABLE");
        assertThat(kept.at("/plateCount").asInt()).isEqualTo(4);
        assertThat(kept.at("/cost").decimalValue()).isEqualByComparingTo("1500000");

        JsonNode asked = data(http.asRole(Role.SALES_STAFF, sales, post("/api/v1/cost-requests")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sku", revision.sku(), "cartons", List.of(10)))))
                .andExpect(status().isOk()));
        JsonNode ofRequest = data(http.asRole(Role.SALES_MANAGER, manager,
                get("/api/v1/cost-requests/" + asked.path("id").asText() + "/comparison")).andExpect(status().isOk()));
        assertThat(ofRequest).isEqualTo(ofSku);

        UUID sheet = CostSheetRows.cover(jdbc, tx, entityManager, revision.sku());
        JsonNode ofSheet = data(http.asRole(Role.ACCOUNTANT, accountant,
                get("/api/v1/cost-sheets/" + sheet + "/comparison")).andExpect(status().isOk()));
        assertThat(ofSheet.at("/parent/sku").asText()).isEqualTo(parent.sku());
        assertThat(ofSheet.at("/differences")).hasSize(2);
    }

    @Test
    @DisplayName("A SKU that revises nothing has no previous side and no differences: no block; unknown ids are 404")
    void noBlock() throws Exception {
        JsonNode plain = data(http.asRole(Role.ACCOUNTANT, accountant,
                get("/api/v1/customer-skus/" + parent.sku() + "/comparison")).andExpect(status().isOk()));
        assertThat(plain.at("/current/sku").asText()).isEqualTo(parent.sku());
        assertThat(absent(plain.path("parent"))).isTrue();
        assertThat(absent(plain.path("parentLastCostSheet"))).isTrue();
        assertThat(plain.path("differences")).isEmpty();
        assertThat(plain.path("parentPlateSets")).as("no previous SKU, no plates to show").isEmpty();

        JsonNode forSales = data(salesView(parent.sku()).andExpect(status().isOk()));
        assertThat(absent(forSales.path("parent"))).isTrue();

        http.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/customer-skus/NO-SUCH/comparison"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_NOT_FOUND"));
        http.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/cost-sheets/" + UUID.randomUUID() + "/comparison"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("COST_SHEET_NOT_FOUND"));
        http.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/cost-requests/" + UUID.randomUUID() + "/comparison"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("Sales see the same sides and differences from a quote line, and no field that could carry a cost")
    void salesSeeNoCost() throws Exception {
        CostSheetRows.cover(jdbc, tx, entityManager, parent.sku(), 1200);
        CostSheetRows.cover(jdbc, tx, entityManager, revision.sku(), 1300);

        String body = salesView(revision.sku()).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        JsonNode view = mapper.readTree(body).path("data");
        assertThat(view.at("/parent/sku").asText()).isEqualTo(parent.sku());
        assertThat(view.at("/differences").toString()).isEqualTo("[\"PLATE_COUNT\",\"INKS\"]");
        assertThat(plateSet(view, parentPlates).at("/status").asText()).isEqualTo("NOT_MADE");
        assertThat(fieldNames(view)).noneMatch(name -> name.toLowerCase(Locale.ROOT).contains("cost")
                || name.toLowerCase(Locale.ROOT).contains("price") || name.toLowerCase(Locale.ROOT).contains("sheet"));
    }

    @Test
    @DisplayName("Permissions: Sales Staff read no comparison with a cost (403); the Production Coordinator reads them; "
            + "Sales read only their customers' from a quote line")
    void permissions() throws Exception {
        http.asRole(Role.SALES_STAFF, sales, get("/api/v1/customer-skus/" + revision.sku() + "/comparison"))
                .andExpect(status().isForbidden());
        http.asRole(Role.SALES_STAFF, sales, get("/api/v1/cost-sheets/" + UUID.randomUUID() + "/comparison"))
                .andExpect(status().isForbidden());
        http.asRole(Role.SALES_STAFF, sales, get("/api/v1/cost-requests/" + UUID.randomUUID() + "/comparison"))
                .andExpect(status().isForbidden());
        UUID coordinator = new StaffFixtures(jdbc, tx, entityManager).staff("PRODUCTION_COORDINATOR");
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator,
                get("/api/v1/customer-skus/" + revision.sku() + "/comparison")).andExpect(status().isOk());

        UUID other = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_STAFF");
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET sales_owner_id = ?, "
                + "sales_owner_since = NOW(), sales_owner_state = 'ASSIGNED', version = version + 1 WHERE id = ?",
                other, customer));
        salesView(revision.sku()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        http.asRole(Role.SALES_STAFF, other, get("/api/v1/quotes/lines/print-comparison").param("sku", revision.sku()))
                .andExpect(status().isOk());
    }

    /** The previous SKU's plate set {@code id} in a comparison block. */
    private static JsonNode plateSet(JsonNode block, UUID id) {
        for (JsonNode set : block.path("parentPlateSets")) {
            if (id.toString().equals(set.path("id").asText())) {
                return set;
            }
        }
        throw new AssertionError("no plate set " + id + " in " + block.path("parentPlateSets"));
    }

    private ResultActions salesView(String sku) throws Exception {
        return http.asRole(Role.SALES_STAFF, sales, get("/api/v1/quotes/lines/print-comparison").param("sku", sku));
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                names.add(field.getKey());
                names.addAll(fieldNames(field.getValue()));
            }
        } else if (node.isArray()) {
            node.forEach(child -> names.addAll(fieldNames(child)));
        }
        return names;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }
}
