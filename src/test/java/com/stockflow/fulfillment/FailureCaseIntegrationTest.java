package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.DeliveryFailureDecided;
import com.stockflow.contracts.FailedDeliveryTerminated;
import com.stockflow.contracts.HoldForCustomerDecided;
import com.stockflow.inventory.internal.service.CartonQuarantineService;
import com.stockflow.inventory.internal.service.PutawayService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesFollowUpService;
import com.stockflow.procurement.internal.service.ReturnReceiptService;
import com.stockflow.support.Await;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.OutcomeEvidenceUploads;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TripCrews;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Delivery failure cases as Sales decide them since Part 7a (kltn-docs 17 §4.15 steps 62-67, §5.7, BR-42, BR-43; GT-1
 * ... GT-7, GT-30; 03 §4.2; contract P7-api-contract A and B), through the driver app, the real filter chain, the
 * return receipt and the release: the case opens OPEN the moment the driver records the failure - its answer period
 * fixed from that day - and waits for Sales' decision, which says whose fault it was. Each direction has its
 * conditions: a seller's fault is put right only by delivering again, free; holding the goods and terminating are the
 * customer's fault only; nothing is delivered again before the goods are back; with the next batch only while one may
 * be released; by notice only once the answer period passed. While a case waits, nothing later of the order is released.
 * A redelivery that fails again comes back to the same case. Overdue cases are put to Sales by the hourly follow-up.
 * The refused cartons of a delivery with exceptions come back on a receipt of their own, the shipment left delivered.
 *
 * <p>Fixtures are {@link DriverDeliveryIntegrationTest}'s (the trip as the driver finds it) and
 * {@code RedeliveryIntegrationTest}'s (the receipt, the way out of quarantine), kept here so the classes can change
 * apart. Its own context, hence its own database.</p>
 */
@DisplayName("Delivery failure cases decided by Sales (P7a, 17 §4.15, §5.7)")
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=failure-cases",
        "stockflow.upload-inspection.enabled=false"})
class FailureCaseIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String QUARANTINE = "HCM-QC01";
    private static final String ORDERS = "/api/v1/orders";
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    private static final String LOADS = BASE + "/loads";
    private static final String TRIPS = "/api/v1/driver/trips";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.stockflow.common.storage.StagedUploads staged;
    @Autowired com.stockflow.common.storage.FileTransfers transfers;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired RecordedEvents.Recorder recorded;

    private UUID manager;
    private UUID picker;
    private UUID dispatcher;
    private UUID sales;
    private UUID accountant;
    private UUID truck5t;
    private ConfirmedOrders confirmedOrders;
    private CustomerSkuRows.Issued cup;

    @BeforeEach
    void setUp() {
        OutcomeEvidenceUploads.acceptAsPdf(staged, transfers);
        manager = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        sales = staff("SALES_STAFF");
        accountant = staff("ACCOUNTANT");
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        confirmedOrders = new ConfirmedOrders(context);
        // The test's own cup, so the stock it ships and takes back is nobody else's.
        cup = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
        CartonStationSupport.giveCartonsASize(tx, jdbc, cup.sku());
    }

    // ---- scenarios ---------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("GT-2, GT-4, GT-6, GT-7: the driver records the failure - the case is OPEN at once, legacy false, its "
            + "answer period from today by the contract's days; before the goods are back a redelivery is "
            + "DELIVERY_FAILURE_GOODS_NOT_RECEIVED, the seller's fault has nothing to choose, notice is too early; "
            + "the customer's fault may hold the goods (AWAITING_CUSTOMER, the order still SHIPPED - P7c: never put on "
            + "hold; P9, GT-34: no DELIVERY_FAILED), and that hold is withdrawn at any time")
    void aCaseOpensAtTheDriversFailure() throws Exception {
        Out out = arrived(1);
        UUID orderId = orderOf(out.shipment());
        assertThat(cases(orderId)).as("nothing failed yet, nothing to decide").isEmpty();

        failByDriver(out);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class,
                out.shipment())).as("no longer RETURNED by hand: failed until its goods are received")
                .isEqualTo("DELIVERY_FAILED");
        JsonNode opened = onlyCase(orderId);
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        Integer contractDays = jdbc.queryForObject("SELECT failed_delivery_reply_days FROM ordering.sales_contract "
                + "WHERE order_id = ? AND status <> 'CANCELLED'", Integer.class, orderId);
        assertThat(opened.path("status").asText()).isEqualTo("OPEN");
        assertThat(opened.path("legacy").asBoolean()).isFalse();
        assertThat(opened.path("shipmentId").asText()).isEqualTo(out.shipment().toString());
        assertThat(opened.path("failedShipmentId").asText()).isEqualTo(out.shipment().toString());
        assertThat(opened.path("failureReason").asText()).isEqualTo("CUSTOMER_ABSENT");
        assertThat(opened.path("goodsBack").asBoolean()).isFalse();
        assertThat(opened.path("firstFailedOn").asText()).isEqualTo(today.toString());
        assertThat(opened.path("replyDueOn").asText()).as("GT-4: the contract's days from the first failure")
                .isEqualTo(today.plusDays(contractDays == null ? 7 : contractDays).toString());
        assertThat(opened.path("overdue").asBoolean()).isFalse();
        assertThat(opened.path("awaitingDecision").asBoolean()).isTrue();
        assertThat(strings(opened.path("allowedDecisions"))).as("goods not back: no redelivery yet")
                .containsExactlyInAnyOrder("HOLD_FOR_CUSTOMER", "TERMINATE");
        assertThat(opened.path("decisions")).isEmpty();
        // P7c (owner 12/12/2026, 17 BR-42, GT-9): no hold at the failure - the order follows its one shipment, the
        // case alone waits for Sales.
        assertThat(orderStatus(orderId)).as("not held: it follows its shipment - SHIPPED (P9, GT-34)")
                .isEqualTo("SHIPPED");
        assertThat(openHolds(orderId)).isEmpty();
        UUID caseId = UUID.fromString(opened.path("caseId").asText());

        // The removed D58 decisions answer nothing any more.
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"), "{\"mode\":\"OWN_TRIP\",\"cause\":"
                + "\"REFUSED\",\"redeliveryFee\":0,\"note\":\"x\"}")).andExpect(status().isNotFound());
        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), "{\"note\":\"x\",\"basis\":\"AGREED\"}"))
                .andExpect(status().isNotFound());

        // GT-1: whose fault, on what basis, is always said.
        decide(orderId, caseId, "\"basisNote\":\"Khách vắng nhà\",\"decision\":\"HOLD_FOR_CUSTOMER\"")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        decide(orderId, caseId, "\"faultGroup\":\"CUSTOMER\",\"basisNote\":\" \",\"decision\":\"HOLD_FOR_CUSTOMER\"")
                .andExpect(status().isBadRequest());
        // GT-3: delivering again waits for the goods - for either fault.
        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_SEPARATE", ""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_GOODS_NOT_RECEIVED"));
        // GT-6, GT-7: a seller's fault neither keeps the goods for the customer nor terminates.
        decide(orderId, caseId, decision("SELLER", "TERMINATE", ",\"terminationBasis\":\"AGREED\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_DECISION_NOT_ALLOWED"));
        decide(orderId, caseId, decision("SELLER", "HOLD_FOR_CUSTOMER", ""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_DECISION_NOT_ALLOWED"));
        // GT-7: by notice only once the customer's answer period passed.
        decide(orderId, caseId, decision("CUSTOMER", "TERMINATE", ",\"terminationBasis\":\"NOTICE\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_NOTICE_TOO_EARLY"));
        assertThat(onlyCase(orderId).path("status").asText()).as("nothing refused left a trace").isEqualTo("OPEN");
        assertThat(onlyCase(orderId).path("decisions")).isEmpty();

        // GT-6: the customer's fault - the goods are kept until the customer names a day, before they are even back.
        long version = onlyCase(orderId).path("version").asLong();
        JsonNode held = data(decide(orderId, caseId, decision("CUSTOMER", "HOLD_FOR_CUSTOMER", ""))
                .andExpect(status().isOk()));
        assertThat(held.path("status").asText()).isEqualTo("AWAITING_CUSTOMER");
        assertThat(held.path("faultGroup").asText()).isEqualTo("CUSTOMER");
        assertThat(held.path("decisions")).hasSize(1);
        JsonNode hold = held.path("decisions").get(0);
        assertThat(hold.path("decision").asText()).isEqualTo("HOLD_FOR_CUSTOMER");
        assertThat(hold.path("seq").asInt()).isEqualTo(1);
        assertThat(hold.path("basisNote").asText()).isEqualTo("Căn cứ biên bản giao hàng");
        assertThat(held.path("orderStatus").asText()).as("holding the goods is not a way out: the order still waits")
                .isEqualTo("SHIPPED");
        assertThat(recorded.matching(HoldForCustomerDecided.class, e -> e.caseId().equals(caseId))).singleElement()
                .satisfies(e -> assertThat(e.dueFrom()).isEqualTo(today));
        assertThat(recorded.matching(DeliveryFailureDecided.class, e -> e.caseId().equals(caseId))).singleElement()
                .satisfies(e -> {
                    assertThat(e.decision()).isEqualTo("HOLD_FOR_CUSTOMER");
                    assertThat(e.faultGroup()).isEqualTo("CUSTOMER");
                    assertThat(e.feeInstallmentId()).isNull();
                });
        // A decision already made is not made again on the version it was read at.
        sales(body(post(failures(orderId) + "/" + caseId + "/decisions"), "{\"version\":" + version
                + "," + decision("CUSTOMER", "HOLD_FOR_CUSTOMER", "") + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        // 17 §5.7: a hold is withdrawn at any time; the case waits for Sales again.
        String withdrawal = failures(orderId) + "/" + caseId + "/decisions/" + hold.path("decisionId").asText()
                + "/withdrawal";
        withdraw(withdrawal, orderId, " ").andExpect(status().isBadRequest());
        JsonNode reopened = data(withdraw(withdrawal, orderId, "Khách gọi lại, muốn quyết sau")
                .andExpect(status().isOk()));
        assertThat(reopened.path("status").asText()).isEqualTo("OPEN");
        assertThat(reopened.path("decisions").get(0).path("withdrawnReason").asText())
                .isEqualTo("Khách gọi lại, muốn quyết sau");
        assertThat(reopened.path("replyDueOn").asText()).as("GT-4: never reset").isEqualTo(opened.path("replyDueOn")
                .asText());
        withdraw(withdrawal, orderId, "again").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
    }

    @Test
    @DisplayName("BR-42, GT-3, GT-30: batch 1 fails - batch 2 is not released (DELIVERY_FAILURE_DECISION_PENDING) "
            + "before the goods are back, after, and while the goods wait for the customer; once back, a redelivery "
            + "with the next batch names batch 2 (not batch 1: DELIVERY_BATCH_NOT_NEXT); decided, one release frees "
            + "batch 2 and the goods riding with it")
    void anOpenCaseHoldsTheNextBatchBack() throws Exception {
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * cup.unitsPerCarton());
        ConfirmedOrders.Signed signed = confirmedOrders.signedInBatches(DemoData.CUSTOMER_ID, 2,
                ConfirmedOrders.Line.cartons(cup, 2, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, manager);
        UUID orderId = order.orderId();
        List<UUID> batches = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        assertThat(batches).hasSize(2);
        Out out = arrivedOnTrip(packed(orderId));
        failByDriver(out);
        UUID caseId = UUID.fromString(onlyCase(orderId).path("caseId").asText());
        assertThat(releaseRefused(orderId)).as("the goods are on their way back")
                .isEqualTo("DELIVERY_FAILURE_DECISION_PENDING");

        receivedBack(out.shipment());
        JsonNode back = onlyCase(orderId);
        assertThat(back.path("goodsBack").asBoolean()).isTrue();
        assertThat(strings(back.path("allowedDecisions"))).containsExactlyInAnyOrder("REDELIVER_SEPARATE",
                "REDELIVER_WITH_NEXT_BATCH", "REDELIVER_NEW_ADDRESS", "HOLD_FOR_CUSTOMER", "TERMINATE");
        assertThat(back.path("nextBatches")).singleElement().satisfies(next -> {
            assertThat(next.path("deliveryBatchId").asText()).isEqualTo(batches.get(1).toString());
            assertThat(next.path("seq").asInt()).isEqualTo(2);
        });
        assertThat(releaseRefused(orderId)).as("the goods are back, the decision is not made")
                .isEqualTo("DELIVERY_FAILURE_DECISION_PENDING");

        // GT-6: waiting for the customer is no decision - the next batch still waits.
        JsonNode held = data(decide(orderId, caseId, decision("CUSTOMER", "HOLD_FOR_CUSTOMER", ""))
                .andExpect(status().isOk()));
        assertThat(recorded.matching(HoldForCustomerDecided.class, e -> e.caseId().equals(caseId))).singleElement()
                .satisfies(e -> assertThat(e.deliveryBatchId()).isEqualTo(batches.get(0)));
        assertThat(releaseRefused(orderId)).isEqualTo("DELIVERY_FAILURE_DECISION_PENDING");
        withdraw(failures(orderId) + "/" + caseId + "/decisions/" + held.path("decisions").get(0).path("decisionId")
                .asText() + "/withdrawal", orderId, "The customer will take it with batch 2").andExpect(status().isOk());

        releasedFromQuarantine(out.shipment());
        Await.until("the goods that came back held for their case", ASYNC,
                () -> heldForCase(caseId) == cup.unitsPerCarton());
        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_WITH_NEXT_BATCH",
                ",\"travelsWithBatchId\":\"" + batches.get(0) + "\"")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_BATCH_NOT_NEXT"));
        JsonNode decided = data(decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_WITH_NEXT_BATCH",
                ",\"travelsWithBatchId\":\"" + batches.get(1) + "\"")).andExpect(status().isOk()));
        assertThat(decided.path("status").asText()).isEqualTo("REDELIVERY");
        assertThat(decided.path("decisions")).hasSize(2);
        assertThat(decided.path("decisions").get(1).path("travelsWithBatchId").asText())
                .isEqualTo(batches.get(1).toString());
        assertThat(decided.path("orderStatus").asText()).as("P7c: never held - batch 1's units owed again, batch 2 "
                + "to come").isEqualTo("PARTIALLY_FULFILLED");
        assertThat(openHolds(orderId)).isEmpty();

        release(orderId);
        assertThat(jdbc.queryForList("SELECT delivery_batch_id FROM ordering.delivery_batch_release WHERE order_id = ? "
                + "ORDER BY seq", UUID.class, orderId)).as("batch 2 released, with the goods riding with it")
                .containsExactlyElementsOf(batches);
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY");
        assertThat(caseRow(caseId).get("released_at")).isNotNull();
    }

    @Test
    @DisplayName("GT-3, GT-30: the goods back, the seller's fault is put right by delivering again, free (the Accountant's "
            + "fee is DELIVERY_FAILURE_FEE_NOT_EXPECTED; one batch: no WITH_NEXT_BATCH); released, picked, checked and "
            + "handed over the case stays REDELIVERY; that trip fails too - the same case is OPEN again about it, its "
            + "answer period unchanged, and the trip's own receipt comes back to it; terminated, the rest is closed")
    void aRedeliveryThatFailsAgainComesBackToTheSameCase() throws Exception {
        Out out = arrived(1);
        UUID orderId = orderOf(out.shipment());
        failByDriver(out);
        JsonNode opened = onlyCase(orderId);
        UUID caseId = UUID.fromString(opened.path("caseId").asText());
        receivedBack(out.shipment());
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class,
                out.shipment())).as("03 §4.2 step 12: the confirmed receipt makes it RETURNED").isEqualTo("RETURNED");
        assertThat(cartonsOf(out.shipment())).allSatisfy(carton ->
                assertThat(carton).containsEntry("stock_status", "QUARANTINE")
                        .containsEntry("location_code", QUARANTINE));
        assertThat(strings(onlyCase(orderId).path("allowedDecisions"))).as("one batch: nothing to ride with")
                .doesNotContain("REDELIVER_WITH_NEXT_BATCH");
        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_WITH_NEXT_BATCH",
                ",\"travelsWithBatchId\":\"" + UUID.randomUUID() + "\"")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_DECISION_NOT_ALLOWED"))
                .andExpect(jsonPath("$.details.allowed").isArray());
        // GT-1: the seller's fault - only a redelivery, and it is free (its fee refused below).
        decide(orderId, caseId, decision("SELLER", "TERMINATE", ",\"terminationBasis\":\"AGREED\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_DECISION_NOT_ALLOWED"));

        releasedFromQuarantine(out.shipment());
        Await.until("the goods that came back held for their case", ASYNC,
                () -> heldForCase(caseId) == cup.unitsPerCarton());
        JsonNode decided = data(decide(orderId, caseId, decision("SELLER", "REDELIVER_SEPARATE", ""))
                .andExpect(status().isOk()));
        JsonNode made = decided.path("decisions").get(0);
        assertThat(made.path("feeExpected").asBoolean()).as("the seller's fault expects no fee").isFalse();
        // Owner decision 18/12/2026: the Accountant enters a fee only where one is expected.
        as(accountant, "ACCOUNTANT", body(post(failures(orderId) + "/" + caseId + "/decisions/"
                + made.path("decisionId").asText() + "/fee"), "{\"amount\":300000,\"version\":"
                + decided.path("version").asLong() + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_FEE_NOT_EXPECTED"));
        assertThat(decided.path("status").asText()).isEqualTo("REDELIVERY");
        assertThat(decided.path("faultGroup").asText()).isEqualTo("SELLER");
        assertThat(decided.path("decisions").get(0).path("decision").asText()).isEqualTo("REDELIVER_SEPARATE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'FAILED_TRIP_FEE'", Long.class, orderId)).as("free: no fee item").isZero();

        release(orderId);
        Out again = arrivedOnTrip(packed(orderId));
        assertThat(again.shipment()).isNotEqualTo(out.shipment());
        assertThat(caseRow(caseId)).as("GT-30: open until the trip's result").containsEntry("status", "REDELIVERY");
        assertThat(jdbc.queryForObject("SELECT redelivery_shipment_id FROM ordering.delivery_failure_decision "
                + "WHERE case_id = ? AND seq = 1", UUID.class, caseId)).isEqualTo(again.shipment());

        failByDriver(again);
        Map<String, Object> reopened = caseRow(caseId);
        assertThat(reopened).containsEntry("status", "OPEN").containsEntry("failed_shipment_id", again.shipment())
                .containsEntry("receipt_id", null).containsEntry("released_at", null);
        assertThat(reopened.get("reply_due_on").toString()).as("GT-4: never reset")
                .isEqualTo(opened.path("replyDueOn").asText());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delivery_failure_case WHERE order_id = ?",
                Long.class, orderId)).as("the same case, not a second").isEqualTo(1L);
        JsonNode open = onlyCase(orderId);
        assertThat(open.path("goodsBack").asBoolean()).as("the second trip's goods are on their way back").isFalse();
        assertThat(open.path("decisions")).hasSize(1);
        assertThat(orderStatus(orderId)).as("P7c: not held - the redelivery failed, nothing else out; P9: SHIPPED")
                .isEqualTo("SHIPPED");
        assertThat(openHolds(orderId)).isEmpty();

        receivedBack(again.shipment());
        assertThat(caseRow(caseId).get("receipt_id")).as("the second trip's receipt is the case's").isNotNull();

        JsonNode terminated = data(decide(orderId, caseId, decision("CUSTOMER", "TERMINATE",
                ",\"terminationBasis\":\"AGREED\"")).andExpect(status().isOk()));
        assertThat(terminated.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(terminated.path("closedReason").asText()).isEqualTo("TERMINATED");
        assertThat(terminated.path("decisions")).hasSize(2);
        assertThat(recorded.matching(FailedDeliveryTerminated.class, e -> e.caseId().equals(caseId))).singleElement()
                .satisfies(e -> {
                    assertThat(e.basis()).isEqualTo("AGREED");
                    assertThat(e.nothingDelivered()).isTrue();
                });
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("the rest closed once").isEqualTo(cup.unitsPerCarton());
    }

    @Test
    @DisplayName("GT-4, GT-7, step 66: past its answer period an OPEN case is overdue - listed so, put to Sales once by "
            + "the hourly follow-up - and may be terminated by notice")
    void anOverdueCaseIsRemindedAndTerminatedByNotice() throws Exception {
        Out out = arrived(1);
        UUID orderId = orderOf(out.shipment());
        failByDriver(out);
        UUID caseId = UUID.fromString(onlyCase(orderId).path("caseId").asText());
        receivedBack(out.shipment());
        decide(orderId, caseId, decision("CUSTOMER", "TERMINATE", ",\"terminationBasis\":\"NOTICE\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_NOTICE_TOO_EARLY"));

        // The failure was a while ago: the whole answer period moved back, its length kept (ck_..._gt only asks
        // reply_due_on >= first_failed_on; the triggers that keep both written once are off for this one update).
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_failure_case SET first_failed_on = first_failed_on - 30, "
                    + "reply_due_on = reply_due_on - 30 WHERE id = ?", caseId);
        });
        JsonNode late = onlyCase(orderId);
        assertThat(late.path("overdue").asBoolean()).isTrue();
        assertThat(late.path("noticeAllowed").asBoolean()).isTrue();

        SalesFollowUpService.Reminded reminded = context.getBean(SalesFollowUpService.class).remind();
        assertThat(reminded.deliveryFailuresOverdue()).isPositive();
        String key = "delivery-failure-overdue:" + caseId;
        Await.until("Sales told the case is overdue", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?", Long.class, key) > 0);
        long told = jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                Long.class, key);
        context.getBean(SalesFollowUpService.class).remind();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                Long.class, key)).as("once per answer period").isEqualTo(told);

        JsonNode terminated = data(decide(orderId, caseId, decision("CUSTOMER", "TERMINATE",
                ",\"terminationBasis\":\"NOTICE\"")).andExpect(status().isOk()));
        assertThat(terminated.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(terminated.path("closedReason").asText()).isEqualTo("TERMINATED");
        assertThat(terminated.path("terminationBasis").asText()).isEqualTo("NOTICE");
        assertThat(terminated.path("overdue").asBoolean()).as("closed: nothing waits").isFalse();
        assertThat(recorded.matching(FailedDeliveryTerminated.class, e -> e.caseId().equals(caseId))).singleElement()
                .satisfies(e -> assertThat(e.basis()).isEqualTo("NOTICE"));
        decide(orderId, caseId, decision("CUSTOMER", "HOLD_FOR_CUSTOMER", "")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
    }

    @Test
    @DisplayName("03 §4.2 (contract B): a delivery with exceptions opens no case; its receipt takes back only the "
            + "refused carton - the one received is not of the source - as REFUSED_CARTON, into quarantine, and the "
            + "shipment stays delivered with exceptions")
    void theRefusedCartonsOfADeliveryWithExceptionsComeBack() throws Exception {
        Out out = arrived(2);
        List<String> ids = packageIds(out);
        assertThat(ids).hasSize(2);
        record(out, "{\"result\":\"DELIVERED_WITH_EXCEPTIONS\",\"version\":$version,\"podUploadIds\":[" + file()
                + "],\"reservation\":\"1 thùng sai hàng, trả lại\",\"cartons\":[{\"packageId\":\"" + ids.get(0)
                + "\",\"outcome\":\"RECEIVED\"},{\"packageId\":\"" + ids.get(1) + "\",\"outcome\":\"REFUSED\","
                + "\"refusalReason\":\"WRONG_ITEM\",\"photoUploadIds\":[" + file() + "]}]}")
                .andExpect(status().isOk());
        UUID orderId = orderOf(out.shipment());
        assertThat(cases(orderId)).as("delivered, if short: a card (P7b), never a failure case").isEmpty();
        String received = lpnOfPackage(ids.get(0));
        String refused = lpnOfPackage(ids.get(1));

        var receipts = context.getBean(ReturnReceiptService.class);
        ReturnReceiptService.ReturnReceiptView draft = asClerk(() -> receipts.create(new ReturnReceiptService.Create(
                out.shipment(), null, QUARANTINE, "thùng khách từ chối"), picker));
        assertThat(draft.quarantineLocationCode()).isEqualTo(QUARANTINE);
        assertThat(draft.expectedCartons()).extracting(ReturnReceiptService.ExpectedCarton::lpn)
                .as("only what the customer refused comes back").containsExactly(refused);
        Throwable notOfSource = catchThrowable(() -> asClerk(() -> receipts.scan(draft.id(), received, null, picker)));
        assertThat(notOfSource).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) notOfSource).errorCode().name()).isEqualTo("RETURN_CARTON_NOT_OF_SOURCE");
        ReturnReceiptService.ReturnReceiptView scanned = asClerk(() -> receipts.scan(draft.id(), refused, null,
                picker));
        assertThat(scanned.cartons()).singleElement()
                .satisfies(c -> assertThat(c.source()).isEqualTo("REFUSED_CARTON"));
        asClerk(() -> receipts.confirm(draft.id(), picker));

        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class,
                out.shipment())).as("delivered: its status never moves").isEqualTo("DELIVERED_WITH_EXCEPTIONS");
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.order_shipment WHERE id = ?", String.class,
                out.shipment())).isEqualTo("DELIVERED_WITH_EXCEPTIONS");
        assertThat(jdbc.queryForMap("SELECT status, stock_status, location_code FROM inventory.stock_package "
                + "WHERE lpn = ?", refused)).containsEntry("status", "IN_STOCK")
                .containsEntry("stock_status", "QUARANTINE").containsEntry("location_code", QUARANTINE);
        assertThat(jdbc.queryForObject("SELECT status FROM inventory.stock_package WHERE lpn = ?", String.class,
                received)).as("the customer's: it stays out").isEqualTo("CONSUMED");
        assertThat(cases(orderId)).isEmpty();
    }

    // ---- deciding ----------------------------------------------------------------------------------------------------

    /** The order's cases, as Sales read them. */
    private JsonNode cases(UUID orderId) throws Exception {
        return data(sales(get(failures(orderId))).andExpect(status().isOk()));
    }

    /** The one case of an order of one failed shipment. */
    private JsonNode onlyCase(UUID orderId) throws Exception {
        JsonNode all = cases(orderId);
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    /** A decision's fields: whose fault, the basis, the direction, and {@code more} (each starting with a comma). */
    private static String decision(String faultGroup, String kind, String more) {
        return "\"faultGroup\":\"" + faultGroup + "\",\"basisNote\":\"Căn cứ biên bản giao hàng\",\"decision\":\""
                + kind + "\"" + more;
    }

    /** Sales decide {@code caseId} on the version they just read. */
    private ResultActions decide(UUID orderId, UUID caseId, String fields) throws Exception {
        long version = onlyCase(orderId).path("version").asLong();
        return sales(body(post(failures(orderId) + "/" + caseId + "/decisions"), "{\"version\":" + version + ","
                + fields + "}"));
    }

    private ResultActions withdraw(String path, UUID orderId, String reason) throws Exception {
        long version = onlyCase(orderId).path("version").asLong();
        return sales(body(post(path), "{\"reason\":\"" + reason + "\",\"version\":" + version + "}"));
    }

    private Map<String, Object> caseRow(UUID caseId) {
        return jdbc.queryForMap("SELECT status, failed_shipment_id, receipt_id, released_at, reply_due_on "
                + "FROM ordering.delivery_failure_case WHERE id = ?", caseId);
    }

    private String orderStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class, orderId);
    }

    /** The order's holds not resolved: P7c raises none for a failed delivery. */
    private List<String> openHolds(UUID orderId) {
        return jdbc.queryForList("SELECT reason FROM ordering.order_hold WHERE order_id = ? AND resolved_at IS NULL",
                String.class, orderId);
    }

    private UUID orderOf(UUID shipment) {
        return jdbc.queryForObject("SELECT order_id FROM fulfillment.shipment WHERE id = ?", UUID.class, shipment);
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    private static String failures(UUID orderId) {
        return ORDERS + "/" + orderId + "/delivery-failures";
    }

    // ---- the release -------------------------------------------------------------------------------------------------

    private OrderSummary release(UUID orderId) {
        return WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, manager));
    }

    private String releaseRefused(UUID orderId) {
        Throwable refused = catchThrowable(() -> release(orderId));
        assertThat(refused).isInstanceOf(BusinessException.class);
        return ((BusinessException) refused).errorCode().name();
    }

    // ---- the goods coming back ---------------------------------------------------------------------------------------

    private <T> T asClerk(java.util.function.Supplier<T> call) {
        CurrentUser clerk = new CurrentUser(picker, "clerk", Set.of(Role.WAREHOUSE_STAFF), Set.of(),
                DataScope.WAREHOUSE, Set.of("HCM"), Set.of(HCM));
        return WithCurrentUser.call(clerk, DataScope.WAREHOUSE, call);
    }

    /**
     * Every carton of the failed {@code shipment} received back on a return receipt into quarantine and confirmed - what
     * makes the shipment RETURNED (P7a) - and, after the commit, the receipt attached to the shipment's case.
     */
    private void receivedBack(UUID shipment) {
        var receipts = context.getBean(ReturnReceiptService.class);
        List<String> lpns = cartonsOf(shipment).stream().map(c -> (String) c.get("lpn")).toList();
        assertThat(lpns).isNotEmpty();
        asClerk(() -> {
            var draft = receipts.create(new ReturnReceiptService.Create(shipment, null, QUARANTINE,
                    "hàng giao không thành công"), picker);
            for (String lpn : lpns) {
                receipts.scan(draft.id(), lpn, null, picker);
            }
            return receipts.confirm(draft.id(), picker);
        });
        Await.until("the return receipt on the shipment's case", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM ordering.delivery_failure_case WHERE (shipment_id = ? OR failed_shipment_id = ?) "
                        + "AND receipt_id IS NOT NULL", Long.class, shipment, shipment) == 1);
    }

    /** The cartons {@code shipment} carried, with where their stock stands. */
    private List<Map<String, Object>> cartonsOf(UUID shipment) {
        return jdbc.queryForList("""
                SELECT coalesce(p.lpn, l.lpn) AS lpn, s.stock_status, s.location_code
                  FROM fulfillment.package p
                  LEFT JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                  LEFT JOIN inventory.stock_package s ON s.lpn = coalesce(p.lpn, l.lpn)
                 WHERE p.shipment_id = ? AND coalesce(p.lpn, l.lpn) IS NOT NULL""", shipment);
    }

    private String lpnOfPackage(String packageId) {
        return jdbc.queryForObject("""
                SELECT coalesce(p.lpn, l.lpn) FROM fulfillment.package p
                  LEFT JOIN fulfillment.pick_line l ON l.id = p.pick_line_id WHERE p.id = ?::uuid""", String.class,
                packageId);
    }

    /**
     * The cartons that came back, out of quarantine and put away (20 §4.8, 05 BR-14): only then are they held for their
     * case ({@code DeliveryFailureCase.unitsWanted}) and may a redelivery be released.
     */
    private void releasedFromQuarantine(UUID shipment) {
        var quarantine = context.getBean(CartonQuarantineService.class);
        var putaway = context.getBean(PutawayService.class);
        WithCurrentUser.run(confirmedOrders.sales(), DataScope.ALL, () -> {
            for (Map<String, Object> carton : cartonsOf(shipment)) {
                String lpn = (String) carton.get("lpn");
                UUID task = quarantine.release(lpn, manager);
                String bin = putaway.get(task).suggestions().stream().map(s -> s.locationCode()).findFirst()
                        .orElse("HCM-A01-1-A");
                putaway.confirm(task, bin, lpn, manager);
            }
        });
    }

    private long heldForCase(UUID caseId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.cartons * r.units_per_carton), 0) FROM "
                + "ordering.delivery_failure_case_hold h JOIN inventory.stock_reservation r ON r.id = h.reservation_id "
                + "WHERE h.case_id = ? AND r.status = 'HELD'", Long.class, caseId);
    }

    // ---- the trip out, as the driver finds it (DriverDeliveryIntegrationTest's) ----------------------------------------

    private record Out(UUID shipment, String loadId, UUID driver) { }

    /** A paid one-batch order of {@code cartons} cartons, released, picked, checked, on its trip and ARRIVED. */
    private Out arrived(int cartons) throws Exception {
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cartons * cup.unitsPerCarton());
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, cartons, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, manager);
        return arrivedOnTrip(packed(order.orderId()));
    }

    /** The order's next task - a batch, or goods delivered again - picked and checked: its one shipment. */
    private UUID packed(UUID orderId) throws Exception {
        UUID task = UUID.fromString(data(as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/tasks"),
                "{\"orderId\":\"" + orderId + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated())).path("taskId").asText());
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        return CartonStationSupport.ship(this::packer, jdbc, json, task, null);
    }

    /** {@code shipment} on a confirmed plan of one 5-tonne truck, crewed, handed over, DEPARTED and ARRIVED. */
    private Out arrivedOnTrip(UUID shipment) throws Exception {
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\""
                + HCM + "\",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\"" + truck5t
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isCreated()));
        for (String step : List.of("/calculation", "/confirmation")) {
            plan = data(dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + step),
                    "{\"expectedVersion\":" + plan.path("version").asLong() + "}")).andExpect(status().isOk()));
        }
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        String loadId = plan.path("vehicles").get(0).path("load").path("loadId").asText();
        TripCrews.Crew crew = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        dispatch(body(post(LOADS + "/" + loadId + "/assignment"), TripCrews.body(crew, TripCrews.version(jdbc, loadId))))
                .andExpect(status().isOk());
        HandoverFlow.confirm(this::dispatch, LOADS, loadId).andExpect(status().isOk());
        Out out = new Out(shipment, loadId, crew.driverUserId());
        driver(out.driver(), body(post(TRIPS + "/" + loadId + "/departed"), version(versionOf(out))))
                .andExpect(status().isOk());
        driver(out.driver(), body(post(TRIPS + "/" + loadId + "/shipments/" + shipment + "/arrived"),
                version(versionOf(out)))).andExpect(status().isOk());
        return out;
    }

    /** 09 §4.3 step 2: the driver records the customer absent, with a photo - the shipment DELIVERY_FAILED. */
    private void failByDriver(Out out) throws Exception {
        record(out, "{\"result\":\"FAILED\",\"version\":$version,\"failureReason\":\"CUSTOMER_ABSENT\","
                + "\"evidenceUploadIds\":[" + file() + "]}").andExpect(status().isOk());
    }

    private ResultActions record(Out out, String content) throws Exception {
        return driver(out.driver(), body(post(TRIPS + "/" + out.loadId() + "/shipments/" + out.shipment()
                + "/delivery"), content.replace("$version", Long.toString(versionOf(out)))));
    }

    private long versionOf(Out out) throws Exception {
        return data(driver(out.driver(), get(TRIPS + "/" + out.loadId())).andExpect(status().isOk())).path("version")
                .asLong();
    }

    private List<String> packageIds(Out out) throws Exception {
        JsonNode list = data(driver(out.driver(), get(TRIPS + "/" + out.loadId() + "/shipments/" + out.shipment()
                + "/cartons")).andExpect(status().isOk()));
        List<String> ids = new ArrayList<>();
        list.forEach(c -> ids.add(c.path("packageId").asText()));
        return ids;
    }

    private static String file() {
        return "\"" + UUID.randomUUID() + "\"";
    }

    private static String version(long version) {
        return "{\"version\":" + version + "}";
    }

    // ---- people ------------------------------------------------------------------------------------------------------

    private UUID staff(String role, UUID... warehouses) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            for (UUID warehouse : warehouses) {
                jdbc.update("""
                        INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                        VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, warehouse);
            }
        });
        return user;
    }

    private ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return mvc.perform(request.header("Authorization", "Bearer " + value));
    }

    private ResultActions sales(MockHttpServletRequestBuilder request) throws Exception {
        return as(sales, "SALES_STAFF", request);
    }

    private ResultActions dispatch(MockHttpServletRequestBuilder request) throws Exception {
        return as(dispatcher, "WAREHOUSE_STAFF", request);
    }

    private ResultActions packer(MockHttpServletRequestBuilder request) throws Exception {
        return as(picker, "WAREHOUSE_STAFF", request);
    }

    private ResultActions driver(UUID driver, MockHttpServletRequestBuilder request) throws Exception {
        return as(driver, "DRIVER", request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content).with(OutcomeEvidenceUploads.attached());
    }
}
