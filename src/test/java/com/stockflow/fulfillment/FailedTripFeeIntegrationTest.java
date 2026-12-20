package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.inventory.internal.service.CartonQuarantineService;
import com.stockflow.inventory.internal.service.PutawayService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesContracts;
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

import java.math.BigDecimal;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The fee of a failed delivery and the money of the decisions on it end to end (P8; kltn-docs 15 §4.6 step 19a, §4.10,
 * BR-34, BR-35; 21 BR-16; GT-30; TT-6; contract P8-api-contract A, C, F, H), through the driver app, the return receipt
 * and Sales' decisions: a redelivery's fee is due at the decision - a fee item of its own, due in three days, at the
 * STANDARD VAT of the decision day - and a decision made again after the trip failed again is a new item, the first
 * one unchanged; the shipment delivered at last carries both fees on its invoice, each once, by its decision. A decision
 * Sales withdraw before its release cancels its fee (GT-44): never invoiced, what was paid payable to the customer. Goods
 * kept for the customer make the batch's installment after delivery due from the decision day; a termination's money
 * is payable to the customer as the termination's, and the order stays RETURNED (P9) once it is refunded.
 *
 * <p>Fixtures are {@link FailureCaseIntegrationTest}'s, kept here so the classes can change apart. Its own context, hence
 * its own database.</p>
 */
@DisplayName("Failed-trip fees due at the decision, invoiced by decision; hold and termination money (P8; 15 BR-35)")
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=failed-trip-fees",
        "stockflow.upload-inspection.enabled=false"})
class FailedTripFeeIntegrationTest {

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
    @DisplayName("BR-35, GT-30: a redelivery's fee is a fee item due at the decision (+3 days, fee + VAT); the trip "
            + "fails again and the new decision's fee is a new item, the first unchanged; the shipment delivered at last "
            + "carries both on its invoice, once each, by decision (21 BR-16)")
    void feesDueAtTheDecisionInvoicedByDecision() throws Exception {
        Out out = arrived(1, ConfirmedOrders.paidOnSigning());
        UUID orderId = orderOf(out.shipment());
        failByDriver(out);
        UUID caseId = UUID.fromString(onlyCase(orderId).path("caseId").asText());
        receivedBack(out.shipment());
        releasedFromQuarantine(out.shipment());
        Await.until("the goods held for their case", ASYNC, () -> heldForCase(caseId) == cup.unitsPerCarton());
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);

        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_SEPARATE", ",\"redeliveryFee\":300000"))
                .andExpect(status().isOk());
        Map<String, Object> first = feeOf(caseId, 1);
        assertThat(first).containsEntry("status", "DUE").containsEntry("milestone", "FAILED_TRIP_FEE");
        assertThat(first.get("due_date").toString()).as("BR-29: the decision day + 3").isEqualTo(
                today.plusDays(3).toString());
        assertThat((BigDecimal) first.get("amount")).as("the fee with its VAT")
                .isEqualByComparingTo(((BigDecimal) first.get("fee_net")).add((BigDecimal) first.get("fee_tax")));
        assertThat((BigDecimal) first.get("fee_net")).isEqualByComparingTo("300000");

        release(orderId);
        Out again = arrivedOnTrip(packed(orderId));
        failByDriver(again);
        receivedBack(again.shipment());
        releasedFromQuarantine(again.shipment());
        Await.until("the goods held for their case again", ASYNC,
                () -> heldForCase(caseId) == cup.unitsPerCarton());
        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_SEPARATE", ",\"redeliveryFee\":200000"))
                .andExpect(status().isOk());
        Map<String, Object> second = feeOf(caseId, 2);
        assertThat(second.get("id")).as("GT-30: a new item").isNotEqualTo(first.get("id"));
        assertThat((BigDecimal) second.get("fee_net")).isEqualByComparingTo("200000");
        assertThat(feeOf(caseId, 1)).as("the first unchanged").containsEntry("status", "DUE")
                .containsEntry("amount", first.get("amount"));

        release(orderId);
        Out last = arrivedOnTrip(packed(orderId));
        record(last, "{\"result\":\"DELIVERED\",\"version\":$version,\"podUploadIds\":[" + file() + "]}")
                .andExpect(status().isOk());
        Await.until("the delivery's draft invoice", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class, last.shipment()) == 1);
        List<Map<String, Object>> fees = jdbc.queryForList("""
                SELECT l.amount, l.delivery_failure_case_id, l.delivery_failure_decision_id
                  FROM invoicing.einvoice_line l JOIN invoicing.einvoice e ON e.id = l.einvoice_id
                 WHERE e.shipment_id = ? AND l.fee_kind = 'REDELIVERY_FEE' ORDER BY l.amount""", last.shipment());
        assertThat(fees).as("the trip that failed again leaves its fee to this, the next goods invoice").hasSize(2);
        assertThat(fees).extracting(f -> f.get("delivery_failure_decision_id"))
                .containsExactlyInAnyOrder(second.get("decision_id"), first.get("decision_id"));
        assertThat(fees).allSatisfy(f -> assertThat(f).containsEntry("delivery_failure_case_id", caseId));
    }

    @Test
    @DisplayName("GT-44: a redelivery decision withdrawn before its release cancels its fee - unpaid, the item is "
            + "CANCELLED and nothing is owed; paid in part, CANCELLED and what was paid is payable to the customer "
            + "(FEE_CANCELLED, refund or credit); neither fee ever reaches an invoice")
    void withdrawnDecisionsCancelTheirFees() throws Exception {
        Out out = arrived(1, ConfirmedOrders.paidOnSigning());
        UUID orderId = orderOf(out.shipment());
        failByDriver(out);
        UUID caseId = UUID.fromString(onlyCase(orderId).path("caseId").asText());
        receivedBack(out.shipment());
        releasedFromQuarantine(out.shipment());
        Await.until("the goods held for their case", ASYNC, () -> heldForCase(caseId) == cup.unitsPerCarton());

        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_SEPARATE", ",\"redeliveryFee\":300000"))
                .andExpect(status().isOk());
        Map<String, Object> first = feeOf(caseId, 1);
        assertThat(first).containsEntry("status", "DUE");
        // The customer reads the fee the Accountant entered - on the chat card and on their order - with its VAT.
        assertThat(cardFee(caseId)).isEqualByComparingTo((BigDecimal) first.get("amount"));
        assertThat(customerFee(orderId).redeliveryFeeNet()).isEqualByComparingTo("300000");
        withdraw(failures(orderId) + "/" + caseId + "/decisions/" + first.get("decision_id") + "/withdrawal", orderId,
                "Khách hẹn lại ngày nhận").andExpect(status().isOk());
        assertThat(feeOf(caseId, 1)).as("unpaid: no longer owed").containsEntry("status", "CANCELLED");
        assertThat(cardFee(caseId)).as("cancelled: the card shows no fee").isNull();
        assertThat(customerFee(orderId).redeliveryFeeNet()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.customer_payable WHERE order_id = ? "
                + "AND source_kind = 'FEE_CANCELLED'", Long.class, orderId)).as("nothing was paid").isZero();

        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_SEPARATE", ",\"redeliveryFee\":200000"))
                .andExpect(status().isOk());
        Map<String, Object> second = feeOf(caseId, 2);
        confirmedOrders.pay(DemoData.CUSTOMER_ID, (UUID) second.get("id"), new BigDecimal("100000"));
        withdraw(failures(orderId) + "/" + caseId + "/decisions/" + second.get("decision_id") + "/withdrawal", orderId,
                "Khách đổi ý").andExpect(status().isOk());
        assertThat(feeOf(caseId, 2)).as("paid in part, cancelled all the same").containsEntry("status", "CANCELLED");
        JsonNode owed = data(sales(get(ORDERS + "/" + orderId + "/payables")).andExpect(status().isOk()));
        JsonNode payable = null;
        for (JsonNode p : owed.path("payables")) {
            if ("FEE_CANCELLED".equals(p.path("sourceKind").asText())) {
                payable = p;
            }
        }
        assertThat(payable).as("what was paid on the cancelled fee is payable to the customer").isNotNull();
        assertThat(payable.path("amount").decimalValue()).isEqualByComparingTo("100000");
        assertThat(payable.path("sourceLabel").asText()).isEqualTo("FEE_CANCELLED");
        assertThat(payable.path("sourceId").asText()).isEqualTo(second.get("id").toString());
        assertThat(payable.path("failureCaseId").asText()).isEqualTo(caseId.toString());
        assertThat(payable.path("canChooseCredit").asBoolean()).isTrue();
        assertThat(owed.path("remaining").decimalValue()).isEqualByComparingTo("100000");

        // Delivered again at last, with no fee: neither withdrawn decision's fee is on its invoice, nor ever after.
        decide(orderId, caseId, decision("CUSTOMER", "REDELIVER_SEPARATE", "")).andExpect(status().isOk());
        release(orderId);
        Out last = arrivedOnTrip(packed(orderId));
        record(last, "{\"result\":\"DELIVERED\",\"version\":$version,\"podUploadIds\":[" + file() + "]}")
                .andExpect(status().isOk());
        Await.until("the delivery's draft invoice", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class, last.shipment()) == 1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM invoicing.einvoice_line l JOIN invoicing.einvoice e ON e.id = l.einvoice_id
                 WHERE e.order_id = ? AND l.fee_kind = 'REDELIVERY_FEE'""", Long.class, orderId))
                .as("GT-44: a fee cancelled with its decision is never invoiced").isZero();

        // Owner decision 18/12/2026: the third decision expects a fee nobody entered before its trip delivered - the
        // trip never waited for it. Entered late, it opens its item now and that trip's invoice stays without it.
        JsonNode third = onlyCase(orderId).path("decisions").get(2);
        assertThat(third.path("feeExpected").asBoolean()).isTrue();
        assertThat(third.path("feePending").asBoolean()).isTrue();
        assertThat(cardFee(caseId)).as("not entered yet: no fee, never 0").isNull();
        assertThat(customerFee(orderId).redeliveryFeeNet()).isNull();
        JsonNode worklist = data(as(accountant, "ACCOUNTANT", get(ORDERS + "/delivery-failures/fees-pending"))
                .andExpect(status().isOk()));
        assertThat(worklist.findValuesAsText("caseId")).as("on Accounting's worklist").contains(caseId.toString());
        enterFee(orderId, caseId, third.path("decisionId").asText(), "150000").andExpect(status().isOk());
        assertThat(feeOf(caseId, 3)).containsEntry("status", "DUE");
        assertThat(cardFee(caseId)).isEqualByComparingTo((BigDecimal) feeOf(caseId, 3).get("amount"));
        assertThat(customerFee(orderId).redeliveryFeeTax()).isEqualByComparingTo(
                (BigDecimal) feeOf(caseId, 3).get("fee_tax"));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM invoicing.einvoice_line l JOIN invoicing.einvoice e ON e.id = l.einvoice_id
                 WHERE e.shipment_id = ? AND l.fee_kind = 'REDELIVERY_FEE'""", Long.class, last.shipment()))
                .as("its trip's invoice went without it").isZero();
        assertThat(data(as(accountant, "ACCOUNTANT", get(ORDERS + "/delivery-failures/fees-pending"))
                .andExpect(status().isOk())).findValuesAsText("caseId")).doesNotContain(caseId.toString());
    }

    @Test
    @DisplayName("TT-6, BR-34: goods kept for the customer - the batch's installment after delivery is due from the "
            + "decision day; terminated as agreed, what was paid is payable to the customer as the termination's "
            + "(19a); refunded, the order stays RETURNED (P9) with nothing left to refund")
    void heldThenTerminated() throws Exception {
        Out out = arrived(1, List.of(new SalesContracts.Installment("Thanh toán khi ký", "ON_SIGNING", null,
                        new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("Thanh toán sau giao", "AFTER_DELIVERY", null, new BigDecimal("70"),
                        10, 1)));
        UUID orderId = orderOf(out.shipment());
        failByDriver(out);
        UUID caseId = UUID.fromString(onlyCase(orderId).path("caseId").asText());
        decide(orderId, caseId, decision("CUSTOMER", "HOLD_FOR_CUSTOMER", "")).andExpect(status().isOk());
        Await.until("the installment after delivery due from the decision", ASYNC, () -> "HOLD_FOR_CUSTOMER".equals(
                jdbc.queryForObject("SELECT due_basis FROM payment.installment WHERE order_id = ? AND seq = 2",
                        String.class, orderId)));
        Map<String, Object> held = jdbc.queryForMap("SELECT status, due_date FROM payment.installment "
                + "WHERE order_id = ? AND seq = 2", orderId);
        assertThat(held).containsEntry("status", "DUE");
        assertThat(held.get("due_date").toString()).isEqualTo(LocalDate.now(ConfirmedOrders.VIETNAM).plusDays(10)
                .toString());

        decide(orderId, caseId, decision("CUSTOMER", "TERMINATE", ",\"terminationBasis\":\"AGREED\""))
                .andExpect(status().isOk());
        Await.until("the termination's payable re-labelled", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM payment.customer_payable WHERE order_id = ? AND source_kind = "
                        + "'FAILURE_TERMINATION' AND failure_case_id = ?", Long.class, orderId, caseId) == 1);
        BigDecimal paid = jdbc.queryForObject("SELECT paid_amount FROM payment.installment WHERE order_id = ? "
                + "AND seq = 1", BigDecimal.class, orderId);
        JsonNode owed = data(sales(get(ORDERS + "/" + orderId + "/payables")).andExpect(status().isOk()));
        assertThat(owed.path("refundable").decimalValue()).as("everything paid, no fee").isEqualByComparingTo(paid);
        assertThat(owed.path("payables").get(0).path("sourceLabel").asText()).isEqualTo("FAILURE_TERMINATION");

        as(accountant, "ACCOUNTANT", body(post("/api/v1/refunds/orders/" + orderId + "/records"),
                "{\"amount\":" + paid.setScale(0, java.math.RoundingMode.UNNECESSARY).toPlainString() + ",\"refundedOn\":\"" + LocalDate.now(ConfirmedOrders.VIETNAM)
                        + "\",\"reference\":\"FT-P8-" + UUID.randomUUID().toString().substring(0, 8) + "\"}"))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT payment.order_refund_remaining(?)", BigDecimal.class, orderId))
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(orderStatus(orderId)).as("P9 (TT-8): no REFUNDED - the refund is the payment's information")
                .isEqualTo("RETURNED");
    }

    /** The FAILED_TRIP_FEE item of the case's decision {@code seq}, with the decision's fee. */
    private Map<String, Object> feeOf(UUID caseId, int seq) {
        return jdbc.queryForMap("""
                SELECT i.id, i.status, i.milestone, i.amount, i.due_date, d.fee_net, d.fee_tax, d.id AS decision_id
                  FROM ordering.delivery_failure_decision d JOIN payment.installment i ON i.id = d.fee_installment_id
                 WHERE d.case_id = ? AND d.seq = ?""", caseId, seq);
    }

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

    private static final java.util.regex.Pattern FEE = java.util.regex.Pattern.compile(",\"redeliveryFee\":(\\d+)");

    /**
     * Sales decide {@code caseId} on the version they just read. A {@code "redeliveryFee"} among the fields is no part
     * of the decision since the owner decision of 18/12/2026: the Accountant enters it on the decision right after,
     * and the entry's answer is returned.
     */
    private ResultActions decide(UUID orderId, UUID caseId, String fields) throws Exception {
        java.util.regex.Matcher fee = FEE.matcher(fields);
        String amount = fee.find() ? fee.group(1) : null;
        long version = onlyCase(orderId).path("version").asLong();
        ResultActions decided = sales(body(post(failures(orderId) + "/" + caseId + "/decisions"), "{\"version\":"
                + version + "," + FEE.matcher(fields).replaceAll("") + "}"));
        if (amount == null || decided.andReturn().getResponse().getStatus() != 200) {
            return decided;
        }
        JsonNode recorded = data(decided).path("decisions");
        return enterFee(orderId, caseId, recorded.get(recorded.size() - 1).path("decisionId").asText(), amount);
    }

    /** The redelivery fee with VAT the customer's chat card "Giao không thành công" shows; null when it shows none. */
    private BigDecimal cardFee(UUID caseId) {
        return context.getBean(com.stockflow.order.api.AfterSalesCards.class).deliveryFailure(caseId).orElseThrow()
                .feeGross();
    }

    /** The order's only delivery failure as the customer's order page reads it. */
    private com.stockflow.order.internal.service.CustomerOrders.DeliveryFailure customerFee(UUID orderId) {
        return WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context.getBean(
                com.stockflow.order.internal.service.CustomerOrders.class).myOrder(DemoData.CUSTOMER_ID, orderId))
                .deliveryFailures().getFirst();
    }

    /** The Accountant enters a decision's redelivery fee on the version just read. */
    private ResultActions enterFee(UUID orderId, UUID caseId, String decisionId, String amount) throws Exception {
        long version = onlyCase(orderId).path("version").asLong();
        return as(accountant, "ACCOUNTANT", body(post(failures(orderId) + "/" + caseId + "/decisions/" + decisionId
                + "/fee"), "{\"amount\":" + amount + ",\"version\":" + version + "}"));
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

    /** The same with {@code plan}, the contract printing the failed-delivery clause (14 BR-37, 15 BR-35). */
    private Out arrived(int cartons, List<SalesContracts.Installment> plan) throws Exception {
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cartons * cup.unitsPerCarton());
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, plan,
                ConfirmedOrders.Line.cartons(cup, cartons, 6_000_000));
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.sales_contract SET failed_delivery_fee_clause = TRUE WHERE order_id = ?",
                    signed.orderId());
        });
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
