package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.QuoteShippingFeeEstimateService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SendableQuotes;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The progress of a quote request end to end (B4.1; KE-HOACH 8.1; THIET-KE k.6), over HTTP with security on: the
 * seven steps as the designs are reviewed, the SKUs priced, the quote drawn, sent and accepted, with who holds each,
 * since when and whether it is overdue; the customer's five steps with no word of cost; who may read which; and a
 * fixed number of statements whatever the number of designs.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000", ThreadStatements.PROPERTY})
class QuoteRequestProgressIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired Quotes quotes;
    @Autowired QuoteShippingFeeEstimateService budgets;
    @Autowired CustomerService customers;

    private SecuredMvc http;
    private UUID owner;
    private UUID account;
    private UUID customer;
    private LocalDate wanted;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        SalesOwners owners = new SalesOwners(context);
        owner = owners.salesperson();
        account = new StaffFixtures(jdbc, tx, entityManager).staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        owners.own(customer, owner);
        wanted = LocalDate.now(BusinessCalendar.ZONE).plusDays(30);
    }

    @Test
    @DisplayName("From a design with Sales to the customer's acceptance: every step's state, holder, since and "
            + "overdue as it moves; the customer's version follows with no cost word and no name")
    void stepsFromDesignsToTheAnswer() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued c = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CostSheetRows.cover(jdbc, tx, entityManager, a.sku());
        UUID designC = CustomerSkuRows.designOf(jdbc, c);
        Instant submitted = Instant.now().minus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS);
        UUID project = project();
        Map<UUID, Integer> lines = new LinkedHashMap<>();
        lines.put(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40);
        lines.put(inProject(designC, project), 20);
        submit(designC, project, submitted);
        UUID request = projectRequest(project, lines);
        String ownerName = jdbc.queryForObject("SELECT COALESCE(full_name, username) FROM identity.app_user "
                + "WHERE id = ?", String.class, owner);

        // 1. A design waits for Sales.
        JsonNode staff = staff(request);
        assertThat(staff.path("steps")).hasSize(7);
        assertThat(keys(staff)).containsExactly("SALES_REVIEW", "TECHNICAL_REVIEW", "COSTING", "DRAFTING",
                "PRICE_REVIEW", "SENT", "CUSTOMER_ANSWER");
        assertStep(step(staff, "SALES_REVIEW"), "CURRENT", "SALES", 1, 2);
        assertThat(step(staff, "SALES_REVIEW").path("holder").path("userName").asText()).isEqualTo(ownerName);
        assertThat(instant(step(staff, "SALES_REVIEW").path("since"))).isEqualTo(submitted);
        assertStep(step(staff, "TECHNICAL_REVIEW"), "TODO", "PRODUCTION_COORDINATOR", 1, 2);
        assertStep(step(staff, "COSTING"), "TODO", "ACCOUNTANT", 1, 2);
        for (String later : List.of("DRAFTING", "PRICE_REVIEW", "SENT", "CUSTOMER_ANSWER")) {
            assertThat(step(staff, later).path("state").asText()).as(later).isEqualTo("TODO");
        }
        assertThat(absent(step(staff, "COSTING").path("holder").path("userName"))).isTrue();
        assertThat(absent(staff.path("quoteId"))).isTrue();
        assertThat(staff.path("requestStatus").asText()).isEqualTo("OPEN");
        JsonNode mine = mine(request);
        assertThat(keys(mine)).containsExactly("SALES_REVIEW", "TECHNICAL_REVIEW", "PREPARING_QUOTE", "SENT",
                "CUSTOMER_ANSWER");
        assertThat(step(mine, "SALES_REVIEW").path("state").asText()).isEqualTo("CURRENT");
        assertNoInternals(mine, ownerName);

        // 2. Sales forwarded it: the coordinator's, since the forwarding (read from its review round).
        Instant forwarded = submitted.plus(Duration.ofMinutes(30));
        forward(designC, forwarded);
        staff = staff(request);
        assertStep(step(staff, "SALES_REVIEW"), "DONE", "SALES", 2, 2);
        assertStep(step(staff, "TECHNICAL_REVIEW"), "CURRENT", "PRODUCTION_COORDINATOR", 1, 2);
        assertThat(instant(step(staff, "TECHNICAL_REVIEW").path("since"))).isEqualTo(forwarded);
        assertThat(absent(step(staff, "SALES_REVIEW").path("since"))).isTrue();

        // 3. Approved, its pricing request past due: the Accountant's, overdue.
        Instant approvedAt = Instant.now().minus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        approve(designC, approvedAt);
        openCostRequest(c.sku(), approvedAt, Instant.now().minus(Duration.ofMinutes(1)));
        staff = staff(request);
        assertStep(step(staff, "TECHNICAL_REVIEW"), "DONE", "PRODUCTION_COORDINATOR", 2, 2);
        assertStep(step(staff, "COSTING"), "CURRENT", "ACCOUNTANT", 1, 2);
        assertThat(step(staff, "COSTING").path("overdue").asBoolean()).isTrue();
        assertThat(instant(step(staff, "COSTING").path("since"))).isEqualTo(approvedAt);
        assertThat(step(staff, "DRAFTING").path("state").asText()).isEqualTo("TODO");
        mine = mine(request);
        JsonNode preparing = step(mine, "PREPARING_QUOTE");
        assertThat(preparing.path("state").asText()).isEqualTo("CURRENT");
        assertThat(preparing.path("phase").asText()).isEqualTo("PRICING");
        assertThat(preparing.path("holder").path("role").asText()).isEqualTo("SALES");
        assertThat(preparing.path("overdue").asBoolean()).as("the customer is not shown the company late (LUONG 5)")
                .isFalse();
        assertNoInternals(mine, ownerName);

        // 4. Priced: Sales draft it.
        CostSheetRows.cover(jdbc, tx, entityManager, c.sku());
        staff = staff(request);
        assertStep(step(staff, "COSTING"), "DONE", "ACCOUNTANT", 2, 2);
        assertThat(step(staff, "DRAFTING").path("state").asText()).isEqualTo("CURRENT");
        assertThat(step(staff, "DRAFTING").path("holder").path("userName").asText()).isEqualTo(ownerName);
        assertThat(absent(step(staff, "DRAFTING").path("since"))).as("since the last sheet").isFalse();

        // 5. The quote drawn: Sales still draft; the customer is not shown a first draft.
        JsonNode drawn = data(http.asRole(Role.SALES_STAFF, owner,
                post("/api/v1/design-project-quote-requests/" + request + "/quote")).andExpect(status().isCreated()));
        UUID quoteId = UUID.fromString(drawn.path("id").asText());
        staff = staff(request);
        assertThat(staff.path("quoteId").asText()).isEqualTo(quoteId.toString());
        assertThat(staff.path("quoteStatus").asText()).isEqualTo("DRAFT");
        assertThat(staff.path("requestStatus").asText()).isEqualTo("CLOSED");
        assertThat(step(staff, "DRAFTING").path("state").asText()).isEqualTo("CURRENT");
        mine = mine(request);
        assertThat(absent(mine.path("quoteId"))).isTrue();
        assertThat(absent(mine.path("quoteNumber"))).isTrue();
        assertThat(step(mine, "PREPARING_QUOTE").path("phase").asText()).isEqualTo("DRAFTING");

        // 6. Sent: the customer holds it; the price review was not needed.
        CurrentUser sales = SalesOwners.caller(owner, Role.SALES_STAFF);
        Quotes.QuoteView draft = quotes.get(sales, quoteId);
        List<Quotes.Line> priced = new ArrayList<>();
        draft.lines().forEach(line -> priced.add(new Quotes.Line(line.sku(), line.cartons(),
                List.of(new Quotes.Tier(1, new BigDecimal("500000"))))));
        Quotes.QuoteView edited = quotes.edit(sales, quoteId, draft.version(), new Quotes.Draft(
                Instant.now().plus(Duration.ofDays(7)), null, priced));
        Quotes.QuoteView sent = new SendableQuotes(quotes, budgets, customers, jdbc, tx, entityManager).send(sales, quoteId, edited.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        staff = staff(request);
        assertThat(step(staff, "DRAFTING").path("state").asText()).isEqualTo("DONE");
        assertThat(step(staff, "PRICE_REVIEW").path("state").asText()).isEqualTo("SKIPPED");
        JsonNode sentStep = step(staff, "SENT");
        assertThat(sentStep.path("state").asText()).isEqualTo("CURRENT");
        assertThat(sentStep.path("holder").path("role").asText()).isEqualTo("CUSTOMER");
        assertThat(absent(sentStep.path("holder").path("userName"))).isTrue();
        assertThat(sentStep.path("overdue").asBoolean()).isFalse();
        assertThat(absent(sentStep.path("since"))).isFalse();
        mine = mine(request);
        assertThat(mine.path("quoteId").asText()).isEqualTo(quoteId.toString());
        assertThat(step(mine, "PREPARING_QUOTE").path("state").asText()).isEqualTo("DONE");
        assertThat(step(mine, "SENT").path("state").asText()).isEqualTo("CURRENT");
        assertNoInternals(mine, ownerName);

        // 7. Accepted: Sales act on it.
        CurrentUser portal = new CurrentUser(account, "portal-" + account, Set.of(Role.CUSTOMER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        quotes.accept(portal, quoteId, new Quotes.Acceptance(quotes.get(portal, quoteId).version(), Map.of()));
        staff = staff(request);
        assertThat(step(staff, "SENT").path("state").asText()).isEqualTo("DONE");
        JsonNode answer = step(staff, "CUSTOMER_ANSWER");
        assertThat(answer.path("state").asText()).isEqualTo("CURRENT");
        assertThat(answer.path("outcome").asText()).isEqualTo("ACCEPTED");
        assertThat(answer.path("holder").path("userName").asText()).isEqualTo(ownerName);
        assertThat(step(mine(request), "CUSTOMER_ANSWER").path("outcome").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("Who reads which: another salesperson 409, the Sales Manager 200; a customer is refused the "
            + "back-office version (403) and another customer's request (404); staff are refused /mine (403)")
    void whoReadsWhich() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, a), project), 10));
        String staffPath = "/api/v1/design-project-quote-requests/" + request + "/progress";
        String minePath = "/api/v1/design-project-quote-requests/mine/" + request + "/progress";

        SalesOwners owners = new SalesOwners(context);
        UUID other = owners.salesperson();
        http.asRole(Role.SALES_STAFF, other, get(staffPath)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        UUID manager = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER");
        http.asRole(Role.SALES_MANAGER, manager, get(staffPath)).andExpect(status().isOk());
        http.asRole(Role.SALES_STAFF, owner, get(staffPath)).andExpect(status().isOk());

        http.asCustomer(account, get(staffPath)).andExpect(status().isForbidden());
        http.asCustomer(account, get(minePath)).andExpect(status().isOk());
        http.asRole(Role.SALES_STAFF, owner, get(minePath)).andExpect(status().isForbidden());

        UUID otherAccount = new StaffFixtures(jdbc, tx, entityManager).staff("CUSTOMER");
        UUID otherCustomer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", otherAccount,
                otherCustomer));
        http.asCustomer(otherAccount, get(minePath)).andExpect(status().isNotFound());

        UUID nothing = Identifiers.newId();
        http.asRole(Role.SALES_STAFF, owner, get("/api/v1/design-project-quote-requests/" + nothing + "/progress"))
                .andExpect(status().isNotFound());
        http.asCustomer(account, get("/api/v1/design-project-quote-requests/mine/" + nothing + "/progress"))
                .andExpect(status().isNotFound());
        http.anonymous(get(staffPath)).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("A fixed number of statements whatever the number of designs (two vs six, a third waiting for the "
            + "coordinator in each), for Sales and for the customer")
    void fixedStatements() throws Exception {
        UUID small = requestOf(1, 1);
        UUID large = requestOf(4, 2);
        assertThat(statements("/api/v1/design-project-quote-requests/" + large + "/progress", false))
                .as("staff: six designs vs two")
                .isEqualTo(statements("/api/v1/design-project-quote-requests/" + small + "/progress", false));
        assertThat(statements("/api/v1/design-project-quote-requests/mine/" + large + "/progress", true))
                .as("customer: six designs vs two")
                .isEqualTo(statements("/api/v1/design-project-quote-requests/mine/" + small + "/progress", true));
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    /** A request of {@code approved} priced designs and {@code waiting} designs with the coordinator. */
    private UUID requestOf(int approved, int waiting) {
        UUID project = project();
        Map<UUID, Integer> lines = new LinkedHashMap<>();
        for (int i = 0; i < approved + waiting; i++) {
            CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
            UUID design = inProject(CustomerSkuRows.designOf(jdbc, issued), project);
            if (i < approved) {
                CostSheetRows.cover(jdbc, tx, entityManager, issued.sku());
            }
            lines.put(design, 10 + i);
        }
        UUID request = projectRequest(project, lines);
        lines.keySet().stream().skip(approved).forEach(design -> {
            submit(design, project, Instant.now().minus(Duration.ofHours(2)));
            forward(design, Instant.now().minus(Duration.ofHours(1)));
        });
        return request;
    }

    private long statements(String path, boolean asCustomer) throws Exception {
        read(path, asCustomer);
        ThreadStatements.reset();
        read(path, asCustomer);
        return ThreadStatements.count();
    }

    private void read(String path, boolean asCustomer) throws Exception {
        (asCustomer ? http.asCustomer(account, get(path)) : http.asRole(Role.SALES_STAFF, owner, get(path)))
                .andExpect(status().isOk());
    }

    private void assertNoInternals(JsonNode mine, String ownerName) {
        String text = mine.toString();
        String lower = text.toLowerCase(Locale.ROOT);
        assertThat(lower).doesNotContain("cost").doesNotContain("floor").doesNotContain("margin")
                .doesNotContain("accountant").doesNotContain("sales_manager").doesNotContain("username")
                .doesNotContain("price_review").doesNotContain("giá vốn").doesNotContain("sàn");
        assertThat(text).doesNotContain(ownerName);
    }

    private static void assertStep(JsonNode step, String state, String role, int done, int total) {
        assertThat(step.path("state").asText()).as(step.path("key").asText()).isEqualTo(state);
        assertThat(step.path("holder").path("role").asText()).isEqualTo(role);
        assertThat(step.path("done").asInt()).as(step.path("key").asText() + " done").isEqualTo(done);
        assertThat(step.path("total").asInt()).isEqualTo(total);
    }

    private static List<String> keys(JsonNode progress) {
        List<String> keys = new ArrayList<>();
        progress.path("steps").forEach(step -> keys.add(step.path("key").asText()));
        return keys;
    }

    private static JsonNode step(JsonNode progress, String key) {
        for (JsonNode step : progress.path("steps")) {
            if (key.equals(step.path("key").asText())) {
                return step;
            }
        }
        throw new AssertionError("no step " + key + " in " + progress);
    }

    /** Null, or left out of the answer (null fields are not written). */
    private static boolean absent(JsonNode node) {
        return node.isNull() || node.isMissingNode();
    }

    private static Instant instant(JsonNode node) {
        return Instant.parse(node.asText()).truncatedTo(ChronoUnit.SECONDS);
    }

    private JsonNode staff(UUID request) throws Exception {
        return data(http.asRole(Role.SALES_STAFF, owner,
                get("/api/v1/design-project-quote-requests/" + request + "/progress")).andExpect(status().isOk()));
    }

    private JsonNode mine(UUID request) throws Exception {
        return data(http.asCustomer(account, get("/api/v1/design-project-quote-requests/mine/" + request
                + "/progress")).andExpect(status().isOk()));
    }

    /** The customer submitted the design at {@code at}: a review round row waiting for Sales, as the step writes it. */
    private void submit(UUID design, UUID project, Instant at) {
        UUID round = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at,
                        image_rights_terms, version, created_at)
                    VALUES (?, ?, ?, ?, 'IMAGE-RIGHTS/1', 0, NOW())""", round, project, account, Timestamp.from(at));
            jdbc.update("INSERT INTO design.design_review_round_design (round_id, draft_id) VALUES (?, ?)", round,
                    design);
            jdbc.update("UPDATE design.design_draft SET status = 'SALES_REVIEW', review_requested_at = ? WHERE id = ?",
                    Timestamp.from(at), design);
        });
    }

    /** Sales forwarded the design to the coordinator at {@code at}. */
    private void forward(UUID design, Instant at) {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE design.design_review_round_design SET sales_outcome = 'FORWARDED', sales_decided_at = ?,"
                    + " sales_decided_by = ? WHERE draft_id = ? AND outcome IS NULL", Timestamp.from(at), owner, design);
            jdbc.update("UPDATE design.design_draft SET status = 'PENDING_REVIEW' WHERE id = ?", design);
        });
    }

    /** The coordinator approved the design at {@code at}. */
    private void approve(UUID design, Instant at) {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE design.design_review_round_design SET outcome = 'APPROVED', decided_at = ? "
                    + "WHERE draft_id = ? AND outcome IS NULL", Timestamp.from(at), design);
            jdbc.update("UPDATE design.design_draft SET status = 'APPROVED', reviewed_at = ? WHERE id = ?",
                    Timestamp.from(at), design);
        });
    }

    /** A pricing request Sales asked for, open since {@code openedAt}, due at {@code dueAt}. */
    private void openCostRequest(String sku, Instant openedAt, Instant dueAt) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at, due_at,
                        version, created_at)
                    SELECT ?, c.id, c.sku, c.customer_id, 'OPEN', ?, ?, 0, NOW() FROM product.customer_skus c
                     WHERE c.sku = ?""", id, Timestamp.from(openedAt), Timestamp.from(dueAt), sku);
            jdbc.update("""
                    INSERT INTO ordering.cost_request_source (id, cost_request_id, kind, cartons, requested_by,
                        requested_at, version, created_at)
                    VALUES (?, ?, 'SALES_ASK', '{20}', ?, ?, 0, NOW())""", Identifiers.newId(), id, owner,
                    Timestamp.from(openedAt));
        });
    }

    private UUID project() {
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, customer, account));
        return project;
    }

    private UUID inProject(UUID design, UUID project) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?", project,
                design));
        return design;
    }

    private UUID projectRequest(UUID project, Map<UUID, Integer> cartons) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by,
                        desired_delivery_date, status, created_at)
                    VALUES (?, ?, ?, ?, 'OPEN', NOW())""", id, project, account, wanted);
            cartons.forEach((design, n) -> jdbc.update("INSERT INTO design.design_project_quote_request_line"
                    + " (request_id, draft_id, cartons) VALUES (?, ?, ?)", id, design, n));
        });
        return id;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }
}
