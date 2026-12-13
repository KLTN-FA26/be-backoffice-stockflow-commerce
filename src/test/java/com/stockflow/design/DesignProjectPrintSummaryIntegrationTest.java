package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.support.ApprovedPrint;
import com.stockflow.support.ConfirmedDesigns;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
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
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 3.8: the coordinator's print summary of a project over HTTP - an approved design with its confirmed colours, a
 * design waiting for review with its machine count, flags and source file, summed by method; a draft and a design
 * waiting for Sales only counted, never named; guarded like the review queue. Runs in the context of the other secured read-model tests.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class DesignProjectPrintSummaryIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired FileStorage storage;

    private SecuredMvc http;
    private UUID coordinator;
    private UUID sales;
    private UUID project;
    private UUID approved;
    private UUID waiting;
    private UUID drawing;
    private UUID withSales;

    @BeforeEach
    void aProjectOfTwoDesigns() throws Exception {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        coordinator = people.staff("PRODUCTION_COORDINATOR");
        sales = people.staff("SALES_STAFF");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        approved = draftOf(ConfirmedDesigns.confirmed(storage, jdbc, tx, entityManager, customer).snapshotId());
        waiting = draftOf(ConfirmedDesigns.confirmed(storage, jdbc, tx, entityManager, customer).snapshotId());
        project = jdbc.queryForObject("SELECT project_id FROM design.design_draft WHERE id = ?", UUID.class, approved);
        tx.executeWithoutResult(s -> {
            // A source file while still a draft (tg_design_source_file_draft), then the two moves.
            jdbc.update("""
                    INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name,
                        content_type, size_bytes, checksum, created_at)
                    VALUES (?, ?, 'PDF', 'design-sources/2026/12/x.pdf', 'logo.pdf', 'application/pdf', 10, ?, NOW())""",
                    waiting, Identifiers.newId(), "b".repeat(64));
            jdbc.update("UPDATE design.design_draft SET current_artifacts = jsonb_build_object('PRINT_READY', "
                    + "(SELECT a.id FROM design.design_artifact a WHERE a.draft_id = ? LIMIT 1)) WHERE id = ?",
                    approved, approved);
            // Designs of the form before the studio (no template), so neither carries a print choice of its own: the
            // approved one is printed as its snapshot froze it (ApprovedPrint: screen, one side, 2 on 2).
            jdbc.update("UPDATE design.design_draft SET status = 'APPROVED', reviewed_by = ?, reviewed_at = NOW() "
                    + "WHERE id = ?", coordinator, approved);
            // Waiting for the coordinator: the customer (the project's owner) submitted it, Sales forwarded it in a
            // round (tg_design_draft_review_step); the round names its submitter.
            jdbc.update("UPDATE design.design_draft d SET owner_user_id = p.owner_user_id FROM design.design_project p "
                    + "WHERE p.id = d.project_id AND d.id = ?", waiting);
            ApprovedPrint.forwarded(jdbc, waiting);
            jdbc.update("UPDATE design.design_draft SET status = 'PENDING_REVIEW', review_requested_at = NOW(), "
                    + "counted_colours = 3, review_flags = "
                    + "'[{\"rule\":\"COLOURS_OVER_LIMIT\",\"message\":\"x\",\"values\":{}},"
                    + "{\"rule\":\"THIN_LINE\",\"message\":\"y\",\"values\":{}}]'::jsonb WHERE id = ?", waiting);
        });
        // One the customer is still drawing and one waiting for Sales: counted for the coordinator, nothing read.
        drawing = draftIn(customer, "Bản đang vẽ");
        withSales = draftIn(customer, "Bản chờ Sale");
        tx.executeWithoutResult(s -> {
            ApprovedPrint.waitingForSales(jdbc, withSales);
            jdbc.update("UPDATE design.design_draft SET status = 'SALES_REVIEW', review_requested_at = NOW(), "
                    + "counted_colours = 1, review_flags = '[]'::jsonb WHERE id = ?", withSales);
        });
    }

    private UUID draftIn(UUID customer, String name) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO design.design_draft (id, customer_id, product_id, name, "
                + "status, created_at, current_artifacts, project_id, owner_user_id) SELECT ?, ?, ?, ?, 'DRAFT', NOW(), "
                + "'{}'::jsonb, p.id, p.owner_user_id FROM design.design_project p WHERE p.id = ?",
                id, customer, DemoData.PRODUCT_CUP, name, project));
        return id;
    }

    private UUID draftOf(UUID snapshot) {
        return jdbc.queryForObject("SELECT draft_id FROM design.design_snapshot WHERE id = ?", UUID.class, snapshot);
    }

    private JsonNode summary(Role role, UUID user) throws Exception {
        return json.readTree(http.asRole(role, user, get("/api/v1/design-projects/" + project + "/print-summary"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    @Test
    @DisplayName("each design with its stage, method, colours, flags and files; the same summed by method")
    void theCoordinatorReadsTheProjectsPrintFacts() throws Exception {
        JsonNode data = summary(Role.PRODUCTION_COORDINATOR, coordinator);
        assertThat(data.path("projectId").asText()).isEqualTo(project.toString());

        // Only what reached the coordinator is detailed; the rest is a count, nothing named.
        assertThat(data.path("designs")).extracting(d -> d.path("designId").asText())
                .containsExactlyInAnyOrder(approved.toString(), waiting.toString());
        assertThat(data.path("withCustomer").asInt()).isEqualTo(1);
        assertThat(data.path("waitingForSales").asInt()).isEqualTo(1);
        assertThat(data.toString()).doesNotContain(drawing.toString()).doesNotContain(withSales.toString())
                .doesNotContain("Bản đang vẽ").doesNotContain("Bản chờ Sale");

        JsonNode first = byId(data, approved);
        assertThat(first.path("status").asText()).isEqualTo("APPROVED");
        assertThat(first.path("stage").asText()).isEqualTo("APPROVED");
        assertThat(first.path("methodCode").asText()).isEqualTo("SCREEN");
        assertThat(first.path("methodName").asText()).isNotBlank();
        assertThat(first.path("layout").asText()).isEqualTo("ONE_SIDE");
        assertThat(first.path("confirmedColourCount").asInt()).as("ApprovedPrint: 2 on 2").isEqualTo(2);
        assertThat(first.path("confirmedPlateCount").asInt()).isEqualTo(2);
        assertThat(first.path("fileRoles")).extracting(JsonNode::asText).containsExactly("PRINT_READY");
        assertThat(first.path("sourceFileCount").asInt()).isZero();

        JsonNode second = byId(data, waiting);
        assertThat(second.path("stage").asText()).isEqualTo("WAITING_FOR_REVIEW");
        assertThat(second.path("machineColourCount").asInt()).isEqualTo(3);
        assertThat(second.has("confirmedColourCount")).as("not approved: nothing confirmed").isFalse();
        assertThat(second.path("reviewFlagCount").asInt()).isEqualTo(2);
        assertThat(second.path("sourceFileCount").asInt()).isEqualTo(1);

        assertThat(second.has("methodCode")).as("no print choice yet").isFalse();

        assertThat(data.path("byMethod")).hasSize(2);
        JsonNode screen = data.path("byMethod").get(0);
        assertThat(screen.path("methodCode").asText()).isEqualTo("SCREEN");
        assertThat(screen.path("designs").asInt()).isEqualTo(1);
        assertThat(screen.path("byStage").path("APPROVED").asInt()).isEqualTo(1);
        assertThat(screen.path("byStage").path("WAITING_FOR_SALES").asInt()).isZero();
        JsonNode none = data.path("byMethod").get(1);
        assertThat(none.has("methodCode")).isFalse();
        assertThat(none.path("designs").asInt()).as("the counted-only designs are in no method total").isEqualTo(1);
        assertThat(none.path("byStage").path("WAITING_FOR_REVIEW").asInt()).isEqualTo(1);
        assertThat(none.path("byStage").path("WITH_CUSTOMER").asInt()).isZero();
        assertThat(none.path("reviewFlags").asInt()).isEqualTo(2);
        assertThat(none.path("sourceFiles").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("guarded like the review queue: Sales Staff are refused; an unknown project is 404")
    void guardedAndFound() throws Exception {
        http.asRole(Role.SALES_STAFF, sales, get("/api/v1/design-projects/" + project + "/print-summary"))
                .andExpect(status().isForbidden());
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator,
                get("/api/v1/design-projects/" + Identifiers.newId() + "/print-summary"))
                .andExpect(status().isNotFound());
    }

    private static JsonNode byId(JsonNode data, UUID designId) {
        for (JsonNode design : data.path("designs")) {
            if (design.path("designId").asText().equals(designId.toString())) {
                return design;
            }
        }
        throw new AssertionError("design " + designId + " not in the summary");
    }
}
