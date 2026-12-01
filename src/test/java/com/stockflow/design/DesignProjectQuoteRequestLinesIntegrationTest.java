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
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Adding designs to a project's quote request (owner decision 2026-12-01: the project's request is the only one;
 * {@code POST /design-projects/{id}/quote-request-lines}), over HTTP with the real security chain: an add keeps every
 * other line, opens a request only when none is open - or once a quote answered the last -, changes nothing when it asks
 * what the request already asks, and is refused for what the request may not name. The customer's edit of every line
 * names the version it read ({@code POST /design-projects/{id}/quote-requests}). Rows as the design module leaves them
 * ({@link CustomerSkuRows}); a submission asking a quote and the review's approval are {@code DesignProjectIntegrationTest}'s
 * subject.
 */
@SecuredIntegrationTest
class DesignProjectQuoteRequestLinesIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;

    private SecuredMvc http;
    private StaffFixtures people;
    private UUID sales;
    private UUID account;
    private UUID customer;
    private UUID project;
    private LocalDate wanted;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        people = new StaffFixtures(jdbc, tx, entityManager);
        sales = people.staff("SALES_STAFF");
        account = people.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        new SalesOwners(context).own(customer, sales);
        wanted = LocalDate.now(VIETNAM).plusDays(30);
        project = project();
    }

    @Test
    @DisplayName("B1: an add keeps every other line, takes the cartons asked now for a design already on it, keeps the "
            + "date unless one is given, and moves the version")
    void anAddKeepsTheOtherLines() throws Exception {
        UUID cup = approved(project);
        UUID mug = approved(project);

        JsonNode first = data(add(project, wanted, cup, 10).andExpect(status().isCreated()));
        String request = first.path("id").asText();
        assertThat(first.path("lines")).hasSize(1);
        assertThat(first.path("desiredDeliveryDate").asText()).isEqualTo(wanted.toString());
        long opened = first.path("version").asLong();

        JsonNode second = data(add(project, null, mug, 20).andExpect(status().isOk()));
        assertThat(second.path("id").asText()).isEqualTo(request);
        assertThat(cartonsOf(second)).containsExactlyInAnyOrderEntriesOf(Map.of(cup, 10, mug, 20));
        assertThat(second.path("desiredDeliveryDate").asText()).as("no date given: the request's own")
                .isEqualTo(wanted.toString());
        assertThat(second.path("version").asLong()).isGreaterThan(opened);
        assertThat(second.path("approvedCount").asInt()).isEqualTo(2);
        assertThat(second.path("lineCount").asInt()).isEqualTo(2);

        LocalDate later = wanted.plusDays(5);
        JsonNode third = data(add(project, later, cup, 12).andExpect(status().isOk()));
        assertThat(cartonsOf(third)).containsExactlyInAnyOrderEntriesOf(Map.of(cup, 12, mug, 20));
        assertThat(third.path("desiredDeliveryDate").asText()).isEqualTo(later.toString());

        // Asked as it stands: the request as it is, nothing written, nobody told.
        long history = projectEvents("PROJECT_QUOTE_REQUESTED");
        long decisions = decisions(cup);
        long told = published("com.stockflow.contracts.DesignProjectQuoteRequested", request);
        assertThat(told).as("each change told the sales staff").isEqualTo(3);
        JsonNode again = data(add(project, later, cup, 12).andExpect(status().isOk()));
        assertThat(again.path("version").asLong()).isEqualTo(third.path("version").asLong());
        assertThat(projectEvents("PROJECT_QUOTE_REQUESTED")).isEqualTo(history);
        assertThat(decisions(cup)).isEqualTo(decisions);
        assertThat(published("com.stockflow.contracts.DesignProjectQuoteRequested", request)).isEqualTo(told);
        assertThat(requests(project)).isEqualTo(1);
    }

    @Test
    @DisplayName("B1: once Sales drew the quote, the next add opens a new request over the designs added only")
    void afterTheQuoteTheNextAddOpensANewRequest() throws Exception {
        UUID cup = approved(project);
        UUID mug = approved(project);
        UUID request = UUID.fromString(data(add(project, wanted, cup, 10).andExpect(status().isCreated()))
                .path("id").asText());
        http.asRole(Role.SALES_STAFF, sales, post("/api/v1/design-project-quote-requests/" + request + "/quote"))
                .andExpect(status().isCreated());
        assertThat(requestStatus(request)).isEqualTo("CLOSED");

        JsonNode next = data(add(project, wanted, mug, 4).andExpect(status().isCreated()));
        assertThat(next.path("id").asText()).isNotEqualTo(request.toString());
        assertThat(cartonsOf(next)).containsExactlyEntriesOf(Map.of(mug, 4));
        assertThat(lineCount(request)).as("the quoted request keeps what was quoted").isEqualTo(1);
    }

    @Test
    @DisplayName("B1: the edit of every line naming the version it read: a line added since -> 409 CONFLICT, nothing "
            + "dropped; at the version now -> replaced; no version -> replaced as before")
    void anEditNamingAnOlderVersionDropsNothing() throws Exception {
        UUID cup = approved(project);
        UUID mug = approved(project);
        UUID bag = approved(project);
        JsonNode read = data(add(project, wanted, cup, 10, mug, 20).andExpect(status().isCreated()));
        String request = read.path("id").asText();
        // Another tab adds the bag.
        long now = data(add(project, null, bag, 5).andExpect(status().isOk())).path("version").asLong();

        edit(project, request, read.path("version").asLong(), cup, 10).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CONFLICT"));
        assertThat(lineCount(UUID.fromString(request))).isEqualTo(3);

        JsonNode edited = data(edit(project, request, now, cup, 10, bag, 5).andExpect(status().isOk()));
        assertThat(cartonsOf(edited)).containsExactlyInAnyOrderEntriesOf(Map.of(cup, 10, bag, 5));
        assertThat(edited.path("version").asLong()).isGreaterThan(now);

        JsonNode unversioned = data(edit(project, request, null, cup, 3).andExpect(status().isOk()));
        assertThat(cartonsOf(unversioned)).containsExactlyEntriesOf(Map.of(cup, 3));

        // A version goes with the request it was read from: versions count per request, and a request opened since
        // starts at 0 again - a bare number could match it and drop its lines.
        edit(project, null, unversioned.path("version").asLong(), cup, 3).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("requestId"));
        edit(project, request, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CLOSED"));
        UUID mug2 = approved(project);
        JsonNode reopened = data(add(project, wanted, mug2, 1).andExpect(status().isCreated()));
        assertThat(reopened.path("version").asLong()).as("a new request starts at 0 again").isZero();
        edit(project, request, 0L, cup, 3).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_QUOTE_REQUEST_CLOSED"));
        assertThat(lineCount(UUID.fromString(reopened.path("id").asText()))).as("the new request untouched")
                .isEqualTo(1);
        assertThat(requests(project)).isEqualTo(2);
    }

    @Test
    @DisplayName("B1: refused - a draft never reviewed (409 DESIGN_NOT_APPROVED), another project's design or "
            + "someone else's project (404), no line, a design twice, cartons or date out of range (400), a customer "
            + "no longer active (409 CUSTOMER_NOT_ACTIVE); nothing written")
    void whatAnAddMayNotName() throws Exception {
        UUID cup = approved(project);
        UUID fresh = neverSubmitted(project);
        UUID elsewhere = approved(project());

        add(project, wanted, cup, 1, fresh, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_APPROVED"))
                .andExpect(jsonPath("$.details.designIds[0]").value(fresh.toString()));
        add(project, wanted, elsewhere, 1).andExpect(status().isNotFound());
        UUID stranger = people.staff("CUSTOMER");
        http.asCustomer(stranger, post("/api/v1/design-projects/" + project + "/quote-request-lines")
                        .contentType(MediaType.APPLICATION_JSON).content(body(null, null, null, cup, 1)))
                .andExpect(status().isNotFound());
        add(project, wanted).andExpect(status().isBadRequest());
        add(project, wanted, cup, 1, cup, 2).andExpect(status().isBadRequest());
        add(project, wanted, cup, 0).andExpect(status().isBadRequest());
        add(project, LocalDate.now(VIETNAM).minusDays(1), cup, 1).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("desiredDeliveryDate"));
        assertThat(requests(project)).isZero();

        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET status = 'INACTIVE' WHERE id = ?",
                customer));
        add(project, wanted, cup, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_ACTIVE"));
        assertThat(requests(project)).isZero();
    }

    @Test
    @DisplayName("B1: two adds of different designs at once -> one request (201 and 200) holding both lines")
    void twoAddsAtOnceMakeOneRequestWithBothLines() throws Exception {
        UUID cup = approved(project);
        UUID mug = approved(project);
        String token = http.token(Role.CUSTOMER, account);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> adds = new ArrayList<>();
            for (UUID design : List.of(cup, mug)) {
                adds.add(pool.submit(() -> {
                    start.await();
                    return mvc.perform(post("/api/v1/design-projects/" + project + "/quote-request-lines")
                                    .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                                    .content(body(null, wanted, null, design, 3)))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> add : adds) {
                statuses.add(add.get(60, TimeUnit.SECONDS));
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(requests(project)).isEqualTo(1);
        UUID request = jdbc.queryForObject("SELECT id FROM design.design_project_quote_request WHERE project_id = ?",
                UUID.class, project);
        assertThat(lineCount(request)).isEqualTo(2);
    }

    // ---- helpers

    /** {@code designAndCartons} as pairs: a design, its cartons. */
    private ResultActions add(UUID inProject, LocalDate date, Object... designAndCartons) throws Exception {
        return http.asCustomer(account, post("/api/v1/design-projects/" + inProject + "/quote-request-lines")
                .contentType(MediaType.APPLICATION_JSON).content(body(null, date, null, designAndCartons)));
    }

    private ResultActions edit(UUID inProject, String request, Long version, Object... designAndCartons)
            throws Exception {
        return http.asCustomer(account, post("/api/v1/design-projects/" + inProject + "/quote-requests")
                .contentType(MediaType.APPLICATION_JSON).content(body(request, wanted, version, designAndCartons)));
    }

    private static String body(String request, LocalDate date, Long version, Object... designAndCartons) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i + 1 < designAndCartons.length; i += 2) {
            lines.add("{\"designId\":\"" + designAndCartons[i] + "\",\"cartons\":" + designAndCartons[i + 1] + "}");
        }
        return "{\"lines\":[" + String.join(",", lines) + "]"
                + (date == null ? "" : ",\"desiredDeliveryDate\":\"" + date + "\"")
                + (request == null ? "" : ",\"requestId\":\"" + request + "\"")
                + (version == null ? "" : ",\"version\":" + version) + "}";
    }

    private static Map<UUID, Integer> cartonsOf(JsonNode request) {
        List<JsonNode> lines = new ArrayList<>();
        request.path("lines").forEach(lines::add);
        return lines.stream().collect(Collectors.toMap(l -> UUID.fromString(l.path("designId").asText()),
                l -> l.path("cartons").asInt()));
    }

    private UUID project() {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", id, customer, account));
        return id;
    }

    /** An approved design of the customer's, with its own SKU, owned by the account and in {@code inProject}. */
    private UUID approved(UUID inProject) {
        UUID design = CustomerSkuRows.designOf(jdbc, CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer,
                50));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ?, owner_user_id = ? "
                + "WHERE id = ?", inProject, account, design));
        return design;
    }

    /** A draft of the account's in {@code inProject}, never submitted for review. */
    private UUID neverSubmitted(UUID inProject) {
        UUID design = Identifiers.newId();
        UUID product = jdbc.queryForObject("SELECT product_id FROM design.design_draft WHERE project_id = ? LIMIT 1",
                UUID.class, inProject);
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO design.design_draft (id, customer_id, product_id, name, "
                + "status, created_at, current_artifacts, owner_user_id, project_id) VALUES (?, ?, ?, 'x', 'DRAFT', "
                + "NOW(), '{}'::jsonb, ?, ?)", design, customer, product, account, inProject));
        return design;
    }

    private long requests(UUID inProject) {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_project_quote_request WHERE project_id = ?",
                Long.class, inProject);
    }

    private String requestStatus(UUID request) {
        return jdbc.queryForObject("SELECT status FROM design.design_project_quote_request WHERE id = ?", String.class,
                request);
    }

    private long lineCount(UUID request) {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_project_quote_request_line WHERE request_id = ?",
                Long.class, request);
    }

    private long projectEvents(String event) {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_project_event WHERE project_id = ? AND event = ?",
                Long.class, project, event);
    }

    /** The publications of {@code eventType} about {@code request}: one per notice the listeners are sent. */
    private long published(String eventType, String request) {
        return jdbc.queryForObject("SELECT count(DISTINCT serialized_event) FROM event_publication WHERE event_type = ?"
                + " AND serialized_event LIKE ?", Long.class, eventType, "%" + request + "%");
    }

    private long decisions(UUID design) {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_decision WHERE draft_id = ?", Long.class,
                design);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }
}
