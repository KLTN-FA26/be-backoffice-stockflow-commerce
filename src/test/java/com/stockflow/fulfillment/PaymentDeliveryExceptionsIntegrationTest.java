package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesContracts;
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
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The money of a delivery with exceptions end to end (P8; kltn-docs 15 §4.1 step 2a, §4.2 step 6c, §4.4 step 13a,
 * §4.5, §4.6 step 19b, §4.7, §5.2, §5.6, BR-34 ... BR-39; TT-1, TT-9, TT-10, TT-11, TT-12; contract P8-api-contract
 * A ... E, G), through the driver app, the real filter chain and the order's own transactions: the batch's installment
 * after delivery is split by the cartons received - the original due from the delivery, the remainder waiting; the
 * reduction carried out takes the remainder first, and what was paid beyond what was still unpaid is payable to the
 * customer, who keeps it as a credit on the portal; a reversal is then refused; the accountant offsets the credit
 * against an installment of the customer's other order, and voids it - the credit comes back; the receivables report
 * shows the credit left beside the debt.
 *
 * <p>Fixtures are {@link ShortfallCardIntegrationTest}'s (the trip as the driver finds it), kept here so the classes can
 * change apart. Its own context, hence its own database.</p>
 */
@DisplayName("Money of a delivery with exceptions: split, reduction, credit, offset (P8; 15 BR-34 ... BR-39)")
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=payment-exceptions",
        "stockflow.upload-inspection.enabled=false"})
class PaymentDeliveryExceptionsIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    /** The demo customer's own account (DemoData.CUSTOMER_ID): the owner who chooses on the portal. */
    private static final UUID CUSTOMER_USER = UUID.fromString("82c2b7d7-c0ae-51e1-4414-23e2e625febb");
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
    private UUID truck8t;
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
        truck8t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-8T'", UUID.class);
        confirmedOrders = new ConfirmedOrders(context);
        cup = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
        CartonStationSupport.giveCartonsASize(tx, jdbc, cup.sku());
    }

    /** 30% on signing, 70% ten days after batch 1 is delivered (15 §4.1, BR-09). */
    private static List<SalesContracts.Installment> plan() {
        return List.of(new SalesContracts.Installment("Thanh toán khi ký", "ON_SIGNING", null, new BigDecimal("30"),
                        0, null),
                new SalesContracts.Installment("Thanh toán sau giao", "AFTER_DELIVERY", null, new BigDecimal("70"),
                        10, 1));
    }

    // ---- the scenario ------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("BR-38: 1 of 10 cartons refused - the 70% is split 9/10 due from the delivery, 1/10 waiting; paid, "
            + "then reduced (BR-37): the remainder cancelled, the rest of the carton's value payable to the customer; "
            + "kept as a credit on the portal (TT-1, TT-11); final - a correction giving the carton back is refused "
            + "(GT-43, SHORTFALL_REDUCTION_IN_PLACE); "
            + "offset against the other order's installment and voided (6c, 13a); the report's credit left (TT-12)")
    void splitReducedCreditedOffsetAndVoided() throws Exception {
        Out out = arrived(10);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 10);
        Map<String, Object> planned = installment(orderId, 2);
        BigDecimal plannedAmount = (BigDecimal) planned.get("amount");
        deliverWithRefused(out, 1);

        Await.until("the installment after delivery split", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM payment.installment WHERE order_id = ? AND split_role = 'REMAINDER'", Long.class,
                orderId) == 1);
        Map<String, Object> original = installment(orderId, 2);
        Map<String, Object> remainder = installment(orderId, 42);
        BigDecimal share = plannedAmount.multiply(BigDecimal.valueOf(9)).divide(BigDecimal.TEN, 0, RoundingMode.DOWN);
        assertThat((BigDecimal) original.get("amount")).as("9 of 10 cartons received, rounded down")
                .isEqualByComparingTo(share);
        assertThat(original).containsEntry("split_role", "ORIGINAL").containsEntry("status", "DUE");
        assertThat(original.get("due_date").toString()).as("the delivery day + 10")
                .isEqualTo(LocalDate.now(ConfirmedOrders.VIETNAM).plusDays(10).toString());
        assertThat((BigDecimal) remainder.get("amount")).isEqualByComparingTo(plannedAmount.subtract(share));
        assertThat(remainder).containsEntry("split_role", "REMAINDER").containsEntry("status", "NOT_DUE")
                .containsEntry("due_date", null).containsEntry("parent_installment_id", original.get("id"));
        JsonNode listed = data(sales(get("/api/v1/installments/orders/" + orderId)).andExpect(status().isOk()));
        assertThat(listed.path("installments").toString()).contains("\"splitRole\":\"REMAINDER\"")
                .contains("\"parentSeq\":2").contains("DOT2CL");

        // The customer pays the original in full: the reduction then finds nothing unpaid but the remainder.
        confirmedOrders.pay(DemoData.CUSTOMER_ID, (UUID) original.get("id"), (BigDecimal) original.get("amount"));
        JsonNode card = awaitCard(orderId, "ANSWERED");
        JsonNode executed = data(execute(orderId, card).andExpect(status().isOk()));
        UUID reductionId = UUID.fromString(executed.path("reductionId").asText());
        BigDecimal value = jdbc.queryForObject("SELECT SUM(amount) FROM ordering.order_reduction_line "
                + "WHERE reduction_id = ?", BigDecimal.class, reductionId);
        assertThat(installment(orderId, 42)).as("the remainder first (BR-37)").containsEntry("status", "CANCELLED");
        BigDecimal excess = value.subtract((BigDecimal) remainder.get("amount"));
        assertThat(excess.signum()).as("a carton is worth more than the 70% share of it").isPositive();
        assertThat(jdbc.queryForObject("SELECT amount FROM payment.customer_payable WHERE reduction_id = ?",
                BigDecimal.class, reductionId)).isEqualByComparingTo(excess);

        JsonNode owed = data(sales(get(ORDERS + "/" + orderId + "/payables")).andExpect(status().isOk()));
        assertThat(owed.path("refundable").decimalValue()).isEqualByComparingTo(excess);
        assertThat(owed.path("remaining").decimalValue()).isEqualByComparingTo(excess);
        JsonNode payable = owed.path("payables").get(0);
        assertThat(payable.path("sourceKind").asText()).isEqualTo("REDUCTION");
        assertThat(payable.path("canChooseCredit").asBoolean()).isTrue();

        // TT-11: the customer chooses on the portal - keep it as a credit.
        JsonNode kept = data(customer(body(post(ORDERS + "/me/" + orderId + "/payables/" + payable.path("payableId")
                .asText() + "/choice"), "{\"choice\":\"CREDIT\",\"version\":" + payable.path("version").asLong()
                + "}")).andExpect(status().isOk()));
        assertThat(kept.path("credited").decimalValue()).isEqualByComparingTo(excess);
        assertThat(kept.path("remaining").decimalValue()).isEqualByComparingTo(BigDecimal.ZERO);
        UUID creditId = UUID.fromString(kept.path("credits").get(0).path("creditId").asText());
        // GT-43: the reduction is final - there is no reversal, and a correction giving the carton back is refused.
        correct(out, 10, "khách nhận đủ").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHORTFALL_REDUCTION_IN_PLACE"));

        // 6c: the other order of the customer, signed and paid on signing - its 70% offset out of the credit.
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 2 * cup.unitsPerCarton());
        ConfirmedOrders.Confirmed other = confirmedOrders.pay(confirmedOrders.signed(DemoData.CUSTOMER_ID, plan(),
                ConfirmedOrders.Line.cartons(cup, 2, 6_000_000)));
        UUID target = (UUID) installment(other.orderId(), 2).get("id");
        offset(creditId, (UUID) original.get("id"), BigDecimal.ONE).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OFFSET_RECEIPT_SELF"));
        offset(creditId, target, excess.add(BigDecimal.ONE)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OFFSET_RECEIPT_EXCEEDS_CREDIT"));
        JsonNode receipt = data(offset(creditId, target, excess).andExpect(status().isCreated()));
        assertThat(receipt.path("kind").asText()).isEqualTo("OFFSET");
        assertThat(receipt.path("reference").isMissingNode() || receipt.path("reference").isNull())
                .as("no statement reference (non-null JSON leaves it out)").isTrue();
        assertThat(installment(other.orderId(), 2)).containsEntry("status", "PARTIALLY_PAID");
        assertThat(credit(creditId)).containsEntry("status", "USED");

        accountant(body(post("/api/v1/payment-receipts/" + receipt.path("receiptId").asText() + "/void"),
                "{\"reason\":\"đối trừ nhầm đợt\",\"holdOrders\":false}")).andExpect(status().isOk());
        assertThat(credit(creditId)).as("13a: the credit gets it back").containsEntry("status", "OPEN");
        assertThat(installment(other.orderId(), 2)).containsEntry("status", "NOT_DUE");

        JsonNode report = data(accountant(get("/api/v1/reports/receivables?customerId=" + DemoData.CUSTOMER_ID))
                .andExpect(status().isOk()));
        assertThat(report.path("rows").path("items").get(0).path("creditRemaining").decimalValue())
                .as("TT-12: beside the debt, never off it").isEqualByComparingTo(excess);
    }

    // ---- money rows --------------------------------------------------------------------------------------------------

    private Map<String, Object> installment(UUID orderId, int seq) {
        return jdbc.queryForMap("SELECT id, amount, status, due_date, split_role, parent_installment_id "
                + "FROM payment.installment WHERE order_id = ? AND seq = ?", orderId, seq);
    }

    private Map<String, Object> credit(UUID creditId) {
        return jdbc.queryForMap("SELECT status, used_amount FROM payment.customer_credit WHERE id = ?", creditId);
    }

    private ResultActions offset(UUID creditId, UUID installmentId, BigDecimal amount) throws Exception {
        return accountant(body(post("/api/v1/payment-receipts"), "{\"customerId\":\"" + DemoData.CUSTOMER_ID
                + "\",\"kind\":\"OFFSET\",\"customerCreditId\":\"" + creditId + "\",\"lines\":[{\"installmentId\":\""
                + installmentId + "\",\"amount\":" + amount.setScale(0, RoundingMode.UNNECESSARY).toPlainString() + "}]}"));
    }

    // ---- the card ----------------------------------------------------------------------------------------------------

    /** The contract's quantity tolerance - the small-shortfall threshold - as Sales typed it when drawing it up. */
    private void tolerance(UUID orderId, int percent) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.sales_contract SET quantity_tolerance_percent = ?, shortfall_choice_days = 7, "
                    + "failed_delivery_fee_clause = TRUE WHERE order_id = ?", percent, orderId);
        });
    }

    private List<Map<String, Object>> cardRows(UUID orderId) {
        return jdbc.queryForList("SELECT id, status FROM ordering.delivery_shortfall_card WHERE order_id = ?", orderId);
    }

    /** The order's one card, drawn after the delivery's commit, once it is {@code status}. */
    private JsonNode awaitCard(UUID orderId, String status) throws Exception {
        Await.until("the shortfall card drawn up", ASYNC, () -> cardRows(orderId).stream()
                .anyMatch(row -> status.equals(row.get("status"))));
        JsonNode all = data(sales(get(ORDERS + "/" + orderId + "/shortfall-cards")).andExpect(status().isOk()));
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    private ResultActions execute(UUID orderId, JsonNode card) throws Exception {
        return sales(body(post(ORDERS + "/" + orderId + "/shortfall-cards/" + card.path("cardId").asText()
                + "/execution"), "{\"version\":" + card.path("version").asLong() + "}"));
    }

    private UUID orderOf(UUID shipment) {
        return jdbc.queryForObject("SELECT order_id FROM fulfillment.shipment WHERE id = ?", UUID.class, shipment);
    }

    // ---- the delivery and its correction -----------------------------------------------------------------------------

    /** The driver records the delivery: the last {@code refused} cartons refused (WRONG_ITEM), the rest received. */
    private void deliverWithRefused(Out out, int refused) throws Exception {
        record(out, "{\"result\":\"DELIVERED_WITH_EXCEPTIONS\",\"version\":$version,\"podUploadIds\":[" + file()
                + "],\"reservation\":\"thùng sai hàng, trả lại\",\"cartons\":[" + cartons(out, refused) + "]}")
                .andExpect(status().isOk());
    }

    /** Every carton of the shipment: the last {@code refused} REFUSED (WRONG_ITEM, with a photo), the rest RECEIVED. */
    private String cartons(Out out, int refused) throws Exception {
        return cartons(packageIds(out), refused);
    }

    private static String cartons(List<String> ids, int refused) {
        List<String> cartons = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            cartons.add(i >= ids.size() - refused
                    ? "{\"packageId\":\"" + ids.get(i) + "\",\"outcome\":\"REFUSED\",\"refusalReason\":\"WRONG_ITEM\","
                    + "\"photoUploadIds\":[" + file() + "]}"
                    : "{\"packageId\":\"" + ids.get(i) + "\",\"outcome\":\"RECEIVED\"}");
        }
        return String.join(",", cartons);
    }

    /**
     * The warehouse manager corrects the delivery (P6): {@code received} cartons received and the rest refused, or
     * DELIVERED when every one is.
     */
    private ResultActions correct(Out out, int received, String reason) throws Exception {
        // The warehouse manager's reading of the cartons, as the correction screen has it.
        List<String> ids = new ArrayList<>();
        data(as(manager, "WAREHOUSE_MANAGER", get(BASE + "/shipments/" + out.shipment() + "/cartons"))
                .andExpect(status().isOk())).forEach(c -> ids.add(c.path("packageId").asText()));
        long version = jdbc.queryForObject("SELECT version FROM fulfillment.shipment WHERE id = ?", Long.class,
                out.shipment());
        String content = received == ids.size()
                ? "{\"outcome\":\"DELIVERED\",\"version\":" + version + ",\"reason\":\"" + reason
                + "\",\"evidenceUploadIds\":[" + file() + "]}"
                : "{\"outcome\":\"DELIVERED_WITH_EXCEPTIONS\",\"version\":" + version + ",\"reason\":\"" + reason
                + "\",\"evidenceUploadIds\":[" + file() + "],\"cartons\":[" + cartons(ids, ids.size() - received)
                + "]}";
        return as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/shipments/" + out.shipment()
                + "/delivery-outcome-correction"), content));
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

    // ---- the trip out, as the driver finds it (FailureCaseIntegrationTest's) -----------------------------------------

    private record Out(UUID shipment, String loadId, UUID driver) { }

    /** A paid one-batch order of {@code cartons} cartons, released, picked, checked, on its trip and ARRIVED. */
    private Out arrived(int cartons) throws Exception {
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cartons * cup.unitsPerCarton());
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, plan(),
                ConfirmedOrders.Line.cartons(cup, cartons, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, manager);
        return arrivedOnTrip(packed(order.orderId()));
    }

    /** The order's next task - a batch, or a make-up - picked and checked: its one shipment. */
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

    /** {@code shipment} on a confirmed plan of one 8-tonne truck, crewed, handed over, DEPARTED and ARRIVED. */
    private Out arrivedOnTrip(UUID shipment) throws Exception {
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\""
                + HCM + "\",\"shipmentIds\":[\"" + shipment + "\"],\"vehicleTypeIds\":[\"" + truck8t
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

    private ResultActions accountant(MockHttpServletRequestBuilder request) throws Exception {
        return as(accountant, "ACCOUNTANT", request);
    }

    private ResultActions customer(MockHttpServletRequestBuilder request) throws Exception {
        return as(CUSTOMER_USER, "CUSTOMER", request);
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
