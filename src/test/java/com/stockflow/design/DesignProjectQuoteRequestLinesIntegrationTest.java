package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.design.internal.domain.QuoteRequestRules;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
 *
 * <p>Flow audit 2026-12-03 §3: one open request per project and delivery address, asking again never overwrites unseen
 * ({@code whenAlreadyAsked}), and {@code GET /design-projects/{id}/quote-options}.</p>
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
    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;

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
        // Flow audit 2026-12-03 §3.2: other cartons for a design already on it wait for the customer's choice.
        add(project, later, cup, 12).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_DESIGN_ALREADY_ASKED"));
        JsonNode third = data(addAt(null, later, "REPLACE", cup, 12).andExpect(status().isOk()));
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
    @DisplayName("B1: once Sales confirmed a pricing request from it, the next add opens a new request over the designs "
            + "added only")
    void afterTheQuoteTheNextAddOpensANewRequest() throws Exception {
        UUID cup = approved(project);
        UUID mug = approved(project);
        UUID request = UUID.fromString(data(add(project, wanted, cup, 10).andExpect(status().isCreated()))
                .path("id").asText());
        confirm(request).andExpect(status().isCreated());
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

    // ---- flow audit 2026-12-03 §3: a delivery address per request; asking again never overwrites unseen

    @Test
    @DisplayName("§3: one open request per project and address - the default SHIPPING address when none is named, "
            + "another address another request; the request shows its address; the sales list filters by project; "
            + "the customer's edit keeps the request's address")
    void eachAddressHasItsOwnOpenRequest() throws Exception {
        UUID home = address(customer, "SHIPPING", true);
        UUID site = address(customer, "SHIPPING", false);
        UUID cup = approved(project);
        UUID mug = approved(project);

        JsonNode atHome = data(add(project, wanted, cup, 10).andExpect(status().isCreated()));
        assertThat(atHome.path("deliveryAddressId").asText()).as("none named: the default").isEqualTo(home.toString());
        assertThat(atHome.path("deliveryAddressLabel").asText()).isEqualTo("12 Le Loi, Phuong Ben Nghe, TP HCM");
        JsonNode atSite = data(addAt(site, null, null, mug, 20).andExpect(status().isCreated()));
        assertThat(atSite.path("id").asText()).isNotEqualTo(atHome.path("id").asText());
        assertThat(atSite.path("deliveryAddressId").asText()).isEqualTo(site.toString());
        JsonNode again = data(addAt(home, null, null, mug, 5).andExpect(status().isOk()));
        assertThat(again.path("id").asText()).as("the same address: the same request")
                .isEqualTo(atHome.path("id").asText());
        assertThat(cartonsOf(again)).containsExactlyInAnyOrderEntriesOf(Map.of(cup, 10, mug, 5));
        assertThat(requests(project)).isEqualTo(2);

        http.asCustomer(account, post("/api/v1/design-projects/" + project + "/quote-requests")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lines\":[{\"designId\":\"" + mug
                                + "\",\"cartons\":7}],\"requestId\":\"" + atSite.path("id").asText()
                                + "\",\"deliveryAddressId\":\"" + home + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_ADDRESS_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("deliveryAddressId"));

        JsonNode options = data(http.asCustomer(account, get("/api/v1/design-projects/" + project
                + "/quote-options").param("deliveryAddressId", site.toString())).andExpect(status().isOk()));
        assertThat(options.path("deliveryAddress").path("id").asText()).isEqualTo(site.toString());
        assertThat(options.path("openRequest").path("id").asText()).isEqualTo(atSite.path("id").asText());
        assertThat(options.path("designs")).hasSize(2);
        assertThat(options.path("deals")).isEmpty();
        for (JsonNode design : options.path("designs")) {
            List<String> where = new ArrayList<>();
            design.path("alreadyOn").forEach(on -> where.add(on.path("where").asText()));
            assertThat(where).as("cup on one request, mug on both")
                    .hasSize(design.path("designId").asText().equals(mug.toString()) ? 2 : 1).containsOnly("REQUEST");
        }

        http.asRole(Role.SALES_STAFF, sales, get("/api/v1/design-project-quote-requests")
                        .param("projectId", project.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2));
        http.asRole(Role.SALES_STAFF, sales, get("/api/v1/design-project-quote-requests")
                        .param("projectId", project().toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));

        // The design is on two requests: its review reaches both cards.
        assertThat(context.getBean(com.stockflow.design.api.QuoteRequests.class).openProjectRequestsOf(mug))
                .containsExactlyInAnyOrder(UUID.fromString(atHome.path("id").asText()),
                        UUID.fromString(atSite.path("id").asText()));
    }

    @Test
    @DisplayName("§3.2: a design asked again at other cartons waits for the customer's choice - REPLACE, ADD; "
            + "SEPARATE is refused on the same address; the same cartons again change nothing; ADD over the limit 400")
    void askingAgainNeverOverwritesUnseen() throws Exception {
        UUID cup = approved(project);
        String request = data(add(project, wanted, cup, 40).andExpect(status().isCreated())).path("id").asText();

        addAt(null, null, null, cup, 50).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_DESIGN_ALREADY_ASKED"))
                .andExpect(jsonPath("$.details.conflicts[0].designId").value(cup.toString()))
                .andExpect(jsonPath("$.details.conflicts[0].where").value("REQUEST"))
                .andExpect(jsonPath("$.details.conflicts[0].requestId").value(request))
                .andExpect(jsonPath("$.details.conflicts[0].cartonsNow").value(40))
                .andExpect(jsonPath("$.details.conflicts[0].cartonsAsked").value(50))
                .andExpect(jsonPath("$.details.conflicts[0].choices[0]").value("REPLACE"))
                .andExpect(jsonPath("$.details.conflicts[0].choices[1]").value("ADD"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("lines[0].whenAlreadyAsked"));
        assertThat(cartons(request, cup)).as("nothing overwritten").isEqualTo(40);

        assertThat(cartonsOf(data(addAt(null, null, "REPLACE", cup, 50).andExpect(status().isOk()))))
                .containsExactlyEntriesOf(Map.of(cup, 50));
        JsonNode added = data(addAt(null, null, "ADD", cup, 5).andExpect(status().isOk()));
        assertThat(cartonsOf(added)).containsExactlyEntriesOf(Map.of(cup, 55));
        addAt(null, null, "SEPARATE", cup, 5).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.conflicts[0].reason").value("SAME_ADDRESS_HAS_ONE_REQUEST"));
        JsonNode same = data(addAt(null, null, null, cup, 55).andExpect(status().isOk()));
        assertThat(same.path("version").asLong()).as("a second click").isEqualTo(added.path("version").asLong());
        addAt(null, null, "ADD", cup, QuoteRequestRules.MAX_CARTONS).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("lines[0].cartons"));
        assertThat(cartons(request, cup)).isEqualTo(55);
        assertThat(requests(project)).isEqualTo(1);
    }

    @Test
    @DisplayName("§3.2: a design on a quote of the project in progress is asked again only as a request of its own "
            + "(SEPARATE), REPLACE or ADD there is a merge (USE_MERGE), the very cartons quoted ask nothing "
            + "(ALREADY_QUOTED_AS_ASKED); the line and the options show the quote, "
            + "with no number while it was never sent")
    void aDesignOnALiveQuoteIsAskedSeparately() throws Exception {
        UUID cup = approved(project);
        String request = data(add(project, wanted, cup, 10).andExpect(status().isCreated())).path("id").asText();
        String quote = drawQuote(UUID.fromString(request));

        addAt(null, null, null, cup, 12).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_DESIGN_ALREADY_ASKED"))
                .andExpect(jsonPath("$.details.conflicts[0].where").value("QUOTE"))
                .andExpect(jsonPath("$.details.conflicts[0].quoteId").value(quote))
                .andExpect(jsonPath("$.details.conflicts[0].quoteNumber").doesNotExist())
                .andExpect(jsonPath("$.details.conflicts[0].cartonsNow").value(10))
                .andExpect(jsonPath("$.details.conflicts[0].choices[0]").value("SEPARATE"))
                .andExpect(jsonPath("$.details.conflicts[0].reason").doesNotExist());
        addAt(null, null, "REPLACE", cup, 12).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.conflicts[0].reason").value("USE_MERGE"));
        // Audit round 2 Q12b: asked at the very cartons quoted it changes nothing - alone, there is nothing to ask.
        addAt(null, null, null, cup, 10).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.conflicts[0].reason").value("ALREADY_QUOTED_AS_ASKED"))
                .andExpect(jsonPath("$.details.conflicts[0].choices[0]").value("SEPARATE"));
        JsonNode separate = data(addAt(null, null, "SEPARATE", cup, 10).andExpect(status().isCreated()));
        JsonNode line = separate.path("lines").get(0);
        assertThat(line.path("alreadyOn").get(0).path("where").asText()).isEqualTo("QUOTE");
        assertThat(line.path("alreadyOn").get(0).path("quoteId").asText()).isEqualTo(quote);

        JsonNode options = data(http.asCustomer(account, get("/api/v1/design-projects/" + project
                + "/quote-options")).andExpect(status().isOk()));
        assertThat(options.path("deals")).hasSize(1);
        assertThat(options.path("deals").get(0).path("kind").asText()).isEqualTo("QUOTE");
        assertThat(options.path("deals").get(0).path("quoteId").asText()).isEqualTo(quote);
        assertThat(options.path("deals").get(0).has("quoteNumber")).as("never sent: Sales' working copy").isFalse();
        List<String> where = new ArrayList<>();
        options.path("designs").get(0).path("alreadyOn").forEach(on -> where.add(on.path("where").asText()));
        assertThat(where).containsExactlyInAnyOrder("REQUEST", "QUOTE");
    }

    @Test
    @DisplayName("§3.2: a BILLING address, one of another customer, one deleted: 400 QUOTE_REQUEST_ADDRESS_INVALID on "
            + "deliveryAddressId, nothing written")
    void onlyTheCustomersShippingAddress() throws Exception {
        UUID billing = address(customer, "BILLING", true);
        UUID foreign = address(tx.execute(s -> ReferenceRows.customer(entityManager)), "SHIPPING", true);
        UUID cup = approved(project);
        for (UUID wrong : List.of(billing, foreign, UUID.randomUUID())) {
            addAt(wrong, wanted, null, cup, 1).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_ADDRESS_INVALID"))
                    .andExpect(jsonPath("$.fieldErrors[0].field").value("deliveryAddressId"));
        }
        http.asCustomer(account, get("/api/v1/design-projects/" + project + "/quote-options")
                        .param("deliveryAddressId", billing.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_ADDRESS_INVALID"));
        http.asCustomer(people.staff("CUSTOMER"), get("/api/v1/design-projects/" + project + "/quote-options"))
                .andExpect(status().isNotFound());
        assertThat(requests(project)).isZero();
    }

    @Test
    @DisplayName("§3.1: the customer deletes the address an open request names: the delete goes through, the request "
            + "stays open with no address and keeps its key, and that address is no longer asked for")
    void deletingTheAddressOfAnOpenRequest() throws Exception {
        address(customer, "SHIPPING", true);
        UUID site = address(customer, "SHIPPING", false);
        UUID cup = approved(project);
        String request = data(addAt(site, wanted, null, cup, 3).andExpect(status().isCreated())).path("id").asText();

        context.getBean(com.stockflow.customer.api.CustomerService.class).deleteAddress(customer, site, null, true);
        Map<String, Object> row = jdbc.queryForMap("SELECT status, delivery_address_id, address_key FROM "
                + "design.design_project_quote_request WHERE id = ?::uuid", request);
        assertThat(row).containsEntry("status", "OPEN").containsEntry("delivery_address_id", null)
                .containsEntry("address_key", site);
        JsonNode listed = data(http.asCustomer(account, get("/api/v1/design-projects/" + project
                + "/quote-requests")).andExpect(status().isOk())).get(0);
        assertThat(listed.has("deliveryAddressId")).isFalse();
        addAt(site, wanted, null, cup, 4).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_ADDRESS_INVALID"));
        assertThat(cartons(request, cup)).isEqualTo(3);
    }

    @Test
    @DisplayName("§3.2, BR-25.1: a batch asking a quote for a design already asked at other cartons is refused before "
            + "the preflight, on quoteRequest.lines[i].whenAlreadyAsked; nothing submitted")
    void aBatchWithAConflictSubmitsNothing() throws Exception {
        approved(project);
        UUID returned = neverSubmitted(project);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET reviewed_at = NOW(), "
                + "review_notes = 'Logo lech' WHERE id = ?", returned));
        UUID other = neverSubmitted(project);
        add(project, wanted, returned, 10).andExpect(status().isCreated());

        http.asCustomer(account, post("/api/v1/design-projects/" + project + "/review-rounds")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + returned
                                + "\",\"version\":0},{\"id\":\"" + other + "\",\"version\":0}],\"quoteRequest\":"
                                + "{\"lines\":[{\"designId\":\"" + returned + "\",\"cartons\":20}]}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_DESIGN_ALREADY_ASKED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("quoteRequest.lines[0].whenAlreadyAsked"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_review_round WHERE project_id = ?",
                Long.class, project)).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM design.design_draft WHERE id IN (?, ?)", String.class,
                returned, other)).containsOnly("DRAFT");
    }

    // ---- helpers

    /** An add naming {@code address} (null: none named) and {@code when} for every line (null: no choice). */
    private ResultActions addAt(UUID address, LocalDate date, String when, Object... designAndCartons)
            throws Exception {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i + 1 < designAndCartons.length; i += 2) {
            lines.add("{\"designId\":\"" + designAndCartons[i] + "\",\"cartons\":" + designAndCartons[i + 1]
                    + (when == null ? "" : ",\"whenAlreadyAsked\":\"" + when + "\"") + "}");
        }
        String body = "{\"lines\":[" + String.join(",", lines) + "]"
                + (date == null ? "" : ",\"desiredDeliveryDate\":\"" + date + "\"")
                + (address == null ? "" : ",\"deliveryAddressId\":\"" + address + "\"") + "}";
        return http.asCustomer(account, post("/api/v1/design-projects/" + project + "/quote-request-lines")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** An address in {@code of}'s book, of {@code type}. */
    private UUID address(UUID of, String type, boolean isDefault) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, ward_code,
                                              province, province_code, country, is_default, version, created_at)
                VALUES (?, ?, ?, 'Nguyen Van An', '0901234567', '12 Le Loi', 'Phuong Ben Nghe', '26734', 'TP HCM', '79',
                        'VN', ?, 0, NOW())""", id, of, type, isDefault));
        return id;
    }

    private int cartons(String request, UUID design) {
        return jdbc.queryForObject("SELECT cartons FROM design.design_project_quote_request_line WHERE request_id = "
                + "?::uuid AND draft_id = ?", Integer.class, request, design);
    }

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

    /** Sales answer the request: a pricing request confirmed from it (ADR-0022). */
    private ResultActions confirm(UUID request) throws Exception {
        return new com.stockflow.support.QuoteRequestConfirmations(http, json, jdbc, tx).confirm(sales, request);
    }

    /** The quote of the request: confirmed, routed and costed, then drawn by Sales (ADR-0022). */
    private String drawQuote(UUID request) throws Exception {
        UUID pricing = UUID.fromString(data(confirm(request).andExpect(status().isCreated())).path("id").asText());
        drawnQuotes.cost(pricing, com.stockflow.support.DemoData.WAREHOUSE_HCM, Map.of());
        return data(http.asRole(Role.SALES_STAFF, sales, post("/api/v1/pricing-requests/" + pricing + "/quote")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated())).path("id").asText();
    }
}
