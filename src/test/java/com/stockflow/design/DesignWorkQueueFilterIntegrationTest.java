package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.ApprovedPrint;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens §C-Q in the design module (Q-4): the sales staff's project quote request inbox, kept to the customers the
 * caller owns or covers today ({@code responsibleToMe}, QUYET-DINH B4) and split into the requests Sales can quote now
 * ({@code ready=true}) and those waiting for a design ({@code ready=false}), over HTTP with the real security chain.
 *
 * <p>Who asks, as in {@code OrderWorkQueueFilterIntegrationTest}: the owner of {@code mine}, a stand-in whose cover is
 * in force today, a former stand-in whose cover ended, another salesperson (owner of {@code theirs}), and a Sales
 * Manager, who answers for no customer in particular. A manager's 200 with an empty page shows the service answered
 * without the query: the query refuses an empty set of customers.</p>
 *
 * <p>Without {@code responsibleToMe} the inbox is still scoped (owner decision 2026-12-14): a salesperson lists the
 * requests of the customers they may act for - owned, covered, or with no working owner - and is answered 404 on another
 * salesperson's customer's request when closing it or drawing a quote from it; a Sales Manager lists every customer's.</p>
 *
 * <p>The designs, projects and requests are written as the design module leaves them, by SQL (as
 * {@code QuoteFromRequestIntegrationTest} does): a design APPROVED or still PENDING_REVIEW, in a project. The Q-3 list
 * of a single design's requests went with them (owner decision 2026-12-01: a quote is asked only per project).</p>
 */
@SecuredProductionReceiptTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesignWorkQueueFilterIntegrationTest {

    private static final String PROJECT = "/api/v1/design-project-quote-requests";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;

    private SecuredMvc http;

    private UUID owner;
    private UUID standIn;
    private UUID formerStandIn;
    private UUID otherSale;
    private UUID manager;

    private UUID projectReady;
    private UUID projectWaiting;
    private UUID theirProjectWaiting;
    private UUID unownedRequest;
    private UUID theirs;

    @BeforeAll
    void world() {
        LocalDate today = BusinessCalendar.date(clock.instant());
        SalesOwners people = new SalesOwners(context);
        owner = people.salesperson();
        standIn = people.salesperson();
        formerStandIn = people.salesperson();
        otherSale = people.salesperson();
        manager = people.account("SALES_MANAGER");
        UUID mine = customer();
        theirs = customer();
        UUID unowned = customer();
        people.own(mine, owner);
        people.own(theirs, otherSale);
        people.cover(owner, standIn, today);
        sql("""
                INSERT INTO identity.staff_cover (id, user_id, cover_user_id, from_date, to_date, reason, status,
                                                  arranged_by, version, created_at)
                VALUES (?, ?, ?, ?, ?, 'test', 'ACTIVE', ?, 0, NOW())""", Identifiers.newId(), owner, formerStandIn,
                today.minusDays(5), today.minusDays(3), owner);
        UUID account = people.account("CUSTOMER");

        // Q-4: a project whose every design is approved (approvedCount == lineCount), one with a design still
        // waiting, and the other Sale's with a design waiting.
        UUID ready = project(mine, account);
        projectReady = projectRequest(ready, account, design(mine, account, "APPROVED", ready),
                design(mine, account, "APPROVED", ready));
        UUID waiting = project(mine, account);
        projectWaiting = projectRequest(waiting, account, design(mine, account, "APPROVED", waiting),
                design(mine, account, "PENDING_REVIEW", waiting));
        UUID theirProject = project(theirs, account);
        theirProjectWaiting = projectRequest(theirProject, account,
                design(theirs, account, "PENDING_REVIEW", theirProject));
        UUID unownedProject = project(unowned, account);
        unownedRequest = projectRequest(unownedProject, account,
                design(unowned, account, "APPROVED", unownedProject));
    }

    @BeforeEach
    void signIn() {
        http = new SecuredMvc(mvc, decoder);
    }

    @Test
    @DisplayName("Q-4 design project quote requests responsibleToMe: the owner and the stand-in in force see the "
            + "owner's customer's requests, the stand-in whose cover ended and the other Sale do not, a manager sees "
            + "none")
    void projectRequestsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        Set<String> ours = ids(projectReady, projectWaiting);

        assertThat(rows(Role.SALES_STAFF, owner, PROJECT, mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, PROJECT, mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, PROJECT, mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, PROJECT, mine())).isEqualTo(ids(theirProjectWaiting));
        assertThat(rows(Role.SALES_MANAGER, manager, PROJECT, mine())).isEmpty();
    }

    @Test
    @DisplayName("Q-4 ready=true keeps the requests whose every design is approved (approvedCount == lineCount), "
            + "ready=false those with a design still waiting - as the rows' own counts say")
    void projectRequestsReadyIsApprovedCountEqualsLineCount() throws Exception {
        JsonNode ready = page(Role.SALES_STAFF, owner, PROJECT, Map.of("ready", List.of("true"),
                "responsibleToMe", List.of("true")), 0, 200).path("items");
        assertThat(ids(ready)).isEqualTo(ids(projectReady));
        ready.forEach(row -> assertThat(row.path("approvedCount").asInt()).isEqualTo(row.path("lineCount").asInt()));

        JsonNode waiting = page(Role.SALES_STAFF, owner, PROJECT, Map.of("ready", List.of("false"),
                "responsibleToMe", List.of("true")), 0, 200).path("items");
        assertThat(ids(waiting)).isEqualTo(ids(projectWaiting));
        waiting.forEach(row -> assertThat(row.path("approvedCount").asInt())
                .isLessThan(row.path("lineCount").asInt()));
        assertThat(rows(Role.SALES_STAFF, otherSale, PROJECT, Map.of("ready", List.of("false"),
                "responsibleToMe", List.of("true")))).isEqualTo(ids(theirProjectWaiting));
    }

    @Test
    @DisplayName("Q-4 tiles - count equals list: status=OPEN&ready=true|false&responsibleToMe=true")
    void requestTilesCountEqualsList() throws Exception {
        Map<String, List<String>> openReady = Map.of("status", List.of("OPEN"), "ready", List.of("true"),
                "responsibleToMe", List.of("true"));
        Map<String, List<String>> openWaiting = Map.of("status", List.of("OPEN"), "ready", List.of("false"),
                "responsibleToMe", List.of("true"));

        assertTile(owner, PROJECT, openReady, ids(projectReady));
        assertTile(owner, PROJECT, openWaiting, ids(projectWaiting));
        assertTile(otherSale, PROJECT, openWaiting, ids(theirProjectWaiting));
    }

    @Test
    @DisplayName("Owner decision 2026-12-14: without responsibleToMe a salesperson lists their own and unowned "
            + "customers' requests, never another salesperson's; a Sales Manager lists all; the total counts the scope")
    void projectRequestsAreScopedByTheSalesReach() throws Exception {
        Map<String, List<String>> all = Map.of();

        Set<String> ownerSees = rows(Role.SALES_STAFF, owner, PROJECT, all);
        assertThat(ownerSees).contains(projectReady.toString(), projectWaiting.toString(), unownedRequest.toString())
                .doesNotContain(theirProjectWaiting.toString());
        assertThat(rows(Role.SALES_STAFF, standIn, PROJECT, all)).contains(projectReady.toString())
                .doesNotContain(theirProjectWaiting.toString());
        Set<String> otherSees = rows(Role.SALES_STAFF, otherSale, PROJECT, all);
        assertThat(otherSees).contains(theirProjectWaiting.toString(), unownedRequest.toString())
                .doesNotContain(projectReady.toString(), projectWaiting.toString());
        assertThat(rows(Role.SALES_MANAGER, manager, PROJECT, all)).contains(projectReady.toString(),
                projectWaiting.toString(), theirProjectWaiting.toString(), unownedRequest.toString());

        // The page total is counted after the scope, not before: the first page of one says how many were listed.
        assertThat(page(Role.SALES_STAFF, owner, PROJECT, all, 0, 1).path("totalElements").asLong())
                .isEqualTo(ownerSees.size());
        assertThat(page(Role.SALES_STAFF, otherSale, PROJECT, all, 0, 1).path("totalElements").asLong())
                .isEqualTo(otherSees.size());
        // Asking for another salesperson's customer by name lists nothing either.
        JsonNode named = page(Role.SALES_STAFF, owner, PROJECT, Map.of("customerId", List.of(theirs.toString())),
                0, 20);
        assertThat(named.path("totalElements").asLong()).isZero();
        assertThat(named.path("items")).isEmpty();
        assertThat(page(Role.SALES_MANAGER, manager, PROJECT, Map.of("customerId", List.of(theirs.toString())), 0, 20)
                .path("totalElements").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("Owner decision 2026-12-14: closing or answering another salesperson's customer's request "
            + "is 404, and the request stays open")
    void actionsOnARequestOutsideTheReachAre404() throws Exception {
        http.asRole(Role.SALES_STAFF, owner, post(PROJECT + "/" + theirProjectWaiting + "/closure")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Khong phai khach cua toi\"}"))
                .andExpect(status().isNotFound());
        // Answering it is confirming a pricing request from it (ADR-0022): its form is not there for them either.
        http.asRole(Role.SALES_STAFF, owner, get("/api/v1/pricing-requests/prefill")
                        .param("quoteRequestId", theirProjectWaiting.toString()))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT status FROM design.design_project_quote_request WHERE id = ?",
                String.class, theirProjectWaiting)).isEqualTo("OPEN");
    }

    // ---------------------------------------------------------------------------------------------- reading

    private static Map<String, List<String>> mine() {
        return Map.of("responsibleToMe", List.of("true"));
    }

    private static Set<String> ids(UUID... ids) {
        Set<String> all = new LinkedHashSet<>();
        for (UUID id : ids) {
            all.add(id.toString());
        }
        return all;
    }

    private static Set<String> ids(JsonNode items) {
        Set<String> all = new LinkedHashSet<>();
        items.forEach(item -> all.add(item.path("id").asText()));
        return all;
    }

    private void assertTile(UUID user, String path, Map<String, List<String>> params, Set<String> expected)
            throws Exception {
        Set<String> listed = rows(Role.SALES_STAFF, user, path, params);
        assertThat(listed).as(path + " " + params).isEqualTo(expected);
        assertThat(page(Role.SALES_STAFF, user, path, params, 0, 1).path("totalElements").asLong())
                .as("count of " + path + " " + params).isEqualTo(listed.size());
    }

    private Set<String> rows(Role role, UUID user, String path, Map<String, List<String>> params) throws Exception {
        Set<String> found = new LinkedHashSet<>();
        int page = 0;
        JsonNode data;
        do {
            data = page(role, user, path, params, page++, 200);
            found.addAll(ids(data.path("items")));
        } while (data.path("hasNext").asBoolean());
        return found;
    }

    private JsonNode page(Role role, UUID user, String path, Map<String, List<String>> params, int page, int size)
            throws Exception {
        MockHttpServletRequestBuilder request = get(path).param("page", String.valueOf(page))
                .param("size", String.valueOf(size));
        params.forEach((name, values) -> request.param(name, values.toArray(String[]::new)));
        String body = http.asRole(role, user, request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data");
    }

    // ---------------------------------------------------------------------------------------------- the world

    private UUID customer() {
        return tx.execute(s -> ReferenceRows.customer(entityManager));
    }

    private UUID design(UUID customerId, UUID account, String status, UUID projectId) {
        UUID id = Identifiers.newId();
        UUID project = projectId != null ? projectId
                : tx.execute(s -> ReferenceRows.designProject(entityManager, customerId));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                        current_artifacts, name, project_id)
                    VALUES (?, ?, ?, ?, ?, NOW(), '{}'::jsonb, 'Coc logo', ?)""", id, customerId, DemoData.PRODUCT_CUP,
                    account, status, project);
            if ("PENDING_REVIEW".equals(status)) {
                // Waiting for the coordinator, Sales forwarded it (design-3d-print plan §11): checked at commit.
                ApprovedPrint.forwarded(jdbc, id);
            }
        });
        return id;
    }

    private UUID project(UUID customerId, UUID account) {
        UUID id = Identifiers.newId();
        sql("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien', 'ACTIVE', NOW())""", id, customerId, account);
        return id;
    }

    private UUID projectRequest(UUID project, UUID account, UUID... designs) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, status, created_at)
                    VALUES (?, ?, ?, 'OPEN', NOW())""", id, project, account);
            for (UUID design : designs) {
                jdbc.update("INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons)"
                        + " VALUES (?, ?, 20)", id, design);
            }
        });
        return id;
    }

    /** Hikari runs without auto-commit: a write outside a transaction would be rolled back. */
    private void sql(String statement, Object... values) {
        tx.executeWithoutResult(s -> jdbc.update(statement, values));
    }
}
