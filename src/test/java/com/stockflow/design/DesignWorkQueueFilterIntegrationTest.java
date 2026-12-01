package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens §C-Q in the design module (Q-3, Q-4): the sales staff's quote request inbox, kept to the customers the
 * caller owns or covers today ({@code responsibleToMe}, QUYET-DINH B4) and split into the requests Sales can quote now
 * ({@code ready=true}) and those waiting for a design ({@code ready=false}), over HTTP with the real security chain.
 *
 * <p>Who asks, as in {@code OrderWorkQueueFilterIntegrationTest}: the owner of {@code mine}, a stand-in whose cover is
 * in force today, a former stand-in whose cover ended, another salesperson (owner of {@code theirs}), and a Sales
 * Manager, who answers for no customer in particular. A manager's 200 with an empty page shows the service answered
 * without the query: the query refuses an empty set of customers.</p>
 *
 * <p>The designs, projects and requests are written as the design module leaves them, by SQL (as
 * {@code QuoteFromRequestIntegrationTest} does): a design APPROVED or still PENDING_REVIEW, in a project or alone.</p>
 */
@SecuredProductionReceiptTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesignWorkQueueFilterIntegrationTest {

    private static final String SINGLE = "/api/v1/design-quote-requests";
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

    private UUID singleReady;
    private UUID singleWaiting;
    private UUID singleClosed;
    private UUID theirSingleReady;
    private UUID projectReady;
    private UUID projectWaiting;
    private UUID theirProjectWaiting;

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
        UUID theirs = customer();
        people.own(mine, owner);
        people.own(theirs, otherSale);
        people.cover(owner, standIn, today);
        sql("""
                INSERT INTO identity.staff_cover (id, user_id, cover_user_id, from_date, to_date, reason, status,
                                                  arranged_by, version, created_at)
                VALUES (?, ?, ?, ?, ?, 'test', 'ACTIVE', ?, 0, NOW())""", Identifiers.newId(), owner, formerStandIn,
                today.minusDays(5), today.minusDays(3), owner);
        UUID account = people.account("CUSTOMER");

        // Q-3: a single design's request on an approved design, one on a design still waiting for review, one
        // already answered, and the other Sale's.
        singleReady = singleRequest(design(mine, account, "APPROVED", null), account, "OPEN");
        singleWaiting = singleRequest(design(mine, account, "PENDING_REVIEW", null), account, "OPEN");
        singleClosed = singleRequest(design(mine, account, "APPROVED", null), account, "CLOSED");
        theirSingleReady = singleRequest(design(theirs, account, "APPROVED", null), account, "OPEN");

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
    }

    @BeforeEach
    void signIn() {
        http = new SecuredMvc(mvc, decoder);
    }

    @Test
    @DisplayName("Q-3 design quote requests responsibleToMe: the owner and the stand-in in force see the owner's "
            + "customer's requests, the stand-in whose cover ended and the other Sale do not, a manager sees none")
    void singleRequestsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        Set<String> ours = ids(singleReady, singleWaiting, singleClosed);

        assertThat(rows(Role.SALES_STAFF, owner, SINGLE, mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, SINGLE, mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, SINGLE, mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, SINGLE, mine())).isEqualTo(ids(theirSingleReady));
        assertThat(rows(Role.SALES_MANAGER, manager, SINGLE, mine())).isEmpty();
    }

    @Test
    @DisplayName("Q-3 ready=true keeps the requests on an APPROVED design, ready=false those whose design is not "
            + "approved yet")
    void singleRequestsReadySplitsOnTheDesignApproval() throws Exception {
        assertThat(rows(Role.SALES_STAFF, owner, SINGLE, Map.of("ready", List.of("true"),
                "responsibleToMe", List.of("true")))).isEqualTo(ids(singleReady, singleClosed));
        assertThat(rows(Role.SALES_STAFF, owner, SINGLE, Map.of("ready", List.of("false"),
                "responsibleToMe", List.of("true")))).isEqualTo(ids(singleWaiting));
        assertThat(rows(Role.SALES_STAFF, otherSale, SINGLE, Map.of("ready", List.of("false"),
                "responsibleToMe", List.of("true")))).isEmpty();
        assertThat(rows(Role.SALES_STAFF, standIn, SINGLE, Map.of("ready", List.of("true"),
                "responsibleToMe", List.of("true")))).isEqualTo(ids(singleReady, singleClosed));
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
    @DisplayName("Q-3, Q-4 tiles - count equals list: status=OPEN&ready=true|false&responsibleToMe=true on both lists")
    void requestTilesCountEqualsList() throws Exception {
        Map<String, List<String>> openReady = Map.of("status", List.of("OPEN"), "ready", List.of("true"),
                "responsibleToMe", List.of("true"));
        Map<String, List<String>> openWaiting = Map.of("status", List.of("OPEN"), "ready", List.of("false"),
                "responsibleToMe", List.of("true"));

        assertTile(owner, SINGLE, openReady, ids(singleReady));
        assertTile(owner, SINGLE, openWaiting, ids(singleWaiting));
        assertTile(owner, PROJECT, openReady, ids(projectReady));
        assertTile(owner, PROJECT, openWaiting, ids(projectWaiting));
        assertTile(otherSale, SINGLE, openReady, ids(theirSingleReady));
        assertTile(otherSale, PROJECT, openWaiting, ids(theirProjectWaiting));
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
        sql("""
                INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                    current_artifacts, name, project_id)
                VALUES (?, ?, ?, ?, ?, NOW(), '{}'::jsonb, 'Coc logo', ?)""", id, customerId, DemoData.PRODUCT_CUP,
                account, status, projectId != null ? projectId
                        : tx.execute(s -> ReferenceRows.designProject(entityManager, customerId)));
        return id;
    }

    private UUID singleRequest(UUID design, UUID account, String status) {
        UUID id = Identifiers.newId();
        sql("""
                INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, status, closed_at,
                    created_at)
                VALUES (?, ?, ?, 40, ?, CASE WHEN ? = 'CLOSED' THEN NOW() END, NOW())""", id, design, account,
                status, status);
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
