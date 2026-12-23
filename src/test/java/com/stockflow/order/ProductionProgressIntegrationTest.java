package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.SampleRound;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.order.internal.service.ProductionProgressService;
import com.stockflow.order.internal.service.ProductionSampleService;
import com.stockflow.support.Await;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PresigningStorage;
import com.stockflow.support.PrintSamples;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import org.hibernate.Session;
import org.hibernate.SessionEventListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Tiến độ đơn của khách", {@code GET /api/v1/production-progress} (role screens G-1; QUYET-DINH B6), over HTTP with
 * the real grants: one row per delivery batch still to be delivered, in the state the order page shows it, with its
 * production order and the print sample waiting for the customer - and never what production keeps to itself. Each view, the
 * {@code responsibleToMe} reach of an owner, a cover, another salesperson and a manager, the distinct-order count, and
 * a page whose statements do not grow with its size.
 *
 * <p>Annotated as {@code ProductionOrderDispatchSecurityIntegrationTest} is, so the two share one application context;
 * each test's order - a confirmed order of a signed contract, 12 then 8 cartons, shipping from a warehouse of its own
 * with no stock - is {@link ProductionOrderDispatchFixtures}'. Every request names that order or its customer, so the
 * rest of the shared database never enters the counts.</p>
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class, PresigningStorage.Config.class})
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionProgressIntegrationTest extends ProductionOrderDispatchFixtures {

    private static final String PROGRESS = "/api/v1/production-progress";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired ProductionSampleService samples;
    @Autowired ProductionProgressService progress;
    @Autowired Clock clock;

    private SecuredMvc http;
    private SalesOwners people;
    private UUID owner;
    private UUID orderId;

    @BeforeEach
    void anOrderOfACustomerWithAnOwner() {
        http = new SecuredMvc(mockMvc, decoder);
        people = new SalesOwners(context);
        owner = people.salesperson();
        orderId = confirmedOrder();
        people.own(customerId, owner);
        // Signing and choosing the warehouse recompute the order's delay alerts after commit, asynchronously
        // (DelayAlertListener on ContractOrderSaved). Wait for them first: a recompute landing after this point
        // reconciles the alerts a test opens by hand against the order's facts and closes them (a DELIVERY_LATE whose
        // window has not ended "no longer holds"), and theBatchesAtRisk read one batch where it had opened two.
        Await.until("the order's after-commit listeners", ASYNC, () -> pendingPublications(orderId) == 0);
        // Whatever the system's own jobs opened for this order is closed: each test opens the alerts it reads.
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.delay_alert SET closed_at = NOW() WHERE sales_order_id = ? AND closed_at IS NULL",
                orderId));
    }

    private JsonNode read(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(http.asRole(role, user, request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).path("data");
    }

    private JsonNode ofOrder(Role role, UUID user, String view) throws Exception {
        return read(role, user, get(PROGRESS).param("view", view).param("salesOrderId", orderId.toString()));
    }

    @Test
    @DisplayName("G-1 view ALL and WAITING_STOCK: both batches of the order, window order, waiting for stock, their "
            + "cartons needed and held; orderCount counts the two batches of one order once")
    void bothBatchesWaitForStock() throws Exception {
        for (String view : List.of("ALL", "WAITING_STOCK")) {
            JsonNode found = ofOrder(Role.SALES_STAFF, owner, view);
            assertThat(found.path("rows").path("totalElements").asLong()).as(view).isEqualTo(2);
            assertThat(found.path("orderCount").asLong()).as("two batches, one order").isEqualTo(1);
            JsonNode first = found.path("rows").path("items").get(0);
            JsonNode second = found.path("rows").path("items").get(1);
            assertThat(first.path("batchSeq").asInt()).isEqualTo(1);
            assertThat(second.path("batchSeq").asInt()).isEqualTo(2);
            assertThat(first.path("batchState").asText()).isEqualTo("AWAITING_STOCK");
            assertThat(first.path("orderId").asText()).isEqualTo(orderId.toString());
            assertThat(first.path("customerId").asText()).isEqualTo(customerId.toString());
            assertThat(first.path("customerName").asText()).isEqualTo("Dispatch Test Co");
            assertThat(first.path("salesOwnerId").asText()).isEqualTo(owner.toString());
            assertThat(first.path("shippingWarehouseId").asText()).isEqualTo(a.id().toString());
            assertThat(first.path("shippingWarehouseName").asText()).isEqualTo("Warehouse " + a.code());
            assertThat(first.path("windowStart").asText()).isEqualTo(today.plusDays(21).toString());
            assertThat(first.path("lines").get(0).path("cartons").asInt()).isEqualTo(12);
            assertThat(first.path("lines").get(0).path("heldCartons").asInt()).isZero();
            assertThat(second.path("lines").get(0).path("cartons").asInt()).isEqualTo(8);
            assertThat(first.has("productionOrder")).as("none made yet").isFalse();
            assertThat(first.has("sampleRound")).isFalse();
        }
        JsonNode waiting = ofOrder(Role.SALES_STAFF, owner, "AWAITING_SAMPLE");
        assertThat(waiting.path("rows").path("totalElements").asLong()).isZero();
        assertThat(waiting.path("orderCount").asLong()).isZero();
    }

    @Test
    @DisplayName("G-1 view AWAITING_SAMPLE: the batch whose production order waits for the customer's answer on a print "
            + "sample, with the round and the free rounds; the production order without its note")
    void aPrintSampleWaitingForTheCustomer() throws Exception {
        ProductionOrder draft = productionOrders.drawUp(orderId, 1, ProductionOrderService.WorkshopChoice.NONE, coordinator);
        ProductionOrder sent = productionOrders.send(draft.id(), draft.version(), coordinator);
        ProductionOrder accepted = productionOrders.accept(sent.id(), sent.version(), today.plusDays(10), "note",
                coordinator);
        samples.open(accepted.id(), null, null, PrintSamples.photos(1), coordinator);

        JsonNode found = ofOrder(Role.SALES_STAFF, owner, "AWAITING_SAMPLE");
        assertThat(found.path("rows").path("totalElements").asLong()).isEqualTo(1);
        JsonNode row = found.path("rows").path("items").get(0);
        assertThat(row.path("batchSeq").asInt()).isEqualTo(1);
        assertThat(row.path("productionOrder").path("code").asText()).isEqualTo(sent.code());
        assertThat(row.path("productionOrder").path("status").asText()).isEqualTo("SAMPLE_PENDING");
        assertThat(row.path("productionOrder").path("cartons").asInt()).isEqualTo(12);
        assertThat(row.path("productionOrder").path("receivedCartons").asInt()).isZero();
        assertThat(row.path("productionOrder").path("expectedCompletionDate").asText())
                .isEqualTo(today.plusDays(10).toString());
        assertThat(row.path("sampleRound").path("roundNo").asInt()).isEqualTo(1);
        assertThat(row.path("sampleRound").path("countedRounds").asInt()).isEqualTo(1);
        int free = jdbc.queryForObject("SELECT free_sample_rounds FROM ordering.sales_contract WHERE order_id = ? "
                + "AND status <> 'CANCELLED'", Integer.class, orderId);
        assertThat(row.path("sampleRound").path("freeRounds").asInt()).isEqualTo(free);
        assertThat(row.path("sampleRound").path("freeRoundsExceeded").asBoolean()).isEqualTo(1 > free);
        assertNothingInternal(found);

        // KE-HOACH §2.4 (lead's question 5): the latest round's photos and, once answered, the customer's note, as the
        // sample rounds read shows them - media references only, their bytes through that read's view-url.
        JsonNode latest = row.path("latestSampleRound");
        UUID roundId = UUID.fromString(latest.path("id").asText());
        assertThat(latest.path("roundNo").asInt()).isEqualTo(1);
        assertThat(latest.path("state").asText()).isEqualTo("WAITING");
        assertThat(latest.path("openedAt").isMissingNode()).isFalse();
        assertThat(latest.has("answeredAt")).isFalse();
        assertThat(latest.has("customerNote")).isFalse();
        assertThat(latest.path("media")).hasSize(1);
        JsonNode photo = latest.path("media").get(0);
        assertThat(photo.path("fileName").asText()).isEqualTo("sample-0.jpg");
        assertThat(photo.path("contentType").asText()).isEqualTo("image/jpeg");
        assertThat(photo.path("video").asBoolean()).isFalse();
        assertThat(photo.path("sizeBytes").asLong()).isPositive();
        assertThat(latest.toString()).as("no link in a list: links are signed on demand").doesNotContain("http",
                "url", "storage");
        UUID mediaId = UUID.fromString(photo.path("id").asText());
        http.asRole(Role.SALES_STAFF, owner, get("/api/v1/production-orders/" + sent.id() + "/sample-rounds/"
                + roundId + "/media/" + mediaId + "/view-url")).andExpect(status().isOk());

        // The customer answers from its portal account (13 BR-13): the fixture's customer is given one.
        UUID portal = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", portal,
                customerId));
        samples.answer(customerId, portal, roundId, SampleRound.Result.REPRINT_REQUESTED, "Màu logo nhạt hơn mẫu");

        JsonNode answered = ofOrder(Role.SALES_STAFF, owner, "ALL").path("rows").path("items").get(0);
        assertThat(answered.path("batchSeq").asInt()).isEqualTo(1);
        assertThat(answered.has("sampleRound")).as("nothing waits for the customer any more").isFalse();
        JsonNode answeredRound = answered.path("latestSampleRound");
        assertThat(answeredRound.path("id").asText()).isEqualTo(roundId.toString());
        assertThat(answeredRound.path("state").asText()).isEqualTo("REPRINT_REQUESTED");
        assertThat(answeredRound.path("customerNote").asText()).isEqualTo("Màu logo nhạt hơn mẫu");
        assertThat(answeredRound.path("answeredAt").isMissingNode()).isFalse();
        assertThat(answeredRound.path("media")).hasSize(1);
    }

    @Test
    @DisplayName("G-1 view AT_RISK: the batches with an open delay alert - on the batch or its production order; "
            + "DELIVERY_LATE counts only for those who follow delivery (Sales yes, the coordinator no)")
    void theBatchesAtRisk() throws Exception {
        UUID first = batch(1);
        UUID second = batch(2);
        openAlert("DELIVERY_LATE", second);

        JsonNode forSales = ofOrder(Role.SALES_STAFF, owner, "AT_RISK");
        assertThat(forSales.path("rows").path("totalElements").asLong()).isEqualTo(1);
        JsonNode late = forSales.path("rows").path("items").get(0);
        assertThat(late.path("batchId").asText()).isEqualTo(second.toString());
        assertThat(late.path("alerts").get(0).path("type").asText()).isEqualTo("DELIVERY_LATE");
        assertThat(late.path("alerts").get(0).path("since").isMissingNode()).isFalse();
        assertThat(ofOrder(Role.PRODUCTION_COORDINATOR, coordinator, "AT_RISK").path("rows").path("totalElements")
                .asLong()).as("the coordinator does not follow delivery").isZero();

        openAlert("PO_NEEDED", first);
        JsonNode both = ofOrder(Role.SALES_STAFF, owner, "AT_RISK");
        assertThat(both.path("rows").path("totalElements").asLong()).isEqualTo(2);
        assertThat(both.path("orderCount").asLong()).isEqualTo(1);
        JsonNode forTheCoordinator = ofOrder(Role.PRODUCTION_COORDINATOR, coordinator, "AT_RISK");
        assertThat(forTheCoordinator.path("rows").path("items").get(0).path("batchId").asText())
                .isEqualTo(first.toString());
        assertThat(forTheCoordinator.path("rows").path("items").get(0).path("alerts").size()).isEqualTo(1);
    }

    @Test
    @DisplayName("G-1 responsibleToMe: the owner and the cover in force see the order; another salesperson and a "
            + "manager get an empty page")
    void responsibleToMeIsOwnerAndCover() throws Exception {
        UUID standIn = people.salesperson();
        UUID other = people.salesperson();
        UUID manager = people.account("SALES_MANAGER");
        people.cover(owner, standIn, BusinessCalendar.date(clock.instant()));

        for (UUID sees : List.of(owner, standIn)) {
            JsonNode mine = read(Role.SALES_STAFF, sees, get(PROGRESS).param("responsibleToMe", "true")
                    .param("salesOrderId", orderId.toString()));
            assertThat(mine.path("rows").path("totalElements").asLong()).isEqualTo(2);
        }
        JsonNode notMine = read(Role.SALES_STAFF, other, get(PROGRESS).param("responsibleToMe", "true"));
        assertThat(notMine.path("rows").path("totalElements").asLong()).isZero();
        assertThat(notMine.path("orderCount").asLong()).isZero();
        assertThat(read(Role.SALES_MANAGER, manager, get(PROGRESS).param("responsibleToMe", "true"))
                .path("rows").path("totalElements").asLong()).isZero();
        // Without the flag another salesperson follows every customer's progress, as the schedule always did.
        assertThat(ofOrder(Role.SALES_STAFF, other, "ALL").path("rows").path("totalElements").asLong()).isEqualTo(2);
    }

    @Test
    @DisplayName("WF03 (SORT-COL-0303): the row touched last is first - drawing up, then sending, the production order "
            + "of one batch or the other brings that batch's row up, also under responsibleToMe")
    void theRowTouchedLastIsFirst() throws Exception {
        for (String mine : List.of("false", "true")) {
            assertThat(firstBatch(mine)).as("responsibleToMe=%s: nothing touched yet, batches by number".formatted(mine))
                    .isEqualTo(1);
        }

        ProductionOrder second = productionOrders.drawUp(orderId, 2, ProductionOrderService.WorkshopChoice.NONE, coordinator);
        for (String mine : List.of("false", "true")) {
            assertThat(firstBatch(mine)).as("responsibleToMe=%s: a production order drawn up for batch 2".formatted(mine))
                    .isEqualTo(2);
        }

        productionOrders.drawUp(orderId, 1, ProductionOrderService.WorkshopChoice.NONE, coordinator);
        for (String mine : List.of("false", "true")) {
            assertThat(firstBatch(mine)).as("responsibleToMe=%s: then one for batch 1".formatted(mine)).isEqualTo(1);
        }

        productionOrders.send(second.id(), second.version(), coordinator);
        for (String mine : List.of("false", "true")) {
            assertThat(firstBatch(mine)).as("responsibleToMe=%s: batch 2's production order sent".formatted(mine))
                    .isEqualTo(2);
        }
    }

    /** The batch number of the first row of the order's progress, as the owner reads it. */
    private int firstBatch(String responsibleToMe) throws Exception {
        return read(Role.SALES_STAFF, owner, get(PROGRESS).param("view", "ALL")
                .param("salesOrderId", orderId.toString()).param("responsibleToMe", responsibleToMe))
                .path("rows").path("items").get(0).path("batchSeq").asInt();
    }

    @Test
    @DisplayName("G-1: nothing of the production's own in the answer, whatever the caller; a warehouse manager of another "
            + "warehouse does not see the order")
    void nothingInternalAndTheWarehouseRule() throws Exception {
        ProductionOrder draft = productionOrders.drawUp(orderId, 2, ProductionOrderService.WorkshopChoice.NONE, coordinator);
        productionOrders.send(draft.id(), draft.version(), coordinator);
        assertNothingInternal(ofOrder(Role.PRODUCTION_COORDINATOR, coordinator, "ALL"));
        assertNothingInternal(ofOrder(Role.SALES_STAFF, owner, "ALL"));
        assertThat(ofOrder(Role.WAREHOUSE_MANAGER, warehouseManager, "ALL").path("rows").path("totalElements")
                .asLong()).isEqualTo(2);
        UUID elsewhere = managerOf(warehouse());
        assertThat(ofOrder(Role.WAREHOUSE_MANAGER, elsewhere, "ALL").path("rows").path("totalElements").asLong())
                .isZero();
    }

    @Test
    @DisplayName("G-1: 400 VALIDATION_FAILED for an unknown view and a size above 100")
    void badArgumentsAreRefused() throws Exception {
        http.asRole(Role.SALES_STAFF, owner, get(PROGRESS).param("view", "LATE"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        http.asRole(Role.SALES_STAFF, owner, get(PROGRESS).param("size", "101"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        http.asRole(Role.CUSTOMER, owner, get(PROGRESS)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("G-1, jpa-orm-review: a page of one row and a page of two rows of the same match cost the same "
            + "statements - the page's labels and production are read once for the page, not per row")
    void thePageIsReadInAFixedNumberOfStatements() {
        long one = statements(1);
        long two = statements(2);
        assertThat(two).as("page of 2 vs page of 1").isEqualTo(one);
    }

    /**
     * Review T-2: the batch state of every matching order is needed before the page is cut (counts are exact), and it
     * was read order by order - about fifteen statements more per order in progress, on every request, a home tile's
     * {@code size=1} included. The schedules are now read for all the matching orders together.
     *
     * <p>What it counts is Hibernate's statements on the call's session: a statement sent through {@code JdbcTemplate}
     * - the contracts' schedules and plans ({@code SalesContractRepositoryAdapter.restore}) - is not seen. Those are read
     * for all the orders together by construction, a fixed set per {@code IdLists.CHUNK} orders (review N-4).</p>
     */
    @Test
    @DisplayName("G-1, T-2: one matching order or five cost the same statements - the batch states of every match are "
            + "read together, not order by order - and the counts stay exact")
    void theStatementsDoNotGrowWithTheMatchingOrders() {
        long forOne = statementsOfTheCustomer(2);
        // The fixture's salesperson draws the contracts up: while they do, the customer waits for an owner, so anyone
        // may act for it (BR-S12); then it is the owner's again.
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE customer.customer SET sales_owner_state = 'NEEDS_ASSIGNMENT' WHERE id = ?", customerId));
        for (int i = 0; i < 4; i++) {
            confirmedOrder();
        }
        people.own(customerId, owner);
        long forFive = statementsOfTheCustomer(10);

        assertThat(forFive).as("five matching orders vs one").isEqualTo(forOne);
    }

    // ---------------------------------------------------------------------------------------------------------------

    /**
     * The statements one call to the service prepares on its own session, for a page of one row of every batch of the
     * test's customer - {@code matching} of them, two per order, which the call must count exactly.
     */
    private long statementsOfTheCustomer(long matching) {
        return tx.execute(status -> {
            AtomicLong prepared = new AtomicLong();
            entityManager.unwrap(Session.class).addEventListeners(new SessionEventListener() {
                @Override
                public void jdbcPrepareStatementStart() {
                    prepared.incrementAndGet();
                }
            });
            ProductionProgressService.Progress page = progress.progress(new ProductionProgressService.Query(
                    ProductionProgressService.View.ALL, false, customerId, null, 0, 1, owner, true));
            assertThat(page.rows().items()).hasSize(1);
            assertThat(page.rows().totalElements()).isEqualTo(matching);
            assertThat(page.orderCount()).isEqualTo(matching / 2);
            status.setRollbackOnly();
            return prepared.get();
        });
    }

    /** The statements one call to the service prepares on its own session, for a page of {@code size}. */
    private long statements(int size) {
        return tx.execute(status -> {
            AtomicLong prepared = new AtomicLong();
            entityManager.unwrap(Session.class).addEventListeners(new SessionEventListener() {
                @Override
                public void jdbcPrepareStatementStart() {
                    prepared.incrementAndGet();
                }
            });
            ProductionProgressService.Progress page = progress.progress(new ProductionProgressService.Query(
                    ProductionProgressService.View.ALL, false, null, orderId, 0, size, owner, true));
            assertThat(page.rows().items()).hasSize(size);
            status.setRollbackOnly();
            return prepared.get();
        });
    }

    private UUID batch(int seq) {
        return jdbc.queryForObject("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? AND c.status <> 'CANCELLED' AND b.seq = ?""", UUID.class, orderId, seq);
    }

    private void openAlert(String type, UUID batchId) {
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.delay_alert (id, type, delivery_batch_id, sales_order_id, opened_at)
                VALUES (?, ?, ?, ?, NOW())""", Identifiers.newId(), type, batchId, orderId));
    }

    private void assertNothingInternal(JsonNode answer) {
        assertThat(answer.toString()).doesNotContain("acceptanceNote", "slip", "dispatch", "projectedFreeM3", "capacity");
    }
}
