package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.inventory.internal.service.CartonQuarantineService;
import com.stockflow.inventory.internal.service.PutawayService;
import com.stockflow.order.api.DeliveredShipments;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.WindowChangeReason;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.procurement.internal.service.ReturnReceiptService;
import com.stockflow.support.Await;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.OutcomeEvidenceUploads;
import com.stockflow.support.PostgresContainer;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A failed delivery delivered again end to end, as Part 7a runs it (kltn-docs 17 §4.15 step 64, §5.7; 15 BR-35; GT-1 ...
 * GT-7): the shipment fails and its case is OPEN at once; its goods come back on a return receipt, into quarantine, and
 * are put away; Sales decide - whose fault, on what basis, delivered again separately or with the next batch - through
 * {@code POST /orders/{id}/delivery-failures/{caseId}/decisions}; the fee falls due at that decision on a FAILED_TRIP_FEE
 * item; the warehouse then carries it out with the D58 machinery - the release, a second pick of the returned cartons
 * keyed by {@code redelivery_case_id}, the carton check, a vehicle, the handover - and the case closes REDELIVERED only
 * when the new shipment is delivered (it stays REDELIVERY at the handover: a redelivery that fails again comes back to
 * the same case, GT-30, which {@code order.FailureCaseIntegrationTest} covers with the other decisions).
 *
 * <p>What the D58 tests of this class pinned and GT no longer does is gone with them: a fee charged, dropped and owed
 * back by the trip's outcome ({@code TripFee}), Accounting's refunds of such fees, a redelivery taken straight from the
 * dispatch area (every carton now comes back into quarantine), a released redelivery terminated. A D58 case still reads,
 * read only ({@link #aLegacyCaseIsReadOnly}).</p>
 *
 * <p>Its own context, hence its own database. Helpers are those of {@link FtlDispatchIntegrationTest}, kept here so the
 * two classes can change apart.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=redelivery",
        "stockflow.upload-inspection.enabled=false"})
class RedeliveryIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String ORDERS = "/api/v1/orders";
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    private static final String LOADS = BASE + "/loads";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    StagedUploads staged;
    @Autowired FileTransfers transfers;
    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID coordinator;
    private UUID sales;
    private UUID picker;
    private UUID dispatcher;
    private UUID accountant;
    private UUID truck5t;
    private ConfirmedOrders confirmedOrders;

    @BeforeEach
    void setUp() {
        OutcomeEvidenceUploads.acceptAsPdf(staged, transfers);
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        sales = staff("SALES_STAFF");
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        accountant = staff("ACCOUNTANT");
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        confirmedOrders = new ConfirmedOrders(context);
    }

    // ---- delivered again separately: charged at the decision ---------------------------------------------------

    @Test
    @DisplayName("REDELIVER_SEPARATE end to end: batch 1 fails (customer absent) and its case is OPEN at once - "
            + "delivering again waits for the goods (DELIVERY_FAILURE_GOODS_NOT_RECEIVED); back and put away, Sales "
            + "decide - a seller's fault takes no fee, a stale version is 409 - REDELIVER_SEPARATE for 500,000 with the "
            + "customer's fault: the FAILED_TRIP_FEE item is due at once (15 BR-35); the release frees the returned "
            + "cartons alone and batch 2 waits (DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT); a second pick, the carton check "
            + "and a vehicle hand it over - the case stays REDELIVERY, nothing more charged; delivered, the case is "
            + "REDELIVERED, batch 1's AFTER_DELIVERY falls due from that delivery; then batch 2 is released")
    void aSeparateRedeliveryIsChargedAtTheDecision() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        Await.until("batch 1's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(0)).get("reached_at") != null);
        Map<String, Object> beforeBatch1 = beforeDelivery(orderId, batches.get(0));

        failed(first[0], "CUSTOMER_ABSENT");
        UUID caseId = caseOf(first[0]);
        assertThat(caseRow(caseId)).as("17 §4.15 step 62: the case opens at the failure, a GT case")
                .containsEntry("status", "OPEN").containsEntry("legacy", false).containsEntry("receipt_id", null);
        decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "0").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_GOODS_NOT_RECEIVED"));

        receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);

        JsonNode open = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(open.path("awaitingDecision").asBoolean()).isTrue();
        assertThat(open.path("goodsBack").asBoolean()).isTrue();
        assertThat(open.path("allowedDecisions").toString()).contains("REDELIVER_SEPARATE", "REDELIVER_WITH_NEXT_BATCH",
                "REDELIVER_NEW_ADDRESS", "HOLD_FOR_CUSTOMER", "TERMINATE");
        assertThat(open.path("nextBatches").get(0).path("deliveryBatchId").asText())
                .isEqualTo(batches.get(1).toString());
        assertThat(open.path("nextBatches").get(0).path("seq").asInt()).isEqualTo(2);

        // The fee suggestion went with the carrier integration (decision 2026-12-02): Sales type the fee.
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery-fee-suggestions"), "{\"mode\":\"OWN_TRIP\"}"))
                .andExpect(status().isNotFound());
        // The D58 decision endpoint is gone (P7a): only /decisions decides.
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"), "{\"mode\":\"OWN_TRIP\"}"))
                .andExpect(status().isNotFound());

        // GT-1: a seller's fault is put right free of charge; whose fault is required; Sales decide, not the warehouse.
        // (Owner decision 18/12/2026: Sales no longer type a fee; a seller's fault expects none, so the Accountant's
        // entry refuses one - aFeeNeedsTheClause.)
        sales(body(post(decisions(orderId, caseId)), "{\"version\":" + caseVersion(caseId) + ",\"basisNote\":\"x\","
                + "\"decision\":\"REDELIVER_SEPARATE\"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        oc(body(post(decisions(orderId, caseId)), decision(caseVersion(caseId), "CUSTOMER", "REDELIVER_SEPARATE", null,
                "500000"))).andExpect(status().isForbidden());
        sales(body(post(decisions(orderId, caseId)), decision(caseVersion(caseId) - 1, "CUSTOMER", "REDELIVER_SEPARATE",
                null, "500000"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        assertThat(caseRow(caseId)).containsEntry("status", "OPEN");
        assertThat(feeItems(orderId)).as("nothing refused opened an item").isEmpty();

        JsonNode decided = data(decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "500000")
                .andExpect(status().isOk()));
        assertThat(decided.path("status").asText()).isEqualTo("REDELIVERY");
        assertThat(decided.path("faultGroup").asText()).isEqualTo("CUSTOMER");
        assertThat(decided.path("failureReason").asText()).as("the driver's word").isEqualTo("CUSTOMER_ABSENT");
        assertThat(absent(decided.path("decidedCause"))).as("a GT case records the fault group, never a D58 cause")
                .isTrue();
        assertThat(decided.path("redeliveryMode").asText()).isEqualTo("OWN_TRIP");
        assertThat(decided.path("redeliveryFeeNet").decimalValue()).isEqualByComparingTo("500000");
        BigDecimal tax = decided.path("redeliveryFeeTax").decimalValue();
        BigDecimal rate = decided.path("redeliveryFeeTaxRate").decimalValue();
        assertThat(tax).isEqualByComparingTo(new BigDecimal("500000").multiply(rate)
                .divide(BigDecimal.valueOf(100), 0, java.math.RoundingMode.HALF_UP));
        BigDecimal gross = new BigDecimal("500000").add(tax);
        assertThat(decided.path("redeliveryFeeTotal").decimalValue()).isEqualByComparingTo(gross);
        assertThat(absent(decided.path("failedTripFee"))).as("the D58 fee column is never written on a GT case")
                .isTrue();
        assertThat(decided.path("orderStatus").asText()).as("P7c: never held - batch 1's units owed again")
                .isEqualTo("PARTIALLY_FULFILLED");
        assertThat(openHolds(orderId)).isEmpty();
        JsonNode recorded = decided.path("decisions");
        assertThat(recorded).hasSize(1);
        assertThat(recorded.get(0).path("decision").asText()).isEqualTo("REDELIVER_SEPARATE");
        assertThat(recorded.get(0).path("redeliveryFee").decimalValue()).isEqualByComparingTo("500000");
        // 15 BR-35 (owner decision 18/12/2026): due when the Accountant entered it - an item of its own, named by the
        // decision.
        List<Map<String, Object>> fees = feeItems(orderId);
        assertThat(fees).singleElement().satisfies(fee -> {
            assertThat(fee).containsEntry("status", "DUE");
            assertThat(fee.get("id").toString()).isEqualTo(recorded.get(0).path("feeInstallmentId").asText());
            assertThat((BigDecimal) fee.get("amount")).isEqualByComparingTo(gross);
        });
        assertThat(caseRow(caseId)).as("ck_delivery_failure_case_gt: the fee lives on the decision")
                .containsEntry("failed_trip_fee", null).containsEntry("fee_installment_id", null)
                .containsEntry("redelivery_fee_state", null);
        decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "0").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        // Owner decision 18/12/2026: the fee is the Accountant's, entered once; Sales cannot enter it.
        assertThat(recorded.get(0).path("feeExpected").asBoolean()).isTrue();
        assertThat(recorded.get(0).path("feePending").asBoolean()).isFalse();
        assertThat(recorded.get(0).path("feeEnteredBy").asText()).isEqualTo(accountant.toString());
        String decisionId = recorded.get(0).path("decisionId").asText();
        enterFee(orderId, caseId, decisionId, "600000").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_FEE_ALREADY_ENTERED"));
        sales(body(post(decisions(orderId, caseId) + "/" + decisionId + "/fee"), "{\"amount\":1,\"version\":"
                + caseVersion(caseId) + "}")).andExpect(status().isForbidden());
        assertThat(feeItems(orderId)).as("still the one item").hasSize(1);

        // Audit D1: the warehouse's work row lists the redelivery to release, as its kind.
        JsonNode row = data(oc(get("/api/v1/orders/releasable-batches?limit=100")).andExpect(status().isOk()));
        boolean listed = false;
        for (JsonNode item : row.path("items")) {
            if (item.path("orderId").asText().equals(orderId.toString())) {
                assertThat(item.path("kind").asText()).isEqualTo("REDELIVERY");
                listed = true;
            }
        }
        assertThat(listed).as("the redelivery is on the warehouse's row").isTrue();

        // The release: the returned cartons alone; batch 2 waits for them (A9).
        OrderSummary released = release(orderId);
        assertThat(released.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(caseRow(caseId).get("released_at")).isNotNull();
        assertThat(releaseRefused(orderId)).isEqualTo("DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT");
        assertThat(beforeDelivery(orderId, batches.get(0))).as("BEFORE_DELIVERY reached once")
                .isEqualTo(beforeBatch1);

        // A second pick of the very cartons, the check station, a vehicle.
        UUID[] again = handedOver(released);
        assertThat(again[1]).isNotEqualTo(first[1]);
        assertThat(jdbc.queryForObject("SELECT redelivery_case_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                again[1])).isEqualTo(caseId);
        JsonNode task = data(oc(get(BASE + "/tasks/" + again[1])).andExpect(status().isOk()));
        assertThat(task.path("redeliveryCaseId").asText()).isEqualTo(caseId.toString());
        assertThat(absent(task.path("travelsWithBatchSeq"))).isTrue();
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                again[0])).as("booked to its own batch").isEqualTo(batches.get(0));
        assertThat(caseRow(caseId)).as("GT-30: the case waits for the trip's result")
                .containsEntry("status", "REDELIVERY").containsEntry("redelivery_shipment_id", again[0]);
        assertThat(decisionRows(caseId)).singleElement()
                .satisfies(d -> assertThat(d).containsEntry("redelivery_shipment_id", again[0]));
        assertThat(feeItems(orderId)).as("nothing charged at the handover").hasSize(1);
        assertThat(beforeDelivery(orderId, batches.get(0))).isEqualTo(beforeBatch1);
        assertThat(afterDeliveryStatus(orderId, batches.get(0))).as("nothing delivered of batch 1 yet")
                .isEqualTo("NOT_DUE");

        oc(body(post(BASE + "/shipments/" + again[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERED").containsEntry("closed_reason", "REDELIVERED");
        assertThat(feeItems(orderId)).as("nothing charged at the delivery either").singleElement()
                .satisfies(fee -> assertThat(fee).containsEntry("status", "DUE"));
        Await.until("batch 1's AFTER_DELIVERY due from the redelivery", ASYNC,
                () -> "DUE".equals(afterDeliveryStatus(orderId, batches.get(0))));
        // Part 8: the GT redelivery fee (FAILED_TRIP_FEE due at the decision, 15 BR-35) is not handed to invoicing on
        // this branch (DeliveredShipmentsService.redeliveryFees reads the D58 failedTripFee only) - only the goods'
        // invoice is asserted here, not a fee line on it.
        awaitDraft(orderId, "the redelivery's invoice", "shipment_id = ?", again[0]);

        // Batch 1 is delivered: batch 2 may go now.
        assertThat(release(orderId).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(jdbc.queryForList("SELECT delivery_batch_id FROM ordering.delivery_batch_release WHERE order_id = ? "
                + "ORDER BY seq", UUID.class, orderId)).containsExactlyElementsOf(batches);
    }

    // ---- with the next batch, on one vehicle -----------------------------------------------------------------------

    @Test
    @DisplayName("REDELIVER_WITH_NEXT_BATCH end to end: another batch named is DELIVERY_BATCH_NOT_NEXT; decided with "
            + "batch 2 for 300,000 (due at once); one release frees the returned cartons and batch 2 together, batch 2's "
            + "BEFORE_DELIVERY reached and batch 1's left as it was; two tasks, the redelivery's tagged with batch 2; "
            + "handed over together - each shipment booked to its own batch, nothing more charged; batch 2 delivered "
            + "first leaves the case REDELIVERY, the returned goods delivered close it; each batch's AFTER_DELIVERY "
            + "falls due")
    void aReturnedBatchRidesWithTheNext() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        Await.until("batch 1's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(0)).get("reached_at") != null);
        Map<String, Object> beforeBatch1 = beforeDelivery(orderId, batches.get(0));
        UUID caseId = returnedAndPutAway(first[0], "WRONG_ADDRESS");

        decide(orderId, caseId, "CUSTOMER", "REDELIVER_WITH_NEXT_BATCH", batches.get(0), "300000")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("DELIVERY_BATCH_NOT_NEXT"));
        JsonNode decided = data(decide(orderId, caseId, "CUSTOMER", "REDELIVER_WITH_NEXT_BATCH", batches.get(1),
                "300000").andExpect(status().isOk()));
        assertThat(decided.path("redeliveryMode").asText()).isEqualTo("WITH_NEXT_BATCH");
        assertThat(decided.path("travelsWithBatchSeq").asInt()).isEqualTo(2);
        assertThat(decided.path("decisions").get(0).path("travelsWithBatchId").asText())
                .isEqualTo(batches.get(1).toString());
        BigDecimal gross = decided.path("redeliveryFeeTotal").decimalValue();
        assertThat(feeItems(orderId)).as("15 BR-35: due at the decision").singleElement()
                .satisfies(fee -> assertThat((BigDecimal) fee.get("amount")).isEqualByComparingTo(gross));

        // Batch 2 opens two weeks out: moved to today, with the customer's consent, so both may leave now.
        moveToToday(customer, orderId, batches.get(1));

        OrderSummary released = release(orderId);
        assertThat(released.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(caseRow(caseId).get("released_at")).as("released together").isNotNull();
        assertThat(jdbc.queryForList("SELECT delivery_batch_id FROM ordering.delivery_batch_release WHERE order_id = ? "
                + "ORDER BY seq", UUID.class, orderId)).containsExactlyElementsOf(batches);
        assertThat(beforeDelivery(orderId, batches.get(0))).as("never due twice").isEqualTo(beforeBatch1);
        Await.until("batch 2's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(1)).get("reached_at") != null);
        payBeforeDelivery(customer, orderId, batches.get(1));
        assertThat(orders.unitsDueTogether(List.of(orderId))).as("the returned units and batch 2's leave together")
                .containsEntry(orderId, 8);

        UUID[] returnedAgain = packed(released);
        UUID[] next = packed(released);
        assertThat(jdbc.queryForObject("SELECT redelivery_case_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                returnedAgain[1])).isEqualTo(caseId);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                next[1])).isEqualTo(batches.get(1));
        assertThat(data(oc(get(BASE + "/tasks/" + returnedAgain[1])).andExpect(status().isOk()))
                .path("travelsWithBatchSeq").asInt()).isEqualTo(2);

        JsonNode plan = confirmed(List.of(returnedAgain[0], next[0]));
        for (int seq = 1; seq <= plan.path("vehicles").size(); seq++) {
            String loadId = loadOf(plan, seq);
            assign(loadId);
            handOver(loadId).andExpect(status().isOk());
        }
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                returnedAgain[0])).isEqualTo(batches.get(0));
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                next[0])).isEqualTo(batches.get(1));
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY")
                .containsEntry("redelivery_shipment_id", returnedAgain[0]);

        oc(body(post(BASE + "/shipments/" + next[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        UUID nextInvoice = awaitDraft(orderId, "batch 2's invoice", "shipment_id = ?", next[0]);
        // Part 8: which invoice carries the GT fee is Part 8's; this only says the next batch's never does.
        assertThat(redeliveryFeeLines(nextInvoice)).as("never on the next batch's invoice").isZero();
        assertThat(caseRow(caseId)).as("its own shipment is still out").containsEntry("status", "REDELIVERY");
        assertThat(afterDeliveryStatus(orderId, batches.get(0))).as("batch 1 not delivered yet").isEqualTo("NOT_DUE");
        oc(body(post(BASE + "/shipments/" + returnedAgain[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERED");
        assertThat(feeItems(orderId)).as("charged once, at the decision").hasSize(1);
        Await.until("each batch's AFTER_DELIVERY due from its own delivery", ASYNC,
                () -> "DUE".equals(afterDeliveryStatus(orderId, batches.get(0)))
                        && "DUE".equals(afterDeliveryStatus(orderId, batches.get(1))));
    }

    @Test
    @DisplayName("Round 3 R3-4 under GT: the batch's plan leaves without the goods riding with it (Sales allowed "
            + "partial shipment) - the ride is missed: the system withdraws the decision, the case is OPEN again "
            + "(MISSED_RIDE), released no more, its answer period not reset (GT-4) and the fee charged at the decision "
            + "kept; Sales told, the order not put on hold, the rider's task cancelled; Sales decide a trip of its own "
            + "and withdraw it again before its release - every fee decided stays")
    void aMissedRideGoesBackToSales() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        UUID caseId = returnedAndPutAway(first[0], "WRONG_ADDRESS");
        Object replyDueOn = caseRow(caseId).get("reply_due_on");
        decide(orderId, caseId, "CUSTOMER", "REDELIVER_WITH_NEXT_BATCH", batches.get(1), "300000")
                .andExpect(status().isOk());
        moveToToday(customer, orderId, batches.get(1));
        OrderSummary released = release(orderId);
        Await.until("batch 2's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(1)).get("reached_at") != null);
        payBeforeDelivery(customer, orderId, batches.get(1));
        UUID[] rider = packed(released);
        UUID[] next = packed(released);
        sales(put(ORDERS + "/" + orderId + "/partial-shipment").contentType("application/json")
                .content("{\"allowed\":true,\"note\":\"Batch 2 goes first\"}")).andExpect(status().isOk());

        JsonNode plan = confirmed(List.of(next[0]));
        for (int seq = 1; seq <= plan.path("vehicles").size(); seq++) {
            String loadId = loadOf(plan, seq);
            assign(loadId);
            handOver(loadId).andExpect(status().isOk());
        }

        Map<String, Object> missed = caseRow(caseId);
        assertThat(missed).containsEntry("status", "OPEN").containsEntry("released_at", null)
                .containsEntry("redelivery_withdrawn_reason", "MISSED_RIDE")
                .containsEntry("reply_due_on", replyDueOn).containsEntry("last_missed_ride_at", null);
        assertThat(decisionRows(caseId)).singleElement().satisfies(d -> {
            assertThat(d.get("withdrawn_at")).as("withdrawn by the system").isNotNull();
            assertThat(d.get("withdrawn_by")).isNull();
            assertThat((String) d.get("withdrawn_reason")).startsWith("MISSED_RIDE");
        });
        assertThat(feeItems(orderId)).as("the fee was due at the decision and stays").singleElement()
                .satisfies(fee -> assertThat(fee).containsEntry("status", "DUE"));
        JsonNode open = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(open.path("redeliveryWithdrawnReason").asText()).isEqualTo("MISSED_RIDE");
        assertThat(open.path("awaitingDecision").asBoolean()).as("in Sales' work queue").isTrue();
        assertThat(orders.findById(orderId).orElseThrow().status()).as("round 4 R4-3: never on hold mid-dispatch")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        Await.until("Sales told, after the commit (round 5 m5-5)", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE source_id = ?", Long.class,
                caseId.toString()) > 0);
        Await.until("the rider's task cancelled", ASYNC, () -> "CANCELLED".equals(jdbc.queryForObject(
                "SELECT status FROM fulfillment.pick WHERE id = ?", String.class, rider[1])));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = "
                + "'delivery-failure-case' AND resource_id = ? AND details LIKE '%MISSED_RIDE%'", Long.class,
                caseId.toString())).as("round 5 m5-1: audited once, for the case withdrawn").isEqualTo(1);

        JsonNode again = data(decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "450000")
                .andExpect(status().isOk()));
        assertThat(again.path("redeliveryMode").asText()).isEqualTo("OWN_TRIP");
        assertThat(again.path("decisions")).hasSize(2);
        assertThat(feeItems(orderId)).as("a fee of its own, due at once").hasSize(2);

        // Sales withdraw that decision before its release: OPEN again, its unpaid fee cancelled with it (GT-44, owner
        // 14/12/2026); the missed ride's fee, withdrawn by the system, stays due.
        withdraw(orderId, caseId, lastDecision(caseId), "Customer asks to wait").andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "OPEN").containsEntry("redelivery_withdrawn_reason", "SALES")
                .containsEntry("reply_due_on", replyDueOn);
        assertThat(feeItems(orderId)).extracting(fee -> fee.get("status")).containsExactly("DUE", "CANCELLED");
        // ck_delivery_failure_case_gt: a GT case never restarts its answer period.
        refusedBySql("UPDATE ordering.delivery_failure_case SET last_missed_ride_at = NOW() WHERE id = ?", caseId);
    }

    @Test
    @DisplayName("Round 4 R4-1, BR-56: an order without partial shipments, its batch and the goods riding with it "
            + "spread over two vehicles, the rider on each (split per vehicle at the confirmation) - the first vehicle "
            + "leaving withdraws nothing: the redelivery is handed over and stays REDELIVERY for its result; the second "
            + "hands the rest over")
    void aRiderOnTheFirstOfTwoVehiclesIsNotWithdrawn() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        UUID caseId = returnedAndPutAway(first[0], "WRONG_ADDRESS");
        decide(orderId, caseId, "CUSTOMER", "REDELIVER_WITH_NEXT_BATCH", batches.get(1), "0")
                .andExpect(status().isOk());
        moveToToday(customer, orderId, batches.get(1));
        OrderSummary released = release(orderId);
        Await.until("batch 2's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(1)).get("reached_at") != null);
        payBeforeDelivery(customer, orderId, batches.get(1));
        UUID[] rider = packed(released);
        UUID[] next = packed(released);
        List<Map<String, Object>> riderBoxes = boxesOf(rider[0]);
        List<Map<String, Object>> nextBoxes = boxesOf(next[0]);
        assertThat(riderBoxes).hasSize(2);
        assertThat(nextBoxes).hasSize(2);
        int l = mm(riderBoxes.get(0).get("length_cm"));
        int w = mm(riderBoxes.get(0).get("width_cm"));
        int h = mm(riderBoxes.get(0).get("height_cm"));
        // A vehicle that takes exactly two cartons side by side: the four need two vehicles.
        UUID twoCartons = twoCartonVehicle(l, w, h);
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"warehouseId\":\"" + HCM + "\",\"shipmentIds\":" + ids(List.of(rider[0], next[0]))
                + ",\"vehicleTypeIds\":[\"" + twoCartons + "\"],\"selectionMode\":\"SINGLE_TYPE\"}"))
                .andExpect(status().isCreated()));
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("vehicles")).hasSize(2);
        // The rider and the batch on both vehicles: each vehicle carries a carton of each.
        plan = data(dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/placements"),
                "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"vehicles\":["
                        + vehicle(1, riderBoxes.get(0), nextBoxes.get(0), w, h, l) + ","
                        + vehicle(2, riderBoxes.get(1), nextBoxes.get(1), w, h, l) + "],\"tray\":[]}"))
                .andExpect(status().isOk()));
        plan = step(plan, "/confirmation", version(plan));
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);

        // BR-56: each vehicle carries its own part of the rider and of the batch.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.dispatch_load_shipment ls JOIN "
                + "fulfillment.shipment s ON s.id = ls.shipment_id WHERE ls.active AND s.pack_id = (SELECT pack_id FROM "
                + "fulfillment.shipment WHERE id = ?)", Integer.class, rider[0])).as("the rider's two parts, one per trip")
                .isEqualTo(2);

        assign(v1);
        handOver(v1).andExpect(status().isOk());
        assertThat(caseRow(caseId)).as("the rider left on vehicle 1 - handed over with it: never a missed ride")
                .containsEntry("status", "REDELIVERY").containsEntry("redelivery_withdrawn_reason", null);
        assertThat(caseRow(caseId).get("redelivery_shipment_id")).isNotNull();
        assertThat(orders.findById(orderId).orElseThrow().status()).isNotEqualTo(OrderStatus.ON_HOLD);

        assign(v2);
        handOver(v2).andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY").containsEntry("redelivery_withdrawn_reason",
                null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.shipment WHERE pack_id = (SELECT pack_id FROM "
                + "fulfillment.shipment WHERE id = ?) AND status = 'HANDED_OVER'", Integer.class, rider[0]))
                .as("both parts of the rider left").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, rider[1]))
                .isNotEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Round 5 R5-1 under GT: the batch leaves on the plan's first vehicle without the goods riding with "
            + "it, and the plan is finished by dropping its second vehicle (another order's goods) - the ride is "
            + "missed all the same: the case is OPEN again (MISSED_RIDE) for Sales")
    void aPlanFinishedByADropWithdrawsAMissedRide() throws Exception {
        // The plan carries two customers' orders on its two vehicles: it is created with consolidation allowed (VC-13;
        // the switch is off by default), and the switch is put back after the plan exists - the plan keeps its own.
        tx.executeWithoutResult(st -> jdbc.update(
                "UPDATE fulfillment.consolidation_setting SET consolidation_allowed = TRUE WHERE id = 1"));
        try {
            missedRideOfAPlanFinishedByADrop();
        } finally {
            tx.executeWithoutResult(st -> jdbc.update(
                    "UPDATE fulfillment.consolidation_setting SET consolidation_allowed = FALSE WHERE id = 1"));
        }
    }

    private void missedRideOfAPlanFinishedByADrop() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        UUID caseId = returnedAndPutAway(first[0], "WRONG_ADDRESS");
        decide(orderId, caseId, "CUSTOMER", "REDELIVER_WITH_NEXT_BATCH", batches.get(1), "0")
                .andExpect(status().isOk());
        moveToToday(customer, orderId, batches.get(1));
        OrderSummary released = release(orderId);
        Await.until("batch 2's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(1)).get("reached_at") != null);
        payBeforeDelivery(customer, orderId, batches.get(1));
        UUID[] rider = packed(released);
        UUID[] next = packed(released);
        sales(put(ORDERS + "/" + orderId + "/partial-shipment").contentType("application/json")
                .content("{\"allowed\":true,\"note\":\"Batch 2 goes first\"}")).andExpect(status().isOk());

        UUID otherCustomer = invoicedCustomer();
        UUID otherOrder = batchedOrder(otherCustomer);
        OrderSummary otherReleased = confirmedOrders.release(otherOrder, HCM, coordinator);
        payBeforeDelivery(otherCustomer, otherOrder, batchIds(otherOrder).get(0));
        UUID[] other = packed(otherReleased);

        List<Map<String, Object>> nextBoxes = boxesOf(next[0]);
        List<Map<String, Object>> otherBoxes = boxesOf(other[0]);
        assertThat(nextBoxes).hasSize(2);
        assertThat(otherBoxes).hasSize(2);
        int l = mm(nextBoxes.get(0).get("length_cm"));
        int w = mm(nextBoxes.get(0).get("width_cm"));
        int h = mm(nextBoxes.get(0).get("height_cm"));
        assertThat(List.of(mm(otherBoxes.get(0).get("length_cm")), mm(otherBoxes.get(0).get("width_cm")),
                mm(otherBoxes.get(0).get("height_cm")))).as("the same carton").containsExactly(l, w, h);
        UUID twoCartons = twoCartonVehicle(l, w, h);
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"warehouseId\":\"" + HCM + "\",\"shipmentIds\":" + ids(List.of(next[0], other[0]))
                + ",\"vehicleTypeIds\":[\"" + twoCartons + "\"],\"selectionMode\":\"SINGLE_TYPE\"}"))
                .andExpect(status().isCreated()));
        plan = step(plan, "/calculation", version(plan));
        assertThat(plan.path("vehicles")).hasSize(2);
        // Batch 2 on vehicle 1, the other order on vehicle 2; the rider on neither.
        plan = data(dispatch(body(put(PLANS + "/" + plan.path("loadPlanId").asText() + "/placements"),
                "{\"expectedVersion\":" + plan.path("version").asLong() + ",\"vehicles\":["
                        + vehicle(1, nextBoxes.get(0), nextBoxes.get(1), w, h, l) + ","
                        + vehicle(2, otherBoxes.get(0), otherBoxes.get(1), w, h, l) + "],\"tray\":[]}"))
                .andExpect(status().isOk()));
        plan = step(plan, "/confirmation", version(plan));
        String v1 = loadOf(plan, 1);
        String v2 = loadOf(plan, 2);

        assign(v1);
        handOver(v1).andExpect(status().isOk());
        assertThat(caseRow(caseId)).as("the plan has not finished: nothing decided yet")
                .containsEntry("status", "REDELIVERY").containsEntry("redelivery_withdrawn_reason", null);

        as(coordinator, "WAREHOUSE_MANAGER", body(post(LOADS + "/" + v2 + "/plan-removal"),
                "{\"reasonCode\":\"KHAC\",\"note\":\"no truck is free today\"}")).andExpect(status().isOk());

        assertThat(caseRow(caseId)).as("the plan finished by the drop: the ride was missed")
                .containsEntry("status", "OPEN").containsEntry("redelivery_withdrawn_reason", "MISSED_RIDE")
                .containsEntry("released_at", null);
        Await.until("the rider's task cancelled", ASYNC, () -> "CANCELLED".equals(jdbc.queryForObject(
                "SELECT status FROM fulfillment.pick WHERE id = ?", String.class, rider[1])));
    }

    private List<Map<String, Object>> boxesOf(UUID shipment) {
        return jdbc.queryForList("SELECT id, length_cm, width_cm, height_cm FROM fulfillment.package "
                + "WHERE shipment_id = ? AND status = 'LABELED' ORDER BY id", shipment);
    }

    private static int mm(Object cm) {
        return ((BigDecimal) cm).multiply(BigDecimal.TEN).intValue();
    }

    /** A vehicle type of HCM that takes exactly two of the cartons side by side, five of them available. */
    private UUID twoCartonVehicle(int l, int w, int h) {
        UUID twoCartons = UUID.randomUUID();
        tx.executeWithoutResult(st -> jdbc.update("""
                INSERT INTO fulfillment.vehicle_type (id, code, name, kind, inner_length_mm, inner_width_mm,
                    inner_height_mm, max_payload_kg, available_count, status)
                VALUES (?, ?, 'Two cartons', 'TRUCK', ?, ?, ?, 5000, 5, 'ACTIVE')""", twoCartons,
                "TWO-" + twoCartons.toString().substring(0, 8).toUpperCase(), l + 20, 2 * w + 20, h + 20));
        tx.executeWithoutResult(st -> com.stockflow.support.Fleet.give(jdbc, twoCartons, HCM, 5));
        return twoCartons;
    }

    private static String vehicle(int seq, Map<String, Object> a, Map<String, Object> b, int w, int h, int l) {
        return "{\"seq\":" + seq + ",\"boxes\":[" + box(a, 0, w, h, l) + "," + box(b, w, w, h, l) + "]}";
    }

    private static String box(Map<String, Object> box, int x, int w, int h, int l) {
        return "{\"ref\":\"" + box.get("id") + "\",\"xMm\":" + x + ",\"yMm\":0,\"zMm\":0,\"wMm\":" + w
                + ",\"hMm\":" + h + ",\"dMm\":" + l + ",\"orientation\":\"LWH\"}";
    }

    // ---- withdrawn, or not -----------------------------------------------------------------------------------------

    @Test
    @DisplayName("17 §5.7: a decision to deliver again is withdrawn before its release - with a reason, the decision in "
            + "force named, at the case's version - the case OPEN again, the order not put on hold (P7c: it stays "
            + "PARTIALLY_FULFILLED, the case holds the rest back), its unpaid fee cancelled (GT-44); the rest is not closed around it; decided again (a seller's fault, free); once "
            + "released it is no longer withdrawn (DELIVERY_FAILURE_ALREADY_RELEASED)")
    void aDecisionIsWithdrawnBeforeItsRelease() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedSeparate(order, "200000");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        UUID decided = lastDecision(caseId);
        withdraw(orderId, caseId, decided, " ").andExpect(status().isBadRequest());
        withdraw(orderId, caseId, UUID.randomUUID(), "Customer asks to wait").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        sales(body(post(decisions(orderId, caseId) + "/" + decided + "/withdrawal"), "{\"reason\":\"Customer asks to "
                + "wait\",\"version\":" + (caseVersion(caseId) - 1) + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        JsonNode open = data(withdraw(orderId, caseId, decided, "Customer asks to wait").andExpect(status().isOk()));
        assertThat(open.path("status").asText()).isEqualTo("OPEN");
        assertThat(absent(open.path("redeliveryMode"))).isTrue();
        // P7c (owner 12/12/2026, BR-42): Order.holdAgainForDecision raises no hold - the case waits again, not the order.
        assertThat(open.path("orderStatus").asText()).isEqualTo("PARTIALLY_FULFILLED");
        assertThat(openHolds(orderId)).isEmpty();
        assertThat(open.path("redeliveryWithdrawnReason").asText()).isEqualTo("SALES");
        JsonNode withdrawn = open.path("decisions").get(0);
        assertThat(withdrawn.hasNonNull("withdrawnAt")).isTrue();
        assertThat(withdrawn.path("withdrawnReason").asText()).isEqualTo("Customer asks to wait");
        assertThat(feeItems(orderId)).as("GT-44: withdrawn by Sales, its unpaid fee is no longer owed").singleElement()
                .satisfies(fee -> assertThat(fee).containsEntry("status", "CANCELLED"));
        sales(body(post(ORDERS + "/" + orderId + "/remainder-closure"), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_DELIVERY_FAILURE_USE_DECISION"));

        JsonNode again = data(decide(orderId, caseId, "SELLER", "REDELIVER_SEPARATE", null, null)
                .andExpect(status().isOk()));
        assertThat(again.path("decisions").get(1).path("feeExpected").asBoolean())
                .as("the seller's fault: no fee for the Accountant to enter").isFalse();
        assertThat(again.path("faultGroup").asText()).isEqualTo("SELLER");
        assertThat(again.path("decisions")).hasSize(2);
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY").containsEntry("fault_group", "SELLER");
        release(orderId);
        withdraw(orderId, caseId, lastDecision(caseId), "Too late").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_ALREADY_RELEASED"));
        assertThat(feeItems(orderId)).as("the seller's fault charged nothing").hasSize(1);
    }

    @Test
    @DisplayName("17 §5.7: a redelivery released and partly picked stands - its withdrawal is "
            + "DELIVERY_FAILURE_ALREADY_RELEASED, a termination DELIVERY_FAILURE_INVALID_TRANSITION (only an undecided "
            + "case is terminated), the generic closure of the rest ORDER_DELIVERY_FAILURE_USE_DECISION; the task and its "
            + "fee are untouched")
    void aReleasedRedeliveryStands() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedSeparate(order, "200000");
        release(orderId);
        UUID task = taskOf(orderId);
        assertThat(jdbc.queryForObject("SELECT redelivery_case_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                task)).isEqualTo(caseId);
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        Map<String, Object> line = jdbc.queryForList("SELECT id, location_code, lpn FROM fulfillment.pick_line "
                + "WHERE pick_id = ? ORDER BY id", task).get(0);
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("lpn") + "\"}"))
                .andExpect(status().isOk());

        withdraw(orderId, caseId, lastDecision(caseId), "Customer cancels").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_ALREADY_RELEASED"));
        sales(body(post(decisions(orderId, caseId)), "{\"version\":" + caseVersion(caseId) + ",\"faultGroup\":"
                + "\"CUSTOMER\",\"basisNote\":\"Customer cancels\",\"decision\":\"TERMINATE\",\"terminationBasis\":"
                + "\"AGREED\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        // Never around the case: the generic closure of the rest would leave it REDELIVERY for units no longer owed.
        sales(body(post(ORDERS + "/" + orderId + "/remainder-closure"), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_DELIVERY_FAILURE_USE_DECISION"));
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY");
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, task))
                .isNotEqualTo("CANCELLED");
        assertThat(feeItems(orderId)).singleElement().satisfies(fee -> assertThat(fee).containsEntry("status", "DUE"));
    }

    @Test
    @DisplayName("A6 (owner-confirmed): a contract sent before the failed-delivery clause takes a redelivery fee of 0 - "
            + "nothing is expected, so the Accountant's entry is 409 DELIVERY_FAILURE_FEE_NOT_EXPECTED; with the next "
            + "batch on a single batch is DELIVERY_FAILURE_DECISION_NOT_ALLOWED naming what is allowed; no item; the "
            + "database refuses a fee for a seller's fault")
    void aFeeNeedsTheClause() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        // A contract sent before PR 1 - and so before P7b's terms (V20270401000300: no fee clause, no shortfall days;
        // both or neither): its days and terms are written once, so the triggers are off for this one update. With the
        // fee clause left TRUE the contract would charge the fee whatever its reply days say (14 BR-50).
        List<String> triggers = List.of("tg_sales_contract_failed_delivery_reply_days",
                "tg_sales_contract_shortfall_terms");
        triggers.forEach(trigger -> tx.executeWithoutResult(s -> jdbc.execute(
                "ALTER TABLE ordering.sales_contract DISABLE TRIGGER " + trigger)));
        try {
            tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.sales_contract SET failed_delivery_reply_days "
                    + "= NULL, failed_delivery_fee_clause = NULL, shortfall_choice_days = NULL WHERE order_id = ?",
                    orderId));
        } finally {
            triggers.forEach(trigger -> tx.executeWithoutResult(s -> jdbc.execute(
                    "ALTER TABLE ordering.sales_contract ENABLE TRIGGER " + trigger)));
        }
        UUID caseId = returnedAndOpen(order, "REFUSED");
        JsonNode open = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(open.path("contractHasFailedDeliveryClause").asBoolean()).isFalse();
        assertThat(open.path("allowedDecisions").toString()).contains("REDELIVER_SEPARATE")
                .doesNotContain("REDELIVER_WITH_NEXT_BATCH");

        String refused = decide(orderId, caseId, "CUSTOMER", "REDELIVER_WITH_NEXT_BATCH", UUID.randomUUID(), null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_DECISION_NOT_ALLOWED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(refused).path("details").path("allowed").toString()).contains("REDELIVER_SEPARATE")
                .doesNotContain("REDELIVER_WITH_NEXT_BATCH");
        JsonNode decided = data(decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, null)
                .andExpect(status().isOk()));
        assertThat(decided.path("redeliveryFeeNet").decimalValue()).isEqualByComparingTo("0");
        assertThat(decided.path("redeliveryFeeTax").decimalValue()).isEqualByComparingTo("0");
        JsonNode made = decided.path("decisions").get(0);
        assertThat(absent(made.path("feeInstallmentId"))).isTrue();
        assertThat(made.path("feeExpected").asBoolean()).as("no clause, no fee expected").isFalse();
        assertThat(made.path("feePending").asBoolean()).isFalse();
        // Owner decision 18/12/2026: the Accountant enters a fee only where one is expected - 0 or above.
        enterFee(orderId, caseId, made.path("decisionId").asText(), "100000").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_FEE_NOT_EXPECTED"));
        enterFee(orderId, caseId, made.path("decisionId").asText(), "0").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_FEE_NOT_EXPECTED"));
        assertThat(feeItems(orderId)).as("no fee, no item").isEmpty();
        // ck_delivery_failure_decision_fee: a fee for a seller's fault never stands, written by the application or not.
        UUID onSigning = jdbc.queryForObject("SELECT id FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'ON_SIGNING'", UUID.class, orderId);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_failure_decision SET fault_group = 'SELLER', fee_net = 100000, "
                    + "fee_tax_rate = 10, fee_tax = 10000, fee_installment_id = ? WHERE case_id = ?", onSigning, caseId);
        })).isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("ck_delivery_failure_decision_fee");
    }

    // ---- decided once, under the order's lock -----------------------------------------------------------------------

    @Test
    @DisplayName("G9: two redeliveries at once at the same version - one wins, the other is 409, one decision; a "
            + "redelivery and a termination at once - one wins: either the case REDELIVERY (its fee still to enter), or "
            + "CANCELLED with the rest closed once and no fee")
    void aDecisionIsMadeOnce() throws Exception {
        OrderSummary twice = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID twiceCase = returnedAndOpen(twice, "REFUSED");
        long version = caseVersion(twiceCase);
        String path = decisions(twice.orderId(), twiceCase);
        List<Integer> statuses = atOnce(
                body(post(path), decision(version, "CUSTOMER", "REDELIVER_SEPARATE", null, "100000")),
                body(post(path), decision(version, "CUSTOMER", "REDELIVER_SEPARATE", null, "200000")));
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(caseRow(twiceCase)).containsEntry("status", "REDELIVERY");
        assertThat(feeItems(twice.orderId())).as("no item until the Accountant enters the fee").isEmpty();
        assertThat(decisionRows(twiceCase)).hasSize(1);

        OrderSummary raced = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID racedCase = returnedAndOpen(raced, "REFUSED");
        long racedVersion = caseVersion(racedCase);
        String racedPath = decisions(raced.orderId(), racedCase);
        List<Integer> both = atOnce(
                body(post(racedPath), decision(racedVersion, "CUSTOMER", "REDELIVER_SEPARATE", null, "100000")),
                body(post(racedPath), "{\"version\":" + racedVersion + ",\"faultGroup\":\"CUSTOMER\",\"basisNote\":"
                        + "\"Customer cancels\",\"decision\":\"TERMINATE\",\"terminationBasis\":\"AGREED\"}"));
        assertThat(both).containsExactlyInAnyOrder(200, 409);
        long closures = jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ? "
                + "AND kind = 'REMAINDER_CLOSED'", Long.class, raced.orderId());
        if (both.get(0) == 200) {
            assertThat(caseRow(racedCase)).containsEntry("status", "REDELIVERY");
            assertThat(feeItems(raced.orderId())).as("the fee waits for the Accountant").isEmpty();
            assertThat(closures).isZero();
        } else {
            assertThat(caseRow(racedCase)).containsEntry("status", "CANCELLED").containsEntry("closed_reason",
                    "TERMINATED");
            assertThat(feeItems(raced.orderId())).isEmpty();
            assertThat(closures).isEqualTo(1L);
        }
        assertThat(decisionRows(racedCase)).hasSize(1);
    }

    /** The requests sent at the same moment, as Sales; their HTTP statuses, in the order given. */
    private List<Integer> atOnce(MockHttpServletRequestBuilder... requests) throws Exception {
        List<MockHttpServletRequestBuilder> signed = new ArrayList<>();
        for (MockHttpServletRequestBuilder request : requests) {
            signed.add(request.header("Authorization", token(sales, "SALES_STAFF")));
        }
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(signed.size())) {
            List<java.util.concurrent.Future<Integer>> sent = new ArrayList<>();
            for (MockHttpServletRequestBuilder request : signed) {
                sent.add(pool.submit(() -> {
                    start.await();
                    return mvc.perform(request).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (var future : sent) {
                statuses.add(future.get(60, java.util.concurrent.TimeUnit.SECONDS));
            }
            return statuses;
        }
    }

    // ---- a D58 case: read only --------------------------------------------------------------------------------------

    @Test
    @DisplayName("P7a: a case of the D58 design - as V20270401000100 left every row written before it: legacy, no GT "
            + "columns; here REDELIVERY with its failed-trip fee charged at the decision on a FAILED_TRIP_FEE item, no "
            + "mode - reads as legacy with nothing to decide, is never handed to invoicing, takes no decision and no "
            + "withdrawal (DELIVERY_FAILURE_INVALID_TRANSITION, and the database refuses a decision row), and keeps "
            + "its fee as it was")
    void aLegacyCaseIsReadOnly() throws Exception {
        OrderSummary order = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID orderId = order.orderId();
        UUID caseId = returnedAndOpen(order, "REFUSED");
        UUID item = Identifiers.newId();
        // The row as the migration's backfill left a D58 case decided by the old flow: written with the triggers off,
        // as the rows of before were never written through the GT rules; every CHECK still applies.
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO payment.installment (id, contract_id, order_id, customer_id, contract_number,
                        order_number, seq, name, milestone, amount, currency, due_days, reached_at, due_date, status)
                    SELECT ?, contract_id, order_id, customer_id, contract_number, order_number, 21, 'Old trip',
                           'FAILED_TRIP_FEE', 850000, currency, 0, NOW(), CURRENT_DATE, 'DUE'
                      FROM payment.installment WHERE order_id = ? AND milestone = 'ON_SIGNING'""", item, orderId);
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    UPDATE ordering.delivery_failure_case SET legacy = TRUE, fault_group = NULL, first_failed_on = NULL,
                           reply_due_on = NULL, closed_reason = NULL, failed_shipment_id = NULL, status = 'REDELIVERY',
                           decided_by = ?, decided_at = NOW(), decision_note = 'old flow', failed_trip_fee = 850000,
                           fee_installment_id = ?, carrier_claim = FALSE WHERE id = ?""", sales, item, caseId);
        });
        JsonNode old = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(old.path("legacy").asBoolean()).isTrue();
        assertThat(old.path("status").asText()).isEqualTo("REDELIVERY");
        assertThat(old.path("allowedDecisions")).as("nothing to decide on a D58 case").isEmpty();
        assertThat(absent(old.path("redeliveryMode"))).isTrue();
        assertThat(old.path("failedTripFee").decimalValue()).isEqualByComparingTo("850000");
        assertThat(context.getBean(DeliveredShipments.class)
                .orderFees(orderId, java.time.Instant.now()).map(f -> f.redeliveryFees()).orElse(List.of()))
                .as("never invoiced").isEmpty();
        refusedBySql("UPDATE ordering.delivery_failure_case SET redelivery_mode = 'OWN_TRIP' WHERE id = ?", caseId);

        decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "0").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        withdraw(orderId, caseId, UUID.randomUUID(), "Customer cancels").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        refusedBySql("a D58 case takes no new decision", """
                INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
                    decided_by, decided_at)
                VALUES (gen_random_uuid(), ?, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'x', ?, NOW())""", caseId, sales);
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY").containsEntry("fee_installment_id", item);
        assertThat((BigDecimal) caseRow(caseId).get("failed_trip_fee")).isEqualByComparingTo("850000");
        assertThat(feeItems(orderId)).singleElement().satisfies(fee -> assertThat(fee.get("status")).isEqualTo("DUE"));
    }

    // ---- the goods on their way, and holds suspended ----------------------------------------------------------------

    @Test
    @DisplayName("GT-2, GT-3: the case is OPEN from the failure; while the goods are on their way only a hold for the "
            + "customer or a termination is open, a redelivery is 409 DELIVERY_FAILURE_GOODS_NOT_RECEIVED; received, "
            + "the order is not held for it (P7c) - a hold Sales raise then holds it as any hold does, the redelivery "
            + "decided leaves it in force, and the goods are released only once that hold is resolved")
    void aRedeliveryWaitsForTheReceiptAndForAnotherHold() throws Exception {
        OrderSummary order = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID orderId = order.orderId();
        UUID[] first = handedOver(order);
        failed(first[0], "CUSTOMER_ABSENT");
        UUID caseId = caseOf(first[0]);
        JsonNode onTheWay = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(onTheWay.path("awaitingReceipt").asBoolean()).isTrue();
        assertThat(onTheWay.path("goodsBack").asBoolean()).isFalse();
        assertThat(onTheWay.path("allowedDecisions").toString()).isEqualTo("[\"HOLD_FOR_CUSTOMER\",\"TERMINATE\"]");
        decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "0").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_GOODS_NOT_RECEIVED"));

        receivedBack(first[0]);
        assertThat(caseOf(first[0])).as("the receipt completes the case the failure opened").isEqualTo(caseId);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        // P7c (owner 12/12/2026, BR-42): no DELIVERY_FAILED hold - the units owed again, the order PARTIALLY_FULFILLED.
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(openHolds(orderId)).isEmpty();
        sales(body(post(ORDERS + "/" + orderId + "/hold"), "{\"reasonCode\":\"OTHER\","
                + "\"note\":\"Waiting for the accountant\"}")).andExpect(status().isOk());
        assertThat(openHolds(orderId)).containsExactly("OTHER");
        assertThat(jdbc.queryForObject("SELECT suspended_at IS NULL FROM ordering.order_hold WHERE order_id = ? "
                + "AND reason = 'OTHER'", Boolean.class, orderId)).as("nothing to suspend it under").isTrue();

        decide(orderId, caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, "0").andExpect(status().isOk());
        OrderSummary held = orders.findById(orderId).orElseThrow();
        assertThat(held.status()).as("the hold Sales raised stands").isEqualTo(OrderStatus.ON_HOLD);
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.OTHER);
        assertThat(openHolds(orderId)).containsExactly("OTHER");
        assertThat(catchThrowable(() -> release(orderId))).as("not past the hold")
                .isInstanceOf(BusinessException.class);

        sales(body(post(ORDERS + "/" + orderId + "/hold/resolution"), "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk());
        assertThat(release(orderId).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(caseRow(caseId).get("released_at")).isNotNull();
    }

    // ---- fixtures -------------------------------------------------------------------------------------------------

    /** A customer whose deliveries are invoiced: a legal profile, a tax code and an invoice e-mail; credit approved. */
    private UUID invoicedCustomer() {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        String taxCode = "03" + (10_000_000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(89_999_999));
        confirmedOrders.legalProfile(customer);
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET tax_code = ? WHERE id = ?", taxCode, customer);
            jdbc.update("UPDATE customer.customer_legal_profile SET invoice_email = ? WHERE customer_id = ?",
                    "ke.toan@" + customer + ".example.com", customer);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                         approved_at)
                    VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant);
        });
        return customer;
    }

    /**
     * Four cartons in two batches, at 10% VAT; 30% on signing (paid), and per batch 10% before delivery and 25% after
     * (10 days).
     */
    private UUID batchedOrder(UUID customer) {
        CustomerSkuRows.Issued cup = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * 4);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.products SET tax_class = 'STANDARD' WHERE id = ?",
                cup.productId()));
        UUID draft = confirmedOrders.draft(customer, List.of(ConfirmedOrders.Line.cartons(cup, 4, 6_000_000)
                .withTax(BigDecimal.TEN)));
        List<SalesContracts.Installment> plan = List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("Before batch 1", "BEFORE_DELIVERY", null, BigDecimal.TEN, null, 1),
                new SalesContracts.Installment("After batch 1", "AFTER_DELIVERY", null, new BigDecimal("25"), 10, 1),
                new SalesContracts.Installment("Before batch 2", "BEFORE_DELIVERY", null, BigDecimal.TEN, null, 2),
                new SalesContracts.Installment("After batch 2", "AFTER_DELIVERY", null, new BigDecimal("25"), 10, 2));
        return confirmedOrders.pay(confirmedOrders.sign(draft, plan, 2)).orderId();
    }

    private List<UUID> batchIds(UUID orderId) {
        return jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
    }

    private void payBeforeDelivery(UUID customer, UUID orderId, UUID batch) {
        Map<String, Object> row = jdbc.queryForMap("SELECT id, amount FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'BEFORE_DELIVERY' AND delivery_batch_id = ?", orderId, batch);
        confirmedOrders.pay(customer, (UUID) row.get("id"), (BigDecimal) row.get("amount"));
    }

    /** The batch's BEFORE_DELIVERY installment: when it was reached and how it stands. */
    private Map<String, Object> beforeDelivery(UUID orderId, UUID batch) {
        return jdbc.queryForMap("SELECT reached_at, due_date FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'BEFORE_DELIVERY' AND delivery_batch_id = ?", orderId, batch);
    }

    private String afterDeliveryStatus(UUID orderId, UUID batch) {
        return jdbc.queryForObject("SELECT status FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'AFTER_DELIVERY' AND delivery_batch_id = ?", String.class, orderId, batch);
    }

    private List<Map<String, Object>> feeItems(UUID orderId) {
        return jdbc.queryForList("SELECT id, status, amount, paid_amount, due_date FROM payment.installment "
                + "WHERE order_id = ? AND milestone = 'FAILED_TRIP_FEE' ORDER BY seq", orderId);
    }

    private long redeliveryFeeLines(UUID invoice) {
        return jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice_line WHERE einvoice_id = ? "
                + "AND fee_kind = 'REDELIVERY_FEE'", Long.class, invoice);
    }

    /** Batch {@code batch} opens two weeks out: moved to today with the customer's consent, so it may leave now. */
    private void moveToToday(UUID customer, UUID orderId, UUID batch) {
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context.getBean(DeliveryBatchService.class)
                .changeWindow(confirmedOrders.sales(), orderId, batch, new DeliveryBatchService.WindowChange(
                        today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST, "With the returned goods", null,
                        consent)));
    }

    /**
     * {@code shipment} failed for {@code reason}, its goods received back into quarantine, released from it and put
     * away, and held for the case again: the case, OPEN with its goods back, waiting for Sales.
     */
    private UUID returnedAndPutAway(UUID shipment, String reason) throws Exception {
        failed(shipment, reason);
        UUID caseId = receivedBack(shipment);
        releasedFromQuarantine(shipment);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        return caseId;
    }

    /** A one-batch order handed over, failed for {@code reason}, received, put away and held for its case again. */
    private UUID returnedAndOpen(OrderSummary order, String reason) throws Exception {
        return returnedAndPutAway(handedOver(order)[0], reason);
    }

    /** As {@link #returnedAndOpen} for REFUSED, then decided REDELIVER_SEPARATE for the customer's fault. */
    private UUID decidedSeparate(OrderSummary order, String fee) throws Exception {
        UUID caseId = returnedAndOpen(order, "REFUSED");
        decide(order.orderId(), caseId, "CUSTOMER", "REDELIVER_SEPARATE", null, fee).andExpect(status().isOk());
        return caseId;
    }

    private UUID taskOf(UUID orderId) throws Exception {
        return UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + orderId
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId").asText());
    }

    /** A field the answer leaves out or sends as null. */
    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private String decisions(UUID orderId, UUID caseId) {
        return failures(orderId) + "/" + caseId + "/decisions";
    }

    /**
     * A decision body (contract {@code DecisionRequest}). It carries no fee since the owner decision of 18/12/2026:
     * {@code fee} is what the Accountant enters afterwards ({@link #decide}), unused here.
     */
    private static String decision(long version, String faultGroup, String kind, UUID travelsWith, String fee) {
        return "{\"version\":" + version + ",\"faultGroup\":\"" + faultGroup + "\",\"basisNote\":\"Agreed with the "
                + "customer by phone\",\"decision\":\"" + kind + "\"" + (travelsWith == null ? ""
                : ",\"travelsWithBatchId\":\"" + travelsWith + "\"") + "}";
    }

    /**
     * Sales decide the case at its current version; with {@code fee}, the Accountant then enters it on the decision
     * (owner decision 18/12/2026) and the entry's answer is returned, else the decision's.
     */
    private ResultActions decide(UUID orderId, UUID caseId, String faultGroup, String kind, UUID travelsWith,
                                 String fee) throws Exception {
        ResultActions decided = sales(body(post(decisions(orderId, caseId)), decision(caseVersion(caseId), faultGroup,
                kind, travelsWith, fee)));
        if (fee == null || decided.andReturn().getResponse().getStatus() != 200) {
            return decided;
        }
        JsonNode recorded = data(decided).path("decisions");
        String decisionId = recorded.get(recorded.size() - 1).path("decisionId").asText();
        return enterFee(orderId, caseId, decisionId, fee);
    }

    /** The Accountant enters a decision's redelivery fee at the case's current version. */
    private ResultActions enterFee(UUID orderId, UUID caseId, String decisionId, String fee) throws Exception {
        return as(accountant, "ACCOUNTANT", body(post(decisions(orderId, caseId) + "/" + decisionId + "/fee"),
                "{\"amount\":" + fee + ",\"version\":" + caseVersion(caseId) + "}"));
    }

    /** Sales withdraw {@code decisionId} at the case's current version. */
    private ResultActions withdraw(UUID orderId, UUID caseId, UUID decisionId, String reason) throws Exception {
        return sales(body(post(decisions(orderId, caseId) + "/" + decisionId + "/withdrawal"), "{\"reason\":\""
                + reason + "\",\"version\":" + caseVersion(caseId) + "}"));
    }

    private long caseVersion(UUID caseId) {
        return jdbc.queryForObject("SELECT version FROM ordering.delivery_failure_case WHERE id = ?", Long.class,
                caseId);
    }

    private List<Map<String, Object>> decisionRows(UUID caseId) {
        return jdbc.queryForList("SELECT id, seq, decision, fault_group, fee_net, fee_installment_id, "
                + "redelivery_shipment_id, withdrawn_at, withdrawn_by, withdrawn_reason "
                + "FROM ordering.delivery_failure_decision WHERE case_id = ? ORDER BY seq", caseId);
    }

    /** The latest decision recorded on the case. */
    private UUID lastDecision(UUID caseId) {
        return (UUID) decisionRows(caseId).getLast().get("id");
    }

    /** The case answering {@code shipment}'s failure: opened for it, or reopened about it (GT-30). */
    private UUID caseOf(UUID shipment) {
        return jdbc.queryForObject("SELECT id FROM ordering.delivery_failure_case WHERE shipment_id = ? "
                + "OR failed_shipment_id = ?", UUID.class, shipment, shipment);
    }

    private OrderSummary release(UUID orderId) {
        return WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL,
                () -> context.getBean(OrderReleases.class).release(orderId, HCM, coordinator));
    }

    private String releaseRefused(UUID orderId) {
        Throwable refused = catchThrowable(() -> release(orderId));
        assertThat(refused).isInstanceOf(BusinessException.class);
        return ((BusinessException) refused).errorCode().name();
    }

    private void refusedBySql(String sql, Object... args) {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(sql, args)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    private void refusedBySql(String because, String sql, Object... args) {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(sql, args)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining(because);
    }

    private UUID awaitDraft(UUID orderId, String what, String where, Object... args) {
        Object[] all = new Object[args.length + 1];
        all[0] = orderId;
        System.arraycopy(args, 0, all, 1, args.length);
        String sql = "SELECT id FROM invoicing.einvoice WHERE order_id = ? AND status = 'DRAFT' AND " + where;
        Await.until(what, ASYNC, () -> jdbc.queryForList(sql, UUID.class, all).size() == 1);
        return jdbc.queryForObject(sql, UUID.class, all);
    }

    private List<String> openHolds(UUID orderId) {
        return jdbc.queryForList("SELECT reason FROM ordering.order_hold WHERE order_id = ? AND resolved_at IS NULL",
                String.class, orderId);
    }

    // ---- the warehouse's road, as FtlDispatchIntegrationTest drives it ----------------------------------------------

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

    private String token(UUID user, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    private ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", token(user, role)));
    }

    private ResultActions dispatch(MockHttpServletRequestBuilder request) throws Exception {
        return as(dispatcher, "WAREHOUSE_STAFF", request);
    }

    private ResultActions oc(MockHttpServletRequestBuilder request) throws Exception {
        return as(coordinator, "WAREHOUSE_MANAGER", request);
    }

    private ResultActions sales(MockHttpServletRequestBuilder request) throws Exception {
        return as(sales, "SALES_STAFF", request);
    }

    private ResultActions packer(MockHttpServletRequestBuilder request) throws Exception {
        return as(picker, "WAREHOUSE_STAFF", request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    /** A JSON body; an outcome that needs evidence gets one upload (decision 2026-12-04, OutcomeEvidenceUploads). */
    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content)
                .with(OutcomeEvidenceUploads.attached());
    }

    private OrderSummary ftlOrder(int cartons, UUID customer) {
        CustomerSkuRows.Issued issued = cupOf(customer);
        CustomerSkuRows.stock(jdbc, tx, issued.sku(), 2 * cartons);
        ConfirmedOrders.Signed signed = confirmedOrders.signed(customer, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(issued, cartons, 6_000_000));
        return confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, coordinator);
    }

    private final Map<UUID, CustomerSkuRows.Issued> cupSkus = new java.util.HashMap<>();

    private CustomerSkuRows.Issued cupOf(UUID customer) {
        return cupSkus.computeIfAbsent(customer, c -> {
            CustomerSkuRows.Issued issued = CustomerSkuRows.like(jdbc, tx, entityManager, c, DemoData.SKU_STOCKED, 2);
            CartonStationSupport.giveCartonsASize(tx, jdbc, issued.sku());
            return issued;
        });
    }

    /** The order's next task picked and checked: one shipment. Returns the shipment and the task. */
    private UUID[] packed(OrderSummary order) throws Exception {
        UUID task = taskOf(order.orderId());
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        UUID shipment = CartonStationSupport.ship(this::packer, jdbc, json, task, null);
        return new UUID[] {shipment, task};
    }

    private static String ids(List<UUID> ids) {
        return ids.stream().map(id -> "\"" + id + "\"").reduce((a, b) -> a + "," + b).map(s -> "[" + s + "]")
                .orElse("[]");
    }

    private JsonNode step(JsonNode plan, String path, String content) throws Exception {
        return data(dispatch(body(post(PLANS + "/" + plan.path("loadPlanId").asText() + path), content))
                .andExpect(status().isOk()));
    }

    private static String version(JsonNode plan) {
        return "{\"expectedVersion\":" + plan.path("version").asLong() + "}";
    }

    private JsonNode confirmed(List<UUID> shipments) throws Exception {
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\""
                + HCM + "\",\"shipmentIds\":" + ids(shipments) + ",\"vehicleTypeIds\":[\"" + truck5t
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isCreated()));
        plan = step(plan, "/calculation", version(plan));
        plan = step(plan, "/confirmation", version(plan));
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        return plan;
    }

    private String loadOf(JsonNode plan, int seq) {
        for (JsonNode v : plan.path("vehicles")) {
            if (v.path("seq").asInt() == seq) {
                return v.path("load").path("loadId").asText();
            }
        }
        throw new AssertionError("no vehicle " + seq);
    }

    /**
     * The trip given a fresh vehicle and driver of its warehouse (09 §4.2 step 6, BR-42, XR-2): ASSIGNED, ready for its
     * documents and handover - nothing is booked or scanned any more.
     */
    private void assign(String loadId) throws Exception {
        TripCrews.Crew crew = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        dispatch(body(post(LOADS + "/" + loadId + "/assignment"), TripCrews.body(crew, TripCrews.version(jdbc, loadId))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ASSIGNED"));
    }

    /** Prints the load's document pack and confirms the handover, every document ticked (09 §4.2 step 8). */
    private ResultActions handOver(String loadId) throws Exception {
        return HandoverFlow.confirm(this::dispatch, LOADS, loadId);
    }

    private UUID[] handedOver(OrderSummary order) throws Exception {
        UUID[] made = packed(order);
        String loadId = loadOf(confirmed(List.of(made[0])), 1);
        assign(loadId);
        handOver(loadId).andExpect(status().isOk());
        return made;
    }

    private List<String> lpnsOf(UUID shipment) {
        return jdbc.queryForList("SELECT lpn FROM fulfillment.package WHERE shipment_id = ? ORDER BY package_no",
                String.class, shipment);
    }

    /**
     * The warehouse manager records {@code shipment} DELIVERY_FAILED for {@code reason} on the driver's behalf: its
     * case is OPEN at once (P7a, 17 §4.15 step 62). Nobody records it RETURNED any more - its return receipt does
     * ({@link #receivedBack}).
     */
    private void failed(UUID shipment, String reason) throws Exception {
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERY_FAILED\","
                + "\"failureReason\":\"" + reason + "\"" + (reason.equals("OTHER")
                ? ",\"note\":\"The driver phoned: taken back to the warehouse\"" : "") + "}"))
                .andExpect(status().isOk());
        Await.until("the case opened at the failure", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM ordering.delivery_failure_case WHERE failed_shipment_id = ? AND status = 'OPEN'",
                Long.class, shipment) == 1);
    }

    /**
     * The return receipt of every carton of {@code shipment} confirmed: the shipment RETURNED by it (P7a), the receipt
     * attached to the case after the commit. Returns the case.
     */
    private UUID receivedBack(UUID shipment) {
        confirmReceipt(shipment);
        Await.until("the return receipt on the delivery failure case", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM ordering.delivery_failure_case WHERE (shipment_id = ? OR failed_shipment_id = ?) "
                        + "AND status = 'OPEN' AND receipt_id IS NOT NULL", Long.class, shipment, shipment) == 1);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class, shipment))
                .as("03 §4.2 step 12: the receipt makes the shipment RETURNED").isEqualTo("RETURNED");
        return caseOf(shipment);
    }

    /** The warehouse confirms the return receipt of every carton of {@code shipment}: all into quarantine (P7a). */
    private void confirmReceipt(UUID shipment) {
        var receipts = context.getBean(ReturnReceiptService.class);
        var clerk = new CurrentUser(picker, "clerk",
                java.util.Set.of(Role.WAREHOUSE_STAFF), java.util.Set.of(),
                DataScope.WAREHOUSE, java.util.Set.of("HCM"), java.util.Set.of(HCM));
        WithCurrentUser.call(clerk, DataScope.WAREHOUSE, () -> {
            var draft = receipts.create(new ReturnReceiptService.Create(
                    shipment, null, "HCM-QC01", "back from the customer"), picker);
            for (String lpn : lpnsOf(shipment)) {
                receipts.scan(draft.id(), lpn, null, picker);
            }
            return receipts.confirm(draft.id(), picker);
        });
    }

    /**
     * The cartons that came back end on a bin: every one came back into quarantine (P7a, plan-giao D5), is released
     * from it and put away (20 §4.8, 05 BR-14) - the case then holds them from the bins. A carton not in quarantine
     * (none since P7a) is quarantined first, as the warehouse manager would.
     */
    private void releasedFromQuarantine(UUID shipment) {
        var quarantine = context.getBean(CartonQuarantineService.class);
        var putaway = context.getBean(PutawayService.class);
        WithCurrentUser.run(confirmedOrders.sales(), DataScope.ALL, () -> {
            for (String lpn : lpnsOf(shipment)) {
                String status = jdbc.queryForObject("SELECT stock_status FROM inventory.stock_package WHERE lpn = ?",
                        String.class, lpn);
                if (!"QUARANTINE".equals(status)) {
                    quarantine.quarantine(lpn, "HCM-QC01", "Damaged on the way back", coordinator);
                }
                UUID task = quarantine.release(lpn, coordinator);
                String bin = putaway.get(task).suggestions().stream().map(s -> s.locationCode()).findFirst()
                        .orElse("HCM-A01-1-A");
                putaway.confirm(task, bin, lpn, coordinator);
            }
        });
    }

    private long heldForCase(UUID caseId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.cartons * r.units_per_carton), 0) FROM "
                + "ordering.delivery_failure_case_hold h JOIN inventory.stock_reservation r ON r.id = h.reservation_id "
                + "WHERE h.case_id = ? AND r.status = 'HELD'", Long.class, caseId);
    }

    private Map<String, Object> caseRow(UUID caseId) {
        return jdbc.queryForMap("SELECT status, legacy, fault_group, reply_due_on, closed_reason, failed_shipment_id, "
                + "receipt_id, failure_reason, failed_trip_fee, fee_installment_id, released_at, "
                + "redelivery_shipment_id, delivery_batch_id, closed_at, decided_cause, redelivery_fee_net, "
                + "redelivery_fee_state, redelivery_withdrawn_reason, last_missed_ride_at "
                + "FROM ordering.delivery_failure_case WHERE id = ?", caseId);
    }

    private String failures(UUID orderId) {
        return ORDERS + "/" + orderId + "/delivery-failures";
    }
}
