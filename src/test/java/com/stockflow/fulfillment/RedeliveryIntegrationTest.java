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
import org.junit.jupiter.api.Disabled;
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
 * WF-05 redelivery spec PR 2 end to end (D58 (3)-(4); kltn-docs 17 §4.15, 15 §4.10, 21 BR-16): Sales deliver again the
 * goods of a shipment the customer made fail - on a trip of their own or with the next batch, with the redelivery fee -
 * through the real filter chain, the release, a second pick of the returned cartons, the check station, a vehicle, the
 * handover that opens the fee item, the delivery and the e-invoice that carries the fee once. The release, pick, carton
 * check and handover chain keyed by {@code redelivery_case_id} had no test since 19/11 (44b9f822d); these are its tests.
 *
 * <p>Its own context, hence its own database. Helpers are those of {@link FtlDispatchIntegrationTest}, kept here so the
 * two classes can change apart.</p>
 */
@Disabled("P7a (V20270401000100): the D58 decisions this drives - POST .../redelivery, .../redelivery-withdrawal, "
        + ".../cancellation, the carrier's RETURNED outcome - are gone; a case opens at the failure and is decided with "
        + "POST .../decisions. To be rewritten as the GT flow's integration test")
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

    // ---- R2a: a trip of its own, charged at its handover --------------------------------------------------------

    @Test
    @DisplayName("R2a end to end: batch 1 comes back (customer absent); the fee is required, above 0 only for a cause of "
            + "the customer's; Sales decide OWN_TRIP for 500,000 - nothing charged yet; the "
            + "release frees the returned cartons alone and batch 2 waits (DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT); a "
            + "second pick, the carton check and a vehicle hand it over: the case REDELIVERED, the FAILED_TRIP_FEE item "
            + "opened for the fee with its VAT, batch 1's BEFORE_DELIVERY reached once; delivered, batch 1's "
            + "AFTER_DELIVERY falls due from that delivery and its e-invoice carries one REDELIVERY_FEE line - a second "
            + "one is refused by the database; then batch 2 is released")
    void anOwnTripRedeliveryIsChargedAtItsDelivery() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        Await.until("batch 1's BEFORE_DELIVERY reached by its release", ASYNC,
                () -> beforeDelivery(orderId, batches.get(0)).get("reached_at") != null);
        Map<String, Object> beforeBatch1 = beforeDelivery(orderId, batches.get(0));

        failedAndCameBack(first[0], "CUSTOMER_ABSENT");
        UUID caseId = receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);

        JsonNode open = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(open.path("awaitingDecision").asBoolean()).isTrue();
        assertThat(open.path("decisionOptions").toString()).contains("OWN_TRIP", "WITH_NEXT_BATCH", "TERMINATE");
        assertThat(open.path("nextBatch").path("id").asText()).isEqualTo(batches.get(1).toString());
        assertThat(open.path("nextBatch").path("seq").asInt()).isEqualTo(2);

        // The fee suggestion went with the carrier integration (decision 2026-12-02): Sales type the fee.
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery-fee-suggestions"), "{\"mode\":\"OWN_TRIP\"}"))
                .andExpect(status().isNotFound());
        sales(get(failures(orderId) + "/" + caseId + "/redelivery-fee-suggestions")).andExpect(status().isNotFound());

        String redelivery = failures(orderId) + "/" + caseId + "/redelivery";
        // G10: a fee above 0 needs a cause of the customer's; the fee is required.
        sales(body(post(redelivery), redeliver("OWN_TRIP", null, "OTHER", "500000")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("redeliveryFee"));
        sales(body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", null)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        oc(body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "500000")))
                .andExpect(status().isForbidden());
        assertThat(caseRow(caseId)).containsEntry("status", "OPEN");

        JsonNode decided = data(sales(body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "500000")))
                .andExpect(status().isOk()));
        assertThat(decided.path("status").asText()).isEqualTo("REDELIVERY");
        assertThat(decided.path("decidedCause").asText()).isEqualTo("REFUSED");
        assertThat(decided.path("failureReason").asText()).as("the carrier's word").isEqualTo("CUSTOMER_ABSENT");
        assertThat(decided.path("redeliveryMode").asText()).isEqualTo("OWN_TRIP");
        assertThat(decided.path("redeliveryFeeNet").decimalValue()).isEqualByComparingTo("500000");
        BigDecimal tax = decided.path("redeliveryFeeTax").decimalValue();
        BigDecimal rate = decided.path("redeliveryFeeTaxRate").decimalValue();
        assertThat(tax).isEqualByComparingTo(new BigDecimal("500000").multiply(rate)
                .divide(BigDecimal.valueOf(100), 0, java.math.RoundingMode.HALF_UP));
        BigDecimal gross = new BigDecimal("500000").add(tax);
        assertThat(decided.path("redeliveryFeeTotal").decimalValue()).isEqualByComparingTo(gross);
        assertThat(decided.has("feeSuggestionId")).as("no suggestion any more").isFalse();
        assertThat(decided.has("feeSuggestionSource")).isFalse();
        assertThat(absent(decided.path("failedTripFee"))).as("A7: nothing charged at the decision").isTrue();
        assertThat(decided.path("orderStatus").asText()).isEqualTo("PARTIALLY_FULFILLED");
        assertThat(feeItems(orderId)).isEmpty();
        assertThat(openHolds(orderId)).isEmpty();
        sales(body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "0")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        refusedBySql("UPDATE ordering.delivery_failure_case SET redelivery_fee_net = 1 WHERE id = ?", caseId);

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

        // The release: the returned cartons alone; batch 2 waits for their handover (A9).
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
        Map<String, Object> handed = caseRow(caseId);
        assertThat(handed).containsEntry("status", "REDELIVERED").containsEntry("redelivery_shipment_id", again[0]);
        assertThat(handed.get("failed_trip_fee")).as("owner decision 6c: nothing at the handover").isNull();
        assertThat(feeItems(orderId)).isEmpty();
        assertThat(beforeDelivery(orderId, batches.get(0))).isEqualTo(beforeBatch1);
        assertThat(afterDeliveryStatus(orderId, batches.get(0))).as("nothing delivered of batch 1 yet")
                .isEqualTo("NOT_DUE");

        oc(body(post(BASE + "/shipments/" + again[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        // The trip's outcome: delivered - the fee item opens now, the fee with the VAT fixed at the decision.
        Map<String, Object> delivered = caseRow(caseId);
        assertThat((BigDecimal) delivered.get("failed_trip_fee")).isEqualByComparingTo(gross);
        List<Map<String, Object>> fees = feeItems(orderId);
        assertThat(fees).hasSize(1);
        assertThat(fees.get(0)).containsEntry("status", "DUE").containsEntry("id", delivered.get("fee_installment_id"));
        assertThat((BigDecimal) fees.get(0).get("amount")).isEqualByComparingTo(gross);
        Await.until("batch 1's AFTER_DELIVERY due from the redelivery", ASYNC,
                () -> "DUE".equals(afterDeliveryStatus(orderId, batches.get(0))));
        UUID invoice = awaitDraft(orderId, "the redelivery's invoice", "shipment_id = ?", again[0]);
        List<Map<String, Object>> feeLines = jdbc.queryForList("SELECT id, amount, delivery_failure_case_id, line_no "
                + "FROM invoicing.einvoice_line WHERE einvoice_id = ? AND fee_kind = 'REDELIVERY_FEE'", invoice);
        assertThat(feeLines).hasSize(1);
        assertThat((BigDecimal) feeLines.get(0).get("amount")).isEqualByComparingTo("500000");
        assertThat(feeLines.get(0)).containsEntry("delivery_failure_case_id", caseId);
        // 21 BR-16 once, keyed by the case: a hand-written second line of it is refused.
        refusedBySql("invoiced once", """
                INSERT INTO invoicing.einvoice_line (id, einvoice_id, line_no, kind, fee_kind, item_name, unit,
                    quantity, unit_price, tax_rate, amount, tax_amount, delivery_failure_case_id)
                SELECT gen_random_uuid(), einvoice_id, 99, kind, fee_kind, item_name, unit, quantity, unit_price,
                       tax_rate, amount, tax_amount, delivery_failure_case_id
                  FROM invoicing.einvoice_line WHERE id = ?""", feeLines.get(0).get("id"));

        // Batch 1 is on its way: batch 2 may go now.
        assertThat(release(orderId).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(jdbc.queryForList("SELECT delivery_batch_id FROM ordering.delivery_batch_release WHERE order_id = ? "
                + "ORDER BY seq", UUID.class, orderId)).containsExactlyElementsOf(batches);
    }

    // ---- R2b: with the next batch, on one vehicle -----------------------------------------------------------------

    @Test
    @DisplayName("R2b end to end: Sales decide WITH_NEXT_BATCH for 300,000 (another batch named: DELIVERY_BATCH_NOT_NEXT); "
            + "one release frees the returned cartons and batch 2 together, batch 2's BEFORE_DELIVERY reached and batch "
            + "1's left as it was; two tasks, the redelivery's tagged with batch 2; the order wants both on the vehicle; "
            + "handed over together - each shipment booked to its own batch, the fee item opened; delivered, the fee "
            + "line is on the redelivery shipment's invoice only, and each batch's AFTER_DELIVERY falls due")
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
        failedAndCameBack(first[0], "WRONG_ADDRESS");
        UUID caseId = receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);

        String redelivery = failures(orderId) + "/" + caseId + "/redelivery";
        sales(body(post(redelivery), redeliver("WITH_NEXT_BATCH", batches.get(0), "WRONG_ADDRESS", "300000")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("DELIVERY_BATCH_NOT_NEXT"));
        JsonNode decided = data(sales(body(post(redelivery), redeliver("WITH_NEXT_BATCH", batches.get(1),
                "WRONG_ADDRESS", "300000"))).andExpect(status().isOk()));
        assertThat(decided.path("redeliveryMode").asText()).isEqualTo("WITH_NEXT_BATCH");
        assertThat(decided.path("travelsWithBatchSeq").asInt()).isEqualTo(2);
        BigDecimal gross = decided.path("redeliveryFeeTotal").decimalValue();

        // Batch 2 opens two weeks out: moved to today, with the customer's consent, so both may leave now.
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context.getBean(DeliveryBatchService.class)
                .changeWindow(confirmedOrders.sales(), orderId, batches.get(1), new DeliveryBatchService.WindowChange(
                        today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST, "With the returned goods", null,
                        consent)));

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
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERED")
                .containsEntry("redelivery_shipment_id", returnedAgain[0]);
        assertThat(feeItems(orderId)).as("owner decision 6c: charged at the outcome").isEmpty();

        // Batch 2 recorded delivered first: its invoice still carries no fee.
        oc(body(post(BASE + "/shipments/" + next[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        UUID nextInvoice = awaitDraft(orderId, "batch 2's invoice", "shipment_id = ?", next[0]);
        assertThat(afterDeliveryStatus(orderId, batches.get(0))).as("batch 1 not delivered yet").isEqualTo("NOT_DUE");
        oc(body(post(BASE + "/shipments/" + returnedAgain[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(feeItems(orderId)).hasSize(1);
        assertThat((BigDecimal) feeItems(orderId).get(0).get("amount")).isEqualByComparingTo(gross);
        UUID redeliveryInvoice = awaitDraft(orderId, "the redelivery's invoice", "shipment_id = ?", returnedAgain[0]);
        assertThat(redeliveryFeeLines(nextInvoice)).as("never on the next batch's invoice").isZero();
        assertThat(redeliveryFeeLines(redeliveryInvoice)).isEqualTo(1);
        Await.until("each batch's AFTER_DELIVERY due from its own delivery", ASYNC,
                () -> "DUE".equals(afterDeliveryStatus(orderId, batches.get(0)))
                        && "DUE".equals(afterDeliveryStatus(orderId, batches.get(1))));
    }

    @Test
    @DisplayName("Round 3 R3-4, round 4: the batch's plan leaves without the goods riding with it (Sales allowed "
            + "partial shipment) - the ride is missed: the case is OPEN again (MISSED_RIDE), released no more, nothing "
            + "charged, Sales told and the order not put on hold, the rider's task cancelled; Sales then decide a "
            + "trip of its own with its fee")
    void aMissedRideGoesBackToSales() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        failedAndCameBack(first[0], "WRONG_ADDRESS");
        UUID caseId = receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"), redeliver("WITH_NEXT_BATCH",
                batches.get(1), "WRONG_ADDRESS", "300000"))).andExpect(status().isOk());
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context.getBean(DeliveryBatchService.class)
                .changeWindow(confirmedOrders.sales(), orderId, batches.get(1), new DeliveryBatchService.WindowChange(
                        today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST, "With the returned goods", null,
                        consent)));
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
                .containsEntry("decided_cause", null).containsEntry("redelivery_fee_net", null);
        assertThat(feeItems(orderId)).as("nothing charged").isEmpty();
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

        // Round 5 R5-4: the goods came back long ago, but the warehouse missed the ride - the customer's answer period
        // restarts from the withdrawal, so no termination by notice yet.
        tx.executeWithoutResult(st -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_failure_case SET goods_back_at = goods_back_at - INTERVAL '60 days' "
                    + "WHERE id = ?", caseId);
        });
        JsonNode restarted = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(restarted.path("noticeAllowed").asBoolean()).as("the period runs again from the missed ride").isFalse();
        assertThat(java.time.Instant.parse(restarted.path("decisionDueAt").asText()))
                .isAfter(java.time.Instant.now());

        JsonNode again = data(sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"),
                redeliver("OWN_TRIP", null, "WRONG_ADDRESS", "450000"))).andExpect(status().isOk()));
        assertThat(again.path("redeliveryMode").asText()).isEqualTo("OWN_TRIP");
        assertThat(again.path("redeliveryFeeNet").decimalValue()).isEqualByComparingTo("450000");

        // Round 6 m6-1: Sales withdraw that decision again - the restart after the missed ride stands, so still no
        // termination by notice.
        JsonNode withdrawn = data(sales(body(post(failures(orderId) + "/" + caseId + "/redelivery-withdrawal"),
                "{\"note\":\"Customer asks to wait\"}")).andExpect(status().isOk()));
        assertThat(withdrawn.path("redeliveryWithdrawnReason").asText()).isEqualTo("SALES");
        assertThat(withdrawn.path("noticeAllowed").asBoolean()).isFalse();
        // The restart point moves only with a missed-ride withdrawal (round 6 m6-1).
        refusedBySql("UPDATE ordering.delivery_failure_case SET last_missed_ride_at = NULL WHERE id = ?", caseId);
    }

    @Test
    @DisplayName("Round 4 R4-1, BR-56: an order without partial shipments, its batch and the goods riding with it "
            + "spread over two vehicles, the rider on each (split per vehicle at the confirmation) - the first vehicle "
            + "leaving withdraws nothing and hands its part of the rider over: the redelivery is REDELIVERED; the second "
            + "hands the rest over")
    void aRiderOnTheFirstOfTwoVehiclesIsNotWithdrawn() throws Exception {
        UUID customer = invoicedCustomer();
        UUID orderId = batchedOrder(customer);
        List<UUID> batches = batchIds(orderId);
        OrderSummary order = confirmedOrders.release(orderId, HCM, coordinator);
        payBeforeDelivery(customer, orderId, batches.get(0));
        UUID[] first = handedOver(order);
        failedAndCameBack(first[0], "WRONG_ADDRESS");
        UUID caseId = receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"), redeliver("WITH_NEXT_BATCH",
                batches.get(1), "WRONG_ADDRESS", "0"))).andExpect(status().isOk());
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context.getBean(DeliveryBatchService.class)
                .changeWindow(confirmedOrders.sales(), orderId, batches.get(1), new DeliveryBatchService.WindowChange(
                        today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST, "With the returned goods", null,
                        consent)));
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
        UUID twoCartons = UUID.randomUUID();
        tx.executeWithoutResult(st -> jdbc.update("""
                INSERT INTO fulfillment.vehicle_type (id, code, name, kind, inner_length_mm, inner_width_mm,
                    inner_height_mm, max_payload_kg, available_count, status)
                VALUES (?, ?, 'Two cartons', 'TRUCK', ?, ?, ?, 5000, 5, 'ACTIVE')""", twoCartons,
                "TWO-" + twoCartons.toString().substring(0, 8).toUpperCase(), l + 20, 2 * w + 20, h + 20));
        tx.executeWithoutResult(st -> com.stockflow.support.Fleet.give(jdbc, twoCartons, HCM, 5));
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
                .containsEntry("status", "REDELIVERED").containsEntry("redelivery_withdrawn_reason", null);
        assertThat(orders.findById(orderId).orElseThrow().status()).isNotEqualTo(OrderStatus.ON_HOLD);

        assign(v2);
        handOver(v2).andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.shipment WHERE pack_id = (SELECT pack_id FROM "
                + "fulfillment.shipment WHERE id = ?) AND status = 'HANDED_OVER'", Integer.class, rider[0]))
                .as("both parts of the rider left").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, rider[1]))
                .isNotEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Round 5 R5-1: the batch leaves on the plan's first vehicle without the goods riding with it, and the "
            + "plan is finished by dropping its second vehicle (another order's goods) - the ride is missed all the "
            + "same: the case is OPEN again (MISSED_RIDE) for Sales")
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
        failedAndCameBack(first[0], "WRONG_ADDRESS");
        UUID caseId = receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"), redeliver("WITH_NEXT_BATCH",
                batches.get(1), "WRONG_ADDRESS", "0"))).andExpect(status().isOk());
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context.getBean(DeliveryBatchService.class)
                .changeWindow(confirmedOrders.sales(), orderId, batches.get(1), new DeliveryBatchService.WindowChange(
                        today, today.plusDays(2), WindowChangeReason.CUSTOMER_REQUEST, "With the returned goods", null,
                        consent)));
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
        UUID twoCartons = UUID.randomUUID();
        tx.executeWithoutResult(st -> jdbc.update("""
                INSERT INTO fulfillment.vehicle_type (id, code, name, kind, inner_length_mm, inner_width_mm,
                    inner_height_mm, max_payload_kg, available_count, status)
                VALUES (?, ?, 'Two cartons', 'TRUCK', ?, ?, ?, 5000, 5, 'ACTIVE')""", twoCartons,
                "TWO-" + twoCartons.toString().substring(0, 8).toUpperCase(), l + 20, 2 * w + 20, h + 20));
        tx.executeWithoutResult(st -> com.stockflow.support.Fleet.give(jdbc, twoCartons, HCM, 5));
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

    private static String vehicle(int seq, Map<String, Object> a, Map<String, Object> b, int w, int h, int l) {
        return "{\"seq\":" + seq + ",\"boxes\":[" + box(a, 0, w, h, l) + "," + box(b, w, w, h, l) + "]}";
    }

    private static String box(Map<String, Object> box, int x, int w, int h, int l) {
        return "{\"ref\":\"" + box.get("id") + "\",\"xMm\":" + x + ",\"yMm\":0,\"zMm\":0,\"wMm\":" + w
                + ",\"hMm\":" + h + ",\"dMm\":" + l + ",\"orientation\":\"LWH\"}";
    }

    @Test
    @DisplayName("Round 3: a CHARGED fee paid in part, then dropped by a corrected delivery - the item is cancelled, the "
            + "paid part recorded as owed back on the case and listed in Accounting's worklist "
            + "GET /orders/delivery-failures/refunds-owed")
    void aPaidFeeDroppedIsOwedBack() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedOwnTrip(order, "300000");
        UUID[] trip = handedOver(release(orderId));
        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        UUID item = (UUID) feeItems(orderId).get(0).get("id");
        confirmedOrders.pay(customer, item, new BigDecimal("100000"));

        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"OTHER\",\"note\":\"driver no-show\","
                        + "\"reason\":\"the driver never came\"}")).andExpect(status().isOk());

        assertThat(feeItems(orderId)).singleElement()
                .satisfies(fee -> assertThat(fee.get("status")).isEqualTo("CANCELLED"));
        assertThat((BigDecimal) caseRow(caseId).get("redelivery_fee_refund_owed")).isEqualByComparingTo("100000");
        JsonNode owed = data(as(accountant, "ACCOUNTANT",
                get(ORDERS + "/delivery-failures/refunds-owed")).andExpect(status().isOk()));
        assertThat(owed.findValuesAsText("caseId")).contains(caseId.toString());
        assertThat(owed.get(0).path("redeliveryFeeRefundOwed").decimalValue()).isEqualByComparingTo("100000");

        // Round 5 R5-2/R5-3 (owner, no netting): the carrier was right after all - charged again on a NEW item, due
        // today; the cancelled one stays cancelled with its 100,000, still owed back until Accounting record it.
        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERED\",\"reason\":\"found\"}")).andExpect(status().isOk());
        List<Map<String, Object>> fees = feeItems(orderId);
        assertThat(fees).hasSize(2);
        assertThat(fees.get(0)).containsEntry("id", item).containsEntry("status", "CANCELLED");
        assertThat((BigDecimal) fees.get(0).get("paid_amount")).isEqualByComparingTo("100000");
        assertThat(fees.get(1)).containsEntry("status", "DUE")
                .containsEntry("due_date", java.sql.Date.valueOf(LocalDate.now(ConfirmedOrders.VIETNAM).plusDays(3)));
        assertThat((BigDecimal) caseRow(caseId).get("redelivery_fee_refund_owed")).isEqualByComparingTo("100000");
        assertThat(data(as(accountant, "ACCOUNTANT", get(ORDERS + "/delivery-failures/refunds-owed"))
                .andExpect(status().isOk())).findValuesAsText("caseId")).contains(caseId.toString());
        // Round 5 m5-2: the figure falls only with a refund recorded in the same transaction.
        refusedBySql("UPDATE ordering.delivery_failure_case SET redelivery_fee_refund_owed = 0 WHERE id = ?", caseId);
    }

    @Test
    @DisplayName("Round 4 R4-2 / R4-4: a fee paid in full, then dropped - the item is cancelled all the same, the whole "
            + "of it owed back and listed; Accounting record the refund (the whole figure, never more) and the case "
            + "leaves the worklist")
    void aFullyPaidFeeDroppedIsRefundedAndRecorded() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedOwnTrip(order, "300000");
        UUID[] trip = handedOver(release(orderId));
        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        Map<String, Object> item = feeItems(orderId).get(0);
        BigDecimal gross = (BigDecimal) item.get("amount");
        confirmedOrders.pay(customer, (UUID) item.get("id"), gross);
        assertThat(feeItems(orderId).get(0)).containsEntry("status", "PAID");

        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"OTHER\",\"note\":\"driver no-show\","
                        + "\"reason\":\"the driver never came\"}")).andExpect(status().isOk());
        assertThat(feeItems(orderId).get(0)).containsEntry("status", "CANCELLED");
        assertThat((BigDecimal) caseRow(caseId).get("redelivery_fee_refund_owed")).isEqualByComparingTo(gross);

        String refunds = failures(orderId) + "/" + caseId + "/redelivery-fee-refunds";
        as(accountant, "ACCOUNTANT", body(post(refunds), "{\"amount\":1000,\"refundedOn\":\""
                + LocalDate.now(ConfirmedOrders.VIETNAM) + "\",\"reference\":\"FT-1\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("amount"));
        sales(body(post(refunds), "{\"amount\":" + gross.toPlainString() + ",\"refundedOn\":\""
                + LocalDate.now(ConfirmedOrders.VIETNAM) + "\",\"reference\":\"FT-1\"}"))
                .andExpect(status().isForbidden());
        JsonNode refunded = data(as(accountant, "ACCOUNTANT", body(post(refunds), "{\"amount\":"
                + gross.toPlainString() + ",\"refundedOn\":\"" + LocalDate.now(ConfirmedOrders.VIETNAM)
                + "\",\"reference\":\"FT-1\",\"note\":\"bank transfer\"}")).andExpect(status().isOk()));
        assertThat(refunded.path("redeliveryFeeRefundOwed").decimalValue()).isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delivery_failure_fee_refund WHERE case_id = ?",
                Long.class, caseId)).isEqualTo(1);
        assertThat(data(as(accountant, "ACCOUNTANT", get(ORDERS + "/delivery-failures/refunds-owed"))
                .andExpect(status().isOk())).findValuesAsText("caseId")).doesNotContain(caseId.toString());

        // Round 5 m5-3: recorded by mistake - Accounting void it, saying why; the case owes the money again.
        JsonNode recorded = data(as(accountant, "ACCOUNTANT", get(refunds)).andExpect(status().isOk()));
        assertThat(recorded).hasSize(1);
        String refundId = recorded.get(0).path("id").asText();
        as(accountant, "ACCOUNTANT", body(post(refunds + "/" + refundId + "/void"), "{\"reason\":\" \"}"))
                .andExpect(status().isBadRequest());
        sales(body(post(refunds + "/" + refundId + "/void"), "{\"reason\":\"wrong case\"}"))
                .andExpect(status().isForbidden());
        JsonNode voided = data(as(accountant, "ACCOUNTANT", body(post(refunds + "/" + refundId + "/void"),
                "{\"reason\":\"the transfer bounced\"}")).andExpect(status().isOk()));
        assertThat(voided.path("redeliveryFeeRefundOwed").decimalValue()).isEqualByComparingTo(gross);
        as(accountant, "ACCOUNTANT", body(post(refunds + "/" + refundId + "/void"), "{\"reason\":\"again\"}"))
                .andExpect(status().isConflict());
        assertThat(data(as(accountant, "ACCOUNTANT", get(refunds)).andExpect(status().isOk())).get(0)
                .path("voidReason").asText()).isEqualTo("the transfer bounced");
        assertThat(data(as(accountant, "ACCOUNTANT", get(ORDERS + "/delivery-failures/refunds-owed"))
                .andExpect(status().isOk())).findValuesAsText("caseId")).contains(caseId.toString());
        // Round 5 m5-4: never dated before the trip whose fee it gives back.
        as(accountant, "ACCOUNTANT", body(post(refunds), "{\"amount\":" + gross.toPlainString()
                + ",\"refundedOn\":\"" + LocalDate.now(ConfirmedOrders.VIETNAM).minusDays(30)
                + "\",\"reference\":\"FT-2\"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("refundedOn"));
        as(accountant, "ACCOUNTANT", body(post(refunds), "{\"amount\":" + gross.toPlainString()
                + ",\"refundedOn\":\"" + LocalDate.now(ConfirmedOrders.VIETNAM) + "\",\"reference\":\"FT-2\"}"))
                .andExpect(status().isOk());
        // Round 5 m5-2: the figure rises back only with a void recorded in the same transaction.
        refusedBySql("UPDATE ordering.delivery_failure_case SET redelivery_fee_refund_owed = ? WHERE id = ?", gross,
                caseId);
    }

    // ---- withdrawn, or not -----------------------------------------------------------------------------------------

    @Test
    @DisplayName("WF-05 review F3 with PR 2: a redelivery released with a fee, its task opened, nothing picked - Sales "
            + "terminate: the case CANCELLED, the task CANCELLED (RedeliveryWithdrawn), no fee item ever opened (A7)")
    void aReleasedRedeliveryIsWithdrawnWithTheCancellation() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedOwnTrip(order, "200000");
        release(orderId);
        UUID task = taskOf(orderId);
        assertThat(jdbc.queryForObject("SELECT redelivery_case_id FROM fulfillment.pick WHERE id = ?", UUID.class,
                task)).isEqualTo(caseId);

        JsonNode cancelled = data(sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"),
                "{\"note\":\"Customer cancelled after all\",\"basis\":\"AGREED\"}")).andExpect(status().isOk()));
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("redeliveryFeeNet").decimalValue()).as("the decision stays on record")
                .isEqualByComparingTo("200000");
        Await.until("fulfillment cancels the redelivery's task", ASYNC, () -> "CANCELLED".equals(jdbc.queryForObject(
                "SELECT status FROM fulfillment.pick WHERE id = ?", String.class, task)));
        assertThat(feeItems(orderId)).as("no trip, no fee").isEmpty();
        assertThat(caseRow(caseId).get("failed_trip_fee")).isNull();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.RETURNED);
    }

    @Test
    @DisplayName("Owner decision 1 (review money m2): the redelivery's picker took a carton - the generic closure of the "
            + "rest is refused (ORDER_DELIVERY_FAILURE_USE_DECISION); Sales terminate the case: CANCELLED, the task "
            + "cancelled with its goods to the put-back queue, nothing charged")
    void aRedeliveryPickedAlreadyIsWithdrawnWithTheTermination() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedOwnTrip(order, "200000");
        UUID firstTask = jdbc.queryForObject("SELECT id FROM fulfillment.pick WHERE order_id = ? "
                + "AND redelivery_case_id IS NULL", UUID.class, orderId);
        release(orderId);
        UUID task = taskOf(orderId);
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        Map<String, Object> line = jdbc.queryForList("SELECT id, location_code, lpn FROM fulfillment.pick_line "
                + "WHERE pick_id = ? ORDER BY id", task).get(0);
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("lpn") + "\"}"))
                .andExpect(status().isOk());
        assertThat(data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0).path("decisionOptions")
                .toString()).contains("TERMINATE");
        // Never around the case: the generic closure of the rest would leave it REDELIVERY for units no longer owed.
        sales(body(post(ORDERS + "/" + orderId + "/remainder-closure"), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_DELIVERY_FAILURE_USE_DECISION"));

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), "{\"note\":\"Cancel\",\"basis\":\"AGREED\"}"))
                .andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "CANCELLED");
        Await.until("fulfillment cancels the picked task, its goods to be put back", ASYNC,
                () -> "CANCELLED".equals(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?",
                        String.class, task)));
        assertThat(jdbc.queryForObject("SELECT needs_put_back FROM fulfillment.pick WHERE id = ?", Boolean.class, task))
                .isTrue();
        assertThat(feeItems(orderId)).as("no trip, no fee").isEmpty();
        // Round 2 N1: the first trip's task, whose goods left (handed over, came back on a receipt), is never cancelled
        // and none of its lines waits to be put back - that would book stock that is already in.
        Await.until("the remainder closure handled", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM fulfillment.pick WHERE order_id = ? AND status = 'CANCELLED'", Long.class,
                orderId) >= 1);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pick WHERE id = ?", String.class, firstTask))
                .isNotEqualTo("CANCELLED");
        JsonNode queue = data(packer(get(BASE + "/put-backs?warehouseId=" + HCM + "&size=200"))
                .andExpect(status().isOk()));
        assertThat(queue.findValuesAsText("taskId")).doesNotContain(firstTask.toString()).contains(task.toString());
    }

    @Test
    @DisplayName("WF-05 2026-12-03: the goods wait in the dispatch area they came back to and Sales decide a trip of "
            + "their own - released at that decision, every carton taken where it waits, the task PICKED and the "
            + "order PARTIALLY_FULFILLED at the carton check (straightToCheck); checked, loaded and handed over, the "
            + "case is REDELIVERED")
    void aRedeliveryFromTheDispatchAreaSkipsPicking() throws Exception {
        UUID customer = invoicedCustomer();
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID[] first = handedOver(order);
        String dispatchArea = jdbc.queryForObject("SELECT dispatch_location_code FROM fulfillment.pick WHERE id = ?",
                String.class, first[1]);
        failedAndCameBack(first[0], "CUSTOMER_ABSENT");
        UUID caseId = receivedBack(first[0]);
        assertThat(jdbc.queryForList("SELECT DISTINCT location_code FROM inventory.stock_package WHERE lpn IN ("
                + "SELECT lpn FROM fulfillment.package WHERE shipment_id = ?)", String.class, first[0]))
                .as("not put away: the cartons wait where they came back to").containsExactly(dispatchArea);

        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"),
                redeliver("OWN_TRIP", null, "CUSTOMER_ABSENT", "0"))).andExpect(status().isOk());

        Await.until("the redelivery's task, its cartons taken where they wait", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM fulfillment.pick WHERE redelivery_case_id = ? AND status = 'PICKED'",
                Long.class, caseId) == 1);
        UUID task = jdbc.queryForObject("SELECT id FROM fulfillment.pick WHERE redelivery_case_id = ?", UUID.class,
                caseId);
        assertThat(jdbc.queryForList("SELECT DISTINCT status || '@' || location_code FROM fulfillment.pick_line "
                + "WHERE pick_id = ?", String.class, task)).containsExactly("PICKED@" + dispatchArea);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .as("its check session waits at the carton check").isEqualTo("PENDING");
        assertThat(caseRow(caseId).get("released_at")).as("released at Sales' decision").isNotNull();
        assertThat(jdbc.queryForObject("SELECT straight_to_check FROM ordering.delivery_failure_case WHERE id = ?",
                Boolean.class, caseId)).isTrue();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        JsonNode decided = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(decided.path("straightToCheck").asBoolean()).isTrue();

        // Sales decided and released it, but Sales is not a warehouse role a task can be given to: no assignee.
        assertThat(jdbc.queryForObject("SELECT assigned_user_id FROM fulfillment.pick WHERE id = ?", UUID.class, task))
                .as("opened with no assignee, not on the Sales user who decided").isNull();
        JsonNode shown = data(packer(get(BASE + "/tasks/" + task)).andExpect(status().isOk()));
        assertThat(shown.hasNonNull("assignedUserId")).as("shown with no assignee").isFalse();
        assertThat(shown.hasNonNull("assignedUserName")).isFalse();
        JsonNode queued = data(packer(get(BASE + "/packing-queue?warehouseId=" + HCM + "&size=200"))
                .andExpect(status().isOk()));
        assertThat(queued.findValuesAsText("taskId")).as("a warehouse user finds it at the carton check")
                .contains(task.toString());

        // The first warehouse worker to start the check holds it, with no "someone else has it" step.
        packer(post(BASE + "/tasks/" + task + "/packing-start")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT started_by FROM fulfillment.pack WHERE pick_id = ?", UUID.class, task))
                .as("whoever starts the check holds it").isEqualTo(picker);
        // And the warehouse manager can still hand it to another warehouse worker.
        oc(body(put(BASE + "/tasks/" + task + "/packing-assignment"),
                "{\"assignedUserId\":\"" + dispatcher + "\"}")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT started_by FROM fulfillment.pack WHERE pick_id = ?", UUID.class, task))
                .isEqualTo(dispatcher);

        UUID shipment = CartonStationSupport.ship(this::dispatch, jdbc, json, task, null);
        String loadId = loadOf(confirmed(List.of(shipment)), 1);
        assign(loadId);
        handOver(loadId).andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERED");
        assertThat(data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0).path("straightToCheck")
                .asBoolean()).as("handed over: no longer at the carton check").isFalse();
    }

    @Test
    @DisplayName("Owner decision 1: a decision to deliver again is withdrawn before its release - OPEN again, cleared, "
            + "the order back on its DELIVERY_FAILED hold; the rest is not closed around it; decided again; once "
            + "released it is no longer withdrawn")
    void aDecisionIsWithdrawnBeforeItsRelease() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedOwnTrip(order, "200000");
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        String withdrawal = failures(orderId) + "/" + caseId + "/redelivery-withdrawal";
        assertThat(data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0).path("decisionOptions")
                .toString()).as("round 2 N7").contains("WITHDRAW").contains("TERMINATE");
        sales(body(post(withdrawal), "{\"note\":\" \"}")).andExpect(status().isBadRequest());

        JsonNode open = data(sales(body(post(withdrawal), "{\"note\":\"Customer asks to wait\"}"))
                .andExpect(status().isOk()));
        assertThat(open.path("status").asText()).isEqualTo("OPEN");
        assertThat(absent(open.path("redeliveryMode"))).isTrue();
        assertThat(absent(open.path("decidedCause"))).isTrue();
        assertThat(open.path("orderStatus").asText()).isEqualTo("ON_HOLD");
        assertThat(caseRow(caseId).get("redelivery_fee_net")).isNull();
        sales(body(post(ORDERS + "/" + orderId + "/remainder-closure"), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_DELIVERY_FAILURE_USE_DECISION"));

        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"),
                redeliver("OWN_TRIP", null, "OTHER", "0"))).andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "REDELIVERY").containsEntry("decided_cause", "OTHER");
        release(orderId);
        sales(body(post(withdrawal), "{\"note\":\"Too late\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_INVALID_TRANSITION"));
        assertThat(feeItems(orderId)).isEmpty();
    }

    @Test
    @DisplayName("A6 (owner-confirmed): a contract sent before the failed-delivery clause takes a redelivery fee of 0 - "
            + "above 0 is 409 DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT; WITH_NEXT_BATCH on a single batch is "
            + "DELIVERY_FAILURE_NO_NEXT_BATCH; 0 is accepted")
    void aFeeNeedsTheClause() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        // A contract sent before PR 1: its days are written once, so the trigger is off for this one update.
        String trigger = "tg_sales_contract_failed_delivery_reply_days";
        tx.executeWithoutResult(s -> jdbc.execute("ALTER TABLE ordering.sales_contract DISABLE TRIGGER " + trigger));
        try {
            tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.sales_contract SET failed_delivery_reply_days "
                    + "= NULL WHERE order_id = ?", orderId));
        } finally {
            tx.executeWithoutResult(s -> jdbc.execute("ALTER TABLE ordering.sales_contract ENABLE TRIGGER " + trigger));
        }
        UUID caseId = returnedAndOpen(order, "REFUSED");
        JsonNode open = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(open.path("contractHasFailedDeliveryClause").asBoolean()).isFalse();
        assertThat(open.path("decisionOptions").toString()).doesNotContain("WITH_NEXT_BATCH");
        String redelivery = failures(orderId) + "/" + caseId + "/redelivery";

        sales(body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "100000")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT"));
        sales(body(post(redelivery), redeliver("WITH_NEXT_BATCH", UUID.randomUUID(), "REFUSED", "0")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_NO_NEXT_BATCH"));
        JsonNode decided = data(sales(body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "0")))
                .andExpect(status().isOk()));
        assertThat(decided.path("redeliveryFeeNet").decimalValue()).isEqualByComparingTo("0");
        assertThat(decided.path("redeliveryFeeTax").decimalValue()).isEqualByComparingTo("0");
        // ck_delivery_failure_case_fee: a fee row with a cause that is not the customer's never stands.
        refusedBySql("UPDATE ordering.delivery_failure_case SET decided_cause = 'DAMAGED' WHERE id = ?", caseId);
    }

    // ---- decided once, under the order's lock -----------------------------------------------------------------------

    @Test
    @DisplayName("G9: two redeliveries at once - one wins, the other is 409; a redelivery and a termination at once end "
            + "the same way whichever comes first: the case CANCELLED, the rest closed once, no fee item")
    void aDecisionIsMadeOnce() throws Exception {
        OrderSummary twice = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID twiceCase = returnedAndOpen(twice, "REFUSED");
        String redelivery = failures(twice.orderId()) + "/" + twiceCase + "/redelivery";
        List<Integer> statuses = atOnce(
                body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "100000")),
                body(post(redelivery), redeliver("OWN_TRIP", null, "REFUSED", "200000")));
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(caseRow(twiceCase)).containsEntry("status", "REDELIVERY");

        OrderSummary raced = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID racedCase = returnedAndOpen(raced, "REFUSED");
        String path = failures(raced.orderId()) + "/" + racedCase;
        List<Integer> both = atOnce(
                body(post(path + "/redelivery"), redeliver("OWN_TRIP", null, "REFUSED", "100000")),
                body(post(path + "/cancellation"), "{\"note\":\"Customer cancels\",\"cause\":\"REFUSED\",\"basis\":\"AGREED\"}"));
        assertThat(both.get(1)).as("the termination always goes through: from OPEN, or withdrawing").isEqualTo(200);
        assertThat(caseRow(racedCase)).containsEntry("status", "CANCELLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.order_settlement WHERE order_id = ? "
                + "AND kind = 'REMAINDER_CLOSED'", Long.class, raced.orderId())).isEqualTo(1L);
        assertThat(feeItems(raced.orderId())).isEmpty();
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

    // ---- R5: rows decided before PR 2 -----------------------------------------------------------------------------

    @Test
    @DisplayName("R5: a case decided by the old flow - REDELIVERY with its failed-trip fee charged at the decision on a "
            + "FAILED_TRIP_FEE item, no mode - passes every constraint, reads without a redelivery, is never handed "
            + "to invoicing, and terminated keeps its fee as it was")
    void oldFailedTripFeeRowsStayAsTheyAre() throws Exception {
        OrderSummary order = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID orderId = order.orderId();
        UUID caseId = returnedAndOpen(order, "REFUSED");
        UUID item = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO payment.installment (id, contract_id, order_id, customer_id, contract_number,
                        order_number, seq, name, milestone, amount, currency, due_days, reached_at, due_date, status)
                    SELECT ?, contract_id, order_id, customer_id, contract_number, order_number, 21, 'Old trip',
                           'FAILED_TRIP_FEE', 850000, currency, 0, NOW(), CURRENT_DATE, 'DUE'
                      FROM payment.installment WHERE order_id = ? AND milestone = 'ON_SIGNING'""", item, orderId);
            jdbc.update("""
                    UPDATE ordering.delivery_failure_case SET status = 'REDELIVERY', decided_by = ?, decided_at = NOW(),
                           decision_note = 'old flow', failed_trip_fee = 850000, fee_installment_id = ?,
                           carrier_claim = FALSE WHERE id = ?""", sales, item, caseId);
        });
        JsonNode old = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(old.path("status").asText()).isEqualTo("REDELIVERY");
        assertThat(absent(old.path("redeliveryMode"))).isTrue();
        assertThat(old.path("failedTripFee").decimalValue()).isEqualByComparingTo("850000");
        assertThat(context.getBean(DeliveredShipments.class)
                .orderFees(orderId, java.time.Instant.now()).map(f -> f.redeliveryFees()).orElse(List.of()))
                .as("never invoiced").isEmpty();
        refusedBySql("UPDATE ordering.delivery_failure_case SET redelivery_mode = 'OWN_TRIP' WHERE id = ?", caseId);

        sales(body(post(failures(orderId) + "/" + caseId + "/cancellation"), "{\"note\":\"Customer cancels\",\"basis\":\"AGREED\"}"))
                .andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("status", "CANCELLED").containsEntry("fee_installment_id", item);
        assertThat((BigDecimal) caseRow(caseId).get("failed_trip_fee")).isEqualByComparingTo("850000");
        assertThat(feeItems(orderId)).singleElement().satisfies(fee -> assertThat(fee.get("status")).isEqualTo("DUE"));
    }

    // ---- a redelivery that comes back again ------------------------------------------------------------------------

    @Test
    @DisplayName("Review round 2 N4, round 3 R3-3: the redelivery delivered charges its fee; corrected to a failure "
            + "that is not the customer's, the item is cancelled and the fee DROPPED, never invoiced; corrected back to "
            + "DELIVERED, it is CHARGED again on a new item")
    void aDeliveryCorrectedToAFailureDropsTheChargedFee() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID caseId = decidedOwnTrip(order, "300000");
        UUID[] trip = handedOver(release(orderId));
        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(feeItems(orderId)).singleElement().satisfies(fee -> assertThat(fee.get("status")).isEqualTo("DUE"));

        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"OTHER\",\"note\":\"driver no-show\","
                        + "\"reason\":\"the driver never came\"}"))
                .andExpect(status().isOk());
        assertThat(feeItems(orderId)).singleElement()
                .satisfies(fee -> assertThat(fee.get("status")).isEqualTo("CANCELLED"));
        Map<String, Object> row = caseRow(caseId);
        assertThat(row).containsEntry("redelivery_fee_state", "DROPPED");
        assertThat(row.get("redelivery_fee_cancelled_at")).isNotNull();
        assertThat(row.get("failed_trip_fee")).as("no item in force").isNull();
        assertThat((BigDecimal) row.get("redelivery_fee_refund_owed")).as("nothing was paid").isEqualByComparingTo("0");
        assertThat(context.getBean(DeliveredShipments.class)
                .orderFees(orderId, java.time.Instant.now()).map(f -> f.redeliveryFees()).orElse(List.of()))
                .as("a dropped fee is never invoiced").isEmpty();

        // Round 3 R3-3: the carrier was right after all - corrected back to DELIVERED, the fee is charged again.
        oc(body(post(BASE + "/shipments/" + trip[0] + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERED\",\"reason\":\"the customer found the goods\"}")).andExpect(status().isOk());
        assertThat(caseRow(caseId)).containsEntry("redelivery_fee_state", "CHARGED");
        // Round 5 R5-2/R5-3: a new item, due from this outcome - never the cancelled one with its old due date.
        List<Map<String, Object>> fees = feeItems(orderId);
        assertThat(fees).extracting(fee -> fee.get("status")).containsExactly("CANCELLED", "DUE");
        assertThat(fees.get(1)).containsEntry("due_date", java.sql.Date.valueOf(LocalDate.now(ConfirmedOrders.VIETNAM).plusDays(3)));
        assertThat(caseRow(caseId).get("fee_installment_id")).isEqualTo(fees.get(1).get("id"));
    }

    @Test
    @DisplayName("Owner decision 6b (review money M4): the redelivery trip comes back DAMAGED by the carrier - its fee is "
            + "dropped, never charged nor invoiced")
    void aRedeliveryTheCarrierDamagedChargesNothing() throws Exception {
        UUID customer = invoicedCustomer();
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID firstCase = decidedOwnTrip(order, "400000");
        UUID[] trip = handedOver(release(orderId));

        failedAndCameBack(trip[0], "DAMAGED");
        confirmReceipt(trip[0]);
        Await.until("the trip's receipt drops its fee", ASYNC,
                () -> caseRow(firstCase).get("redelivery_fee_cancelled_at") != null);
        Map<String, Object> dropped = caseRow(firstCase);
        assertThat(dropped.get("redelivery_fee_cancelled_at")).isNotNull();
        assertThat(dropped.get("failed_trip_fee")).isNull();
        assertThat(feeItems(orderId)).isEmpty();
        assertThat(data(sales(get(failures(orderId))).andExpect(status().isOk())).findValuesAsText("caseId"))
                .contains(firstCase.toString());
        refusedBySql("UPDATE ordering.delivery_failure_case SET redelivery_fee_cancelled_at = NULL WHERE id = ?",
                firstCase);
    }

    @Test
    @DisplayName("Owner 2026-12-01: the redelivery for a fee comes back again (refused) - its fee item stays owed, a "
            + "new case opens on the redelivery shipment and is decided; terminated, the order's units are closed "
            + "once and the fee-rest invoice carries the first trip's fee, exactly once, by its case")
    void aRedeliveryThatComesBackAgainIsInvoicedOnTheRest() throws Exception {
        UUID customer = invoicedCustomer();
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID firstCase = decidedOwnTrip(order, "400000");
        UUID[] trip = handedOver(release(orderId));
        assertThat(caseRow(firstCase)).containsEntry("status", "REDELIVERED");
        assertThat(feeItems(orderId)).as("charged at the trip's outcome, not its handover").isEmpty();

        failedAndCameBack(trip[0], "REFUSED");
        UUID secondCase = receivedBack(trip[0]);
        assertThat(secondCase).isNotEqualTo(firstCase);
        assertThat(caseRow(firstCase)).containsEntry("status", "REDELIVERED");
        assertThat(feeItems(orderId)).as("round 2 N3: never on the carrier's word at the receipt").isEmpty();
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.ON_HOLD);

        sales(body(post(failures(orderId) + "/" + secondCase + "/cancellation"),
                "{\"note\":\"Customer cancels\",\"cause\":\"REFUSED\",\"basis\":\"AGREED\"}")).andExpect(status().isOk());
        assertThat(feeItems(orderId)).as("Sales recorded the customer's cause on the trip's case: owed")
                .singleElement().satisfies(fee -> assertThat(fee.get("status")).isEqualTo("DUE"));
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).as("closed once").isEqualTo(4);
        UUID rest = awaitDraft(orderId, "the rest invoice", "type = 'ORIGINAL' AND shipment_id IS NULL");
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT amount, delivery_failure_case_id FROM "
                + "invoicing.einvoice_line WHERE einvoice_id = ? AND fee_kind = 'REDELIVERY_FEE'", rest);
        assertThat(lines).singleElement().satisfies(line -> {
            assertThat((BigDecimal) line.get("amount")).isEqualByComparingTo("400000");
            assertThat(line.get("delivery_failure_case_id")).isEqualTo(firstCase);
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice_line l JOIN invoicing.einvoice i "
                + "ON i.id = l.einvoice_id WHERE i.order_id = ? AND l.fee_kind = 'REDELIVERY_FEE' "
                + "AND i.status <> 'VOIDED_DRAFT'", Long.class, orderId)).as("once").isEqualTo(1L);
    }

    // ---- on PR 1's report-time case and suspended holds -------------------------------------------------------------

    @Test
    @DisplayName("PR 1's case opens at the carrier's report: while the goods are on their way only a termination is "
            + "offered, a redelivery is 409 DELIVERY_FAILURE_GOODS_NOT_RECEIVED; received, a hold "
            + "Sales raised meanwhile is suspended, and the redelivery holds the order for it again instead of letting "
            + "it go - released only once that hold is resolved")
    void aRedeliveryWaitsForTheReceiptAndRestoresTheHoldsItSuspended() throws Exception {
        OrderSummary order = ftlOrder(2, tx.execute(s -> ReferenceRows.customer(entityManager)));
        UUID orderId = order.orderId();
        UUID[] first = handedOver(order);
        failedAndCameBack(first[0], "CUSTOMER_ABSENT");
        UUID caseId = jdbc.queryForObject("SELECT id FROM ordering.delivery_failure_case WHERE shipment_id = ?",
                UUID.class, first[0]);
        JsonNode onTheWay = data(sales(get(failures(orderId))).andExpect(status().isOk())).get(0);
        assertThat(onTheWay.path("awaitingReceipt").asBoolean()).isTrue();
        assertThat(onTheWay.path("decisionOptions").toString()).isEqualTo("[\"TERMINATE\"]");
        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"),
                redeliver("OWN_TRIP", null, "CUSTOMER_ABSENT", "0"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DELIVERY_FAILURE_GOODS_NOT_RECEIVED"));

        assertThat(receivedBack(first[0])).isEqualTo(caseId);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        sales(body(post(ORDERS + "/" + orderId + "/hold"), "{\"reasonCode\":\"OTHER\","
                + "\"note\":\"Waiting for the accountant\"}")).andExpect(status().isOk());
        assertThat(openHolds(orderId)).containsExactlyInAnyOrder("DELIVERY_FAILED", "OTHER");

        sales(body(post(failures(orderId) + "/" + caseId + "/redelivery"),
                redeliver("OWN_TRIP", null, "CUSTOMER_ABSENT", "0"))).andExpect(status().isOk());
        OrderSummary held = orders.findById(orderId).orElseThrow();
        assertThat(held.status()).as("the suspended hold holds it again").isEqualTo(OrderStatus.ON_HOLD);
        assertThat(held.lifecycle().holdReason()).isEqualTo(HoldReason.OTHER);
        assertThat(openHolds(orderId)).containsExactly("OTHER");
        assertThat(catchThrowable(() -> release(orderId))).as("not past the hold")
                .isInstanceOf(BusinessException.class);

        sales(body(post(ORDERS + "/" + orderId + "/hold/resolution"), "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk());
        assertThat(release(orderId).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(caseRow(caseId).get("released_at")).isNotNull();
    }

    @Test
    @DisplayName("Owner 2026-12-01: a redelivery charged 400,000 comes back again; the second, free, is delivered - "
            + "its invoice carries the first trip's fee (the next goods invoice after it), once, and none of its own; "
            + "the returned shipments' waits are ended by the handovers, the order's units shipped once")
    void aRedeliveryThatComesBackAgainRidesOnTheNextInvoice() throws Exception {
        UUID customer = invoicedCustomer();
        OrderSummary order = ftlOrder(2, customer);
        UUID orderId = order.orderId();
        UUID firstCase = decidedOwnTrip(order, "400000");
        UUID[] trip = handedOver(release(orderId));
        assertThat(jdbc.queryForObject("SELECT owed_again_ended_at IS NOT NULL FROM ordering.order_shipment s "
                + "JOIN ordering.delivery_failure_case c ON c.shipment_id = s.id WHERE c.id = ?", Boolean.class,
                firstCase)).as("the handover ended the wait").isTrue();

        failedAndCameBack(trip[0], "REFUSED");
        UUID secondCase = receivedBack(trip[0]);
        releasedFromQuarantine(trip[0]);
        Await.until("the goods held for the second case", ASYNC, () -> heldForCase(secondCase) == 4);
        sales(body(post(failures(orderId) + "/" + secondCase + "/redelivery"),
                redeliver("OWN_TRIP", null, "REFUSED", "0"))).andExpect(status().isOk());
        UUID[] again = handedOver(release(orderId));
        oc(body(post(BASE + "/shipments/" + again[0] + "/delivery-outcome"), "{\"outcome\":\"DELIVERED\"}"))
                .andExpect(status().isOk());

        UUID invoice = awaitDraft(orderId, "the second redelivery's invoice", "shipment_id = ?", again[0]);
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT amount, delivery_failure_case_id, item_name "
                + "FROM invoicing.einvoice_line WHERE einvoice_id = ? AND fee_kind = 'REDELIVERY_FEE'", invoice);
        assertThat(lines).singleElement().satisfies(line -> {
            assertThat((BigDecimal) line.get("amount")).isEqualByComparingTo("400000");
            assertThat(line.get("delivery_failure_case_id")).isEqualTo(firstCase);
        });
        assertThat(feeItems(orderId)).as("the first trip's fee item, nothing for the free one").hasSize(1);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(jdbc.queryForObject("SELECT SUM(cancelled_quantity) FROM ordering.order_line WHERE order_id = ?",
                Integer.class, orderId)).isZero();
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

    /** A one-batch order handed over, back for {@code reason}, received, put away and held for its case again. */
    private UUID returnedAndOpen(OrderSummary order, String reason) throws Exception {
        UUID[] first = handedOver(order);
        failedAndCameBack(first[0], reason);
        UUID caseId = receivedBack(first[0]);
        releasedFromQuarantine(first[0]);
        Await.until("the goods that came back held for their order again", ASYNC, () -> heldForCase(caseId) == 4);
        return caseId;
    }

    private UUID decidedOwnTrip(OrderSummary order, String fee) throws Exception {
        UUID caseId = returnedAndOpen(order, "REFUSED");
        sales(body(post(failures(order.orderId()) + "/" + caseId + "/redelivery"),
                redeliver("OWN_TRIP", null, "REFUSED", fee))).andExpect(status().isOk());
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

    private static String redeliver(String mode, UUID travelsWith, String cause, String fee) {
        return "{\"mode\":\"" + mode + "\"" + (travelsWith == null ? "" : ",\"travelsWithBatchId\":\"" + travelsWith
                + "\"") + ",\"cause\":\"" + cause + "\"" + (fee == null ? "" : ",\"redeliveryFee\":" + fee)
                + ",\"note\":\"Customer agreed to a new delivery\"}";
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

    private JsonNode load(String loadId) throws Exception {
        return data(dispatch(get(LOADS + "/" + loadId)).andExpect(status().isOk()));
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

    private void failedAndCameBack(UUID shipment, String reason) throws Exception {
        // P5: LOST / DAMAGED are no longer what a delivery is recorded failed with (09 §4.3 step 5); the shipments of
        // before that carry them are made the way the warehouse manager still can - OTHER, then the reason corrected.
        boolean ofBefore = reason.equals("LOST") || reason.equals("DAMAGED");
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"DELIVERY_FAILED\","
                + "\"failureReason\":\"" + (ofBefore ? "OTHER" : reason) + "\""
                + (ofBefore || reason.equals("OTHER") ? ",\"note\":\"The carrier phoned: taken back to the warehouse\""
                : "") + "}")).andExpect(status().isOk());
        if (ofBefore) {
            oc(body(post(BASE + "/shipments/" + shipment + "/failure-reason-correction"), "{\"failureReason\":\""
                    + reason + "\",\"reason\":\"the carrier's report came\"}")).andExpect(status().isOk());
        }
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), "{\"outcome\":\"RETURNED\"}"))
                .andExpect(status().isOk());
    }

    private UUID receivedBack(UUID shipment) {
        confirmReceipt(shipment);
        // PR 1 opens the case at the carrier's report; the receipt attaches itself to it (receipt_id).
        Await.until("the return receipt on the delivery failure case", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM ordering.delivery_failure_case WHERE shipment_id = ? AND status = 'OPEN' "
                        + "AND receipt_id IS NOT NULL", Long.class, shipment) == 1);
        return jdbc.queryForObject("SELECT id FROM ordering.delivery_failure_case WHERE shipment_id = ?", UUID.class,
                shipment);
    }

    /** The warehouse confirms the return receipt of every carton of {@code shipment} (back to its dispatch area). */
    private void confirmReceipt(UUID shipment) {
        var receipts = context.getBean(ReturnReceiptService.class);
        var clerk = new CurrentUser(picker, "clerk",
                java.util.Set.of(Role.WAREHOUSE_STAFF), java.util.Set.of(),
                DataScope.WAREHOUSE, java.util.Set.of("HCM"), java.util.Set.of(HCM));
        WithCurrentUser.call(clerk, DataScope.WAREHOUSE, () -> {
            var draft = receipts.create(new ReturnReceiptService.Create(
                    shipment, null, "HCM-QC01", "back from the carrier"), picker);
            for (String lpn : lpnsOf(shipment)) {
                receipts.scan(draft.id(), lpn, null, picker);
            }
            return receipts.confirm(draft.id(), picker);
        });
    }

    /**
     * The cartons that came back end on a bin, along the one route left for them since nothing of a carrier's return is
     * put away from the dispatch area (team decision 2026-12-03): into quarantine - a carton still at the dispatch area
     * quarantined by the warehouse manager, one that came back LOST / DAMAGED is there already - then released from
     * quarantine and put away (20 §4.8, 05 BR-14). The case then holds them from the bins, as before.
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
        return jdbc.queryForMap("SELECT status, failure_reason, failed_trip_fee, fee_installment_id, carrier_claim, "
                + "released_at, redelivery_shipment_id, delivery_batch_id, closed_at, decided_cause, "
                + "redelivery_fee_net, redelivery_fee_cancelled_at, redelivery_fee_state, redelivery_fee_refund_owed, "
                + "redelivery_withdrawn_reason "
                + "FROM ordering.delivery_failure_case "
                + "WHERE id = ?", caseId);
    }

    private String failures(UUID orderId) {
        return ORDERS + "/" + orderId + "/delivery-failures";
    }
}
