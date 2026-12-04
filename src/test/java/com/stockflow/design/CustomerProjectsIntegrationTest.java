package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.CustomerSkuRows;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/v1/customers/{customerId}/design-projects} (flow audit 2026-12-03 §7.5): the staff's real list of a
 * customer's projects with their approved designs and customer SKUs, for the quote form's project picker and SKU
 * filter - only for whoever may act for the customer today (16 BR-16), never for a portal account.
 */
@SecuredIntegrationTest
class CustomerProjectsIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;

    private SecuredMvc http;
    private StaffFixtures people;
    private UUID owner;
    private UUID account;
    private UUID customer;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        people = new StaffFixtures(jdbc, tx, entityManager);
        owner = people.staff("SALES_STAFF");
        account = people.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        new SalesOwners(context).own(customer, owner);
    }

    @Test
    @DisplayName("§7.5: each project with its approved designs and their customer SKUs; an archived one only on asking; "
            + "a design not approved is not offered")
    void theOwnerReadsTheProjects() throws Exception {
        UUID active = project("Bo nhan dien quan", "ACTIVE");
        UUID archived = project("Tet 2026", "ARCHIVED");
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID design = CustomerSkuRows.designOf(jdbc, issued);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?", active,
                design));

        JsonNode projects = data(http.asRole(Role.SALES_STAFF, owner, get(path())).andExpect(status().isOk()));
        assertThat(ids(projects)).contains(active.toString()).doesNotContain(archived.toString());
        JsonNode mine = find(projects, active);
        assertThat(mine.path("name").asText()).isEqualTo("Bo nhan dien quan");
        assertThat(mine.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(mine.path("approvedDesigns")).hasSize(1);
        assertThat(mine.path("approvedDesigns").get(0).path("id").asText()).isEqualTo(design.toString());
        assertThat(mine.path("approvedDesigns").get(0).path("customerSku").asText()).isEqualTo(issued.sku());

        JsonNode all = data(http.asRole(Role.SALES_STAFF, owner, get(path()).param("includeArchived", "true"))
                .andExpect(status().isOk()));
        assertThat(ids(all)).contains(active.toString(), archived.toString());
    }

    @Test
    @DisplayName("16 BR-16: another salesperson reads 404 CUSTOMER_NOT_FOUND; a portal account 403")
    void onlyWhoeverActsForTheCustomer() throws Exception {
        project("Du an", "ACTIVE");
        http.asRole(Role.SALES_STAFF, people.staff("SALES_STAFF"), get(path())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        http.asCustomer(account, get(path())).andExpect(status().isForbidden());
    }

    private String path() {
        return "/api/v1/customers/" + customer + "/design-projects";
    }

    private UUID project(String name, String status) {
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at, archived_at)
                VALUES (?, ?, ?, ?, ?, NOW(), CASE WHEN ? = 'ARCHIVED' THEN NOW() END)""", project, customer, account,
                name, status, status));
        return project;
    }

    private static List<String> ids(JsonNode projects) {
        List<String> ids = new ArrayList<>();
        projects.forEach(p -> ids.add(p.path("id").asText()));
        return ids;
    }

    private static JsonNode find(JsonNode projects, UUID id) {
        for (JsonNode p : projects) {
            if (p.path("id").asText().equals(id.toString())) {
                return p;
            }
        }
        throw new AssertionError("project " + id + " not listed");
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }
}
