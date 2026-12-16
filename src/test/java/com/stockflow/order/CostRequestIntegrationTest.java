package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.CostRequestDueSoon;
import com.stockflow.contracts.CostRequestOpened;
import com.stockflow.contracts.CostRequestOverdue;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.contracts.CustomerSkuStatusChanged;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.contracts.DesignReviewed;
import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.service.CostRequestService;
import com.stockflow.order.internal.service.CostSheetService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.Await;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.RevisionSkus;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The pricing requests end to end (ADR-0021; B2.2; KE-HOACH 3.6; BR-Q20, BR-Q21; SOAT-THIET-KE #2): opened by a
 * customer's quote request for its approved SKUs and by a later approval, moved onto the quote Sales draw, withdrawn
 * when the request closes with no quote or the quote is cancelled, asked and cancelled by Sales, fulfilled by the cost
 * sheet that prices every count, reminded once - over HTTP with security on, the design events after commit as the
 * design module publishes them.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000", ThreadStatements.PROPERTY})
class CostRequestIntegrationTest {

    private static final String REQUESTS = "/api/v1/cost-requests";
    private static final Duration ASYNC = Duration.ofSeconds(20);

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired CostRequestService costRequests;
    @Autowired com.stockflow.product.internal.service.CustomerSkuLifecycleService lifecycle;
    @Autowired Quotes quotes;
    @Autowired CostSheetService costSheets;

    private SecuredMvc http;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID account;
    private UUID customer;
    private LocalDate wanted;
    private Instant started;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        accountant = staff.staff("ACCOUNTANT");
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        account = staff.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        wanted = LocalDate.now(BusinessCalendar.ZONE).plusDays(30);
        started = Instant.now();
    }

    // ---- the system's sources ---------------------------------------------------------------------------------------

    @Test
    @DisplayName("A quote request of two approved SKUs opens two requests (not the SKU already priced); a design "
            + "approved later opens one more; asked again, nothing doubles")
    void quoteRequestOpensRequests() {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued b = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued later = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued priced = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CostSheetRows.cover(jdbc, tx, entityManager, priced.sku());
        UUID laterDesign = CustomerSkuRows.designOf(jdbc, later);
        // Returned to the customer for changes: on the request, not approved yet, so no SKU to price.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET status = 'DRAFT' WHERE id = ?",
                laterDesign));
        UUID project = project();
        Map<UUID, Integer> lines = new LinkedHashMap<>();
        lines.put(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40);
        lines.put(inProject(CustomerSkuRows.designOf(jdbc, b), project), 20);
        lines.put(inProject(laterDesign, project), 10);
        lines.put(inProject(CustomerSkuRows.designOf(jdbc, priced), project), 30);
        UUID request = projectRequest(project, lines);

        requested(request, project);
        Await.until("two pricing requests opened", ASYNC, () -> openOf(customer) == 2);
        Map<String, Object> ofA = requestOf(a.sku());
        assertThat(ofA).containsEntry("status", "OPEN").containsEntry("customer_id", customer);
        assertThat(((Timestamp) ofA.get("due_at")).toInstant())
                .isAfter(((Timestamp) ofA.get("opened_at")).toInstant());
        assertThat(sourcesOf((UUID) ofA.get("id"))).singleElement().satisfies(source -> {
            assertThat(source).containsEntry("kind", "QUOTE_REQUEST").containsEntry("quote_request_id", request)
                    .containsEntry("cartons", "{40}");
            assertThat(source.get("quote_id")).isNull();
            assertThat(source.get("withdrawn_at")).isNull();
        });
        assertThat(sourcesOf((UUID) requestOf(b.sku()).get("id"))).extracting(s -> s.get("cartons"))
                .containsExactly("{20}");
        assertThat(count("SELECT count(*) FROM ordering.cost_request WHERE sku = ?", priced.sku()))
                .as("priced for the cartons asked: nothing to ask").isZero();

        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET status = 'APPROVED' WHERE id = ?",
                laterDesign));
        tx.executeWithoutResult(s -> publisher.publishEvent(new DesignReviewed(laterDesign, account, "APPROVED",
                later.sku(), Instant.now())));
        Await.until("the later approval opened its request", ASYNC, () -> openOf(customer) == 3);
        assertThat(sourcesOf((UUID) requestOf(later.sku()).get("id"))).extracting(s -> s.get("cartons"))
                .containsExactly("{10}");

        requested(request, project);
        requested(request, project);
        Await.until("the repeated asks followed", ASYNC, () -> eventsDone());
        assertThat(openOf(customer)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM ordering.cost_request_source WHERE quote_request_id = ?", request))
                .isEqualTo(3L);
    }

    @Test
    @DisplayName("SOAT #2: Sales draw the quote - the sources name it and the request stays open; the quote cancelled "
            + "withdraws them and the request is cancelled REQUEST_CLOSED")
    void drawnThenCancelled() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40));
        requested(request, project);
        Await.until("the pricing request opened", ASYNC, () -> openOf(customer) == 1);
        UUID costRequest = (UUID) requestOf(a.sku()).get("id");

        JsonNode quote = data(http.asRole(Role.SALES_STAFF, sales,
                post("/api/v1/design-project-quote-requests/" + request + "/quote")).andExpect(status().isCreated()));
        UUID quoteId = UUID.fromString(quote.path("id").asText());
        Await.until("the source names the quote drawn", ASYNC, () -> quoteId.equals(
                sourcesOf(costRequest).get(0).get("quote_id")));
        assertThat(requestOf(a.sku())).containsEntry("status", "OPEN");
        assertThat(sourcesOf(costRequest).get(0).get("withdrawn_at")).isNull();

        http.asRole(Role.SALES_STAFF, sales, post("/api/v1/quotes/" + quoteId + "/cancellation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + quote.path("version").asLong() + ",\"reason\":\"Khach thoi mua\"}"))
                .andExpect(status().isOk());
        Await.until("the request cancelled with its quote", ASYNC, () -> "CANCELLED".equals(statusOf(costRequest)));
        assertThat(jdbc.queryForMap("SELECT cancel_kind, cancel_reason FROM ordering.cost_request WHERE id = ?",
                costRequest)).containsEntry("cancel_kind", "REQUEST_CLOSED").containsEntry("cancel_reason", null);
        assertThat(sourcesOf(costRequest).get(0).get("withdrawn_at")).isNotNull();
    }

    @Test
    @DisplayName("A quote request closed with no quote cancels the requests it alone kept open; one Sales asked for "
            + "stays open on their ask")
    void closedWithoutQuote() throws Exception {
        CustomerSkuRows.Issued alone = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued asked = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, alone), project), 40,
                inProject(CustomerSkuRows.designOf(jdbc, asked), project), 20));
        requested(request, project);
        Await.until("two pricing requests opened", ASYNC, () -> openOf(customer) == 2);
        ask(Role.SALES_STAFF, sales, asked.sku(), List.of(100), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cartons.length()").value(2));

        http.asRole(Role.SALES_STAFF, sales, post("/api/v1/design-project-quote-requests/" + request + "/closure")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Khach dat qua kenh khac\"}"))
                .andExpect(status().isOk());
        UUID ofAlone = (UUID) requestOf(alone.sku()).get("id");
        Await.until("the request kept open by the quote request alone cancelled", ASYNC,
                () -> "CANCELLED".equals(statusOf(ofAlone)));
        assertThat(jdbc.queryForObject("SELECT cancel_kind FROM ordering.cost_request WHERE id = ?", String.class,
                ofAlone)).isEqualTo("REQUEST_CLOSED");
        Map<String, Object> ofAsked = requestOf(asked.sku());
        assertThat(ofAsked).containsEntry("status", "OPEN");
        List<Map<String, Object>> sources = sourcesOf((UUID) ofAsked.get("id"));
        assertThat(sources).filteredOn(s -> "QUOTE_REQUEST".equals(s.get("kind")))
                .singleElement().satisfies(s -> assertThat(s.get("withdrawn_at")).isNotNull());
        assertThat(sources).filteredOn(s -> "SALES_ASK".equals(s.get("kind")))
                .singleElement().satisfies(s -> assertThat(s.get("withdrawn_at")).isNull());
    }

    // ---- Sales and the Accountant ------------------------------------------------------------------------------------

    @Test
    @DisplayName("Sales ask; a second ask joins the open request; a sheet missing a count keeps it open with what is "
            + "missing; the sheet pricing every count fulfils it and CostSheetPublished names it")
    void askThenFulfil() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        JsonNode first = data(ask(Role.SALES_STAFF, sales, sku, List.of(50, 10), null).andExpect(status().isOk()));
        UUID id = UUID.fromString(first.path("id").asText());
        assertThat(first.path("status").asText()).isEqualTo("OPEN");
        assertThat(first.path("cartons").toString()).isEqualTo("[10,50]");
        assertThat(first.path("missingCartons").toString()).isEqualTo("[10,50]");
        assertThat(first.path("sources").get(0).path("kind").asText()).isEqualTo("SALES_ASK");
        assertThat(first.path("sources").get(0).path("requestedByName").asText()).isNotBlank();
        assertThat(first.path("customerName").asText()).isNotBlank();
        assertThat(events.stream(CostRequestOpened.class).filter(e -> e.costRequestId().equals(id)))
                .singleElement().satisfies(e -> {
                    assertThat(e.cartons()).containsExactly(10, 50);
                    assertThat(e.source()).isEqualTo("SALES_ASK");
                });

        JsonNode joined = data(ask(Role.SALES_MANAGER, manager, sku, List.of(100), null).andExpect(status().isOk()));
        assertThat(joined.path("id").asText()).isEqualTo(id.toString());
        assertThat(joined.path("cartons").toString()).isEqualTo("[10,50,100]");
        assertThat(events.stream(CostRequestOpened.class).filter(e -> e.costRequestId().equals(id))).hasSize(1);

        enterSheet(sku, 20).andExpect(status().isOk());
        assertThat(statusOf(id)).isEqualTo("OPEN");
        assertThat(row(list(Role.ACCOUNTANT, accountant, Map.of("customerId", customer.toString())), id)
                .path("missingCartons").toString()).isEqualTo("[10]");

        JsonNode sheet = data(enterSheet(sku, 1).andExpect(status().isOk()));
        UUID sheetId = UUID.fromString(sheet.path("id").asText());
        assertThat(jdbc.queryForMap("SELECT status, fulfilled_by_sheet_id FROM ordering.cost_request WHERE id = ?", id))
                .containsEntry("status", "FULFILLED").containsEntry("fulfilled_by_sheet_id", sheetId);
        assertThat(events.stream(CostSheetPublished.class).filter(e -> e.costSheetId().equals(sheetId)))
                .singleElement().satisfies(e -> assertThat(e.fulfilledRequestIds()).containsExactly(id));
        cancel(id, 99, "late").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_REQUEST_NOT_OPEN"));

        JsonNode covered = data(ask(Role.SALES_STAFF, sales, sku, List.of(5), null).andExpect(status().isOk()));
        assertThat(covered.path("status").asText()).as("the sheet in force prices it already").isEqualTo("FULFILLED");
    }

    @Test
    @DisplayName("Sales cancel with a reason and the version read; refusals: no reason, stale version, another "
            + "salesperson's customer, a SKU not active, nobody's quote")
    void cancelAndRefusals() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        JsonNode opened = data(ask(Role.SALES_STAFF, sales, sku, List.of(10), null).andExpect(status().isOk()));
        UUID id = UUID.fromString(opened.path("id").asText());
        long version = opened.path("version").asLong();

        cancel(id, version, " ").andExpect(status().isBadRequest());
        cancel(id, version + 7, "Khach doi y").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        JsonNode cancelled = data(cancel(id, version, "Khach doi y").andExpect(status().isOk()));
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cancelKind").asText()).isEqualTo("BY_SALES");
        assertThat(cancelled.path("cancelReason").asText()).isEqualTo("Khach doi y");
        assertThat(cancelled.path("sources").get(0).path("withdrawnAt").asText()).isNotBlank();

        ask(Role.SALES_STAFF, sales, sku, List.of(10), UUID.randomUUID()).andExpect(status().isNotFound());
        ask(Role.SALES_STAFF, sales, sku, List.of(0), null).andExpect(status().isBadRequest());
        ask(Role.SALES_STAFF, sales, "NO-SUCH-SKU", List.of(10), null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_NOT_FOUND"));

        UUID other = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_STAFF");
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET sales_owner_id = ?, "
                + "sales_owner_since = NOW(), sales_owner_state = 'ASSIGNED', version = version + 1 WHERE id = ?",
                other, customer));
        ask(Role.SALES_STAFF, sales, sku, List.of(10), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        assertThat(ids(list(Role.SALES_STAFF, sales, Map.of("customerId", customer.toString()))))
                .as("another salesperson's customer is not in the queue").isEmpty();
        assertThat(ids(list(Role.SALES_STAFF, other, Map.of("customerId", customer.toString())))).contains(id);

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = ?",
                sku));
        ask(Role.SALES_STAFF, other, sku, List.of(10), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_SHEET_SKU_INACTIVE"));
    }

    @Test
    @DisplayName("A retired SKU's open request is cancelled SKU_RETIRED with every source; nothing open, nothing done")
    void retiredSku() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        JsonNode opened = data(ask(Role.SALES_STAFF, sales, issued.sku(), List.of(10), null)
                .andExpect(status().isOk()));
        UUID id = UUID.fromString(opened.path("id").asText());

        costRequests.cancelForRetiredSku(issued.id(), issued.sku());
        assertThat(jdbc.queryForMap("SELECT status, cancel_kind, cancel_reason FROM ordering.cost_request WHERE id = ?",
                id)).containsEntry("status", "CANCELLED").containsEntry("cancel_kind", "SKU_RETIRED")
                .containsEntry("cancel_reason", null);
        assertThat(sourcesOf(id)).allSatisfy(s -> assertThat(s.get("withdrawn_at")).isNotNull());
        costRequests.cancelForRetiredSku(issued.id(), issued.sku());
        assertThat(statusOf(id)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("One CustomerSkuStatusChanged OBSOLETE, after the SKU's commit: the open request is cancelled "
            + "SKU_RETIRED and the SKU's own plate set is retired SKU_RETIRED; BLOCKED touches neither")
    void obsoleteEventCancelsRequestAndRetiresPlates() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, issued.sku()));
        UUID id = UUID.fromString(data(ask(Role.SALES_STAFF, sales, issued.sku(), List.of(10), null)
                .andExpect(status().isOk())).path("id").asText());

        lifecycle.block(issued.id());
        Await.until("the BLOCKED event published", ASYNC, () -> events.stream(CustomerSkuStatusChanged.class)
                .anyMatch(e -> issued.sku().equals(e.sku()) && "BLOCKED".equals(e.status())));
        assertThat(statusOf(id)).as("a blocked SKU may be sold again").isEqualTo("OPEN");

        // The earlier sale CustomerSkuRows records is done: no order still needs the plates (SOAT-CODE-2 #4).
        PlateSetRows.endOrdersOf(jdbc, tx, issued.sku());
        lifecycle.obsolete(issued.id());
        Await.until("request cancelled and plate set retired", ASYNC, () -> "CANCELLED".equals(statusOf(id))
                && "RETIRED".equals(jdbc.queryForObject("SELECT status FROM ordering.plate_set WHERE id = ?",
                String.class, set)));
        assertThat(jdbc.queryForMap("SELECT cancel_kind, cancel_reason FROM ordering.cost_request WHERE id = ?", id))
                .containsEntry("cancel_kind", "SKU_RETIRED").containsEntry("cancel_reason", null);
        assertThat(jdbc.queryForObject("SELECT retired_kind FROM ordering.plate_set WHERE id = ?", String.class, set))
                .isEqualTo("SKU_RETIRED");
        assertThat(events.stream(CustomerSkuStatusChanged.class)
                .filter(e -> issued.sku().equals(e.sku()) && "OBSOLETE".equals(e.status()))).hasSize(1);
    }

    @Test
    @DisplayName("Permissions: the Production Coordinator reads no request; Sales Staff and the Accountant read the "
            + "queue; the Accountant asks for none")
    void permissions() throws Exception {
        UUID coordinator = new StaffFixtures(jdbc, tx, entityManager).staff("PRODUCTION_COORDINATOR");
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(REQUESTS)).andExpect(status().isForbidden());
        http.asRole(Role.SALES_STAFF, sales, get(REQUESTS)).andExpect(status().isOk());
        http.asRole(Role.ACCOUNTANT, accountant, get(REQUESTS)).andExpect(status().isOk());
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        ask(Role.ACCOUNTANT, accountant, sku, List.of(10), null).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("BR-Q20: the reminder before the due time and the overdue notice are each sent once")
    void remindersOnce() throws Exception {
        String soon = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        String late = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        Instant now = Instant.now();
        UUID dueSoon = openedAt(soon, now.minus(Duration.ofHours(10)), now.plus(Duration.ofHours(1)));
        UUID overdue = openedAt(late, now.minus(Duration.ofHours(10)), now.minus(Duration.ofMinutes(1)));

        costRequests.sendNotices(Duration.ofHours(2), 500);
        costRequests.sendNotices(Duration.ofHours(2), 500);

        assertThat(events.stream(CostRequestDueSoon.class).filter(e -> e.costRequestId().equals(dueSoon))).hasSize(1);
        assertThat(events.stream(CostRequestOverdue.class).filter(e -> e.costRequestId().equals(dueSoon))).isEmpty();
        assertThat(events.stream(CostRequestOverdue.class).filter(e -> e.costRequestId().equals(overdue)))
                .singleElement().satisfies(e -> assertThat(e.sku()).isEqualTo(late));
        assertThat(events.stream(CostRequestDueSoon.class).filter(e -> e.costRequestId().equals(overdue))).isEmpty();
        assertThat(jdbc.queryForMap("SELECT reminded_at, overdue_notified_at FROM ordering.cost_request WHERE id = ?",
                overdue).get("overdue_notified_at")).isNotNull();

        JsonNode row = row(list(Role.ACCOUNTANT, accountant, Map.of("customerId", customer.toString(),
                "overdue", "true")), overdue);
        assertThat(row.path("overdue").asBoolean()).isTrue();
        assertThat(ids(list(Role.ACCOUNTANT, accountant, Map.of("customerId", customer.toString(), "overdue", "true"))))
                .doesNotContain(dueSoon);
    }

    @Test
    @DisplayName("The queue marks a revision \"of <SKU>\", and costs a fixed number of statements whatever the page")
    void queueShowsRevisionAndCostsFixedStatements() throws Exception {
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued revision = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 3);
        JsonNode opened = data(ask(Role.SALES_STAFF, sales, revision.sku(), List.of(10), null)
                .andExpect(status().isOk()));
        UUID id = UUID.fromString(opened.path("id").asText());
        assertThat(opened.path("revisionOf").path("sku").asText()).isEqualTo(parent.sku());
        assertThat(jdbc.queryForMap("SELECT revision_of_customer_sku_id, revision_of_sku FROM ordering.cost_request "
                + "WHERE id = ?", id)).containsEntry("revision_of_customer_sku_id", parent.id())
                .containsEntry("revision_of_sku", parent.sku());
        JsonNode plain = data(ask(Role.SALES_STAFF, sales, parent.sku(), List.of(10), null)
                .andExpect(status().isOk()));
        assertThat(plain.path("revisionOf").isNull() || plain.path("revisionOf").isMissingNode()).isTrue();

        for (int i = 0; i < 6; i++) {
            String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
            ask(i % 2 == 0 ? Role.SALES_STAFF : Role.SALES_MANAGER, i % 2 == 0 ? sales : manager, sku,
                    List.of(10, 20), null).andExpect(status().isOk());
        }
        assertThat(row(list(Role.ACCOUNTANT, accountant, Map.of("customerId", customer.toString(), "size", "50")),
                id).path("revisionOf").path("sku").asText()).isEqualTo(parent.sku());
        long two = statements(Role.ACCOUNTANT, accountant, 2);
        long eight = statements(Role.ACCOUNTANT, accountant, 8);
        assertThat(eight).as("page of 8 vs page of 2").isEqualTo(two);
        assertThat(statements(Role.SALES_STAFF, sales, 8)).as("Sales' scoped page of 8 vs 2")
                .isEqualTo(statements(Role.SALES_STAFF, sales, 2));
    }

    // ---- SOAT-CODE-3 ------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("SOAT-CODE-3 #1: a design leaves the quote request and comes back - a new source asks again beside "
            + "Sales' ask; the cartons are what the live sources ask; a sheet from 300 leaves 100 waiting")
    void withdrawnSourceAsksAgain() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID design = CustomerSkuRows.designOf(jdbc, a);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(design, project), 100));
        costRequests.followQuoteRequest(request);
        UUID id = (UUID) requestOf(a.sku()).get("id");
        ask(Role.SALES_STAFF, sales, a.sku(), List.of(300), null).andExpect(status().isOk());

        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET status = 'DRAFT' WHERE id = ?",
                design));
        costRequests.followQuoteRequest(request);
        assertThat(statusOf(id)).as("Sales' ask keeps it open").isEqualTo("OPEN");
        assertThat(liveCartons(id)).containsExactly(300);

        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET status = 'APPROVED' WHERE id = ?",
                design));
        costRequests.followQuoteRequest(request);
        costRequests.followQuoteRequest(request);
        assertThat(sourcesOf(id)).filteredOn(s -> request.equals(s.get("quote_request_id"))).hasSize(2)
                .filteredOn(s -> s.get("withdrawn_at") == null).singleElement()
                .satisfies(s -> assertThat(s.get("cartons")).isEqualTo("{100}"));
        assertThat(liveCartons(id)).containsExactly(100, 300);

        JsonNode sheet = data(enterSheet(a.sku(), 300).andExpect(status().isOk()));
        UUID sheetId = UUID.fromString(sheet.path("id").asText());
        assertThat(statusOf(id)).isEqualTo("OPEN");
        assertThat(row(list(Role.ACCOUNTANT, accountant, Map.of("customerId", customer.toString())), id)
                .path("missingCartons").toString()).isEqualTo("[100]");
        assertThat(events.stream(CostSheetPublished.class).filter(e -> e.costSheetId().equals(sheetId)))
                .singleElement().satisfies(e -> {
                    assertThat(e.fulfilledRequestIds()).isEmpty();
                    assertThat(e.stillMissingCartons()).containsExactly(100);
                });
    }

    @Test
    @DisplayName("SOAT-CODE-3 #2: a SKU taken off the drawn draft, then a count changed on it - each source no longer "
            + "carried is withdrawn after the edit commits and its request, left with none, cancelled")
    void draftEditsWithdraw() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued b = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40,
                inProject(CustomerSkuRows.designOf(jdbc, b), project), 20));
        costRequests.followQuoteRequest(request);
        UUID ofA = (UUID) requestOf(a.sku()).get("id");
        UUID ofB = (UUID) requestOf(b.sku()).get("id");
        UUID quoteId = UUID.fromString(data(http.asRole(Role.SALES_STAFF, sales,
                post("/api/v1/design-project-quote-requests/" + request + "/quote")).andExpect(status().isCreated()))
                .path("id").asText());
        Await.until("the sources name the quote", ASYNC, () -> quoteId.equals(sourcesOf(ofA).get(0).get("quote_id"))
                && quoteId.equals(sourcesOf(ofB).get(0).get("quote_id")));

        CurrentUser caller = new CurrentUser(sales, "sales-" + sales, Set.of(Role.SALES_STAFF), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        Quotes.QuoteView draft = quotes.get(caller, quoteId);
        Quotes.LineView lineB = draft.lines().stream().filter(l -> b.sku().equals(l.sku())).findFirst().orElseThrow();
        assertThat(lineB.tiers()).as("a drawn line carries its own cartons").isEmpty();
        Quotes.QuoteView edited = quotes.edit(caller, quoteId, draft.version(), draftOf(draft,
                List.of(new Quotes.Line(b.sku(), 20, List.of(), false, lineB.batchCartons(), BigDecimal.ZERO))));
        Await.until("A's request cancelled", ASYNC, () -> "CANCELLED".equals(statusOf(ofA)));
        assertThat(jdbc.queryForObject("SELECT cancel_kind FROM ordering.cost_request WHERE id = ?", String.class,
                ofA)).isEqualTo("REQUEST_CLOSED");
        assertThat(statusOf(ofB)).isEqualTo("OPEN");
        assertThat(liveCartons(ofB)).containsExactly(20);

        quotes.edit(caller, quoteId, edited.version(), draftOf(edited,
                List.of(new Quotes.Line(b.sku(), 25, List.of(), false, List.of(25), BigDecimal.ZERO))));
        Await.until("B's request cancelled: 20 is no longer on the quote", ASYNC,
                () -> "CANCELLED".equals(statusOf(ofB)));
        costRequests.followQuoteRequest(request);
        assertThat(openOf(customer)).as("the quote request drawn asks only what the quote carries").isZero();
    }

    @Test
    @DisplayName("SOAT-CODE-3 #2: a sent quote swept EXPIRED withdraws its sources and cancels its requests")
    void expiredQuoteWithdraws() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40));
        costRequests.followQuoteRequest(request);
        UUID id = (UUID) requestOf(a.sku()).get("id");
        UUID quoteId = UUID.fromString(data(http.asRole(Role.SALES_STAFF, sales,
                post("/api/v1/design-project-quote-requests/" + request + "/quote")).andExpect(status().isCreated()))
                .path("id").asText());
        Await.until("the source names the quote", ASYNC, () -> quoteId.equals(sourcesOf(id).get(0).get("quote_id")));
        // Sent long ago and past its validity, as a quote the sweeper finds (sending itself is QuoteIntegrationTest's).
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE ordering.quote_line SET batch_cartons = ARRAY[cartons], "
                    + "shipping_surcharge_per_carton = 0 WHERE quote_id = ? AND cartons IS NOT NULL", quoteId);
            jdbc.update("""
                    UPDATE ordering.quote SET status = 'SENT', sent_at = NOW() - interval '2 days', sent_by = ?,
                           created_at = NOW() - interval '3 days', valid_until = NOW() - interval '1 minute',
                           delivery_line1 = '12 Le Loi', delivery_recipient_name = 'Kho nhan hang',
                           delivery_phone = '0901234567', delivery_ward_code = '26734',
                           delivery_ward_name = 'Phuong Ben Nghe', delivery_country_code = 'VN',
                           delivery_province_code = '79', delivery_province_name = 'Thanh pho Ho Chi Minh',
                           origin_warehouse_id = ?, planned_delivery_batches = 1
                     WHERE id = ?""", sales, com.stockflow.support.DemoData.WAREHOUSE_HCM, quoteId);
        });

        assertThat(quotes.expireDue(500)).isPositive();
        Await.until("the request cancelled with its expired quote", ASYNC, () -> "CANCELLED".equals(statusOf(id)));
        assertThat(sourcesOf(id)).allSatisfy(s -> assertThat(s.get("withdrawn_at")).isNotNull());
    }

    @Test
    @DisplayName("SOAT-CODE-3 #3: following a quote request leaves a BLOCKED SKU's request alone and cancels an "
            + "OBSOLETE one's as SKU_RETIRED")
    void blockedAndObsoleteSkus() {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40));
        costRequests.followQuoteRequest(request);
        UUID id = (UUID) requestOf(a.sku()).get("id");

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE id = ?",
                a.id()));
        costRequests.followQuoteRequest(request);
        assertThat(statusOf(id)).isEqualTo("OPEN");
        assertThat(sourcesOf(id)).singleElement().satisfies(s -> assertThat(s.get("withdrawn_at")).isNull());

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'OBSOLETE', "
                + "obsoleted_at = NOW() WHERE id = ?", a.id()));
        costRequests.followQuoteRequest(request);
        assertThat(jdbc.queryForMap("SELECT status, cancel_kind FROM ordering.cost_request WHERE id = ?", id))
                .containsEntry("status", "CANCELLED").containsEntry("cancel_kind", "SKU_RETIRED");
    }

    @Test
    @DisplayName("SOAT-CODE-3 #4: a request Sales cancelled is not reopened by the quote request asking the same again; "
            + "other cartons asked open a new one")
    void salesCancellationStands() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID design = CustomerSkuRows.designOf(jdbc, a);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(design, project), 40));
        costRequests.followQuoteRequest(request);
        UUID id = (UUID) requestOf(a.sku()).get("id");
        long version = jdbc.queryForObject("SELECT version FROM ordering.cost_request WHERE id = ?", Long.class, id);
        cancel(id, version, "Khach bo ma nay").andExpect(status().isOk());

        costRequests.followQuoteRequest(request);
        requested(request, project);
        Await.until("the repeated ask followed", ASYNC, this::eventsDone);
        assertThat(count("SELECT count(*) FROM ordering.cost_request WHERE sku = ? AND status = 'OPEN'", a.sku()))
                .isZero();

        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_project_quote_request_line SET cartons = 60 "
                + "WHERE request_id = ? AND draft_id = ?", request, design));
        costRequests.followQuoteRequest(request);
        Map<String, Object> reopened = requestOf(a.sku());
        assertThat(reopened).containsEntry("status", "OPEN");
        assertThat(reopened.get("id")).isNotEqualTo(id);
        assertThat(liveCartons((UUID) reopened.get("id"))).containsExactly(60);
    }

    @Test
    @DisplayName("SOAT-CODE-3 #12: a cancel waiting on the SKU's lock while a sheet fulfils the request answers "
            + "COST_REQUEST_NOT_OPEN, not a version conflict")
    void cancelLosingToFulfilment() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        JsonNode opened = data(ask(Role.SALES_STAFF, sales, sku, List.of(10), null).andExpect(status().isOk()));
        UUID id = UUID.fromString(opened.path("id").asText());
        long version = opened.path("version").asLong();
        CurrentUser caller = new CurrentUser(sales, "sales-" + sales, Set.of(Role.SALES_STAFF), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        CountDownLatch held = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> fulfilling = pool.submit(() -> tx.executeWithoutResult(s -> {
                jdbc.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 0))) l",
                        Integer.class, "cost-sheet:" + sku);
                held.countDown();
                Await.until("the cancel waits on the SKU's lock", ASYNC, () -> waitingOnAdvisoryLocks() > 0);
                costSheets.enter(new CostSheetService.EnterCostSheetCommand(sku, null, null,
                        List.of(new CostBreak(1, BigDecimal.valueOf(1000))), null, null), accountant);
            }));
            held.await(20, TimeUnit.SECONDS);
            Future<Throwable> cancelling = pool.submit(() -> {
                try {
                    costRequests.cancel(caller, id, version, "Khach doi y");
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            fulfilling.get(30, TimeUnit.SECONDS);
            assertThat(cancelling.get(30, TimeUnit.SECONDS)).isInstanceOf(BusinessException.class)
                    .satisfies(t -> assertThat(((BusinessException) t).errorCode())
                            .isEqualTo(ErrorCode.COST_REQUEST_NOT_OPEN));
        } finally {
            pool.shutdownNow();
        }
        assertThat(statusOf(id)).isEqualTo("FULFILLED");
    }

    @Test
    @DisplayName("SOAT-CODE-3 #9: the reminder job skips a request another transaction holds, without waiting, and "
            + "reminds it once it is free")
    void noticesSkipLockedRows() throws Exception {
        String late = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        Instant now = Instant.now();
        UUID overdue = openedAt(late, now.minus(Duration.ofHours(10)), now.minus(Duration.ofMinutes(1)));
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(s -> {
                jdbc.queryForObject("SELECT 1 FROM ordering.cost_request WHERE id = ? FOR UPDATE", Integer.class,
                        overdue);
                held.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            held.await(20, TimeUnit.SECONDS);
            pool.submit(() -> costRequests.sendNotices(Duration.ofHours(2), 500)).get(10, TimeUnit.SECONDS);
            assertThat(events.stream(CostRequestOverdue.class).filter(e -> e.costRequestId().equals(overdue)))
                    .as("held elsewhere: skipped").isEmpty();
            release.countDown();
            holder.get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        costRequests.sendNotices(Duration.ofHours(2), 500);
        assertThat(events.stream(CostRequestOverdue.class).filter(e -> e.costRequestId().equals(overdue))).hasSize(1);
    }

    @Test
    @DisplayName("SOAT-CODE-3 test gap: the quote request followed and Sales asking for the same SKU at once - one "
            + "request, one live source of the quote request, no failure, no deadlock")
    void concurrentFollowAndAsk() throws Exception {
        CustomerSkuRows.Issued a = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = project();
        UUID request = projectRequest(project, Map.of(inProject(CustomerSkuRows.designOf(jdbc, a), project), 40));
        CurrentUser caller = new CurrentUser(sales, "sales-" + sales, Set.of(Role.SALES_STAFF), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        int threads = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> runs = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                boolean follow = i % 2 == 0;
                runs.add(pool.submit(() -> {
                    start.await();
                    if (follow) {
                        costRequests.followQuoteRequest(request);
                    } else {
                        costRequests.ask(caller, new CostRequestService.AskCommand(a.sku(), List.of(40, 80), null));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM ordering.cost_request WHERE sku = ?", a.sku())).isEqualTo(1L);
        UUID id = (UUID) requestOf(a.sku()).get("id");
        assertThat(statusOf(id)).isEqualTo("OPEN");
        assertThat(count("SELECT count(*) FROM ordering.cost_request_source WHERE quote_request_id = ? "
                + "AND withdrawn_at IS NULL", request)).isEqualTo(1L);
        assertThat(count("SELECT count(*) FROM ordering.cost_request_source WHERE cost_request_id = ? "
                + "AND kind = 'SALES_ASK'", id)).isEqualTo(3L);
        assertThat(liveCartons(id)).containsExactly(40, 80);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private List<Integer> liveCartons(UUID costRequest) {
        return jdbc.queryForList("SELECT DISTINCT unnest(cartons) AS c FROM ordering.cost_request_source "
                + "WHERE cost_request_id = ? AND withdrawn_at IS NULL ORDER BY c", Integer.class, costRequest);
    }

    private long waitingOnAdvisoryLocks() {
        return count("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted");
    }

    private static Quotes.Draft draftOf(Quotes.QuoteView view, List<Quotes.Line> lines) {
        return new Quotes.Draft(view.validUntil(), view.terms(), lines, view.requestedDeliveryDate(),
                view.fees().stream().map(f -> new Quotes.Fee(f.kind(), f.sku(), f.amount())).toList(),
                view.plannedDeliveryBatches(), view.deliveryProvinceCode(), view.deliveryProvinceName(),
                view.deliveryAddressId(), view.originWarehouseId(), null);
    }

    private long statements(Role role, UUID user, int size) throws Exception {
        Map<String, String> params = Map.of("customerId", customer.toString(), "size", String.valueOf(size));
        list(role, user, params);
        ThreadStatements.reset();
        JsonNode page = list(role, user, params);
        long count = ThreadStatements.count();
        assertThat(page.path("items")).hasSize(size);
        return count;
    }

    /** A request opened by hand at {@code openedAt}, due at {@code dueAt}, asked by Sales. */
    private UUID openedAt(String sku, Instant openedAt, Instant dueAt) {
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
                    VALUES (?, ?, 'SALES_ASK', '{10}', ?, ?, 0, NOW())""", Identifiers.newId(), id, sales,
                    Timestamp.from(openedAt));
        });
        return id;
    }

    private void requested(UUID request, UUID project) {
        List<DesignProjectQuoteRequested.Line> lines = jdbc.query("""
                SELECT l.draft_id, l.cartons FROM design.design_project_quote_request_line l WHERE l.request_id = ?""",
                (rs, i) -> new DesignProjectQuoteRequested.Line(rs.getObject(1, UUID.class), null, rs.getInt(2)),
                request);
        tx.executeWithoutResult(s -> publisher.publishEvent(new DesignProjectQuoteRequested(request, project, customer,
                lines, wanted, Instant.now())));
    }

    /** Whether no event publication of this test's listeners is still waiting. */
    private boolean eventsDone() {
        return count("SELECT count(*) FROM event_publication WHERE completion_date IS NULL AND listener_id LIKE ? "
                + "AND publication_date >= ?", "%CostRequestSourcesListener%", Timestamp.from(started)) == 0;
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

    private long openOf(UUID customerId) {
        return count("SELECT count(*) FROM ordering.cost_request WHERE customer_id = ? AND status = 'OPEN'",
                customerId);
    }

    private Map<String, Object> requestOf(String sku) {
        return jdbc.queryForMap("SELECT * FROM ordering.cost_request WHERE sku = ? ORDER BY opened_at DESC LIMIT 1",
                sku);
    }

    private String statusOf(UUID id) {
        return jdbc.queryForObject("SELECT status FROM ordering.cost_request WHERE id = ?", String.class, id);
    }

    private List<Map<String, Object>> sourcesOf(UUID costRequest) {
        return jdbc.queryForList("SELECT kind, quote_request_id, quote_id, cartons::text AS cartons, withdrawn_at "
                + "FROM ordering.cost_request_source WHERE cost_request_id = ? ORDER BY requested_at, id", costRequest);
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private ResultActions ask(Role role, UUID user, String sku, List<Integer> cartons, UUID quoteId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", sku);
        body.put("cartons", cartons);
        body.put("quoteId", quoteId);
        return http.asRole(role, user, post(REQUESTS).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body)));
    }

    private ResultActions cancel(UUID id, long version, String reason) throws Exception {
        return http.asRole(Role.SALES_STAFF, sales, post(REQUESTS + "/" + id + "/cancellation")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("version", version, "reason", reason))));
    }

    private ResultActions enterSheet(String sku, int minCartons) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", sku);
        body.put("breaks", List.of(Map.of("minCartons", minCartons, "unitCost", 1000)));
        return http.asRole(Role.ACCOUNTANT, accountant, post("/api/v1/cost-sheets")
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
    }

    private JsonNode list(Role role, UUID user, Map<String, String> params) throws Exception {
        MockHttpServletRequestBuilder request = get(REQUESTS);
        params.forEach(request::param);
        return data(http.asRole(role, user, request).andExpect(status().isOk()));
    }

    private static JsonNode row(JsonNode page, UUID id) {
        for (JsonNode item : page.path("items")) {
            if (item.path("id").asText().equals(id.toString())) {
                return item;
            }
        }
        throw new AssertionError("request " + id + " not in " + page);
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        page.path("items").forEach(item -> ids.add(UUID.fromString(item.path("id").asText())));
        return ids;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }
}
