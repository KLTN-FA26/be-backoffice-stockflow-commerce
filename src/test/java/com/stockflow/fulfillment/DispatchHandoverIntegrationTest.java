package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.contracts.OrderCancelled;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.fulfillment.internal.domain.TripCode;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.Await;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.TripCrews;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * G4-2a (SCRUM-288/292/293) through the real filter chain, permission aspect, warehouse scope and database: a load
 * plan's vehicle being loaded, parcels scanned against its manifest (every wrong scan refused with
 * its own code, a retried scan harmless), the signature that hands the shipments over and moves the order in the same
 * transaction (09 BR-03), the outcomes the coordinator records and what they make due, and the customer's view of their
 * shipments (BR-05). Every order ships as a full truckload through a load plan and nothing is collected on delivery
 * (kltn-docs 09 BR-08): the plan is only the way onto a vehicle here, {@link LoadPlanIntegrationTest} tests it.
 *
 * <p>Scanning is a LOADING trip's, and since XR-2 nothing books a vehicle or starts loading: the vehicle scanned here is
 * a trip of before, written by {@link TripCrews#loadingOfBefore}. The assignment of the company's own vehicle and
 * driver that replaced the booking (09 §4.2 step 6, BR-42, BR-49) is {@code assigningTheCompanysVehicleAndDriver}.</p>
 *
 * <p>Every order is a contract's ({@link ConfirmedOrders}): paid in full on signing, paying 30% on signing and the rest
 * before delivery - which holds the goods at the signature until it is paid (15 BR-08) - or paying after delivery on the
 * customer's approved credit, due once the order is delivered in full (15 BR-09). Its lines are the test customer's own
 * cup (14 BR-04), handled like the catalogue's, in cartons of at least two.</p>
 *
 * <p>Its own context, hence its own database: shipped orders keep their stock.</p>
 */
@org.junit.jupiter.api.Disabled("Round 4 of the C3 tests, still disabled: built on loose stock (stock() writes stock_item rows "
        + "outside any carton), SKU-scan picking and the retired repack station (packing-start, /packages, "
        + "scannedCode); 4C-6 replaced it with the carton check station, so the 20 tests need the "
        + "CartonStationSupport flow and every package / vehicle count re-derived. The 4B-8 handover rules "
        + "(LOAD_HANDOVER_BLOCKED, windows, batches) are covered in FtlDispatchIntegrationTest instead. See "
        + "reports/C3-tests.md, Round 4.")
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=dispatch-handover"})
class DispatchHandoverIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(15);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    /** 09 BR-24: {@code <company>-<warehouse code>-<YYMMDD>-<sequence>-<Luhn digit>}. */
    private static final String TRIP_CODE = "SFC-[A-Z0-9]+-\\d{6}-\\d{3,}-\\d";
    private static final String MEASURES = "{\"weightKg\":52.5,\"lengthCm\":215,\"widthCm\":95,\"heightCm\":90}";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.stockflow.common.storage.StagedUploads staged;
    @Autowired com.stockflow.common.storage.FileTransfers transfers;
    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired RecordedEvents.Recorder recorded;

    private UUID coordinator;
    private UUID manager;
    private UUID picker;
    private UUID dispatcher;
    private UUID secondDispatcher;
    private UUID dispatcherElsewhere;
    private UUID elsewhere;
    private UUID accountant;
    private UUID customerUser;
    private UUID otherCustomerUser;
    private UUID customer;
    private UUID sales;
    private UUID truck5t;
    private ConfirmedOrders confirmedOrders;
    /** The test customer's own cup (see the class comment). */
    private Sku cup;

    @BeforeEach
    void setUp() {
        com.stockflow.support.OutcomeEvidenceUploads.acceptAsPdf(staged, transfers);
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        sales = staff("SALES_STAFF");
        manager = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        dispatcher = staff("WAREHOUSE_STAFF", HCM);
        secondDispatcher = staff("WAREHOUSE_STAFF", HCM);
        elsewhere = tx.execute(s -> otherWarehouse());
        dispatcherElsewhere = staff("WAREHOUSE_STAFF", elsewhere);
        accountant = staff("ACCOUNTANT");
        customerUser = staff("CUSTOMER");
        otherCustomerUser = staff("CUSTOMER");
        customer = customerOf(customerUser);
        customerOf(otherCustomerUser);
        confirmedOrders = new ConfirmedOrders(context);
        cup = new Sku(CustomerSkuRows.like(jdbc, tx, entityManager, customer, DemoData.SKU_STOCKED, 50).sku());
        stock(40);
        // Credit approved by accounting, ample: a contract paying after delivery fits it (15 BR-11).
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by, approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(),
                customer, accountant));
        truck5t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
    }

    // ---- fixtures ----------------------------------------------------------------------------

    private UUID otherWarehouse() {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id,
                "D" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(java.util.Locale.ROOT));
        return id;
    }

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

    private UUID customerOf(UUID user) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Dispatch customer', ?, 'ACTIVE', 0, NOW())""", id, user, "dispatch-" + id + "@example.com"));
        return id;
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

    /** What the retired order coordinator did for the customer - holds, cancellation requests - Sales does now. */
    private ResultActions sales(MockHttpServletRequestBuilder request) throws Exception {
        return as(sales, "SALES_STAFF", request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    /** A JSON body; an outcome that needs evidence gets one upload (decision 2026-12-04, OutcomeEvidenceUploads). */
    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content)
                .with(com.stockflow.support.OutcomeEvidenceUploads.attached());
    }

    /** How a contract asks to be paid (15 §4.1-§4.3). */
    private enum Plan {
        /** Everything on signing: paid, nothing is owed when the goods leave. */
        PAID_ON_SIGNING,
        /** 30% on signing (paid), the rest before delivery: owed until paid, and the handover waits for it. */
        DEPOSIT_BEFORE_DELIVERY,
        /** Everything after delivery, on the customer's credit: the goods leave unpaid. */
        AFTER_DELIVERY;

        List<SalesContracts.Installment> installments() {
            return switch (this) {
                case PAID_ON_SIGNING -> ConfirmedOrders.paidOnSigning();
                case DEPOSIT_BEFORE_DELIVERY -> List.of(
                        new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                        new SalesContracts.Installment("Before delivery", "BEFORE_DELIVERY", null,
                                new BigDecimal("70"), null, null));
                case AFTER_DELIVERY -> List.of(new SalesContracts.Installment("After delivery", "AFTER_DELIVERY", null,
                        new BigDecimal("100"), 30, null));
            };
        }
    }

    /**
     * An order of the test customer for {@code cups} cups (at least two: one carton) at {@code price}, its contract
     * signed with {@code plan} and its installment on signing paid - CONFIRMED - released at HCM.
     */
    private OrderSummary order(Plan plan, int cups, long price) {
        ConfirmedOrders.Signed signed = confirmedOrders.signed(customer, plan.installments(),
                ConfirmedOrders.Line.units(cup, cups, Money.vnd(price)));
        UUID orderId = confirmedOrders.pay(signed).orderId();
        // Split shipments throughout: Sales allowed them on the order (PACK-PARTIAL, lead's decision 2026-10-21).
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", orderId));
        return confirmedOrders.release(orderId, HCM, coordinator);
    }

    /** What the order's installment before delivery asks, paid in full by a receipt. */
    private void payBeforeDelivery(OrderSummary order) {
        Map<String, Object> installment = jdbc.queryForMap("""
                SELECT id, amount FROM payment.installment WHERE order_id = ? AND milestone = 'BEFORE_DELIVERY'""",
                order.orderId());
        confirmedOrders.pay(customer, (UUID) installment.get("id"), (BigDecimal) installment.get("amount"));
    }

    /** The order's installment paid after delivery: its status, amount and due day once it is reached. */
    private Map<String, Object> afterDelivery(OrderSummary order) {
        return jdbc.queryForMap("""
                SELECT status, amount::bigint AS amount, reached_at, due_date FROM payment.installment
                 WHERE order_id = ? AND milestone = 'AFTER_DELIVERY'""", order.orderId());
    }

    /** 15 §4.1 step 2, BR-09: delivered in full, what the order pays after delivery is due (payment, after commit). */
    private void awaitDueAfterDelivery(OrderSummary order) {
        Await.until("the installment after delivery due", ASYNC,
                () -> "DUE".equals(afterDelivery(order).get("status")));
    }

    private OrderStatus statusOf(OrderSummary order) {
        return orders.findById(order.orderId()).orElseThrow().status();
    }

    /** OC opens the task, the picker picks every line by scan and completes picking. */
    private UUID pickedTask(OrderSummary order) throws Exception {
        UUID task = UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + order.orderId()
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId").asText());
        as(picker, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, sku, allocated_qty FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id")
                    + "/confirmation"), "{\"locationCode\":\"" + line.get("location_code") + "\",\"scannedCode\":\""
                    + line.get("sku") + "\",\"quantity\":" + line.get("allocated_qty") + "}")).andExpect(status().isOk());
        }
        as(picker, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
        return task;
    }

    /** One shipment of {@code perPackage} cups in each new package, completed (partial when asked). */
    private UUID ship(UUID task, boolean partial, int... perPackage) throws Exception {
        as(picker, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/packing-start")).andExpect(status().isOk());
        for (int units : perPackage) {
            UUID parcel = UUID.fromString(data(as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task
                    + "/packages"), "{}")).andExpect(status().isCreated())).path("packageId").asText());
            as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task + "/packages/" + parcel + "/scans"),
                    "{\"scanId\":\"" + UUID.randomUUID() + "\",\"scannedCode\":\"" + cup.code() + "\",\"quantity\":"
                            + units + "}")).andExpect(status().isOk());
            as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task + "/packages/" + parcel + "/seal"),
                    MEASURES)).andExpect(status().isOk());
        }
        String completion = partial ? "{\"partial\":true,\"note\":\"ready goods first\"}" : "{}";
        return UUID.fromString(data(as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task
                + "/packing-completion"), completion)).andExpect(status().isOk())).path("shipmentId").asText());
    }

    private List<String> labels(UUID shipment) {
        return jdbc.queryForList("SELECT label_code FROM fulfillment.package WHERE shipment_id = ? ORDER BY package_no",
                String.class, shipment);
    }

    private static String ids(UUID... ids) {
        StringBuilder out = new StringBuilder();
        for (UUID id : ids) {
            out.append(out.isEmpty() ? "" : ",").append('"').append(id).append('"');
        }
        return "[" + out + "]";
    }

    private String planBody(UUID requestId, UUID... shipments) {
        return "{\"requestId\":\"" + requestId + "\",\"warehouseId\":\"" + HCM + "\",\"shipmentIds\":" + ids(shipments)
                + ",\"vehicleTypeIds\":[\"" + truck5t + "\"],\"selectionMode\":\"SINGLE_TYPE\"}";
    }

    /**
     * These shipments' load plan on one 5 t truck, its vehicle a trip of before being loaded: the vehicle's load,
     * LOADING. Every order leaves on a vehicle of a plan (09 BR-08).
     */
    private JsonNode vehicle(UUID... shipments) throws Exception {
        return loading(plannedVehicle(shipments));
    }

    /** These shipments' load plan, calculated and confirmed: its vehicle's load, PLANNED. */
    private String plannedVehicle(UUID... shipments) throws Exception {
        return confirmed(data(dispatch(body(post(PLANS), planBody(UUID.randomUUID(), shipments)))
                .andExpect(status().isCreated())).path("loadPlanId").asText());
    }

    /** The plan calculated and confirmed, one 5 t truck carrying all of it: that vehicle's load, PLANNED. */
    private String confirmed(String planId) throws Exception {
        JsonNode plan = data(dispatch(get(PLANS + "/" + planId)).andExpect(status().isOk()));
        for (String step : List.of("/calculation", "/confirmation")) {
            plan = data(dispatch(body(post(PLANS + "/" + planId + step), "{\"expectedVersion\":"
                    + plan.path("version").asLong() + "}")).andExpect(status().isOk()));
        }
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(plan.path("vehicles")).as("one truck carries it all").hasSize(1);
        return plan.path("vehicles").get(0).path("load").path("loadId").asText();
    }

    /**
     * The vehicle made one of before - booked outside the system with its waybill number and being loaded, LOADING -
     * the only trip parcels are scanned onto: nothing is booked or starts loading any more (XR-2), so the history is
     * written on purpose ({@link TripCrews#loadingOfBefore}).
     */
    private JsonNode loading(String loadId) throws Exception {
        tx.executeWithoutResult(s -> TripCrews.loadingOfBefore(jdbc, loadId, "51C-123.45", "Tai", "WB-" + loadId));
        return data(dispatch(get(BASE + "/loads/" + loadId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("LOADING")));
    }

    /** The trip given a fresh vehicle and driver of its warehouse (09 §4.2 step 6, XR-2): ASSIGNED. */
    private JsonNode assign(UUID user, String role, String loadId) throws Exception {
        TripCrews.Crew crew = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        return data(as(user, role, body(post(BASE + "/loads/" + loadId + "/assignment"),
                TripCrews.body(crew, TripCrews.version(jdbc, loadId)))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ASSIGNED")));
    }

    private ResultActions scan(UUID user, String load, UUID scanId, String code) throws Exception {
        return as(user, "WAREHOUSE_STAFF", body(post(BASE + "/loads/" + load + "/scans"), "{\"scanId\":\"" + scanId
                + "\",\"packageCode\":\"" + code + "\"}"));
    }

    private ResultActions scan(String load, String code) throws Exception {
        return scan(dispatcher, load, UUID.randomUUID(), code);
    }

    private long version(String load) throws Exception {
        return data(dispatch(get(BASE + "/loads/" + load)).andExpect(status().isOk())).path("version").asLong();
    }

    private ResultActions handOver(UUID user, String load, long version, boolean signed) throws Exception {
        return as(user, "WAREHOUSE_STAFF", body(post(BASE + "/loads/" + load + "/handover"), "{\"version\":" + version
                + ",\"carrierRepresentative\":\"Nguyen Van Tai\",\"vehiclePlate\":\"51C-999.99\","
                + "\"signatureRef\":\"MF-SIGNED-1\",\"signed\":" + signed
                + "}"));
    }

    private ResultActions handOver(String load) throws Exception {
        return handOver(dispatcher, load, version(load), true);
    }

    private ResultActions outcome(UUID shipment, String body) throws Exception {
        return oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"), body));
    }

    /** The delivery failure case of {@code shipment} - opened at its failure since P7a. */
    private Map<String, Object> caseOf(UUID shipment) {
        return jdbc.queryForMap("SELECT status, legacy, closed_reason, receipt_id FROM ordering.delivery_failure_case "
                + "WHERE shipment_id = ?", shipment);
    }

    /**
     * The HCM clerk receives every carton of the failed {@code shipment} back on a return receipt into the quarantine
     * area and confirms it (P7a, 03 §4.2): the one way a failed shipment becomes RETURNED now.
     */
    private void receivedBack(UUID shipment) {
        var receipts = context.getBean(com.stockflow.procurement.internal.service.ReturnReceiptService.class);
        var clerk = new com.stockflow.common.security.CurrentUser(picker, "clerk",
                java.util.Set.of(com.stockflow.common.security.Role.WAREHOUSE_STAFF), java.util.Set.of(),
                DataScope.WAREHOUSE, java.util.Set.of("HCM"), java.util.Set.of(HCM));
        List<String> lpns = jdbc.queryForList("""
                SELECT coalesce(p.lpn, l.lpn) FROM fulfillment.package p
                  LEFT JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                 WHERE p.shipment_id = ? AND coalesce(p.lpn, l.lpn) IS NOT NULL""", String.class, shipment);
        assertThat(lpns).isNotEmpty();
        WithCurrentUser.call(clerk, DataScope.WAREHOUSE, () -> {
            var draft = receipts.create(new com.stockflow.procurement.internal.service.ReturnReceiptService.Create(
                    shipment, null, "HCM-QC01", "refused at the door"), picker);
            for (String lpn : lpns) {
                receipts.scan(draft.id(), lpn, null, picker);
            }
            return receipts.confirm(draft.id(), picker);
        });
    }

    private Map<String, Object> shipmentRow(UUID shipment) {
        return jdbc.queryForMap("SELECT status, load_id, handed_over_by FROM fulfillment.shipment "
                + "WHERE id = ?", shipment);
    }

    private static ErrorCode code(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    // ---- the whole flow ------------------------------------------------------------------------

    @Test
    @DisplayName("an order paid on signing: its load plan's vehicle being loaded (a trip of before), every scan rule, "
            + "signature hands it over (order SHIPPED), repeat harmless, manifest, customer view, delivered (order "
            + "DELIVERED), who may do what")
    void aStockOrderLeavesOnASignedManifest() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 12_000_000);
        UUID shipment = ship(pickedTask(order), false, 1, 1);
        List<String> parcels = labels(shipment);
        assertThat(statusOf(order)).isEqualTo(OrderStatus.PACKED);

        // 09 §4.2 step 5: the shipment waits at dispatch; its plan's vehicle is loaded.
        dispatch(get(BASE + "/shipments?status=READY_TO_DISPATCH&warehouseId=" + HCM + "&size=200"))
                .andExpect(status().isOk());
        JsonNode load = vehicle(shipment);
        assertThat(load.path("shipmentCount").asInt()).isEqualTo(1);
        assertThat(load.path("expectedPackageCount").asInt()).isEqualTo(2);
        // NC-1b: the load shows the plan's vehicle (type, box, payload); the trip code was made when the plan was
        // confirmed (09 BR-24), with its check digit; the waybill number is the booking's of before, read-only.
        assertThat(load.path("vehicle").path("typeName").asText()).isNotBlank();
        assertThat(load.path("vehicle").path("boxLengthMm").asInt()).isPositive();
        assertThat(load.path("vehicle").path("maxPayloadKg").decimalValue()).isPositive();
        String loadId = load.path("loadId").asText();
        assertThat(load.path("waybillNo").asText()).isEqualTo("WB-" + loadId);
        assertThat(load.has("carrierId")).isFalse();
        assertThat(load.path("code").asText()).matches(TRIP_CODE);
        assertThat(TripCode.isValid(load.path("code").asText())).isTrue();

        // Who may load: not Sales, not a customer, not another warehouse.
        oc(get(BASE + "/loads/" + loadId)).andExpect(status().isOk());
        as(sales, "SALES_STAFF", body(post(BASE + "/loads/" + loadId + "/scans"), "{\"scanId\":\""
                + UUID.randomUUID() + "\",\"packageCode\":\"" + parcels.get(0) + "\"}")).andExpect(status().isForbidden());
        as(customerUser, "CUSTOMER", get(BASE + "/loads")).andExpect(status().isForbidden());
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", get(BASE + "/loads/" + loadId)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        dispatch(get(BASE + "/loads/" + UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FOUND"));

        // SCRUM-292: scans against the manifest.
        scan(loadId, "PKG-NOPE-1").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_FOUND"));
        UUID scanId = UUID.randomUUID();
        scan(dispatcher, loadId, scanId, parcels.get(0)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.loadedPackageCount").value(1));
        scan(dispatcher, loadId, scanId, parcels.get(0)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.loadedPackageCount").value(1));
        scan(loadId, parcels.get(0).toLowerCase()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.loadedPackageCount").value(1));
        scan(dispatcher, loadId, scanId, parcels.get(1)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_SCAN_ID_CONFLICT"));

        // SCRUM-293: not everything on board, unsigned, a stale version - each refused, nothing changes.
        handOver(dispatcher, loadId, version(loadId), true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_NOT_FULLY_LOADED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(parcels.get(1))));
        scan(loadId, parcels.get(1)).andExpect(status().isOk());
        dispatch(delete(BASE + "/loads/" + loadId + "/scans/" + jdbc.queryForObject(
                "SELECT id FROM fulfillment.package WHERE label_code = ?", UUID.class, parcels.get(1))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.loadedPackageCount").value(1));
        long before = version(loadId);
        scan(loadId, parcels.get(1)).andExpect(status().isOk());
        handOver(dispatcher, loadId, version(loadId), false).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("HANDOVER_NOT_SIGNED"));
        handOver(dispatcher, loadId, before, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        assertThat(shipmentRow(shipment)).containsEntry("status", "READY_TO_DISPATCH");
        recorded.clear();

        JsonNode dispatched = data(handOver(loadId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.data.carrierRepresentative").value("Nguyen Van Tai"))
                .andExpect(jsonPath("$.data.shipments[0].status").value("HANDED_OVER")));
        assertThat(shipmentRow(shipment)).containsEntry("status", "HANDED_OVER")
                .containsEntry("load_id", UUID.fromString(loadId)).containsEntry("handed_over_by", dispatcher);
        OrderSummary shipped = orders.findById(order.orderId()).orElseThrow();
        assertThat(shipped.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipped.lifecycle().shipments()).singleElement().satisfies(s -> {
            assertThat(s.shipmentId()).isEqualTo(shipment);
            assertThat(s.carriage().packageCount()).isEqualTo(2);
        });
        assertThat(recorded.ofType(ShipmentStatusChanged.class)).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo("HANDED_OVER");
            assertThat(e.previousStatus()).isEqualTo("READY_TO_DISPATCH");
            assertThat(e.loadCode()).isEqualTo(dispatched.path("code").asText());
            assertThat(e.recordedBy()).isEqualTo(dispatcher);
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.shipment_event WHERE shipment_id = ? AND "
                + "status = 'HANDED_OVER' AND recorded_by = ?", Long.class, shipment, dispatcher)).isEqualTo(1L);

        // Signed again (a retry, a second tap): 200, the same load, nothing twice.
        handOver(dispatcher, loadId, 0, true).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_shipment WHERE order_id = ?", Long.class,
                order.orderId())).isEqualTo(1L);
        scan(loadId, parcels.get(0)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_LOAD_TRANSITION"));

        // The printable manifest.
        dispatch(get(BASE + "/loads/" + loadId + "/manifest")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.carrierName").doesNotExist())
                .andExpect(jsonPath("$.data.vehiclePlate").value("51C-999.99"));
        JsonNode manifest = data(dispatch(get(BASE + "/loads/" + loadId + "/manifest")));
        assertThat(manifest.path("shipmentCount").asInt()).isEqualTo(1);
        assertThat(manifest.path("packageCount").asInt()).isEqualTo(2);
        assertThat(manifest.path("shipments").get(0).path("orderNumber").asText()).isEqualTo(order.orderNumber());
        assertThat(manifest.path("shipments").get(0).path("packages")).hasSize(2);
        assertThat(manifest.path("totalWeightKg").decimalValue()).isEqualByComparingTo("105");
        assertThat(manifest.path("signatureRef").asText()).isEqualTo("MF-SIGNED-1");

        // 09 BR-05: the customer reads their shipment, nothing internal; another customer does not.
        String mine = as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deliveryState").value("IN_TRANSIT"))
                // WF-05 TH-1: the id a return of these goods names, once the order was delivered in several.
                .andExpect(jsonPath("$.data.shipments[0].shipmentId").value(shipment.toString()))
                .andExpect(jsonPath("$.data.shipments[0].status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.data.shipments[0].packageCount").value(2))
                .andReturn().getResponse().getContentAsString();
        assertThat(mine).doesNotContain(dispatcher.toString(), "handedOverBy", "recordedBy", "MF-SIGNED-1",
                "Nguyen Van Tai");
        as(otherCustomerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId()))
                .andExpect(status().isNotFound());

        // 09 BR-02: the warehouse manager records the outcome (the order coordinator, who did, is retired); warehouse
        // staff and Sales may not (only RETURNED).
        as(dispatcher, "WAREHOUSE_STAFF", body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"),
                "{\"outcome\":\"DELIVERED\"}")).andExpect(status().isForbidden());
        as(sales, "SALES_STAFF", body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"),
                "{\"outcome\":\"DELIVERED\"}")).andExpect(status().isForbidden());
        oc(body(post("/api/v1/orders/" + order.orderId() + "/delivery"), "{}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_DELIVERY_VIA_SHIPMENT"));
        outcome(shipment, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipment.status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.timeline[2].recordedBy").value(coordinator.toString()));
        // P5: one record per shipment - the same delivery again is SHIPMENT_ALREADY_SETTLED (no longer a no-op).
        outcome(shipment, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_ALREADY_SETTLED"));
        assertThat(statusOf(order)).isEqualTo(OrderStatus.DELIVERED);
        as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deliveryState").value("DELIVERED"))
                .andExpect(jsonPath("$.data.shipments[0].status").value("DELIVERED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = 'dispatch-load' "
                + "AND outcome = 'SUCCESS' AND resource_id = ?", Long.class, loadId)).isPositive();
    }

    @Test
    @DisplayName("a credit order in two shipments on two vehicles, the later one first: PARTIALLY_FULFILLED, then "
            + "SHIPPED, each shipment with its own vehicle's carrier; delivered one by one, the last makes what it "
            + "pays after delivery due")
    void twoShipmentsLeaveOnTwoVehicles() throws Exception {
        OrderSummary order = order(Plan.AFTER_DELIVERY, 2, 5_000_000);                    // 10M on credit
        UUID task = pickedTask(order);
        UUID s1 = ship(task, true, 1);
        UUID s2 = ship(task, false, 1);

        // The second shipment goes first, with another carrier.
        String loadB = vehicle(s2).path("loadId").asText();
        scan(loadB, labels(s2).getFirst()).andExpect(status().isOk());
        handOver(loadB).andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        String loadA = vehicle(s1).path("loadId").asText();
        scan(loadA, labels(s1).getFirst()).andExpect(status().isOk());
        handOver(loadA).andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipmentRow(s1)).containsEntry("load_id", UUID.fromString(loadA));
        assertThat(shipmentRow(s2)).containsEntry("load_id", UUID.fromString(loadB));
        assertThat(jdbc.queryForList("SELECT id FROM ordering.order_shipment WHERE order_id = ? ORDER BY handed_over_at",
                UUID.class, order.orderId())).containsExactly(s2, s1);

        outcome(s1, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isOk());
        assertThat(statusOf(order)).as("one of two delivered").isEqualTo(OrderStatus.SHIPPED);
        assertThat(afterDelivery(order).get("status")).as("15 BR-09: a part delivered makes nothing due yet")
                .isEqualTo("NOT_DUE");
        outcome(s2, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.DELIVERED);
        awaitDueAfterDelivery(order);
        Map<String, Object> due = afterDelivery(order);
        assertThat(due.get("amount")).isEqualTo(10_000_000L);
        assertThat(due.get("due_date")).as("its days to pay from the delivery in full").isEqualTo(java.sql.Date.valueOf(
                LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).plusDays(30)));
    }

    @Test
    @DisplayName("G3-Q4, 15 BR-08: an order whose installment before delivery is unpaid is refused at the signature "
            + "(naming the shipment) and nothing moves; paid, it goes. An order on hold is refused too; resolved, it goes")
    void unpaidOrHeldOrdersDoNotLeave() throws Exception {
        OrderSummary order = order(Plan.DEPOSIT_BEFORE_DELIVERY, 2, 2_000_000);  // 4M: 1.2M paid, 2.8M before delivery
        UUID shipment = ship(pickedTask(order), false, 2);
        String load = vehicle(shipment).path("loadId").asText();
        scan(load, labels(shipment).getFirst()).andExpect(status().isOk());
        handOver(load).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_BALANCE_NOT_PAID"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        jdbc.queryForObject("SELECT code FROM fulfillment.shipment WHERE id = ?", String.class,
                                shipment))));
        dispatch(get(BASE + "/loads/" + load)).andExpect(jsonPath("$.data.status").value("LOADING"));
        assertThat(shipmentRow(shipment)).containsEntry("status", "READY_TO_DISPATCH");
        assertThat(statusOf(order)).isEqualTo(OrderStatus.PACKED);
        assertThat(jdbc.queryForObject("SELECT amount::bigint FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'BEFORE_DELIVERY'", Long.class, order.orderId())).isEqualTo(2_800_000L);
        payBeforeDelivery(order);
        handOver(load).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        assertThat(statusOf(order)).isEqualTo(OrderStatus.SHIPPED);

        OrderSummary held = order(Plan.PAID_ON_SIGNING, 2, 1_500_000);
        UUID heldShipment = ship(pickedTask(held), false, 2);
        String heldLoad = vehicle(heldShipment).path("loadId").asText();
        scan(heldLoad, labels(heldShipment).getFirst()).andExpect(status().isOk());
        sales(body(post("/api/v1/orders/" + held.orderId() + "/hold"), "{\"reasonCode\":\"ADDRESS\","
                + "\"note\":\"ward missing\"}")).andExpect(status().isOk());
        handOver(heldLoad).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_INVALID_TRANSITION"));
        sales(body(post("/api/v1/orders/" + held.orderId() + "/hold/resolution"), "{\"note\":\"ward fixed\"}"))
                .andExpect(status().isOk());
        handOver(heldLoad).andExpect(status().isOk());
        assertThat(statusOf(held)).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("the wrong parcel: open (not sealed), of a shipment in no load plan, in another load plan, on board "
            + "another vehicle - each refused with its own code; each vehicle hands over its own")
    void wrongParcelsAreRefused() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 3, 1_000_000);
        UUID task = pickedTask(order);
        UUID a = ship(task, true, 1);
        UUID b = ship(task, true, 1);
        JsonNode first = vehicle(a);
        JsonNode second = vehicle(b);
        String load = first.path("loadId").asText();
        String other = second.path("loadId").asText();

        // An open parcel: its label exists but it is not sealed.
        as(picker, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/packing-start")).andExpect(status().isOk());
        UUID open = UUID.fromString(data(as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task
                + "/packages"), "{}")).andExpect(status().isCreated())).path("packageId").asText());
        String openLabel = jdbc.queryForObject("SELECT label_code FROM fulfillment.package WHERE id = ?", String.class,
                open);
        scan(load, openLabel).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_READY"));

        // A parcel of a shipment waiting for dispatch but in no load plan.
        as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task + "/packages/" + open + "/scans"),
                "{\"scanId\":\"" + UUID.randomUUID() + "\",\"scannedCode\":\"" + cup.code() + "\",\"quantity\":1}"))
                .andExpect(status().isOk());
        as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task + "/packages/" + open + "/seal"), MEASURES))
                .andExpect(status().isOk());
        UUID c = UUID.fromString(data(as(picker, "WAREHOUSE_STAFF", body(post(BASE + "/tasks/" + task
                + "/packing-completion"), "{}")).andExpect(status().isOk())).path("shipmentId").asText());
        scan(load, labels(c).getFirst()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_IN_LOAD"));
        // b's parcel is in another load plan, which the refusal names.
        scan(load, labels(b).getFirst()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_IN_LOAD"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        second.path("loadPlanCode").asText())));
        scan(other, labels(b).getFirst()).andExpect(status().isOk());
        // a's parcel is on board its own vehicle: another vehicle is told which.
        scan(load, labels(a).getFirst()).andExpect(status().isOk());
        scan(other, labels(a).getFirst()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_ALREADY_LOADED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        first.path("code").asText())));

        // a leaves with GHN, b with GHTK; c, in no plan yet, keeps the order partly fulfilled until it leaves too.
        handOver(load).andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        handOver(other).andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        String last = vehicle(c).path("loadId").asText();
        scan(last, labels(c).getFirst()).andExpect(status().isOk());
        handOver(last).andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("09 §4.3: failed (customer absent) then corrected to delivered (P5: no retry); another refused whole "
            + "then received back on its return receipt (P7a: each failure opens its case at once); OTHER "
            + "needs a note; an outcome before the handover is refused; an order on credit, delivered, owes what it pays "
            + "after delivery")
    void outcomesPerShipment() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID task = pickedTask(order);
        UUID first = ship(task, true, 1);
        UUID second = ship(task, false, 1);
        // Not handed over yet: on no trip, so no delivery to record (P5).
        outcome(first, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_NOT_ON_TRIP"));
        String load = vehicle(first, second).path("loadId").asText();
        scan(load, labels(first).getFirst()).andExpect(status().isOk());
        scan(load, labels(second).getFirst()).andExpect(status().isOk());
        handOver(load).andExpect(status().isOk());

        outcome(first, "{\"outcome\":\"DELIVERY_FAILED\"}").andExpect(status().isBadRequest());
        outcome(first, "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"OTHER\"}")
                .andExpect(status().isBadRequest());
        outcome(first, "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"CUSTOMER_ABSENT\",\"note\":"
                + "\"gate locked, private note\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipment.failureReason").value("CUSTOMER_ABSENT"));
        // P7c (owner 12/12/2026, 17 BR-42, GT-9): a failed delivery puts no hold on the order - it follows its
        // shipments, and the failure case alone holds later batches back.
        assertThat(statusOf(order)).as("one failed, one still out: SHIPPED, not held").isEqualTo(OrderStatus.SHIPPED);
        outcome(second, "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"REFUSED\"}").andExpect(status().isOk());
        // P9 (17 §5.1, GT-34): a failed delivery is no order status - still SHIPPED; the customer reads the failure
        // from the shipments (deliveryState).
        assertThat(statusOf(order)).as("both failed, nothing else out").isEqualTo(OrderStatus.SHIPPED);
        String view = as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.deliveryState").value("DELIVERY_FAILED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(view).contains("CUSTOMER_ABSENT").doesNotContain("private note");

        // P5: no redelivery on the spot - a failure is recorded once; the warehouse manager corrects it (P6).
        outcome(first, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHIPMENT_ALREADY_SETTLED"));
        // P7a (17 §4.15 step 62): each failure opened its case at once; the one corrected away closes as corrected.
        assertThat(caseOf(second)).containsEntry("status", "OPEN").containsEntry("legacy", false);
        oc(body(post(BASE + "/shipments/" + first + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERED\",\"reason\":\"delivered after all\"}")).andExpect(status().isOk());
        assertThat(caseOf(first)).containsEntry("status", "CANCELLED")
                .containsEntry("closed_reason", "OUTCOME_CORRECTED");
        // P7a (03 §4.2, 09 §5): nobody records "RETURNED" by hand any more - the old body is no delivery record...
        as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/shipments/" + second + "/delivery-outcome"),
                "{\"outcome\":\"RETURNED\"}")).andExpect(status().isBadRequest());
        // ...the confirmed return receipt is what makes the refused shipment RETURNED.
        receivedBack(second);
        assertThat(shipmentRow(second)).containsEntry("status", "RETURNED");
        outcome(second, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isConflict());
        Await.until("the return receipt attached to the refused shipment's case", ASYNC,
                () -> caseOf(second).get("receipt_id") != null);
        OrderSummary after = orders.findById(order.orderId()).orElseThrow();
        assertThat(after.lifecycle().shipments()).extracting(s -> s.status().name())
                .containsExactlyInAnyOrder("DELIVERED", "RETURNED");
        assertThat(after.status()).as("one delivered, one back and its case still OPEN: its units owed again, not "
                + "held (P7c)").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(caseOf(second)).containsEntry("status", "OPEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_hold WHERE order_id = ? AND reason = "
                + "'DELIVERY_FAILED'", Long.class, order.orderId())).as("no DELIVERY_FAILED hold row").isZero();

        OrderSummary credit = order(Plan.AFTER_DELIVERY, 2, 1_000_000);
        UUID creditShipment = ship(pickedTask(credit), false, 2);
        String creditLoad = vehicle(creditShipment).path("loadId").asText();
        scan(creditLoad, labels(creditShipment).getFirst()).andExpect(status().isOk());
        handOver(creditLoad).andExpect(status().isOk());
        assertThat(afterDelivery(credit).get("status")).as("left unpaid, nothing due yet").isEqualTo("NOT_DUE");
        outcome(creditShipment, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isOk());
        awaitDueAfterDelivery(credit);
        as(accountant, "ACCOUNTANT", get("/api/v1/installments?customerId=" + customer + "&status=DUE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].orderId").value(org.hamcrest.Matchers.hasItem(
                        credit.orderId().toString())));
    }

    @Test
    @DisplayName("two dispatchers: scanning the same load at once both land; signing at once hands over once")
    void twoDispatchersOnOneLoad() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID shipment = ship(pickedTask(order), false, 1, 1);
        List<String> parcels = labels(shipment);
        String load = vehicle(shipment).path("loadId").asText();

        // Tokens are minted first: the mocked decoder is stubbed per token and Mockito stubbing is not thread-safe.
        String first = token(dispatcher, "WAREHOUSE_STAFF");
        String second = token(secondDispatcher, "WAREHOUSE_STAFF");
        List<Integer> scans = race(() -> withToken(first, body(post(BASE + "/loads/" + load + "/scans"), "{\"scanId\":\""
                + UUID.randomUUID() + "\",\"packageCode\":\"" + parcels.get(0) + "\"}")), () -> withToken(second,
                body(post(BASE + "/loads/" + load + "/scans"), "{\"scanId\":\"" + UUID.randomUUID()
                        + "\",\"packageCode\":\"" + parcels.get(1) + "\"}")));
        assertThat(scans).containsOnly(200);
        long version = version(load);
        assertThat(version(load)).isEqualTo(version);
        dispatch(get(BASE + "/loads/" + load)).andExpect(jsonPath("$.data.loadedPackageCount").value(2));
        String sign = "{\"version\":" + version + ",\"carrierRepresentative\":\"Tai\",\"vehiclePlate\":\"51C\","
                + "\"signed\":true}";
        String third = token(dispatcher, "WAREHOUSE_STAFF");
        String fourth = token(secondDispatcher, "WAREHOUSE_STAFF");
        List<Integer> signatures = race(() -> withToken(third, body(post(BASE + "/loads/" + load + "/handover"), sign)),
                () -> withToken(fourth, body(post(BASE + "/loads/" + load + "/handover"), sign)));
        assertThat(signatures).containsOnly(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.shipment_event WHERE shipment_id = ? AND "
                + "status = 'HANDED_OVER'", Long.class, shipment)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_shipment WHERE id = ?", Long.class,
                shipment)).isEqualTo(1L);
        // Two plans claiming one shipment at once (one wins, the other 409): LoadPlanIntegrationTest, BR-09.
    }

    @Test
    @DisplayName("an order cancelled between packing and the handover: refused by the order (packed, decision "
            + "2026-10-17); were it cancelled, its shipment leaves the vehicle's manifest, its parcel on board stays "
            + "locked until it is unloaded, and the signature goes without it")
    void cancelledBetweenPackingAndHandover() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID shipment = ship(pickedTask(order), false, 2);
        OrderSummary other = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID stays = ship(pickedTask(other), false, 2);
        String load = vehicle(shipment, stays).path("loadId").asText();
        String doomed = labels(shipment).getFirst();
        scan(load, doomed).andExpect(status().isOk());
        scan(load, labels(stays).getFirst()).andExpect(status().isOk());

        assertThat(code(catchThrowable(() -> WithCurrentUser.run(TestUsers.admin(), DataScope.ALL,
                () -> orders.cancel(order.orderId(), new CancelOrderCommand(CancellationReasonCode.CUSTOMER_REQUEST,
                        "too late", null, null)))))).isEqualTo(ErrorCode.ORDER_NOT_CANCELLABLE);

        // The fulfillment side of a cancellation (data written before the rule, or a future path): the shipment
        // waiting for dispatch is cancelled and leaves the manifest; its parcel is to be unloaded before the vehicle
        // leaves, and nothing else takes it meanwhile.
        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderCancelled(order.orderId(), order.orderNumber(),
                customer, "PACKED", "OTHER", "test", BigDecimal.ZERO, BigDecimal.ZERO, "VND", coordinator,
                Instant.now(), BigDecimal.ZERO)));
        Await.until("the shipment cancelled", ASYNC, () -> "CANCELLED".equals(shipmentRow(shipment).get("status")));
        dispatch(get(BASE + "/loads/" + load)).andExpect(jsonPath("$.data.shipmentCount").value(1))
                .andExpect(jsonPath("$.data.loadedPackageCount").value(1))
                .andExpect(jsonPath("$.data.pendingUnloads.length()").value(1));
        scan(load, doomed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_UNLOAD_PENDING"));
        handOver(load).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_UNLOAD_PENDING"));
        dispatch(body(post(BASE + "/loads/" + load + "/unloads"), "{\"packageCode\":\"" + doomed + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pendingUnloads.length()").value(0));
        scan(load, doomed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACKAGE_NOT_READY"));
        handOver(load).andExpect(status().isOk()).andExpect(jsonPath("$.data.shipmentCount").value(1));
        assertThat(shipmentRow(stays)).containsEntry("status", "HANDED_OVER");
        assertThat(shipmentRow(shipment)).containsEntry("status", "CANCELLED");
    }

    // ---- review of G4-2a -----------------------------------------------------------------------------

    @Test
    @DisplayName("review #1: parcels packed before they recorded contents (V20261021000300 shapes) leave as the whole "
            + "order - marked so - and their outcomes take the whole-order path; the customer sees one shipment; the "
            + "order on credit, delivered, owes what it pays after delivery")
    void parcelsWithoutContentsLeaveAsTheWholeOrder() throws Exception {
        OrderSummary order = order(Plan.AFTER_DELIVERY, 2, 1_000_000);
        UUID shipment = ship(pickedTask(order), false, 2);
        // What V20261021000300 made of a pack completed by the old flow: a sealed parcel with no recorded contents.
        tx.executeWithoutResult(t -> jdbc.update("DELETE FROM fulfillment.package_line WHERE package_id IN "
                + "(SELECT id FROM fulfillment.package WHERE shipment_id = ?)", shipment));
        String load = vehicle(shipment).path("loadId").asText();
        scan(load, labels(shipment).getFirst()).andExpect(status().isOk());
        handOver(load).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT whole_order_handover FROM fulfillment.shipment WHERE id = ?",
                Boolean.class, shipment)).isTrue();
        OrderSummary shipped = orders.findById(order.orderId()).orElseThrow();
        assertThat(shipped.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipped.lifecycle().shipments()).isEmpty();
        as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipments.length()").value(1))
                .andExpect(jsonPath("$.data.shipments[0].shipmentId").doesNotExist())
                .andExpect(jsonPath("$.data.shipments[0].status").value("HANDED_OVER"));

        outcome(shipment, "{\"outcome\":\"DELIVERY_FAILED\",\"failureReason\":\"CUSTOMER_ABSENT\"}")
                .andExpect(status().isOk());
        // P7c (owner 12/12/2026, BR-42): no hold at a failed delivery. P9 (17 §5.1, GT-34): nor an order status - the
        // whole order stays SHIPPED and keeps no failure of its own, so the one shipment it shows the customer (read
        // from the order) still reads as handed over; the failure is the fulfillment shipment's.
        assertThat(statusOf(order)).isEqualTo(OrderStatus.SHIPPED);
        as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipments[0].status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.data.shipments[0].failureReason").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM fulfillment.shipment WHERE id = ?", String.class,
                shipment)).isEqualTo("CUSTOMER_ABSENT");
        // P5: recorded once; the delivery that followed is the warehouse manager's correction.
        oc(body(post(BASE + "/shipments/" + shipment + "/delivery-outcome-correction"),
                "{\"outcome\":\"DELIVERED\",\"reason\":\"delivered after all\"}")).andExpect(status().isOk());
        assertThat(statusOf(order)).isEqualTo(OrderStatus.DELIVERED);
        awaitDueAfterDelivery(order);
        assertThat(afterDelivery(order).get("amount")).isEqualTo(2_000_000L);
        as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipments[0].status").value("DELIVERED"));
    }

    @Test
    @DisplayName("review #3: L1 {O1, O2} and L2 {O2, O1} signed at once - no deadlock, both orders shipped")
    void crossedLoadsDoNotDeadlock() throws Exception {
        OrderSummary o1 = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        OrderSummary o2 = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID t1 = pickedTask(o1);
        UUID t2 = pickedTask(o2);
        UUID o1a = ship(t1, true, 1);
        UUID o2a = ship(t2, true, 1);
        UUID o1b = ship(t1, false, 1);
        UUID o2b = ship(t2, false, 1);
        String l1 = vehicle(o1a, o2b).path("loadId").asText();
        String l2 = vehicle(o2a, o1b).path("loadId").asText();
        for (UUID s : List.of(o1a, o2b)) {
            scan(l1, labels(s).getFirst()).andExpect(status().isOk());
        }
        for (UUID s : List.of(o2a, o1b)) {
            scan(l2, labels(s).getFirst()).andExpect(status().isOk());
        }
        String sign = "{\"version\":%d,\"carrierRepresentative\":\"Tai\",\"vehiclePlate\":\"51C\",\"signed\":true}";
        String a = token(dispatcher, "WAREHOUSE_STAFF");
        String b = token(secondDispatcher, "WAREHOUSE_STAFF");
        String body1 = sign.formatted(version(l1));
        String body2 = sign.formatted(version(l2));
        List<Integer> signed = race(() -> withToken(a, body(post(BASE + "/loads/" + l1 + "/handover"), body1)),
                () -> withToken(b, body(post(BASE + "/loads/" + l2 + "/handover"), body2)));
        assertThat(signed).containsOnly(200);
        assertThat(statusOf(o1)).isEqualTo(OrderStatus.SHIPPED);
        assertThat(statusOf(o2)).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("review: a scan without scanId is accepted (one is made); two load plans created with one requestId at "
            + "once both answer the same plan")
    void scanIdOptionalAndConcurrentPlanReplays() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID shipment = ship(pickedTask(order), false, 2);
        String create = planBody(UUID.randomUUID(), shipment);
        String a = token(dispatcher, "WAREHOUSE_STAFF");
        String b = token(secondDispatcher, "WAREHOUSE_STAFF");
        List<String> plans = race(() -> created(a, create), () -> created(b, create));
        assertThat(plans).allSatisfy(r -> assertThat(r).startsWith("201:"));
        assertThat(plans.get(0)).isEqualTo(plans.get(1));
        String load = loading(confirmed(plans.getFirst().substring(4))).path("loadId").asText();
        dispatch(body(post(BASE + "/loads/" + load + "/scans"), "{\"packageCode\":\"" + labels(shipment).getFirst()
                + "\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.loadedPackageCount").value(1));
        dispatch(body(post(BASE + "/loads/" + load + "/scans"), "{\"packageCode\":\"" + labels(shipment).getFirst()
                + "\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.loadedPackageCount").value(1));
    }

    @Test
    @DisplayName("FE #61: SYSTEM_ADMIN passes every role gate (load plan, assignment and unassignment of the vehicle "
            + "and driver (XR-2), document pack and handover, outcome); shipments carry their task (label reprint)")
    void systemAdminAndShipmentContext() throws Exception {
        UUID admin = staff("SYSTEM_ADMIN");
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID task = pickedTask(order);
        UUID shipment = ship(task, false, 2);
        as(admin, "SYSTEM_ADMIN", get(BASE + "/shipments/" + shipment)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shipment.taskId").value(task.toString()));
        JsonNode plan = data(as(admin, "SYSTEM_ADMIN", body(post(PLANS), planBody(UUID.randomUUID(), shipment)))
                .andExpect(status().isCreated()));
        String planId = plan.path("loadPlanId").asText();
        for (String step : List.of("/calculation", "/confirmation")) {
            plan = data(as(admin, "SYSTEM_ADMIN", body(post(PLANS + "/" + planId + step), "{\"expectedVersion\":"
                    + plan.path("version").asLong() + "}")).andExpect(status().isOk()));
        }
        assertThat(plan.path("vehicles")).hasSize(1);
        String loadId = plan.path("vehicles").get(0).path("load").path("loadId").asText();
        JsonNode assigned = assign(admin, "SYSTEM_ADMIN", loadId);
        assertThat(assigned.path("shipments").get(0).path("taskId").asText()).isEqualTo(task.toString());
        as(admin, "SYSTEM_ADMIN", body(post(BASE + "/loads/" + loadId + "/unassignment"), "{\"reason\":\"test\","
                + "\"version\":" + version(loadId) + "}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PLANNED"));
        assign(admin, "SYSTEM_ADMIN", loadId);
        HandoverFlow.confirm(r -> as(admin, "SYSTEM_ADMIN", r), BASE + "/loads", loadId)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISPATCHED"));
        as(admin, "SYSTEM_ADMIN", body(post(BASE + "/shipments/" + shipment + "/delivery-outcome"),
                "{\"outcome\":\"DELIVERED\"}")).andExpect(status().isOk());
        dispatch(get(BASE + "/shipments?orderId=" + order.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].taskId").value(task.toString()));
        assertThat(statusOf(order)).isEqualTo(OrderStatus.DELIVERED);
    }

    @Test
    @DisplayName("09 §4.2 step 6, BR-42, BR-49 (XR-2): nothing is booked outside the system - the trip, its code made "
            + "at plan confirmation (BR-24) and no waybill number, is given a vehicle and a driver of its warehouse: "
            + "both required; the form offers them; a vehicle of another type or a driver of another warehouse is not "
            + "eligible; a stale version is refused; a vehicle or driver on another trip is busy, naming it; unassigned "
            + "with a reason, the trip is PLANNED again and its history keeps both; another warehouse's staff cannot")
    void assigningTheCompanysVehicleAndDriver() throws Exception {
        UUID shipment = ship(pickedTask(order(Plan.PAID_ON_SIGNING, 2, 1_000_000)), false, 2);
        String loadId = plannedVehicle(shipment);
        String loads = BASE + "/loads/" + loadId;
        JsonNode planned = data(dispatch(get(loads)).andExpect(status().isOk()));
        String code = planned.path("code").asText();
        assertThat(code).matches(TRIP_CODE);
        assertThat(TripCode.isValid(code)).isTrue();
        assertThat(planned.path("waybillNo").isNull() || planned.path("waybillNo").isMissingNode()).isTrue();
        TripCrews.Crew crew = tx.execute(s -> TripCrews.forTrip(jdbc, loadId));
        long version = version(loadId);

        // Required: the vehicle and the driver.
        dispatch(body(post(loads + "/assignment"), "{\"driverUserId\":\"" + crew.driverUserId() + "\",\"version\":"
                + version + "}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        dispatch(body(post(loads + "/assignment"), "{\"vehicleId\":\"" + crew.vehicleId() + "\",\"version\":"
                + version + "}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        // The form: the plan vehicle's type, the warehouse's vehicles of that type, its drivers - none busy yet.
        JsonNode options = data(dispatch(get(loads + "/assignment-options")).andExpect(status().isOk()));
        assertThat(options.path("vehicleType").path("typeCode").asText()).isEqualTo("TRUCK-5T");
        assertThat(options.path("vehicles")).anySatisfy(v -> {
            assertThat(v.path("vehicleId").asText()).isEqualTo(crew.vehicleId().toString());
            assertThat(v.path("plate").asText()).isEqualTo(crew.plate());
            assertThat(v.hasNonNull("busyLoadCode")).isFalse();
        });
        assertThat(options.path("drivers")).anySatisfy(d -> {
            assertThat(d.path("userId").asText()).isEqualTo(crew.driverUserId().toString());
            assertThat(d.path("name").asText()).isEqualTo(crew.driverName());
        });

        // Not eligible: a vehicle of another type; a driver of another warehouse.
        UUID otherType = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-1T25'",
                UUID.class);
        TripCrews.Crew wrongType = tx.execute(s -> TripCrews.at(jdbc, HCM, otherType));
        TripCrews.Crew elsewhereCrew = tx.execute(s -> TripCrews.at(jdbc, elsewhere, truck5t));
        dispatch(body(post(loads + "/assignment"), TripCrews.body(new TripCrews.Crew(wrongType.vehicleId(),
                wrongType.plate(), crew.driverUserId(), crew.driverName()), version)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_VEHICLE_NOT_ELIGIBLE"));
        dispatch(body(post(loads + "/assignment"), TripCrews.body(new TripCrews.Crew(crew.vehicleId(), crew.plate(),
                elsewhereCrew.driverUserId(), elsewhereCrew.driverName()), version)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_DRIVER_NOT_ELIGIBLE"));
        // A version the dispatcher did not see.
        dispatch(body(post(loads + "/assignment"), TripCrews.body(crew, version + 7)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        // Another warehouse's staff and Sales cannot assign it.
        as(dispatcherElsewhere, "WAREHOUSE_STAFF", body(post(loads + "/assignment"), TripCrews.body(crew, version)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        sales(body(post(loads + "/assignment"), TripCrews.body(crew, version))).andExpect(status().isForbidden());
        assertThat(version(loadId)).as("nothing refused changed the trip").isEqualTo(version);

        // Assigned: the plate and the driver's name and phone copied onto the trip (q2), the note kept.
        JsonNode assigned = data(dispatch(body(post(loads + "/assignment"), "{\"vehicleId\":\"" + crew.vehicleId()
                + "\",\"driverUserId\":\"" + crew.driverUserId() + "\",\"note\":\"gate 3\",\"version\":" + version
                + "}")).andExpect(status().isOk()));
        assertThat(assigned.path("status").asText()).isEqualTo("ASSIGNED");
        assertThat(assigned.path("vehiclePlate").asText()).isEqualTo(crew.plate());
        assertThat(assigned.path("driverName").asText()).isEqualTo(crew.driverName());
        assertThat(assigned.path("driverPhone").asText()).isNotBlank();
        assertThat(assigned.path("assignedVehicle").path("vehicleId").asText()).isEqualTo(crew.vehicleId().toString());
        assertThat(assigned.path("assignedDriver").path("userId").asText()).isEqualTo(crew.driverUserId().toString());
        assertThat(assigned.path("assignmentNote").asText()).isEqualTo("gate 3");
        assertThat(assigned.path("assignedByName").asText()).isEqualTo("test-" + dispatcher);
        assertThat(assigned.path("code").asText()).as("the trip keeps its code").isEqualTo(code);
        assertThat(assigned.path("waybillNo").isNull() || assigned.path("waybillNo").isMissingNode()).isTrue();

        // BR-49: one trip at a time - the same vehicle, or the same driver, on another trip is busy, naming it.
        UUID other = ship(pickedTask(order(Plan.PAID_ON_SIGNING, 2, 1_000_000)), false, 2);
        String otherLoad = plannedVehicle(other);
        TripCrews.Crew free = tx.execute(s -> TripCrews.forTrip(jdbc, otherLoad));
        long otherVersion = version(otherLoad);
        dispatch(body(post(BASE + "/loads/" + otherLoad + "/assignment"), TripCrews.body(new TripCrews.Crew(
                crew.vehicleId(), crew.plate(), free.driverUserId(), free.driverName()), otherVersion)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_VEHICLE_BUSY"))
                .andExpect(jsonPath("$.details.loadCode").value(code));
        dispatch(body(post(BASE + "/loads/" + otherLoad + "/assignment"), TripCrews.body(new TripCrews.Crew(
                free.vehicleId(), free.plate(), crew.driverUserId(), crew.driverName()), otherVersion)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("LOAD_DRIVER_BUSY"))
                .andExpect(jsonPath("$.details.loadCode").value(code));
        assertThat(data(dispatch(get(BASE + "/loads/" + otherLoad + "/assignment-options")).andExpect(status().isOk()))
                .path("vehicles")).anySatisfy(v -> {
                    assertThat(v.path("vehicleId").asText()).isEqualTo(crew.vehicleId().toString());
                    assertThat(v.path("busyLoadCode").asText()).isEqualTo(code);
                });

        // Unassigned with a reason (required): PLANNED again, the vehicle and driver free, the history keeps both.
        dispatch(body(post(loads + "/unassignment"), "{\"reason\":\" \",\"version\":" + version(loadId) + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        JsonNode unassigned = data(dispatch(body(post(loads + "/unassignment"), "{\"reason\":\"no driver\","
                + "\"version\":" + version(loadId) + "}")).andExpect(status().isOk()));
        assertThat(unassigned.path("status").asText()).isEqualTo("PLANNED");
        assertThat(unassigned.hasNonNull("assignedVehicle")).isFalse();
        assertThat(unassigned.hasNonNull("vehiclePlate")).isFalse();
        JsonNode history = data(dispatch(get(loads + "/assignments")).andExpect(status().isOk()));
        assertThat(history).hasSize(2);
        assertThat(history.get(0).path("action").asText()).isEqualTo("UNASSIGN");
        assertThat(history.get(0).path("reason").asText()).isEqualTo("no driver");
        assertThat(history.get(0).path("vehiclePlate").asText()).isEqualTo(crew.plate());
        assertThat(history.get(1).path("action").asText()).isEqualTo("ASSIGN");
        assertThat(history.get(1).path("note").asText()).isEqualTo("gate 3");
        assertThat(history.get(1).path("driverName").asText()).isEqualTo(crew.driverName());
        assertThat(history.get(1).path("actedByName").asText()).isEqualTo("test-" + dispatcher);
        // The vehicle is free again: the other trip takes it.
        dispatch(body(post(BASE + "/loads/" + otherLoad + "/assignment"), TripCrews.body(new TripCrews.Crew(
                crew.vehicleId(), crew.plate(), free.driverUserId(), free.driverName()), version(otherLoad))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ASSIGNED"));
    }

    // ---- E2E QA 2026-10-21 ---------------------------------------------------------------------------

    /** {@code cups} of the test customer's cup free at HCM, received long ago: picked first. */
    private void stock(int cups) {
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO inventory.stock_item (id, sku, location_code, lot_number, on_hand, reserved, status, version,
                    created_at, received_at)
                VALUES (?, ?, 'HCM-A02-1-A', ?, 0, 'AVAILABLE', 0, NOW(), NOW() - interval '400 days')""",
                Identifiers.newId(), cup.code(), cups));
    }

    /** Packs, plans, loads and delivers one order on credit: delivered, what it pays after delivery is due. */
    private OrderSummary deliveredOnCredit(long price) throws Exception {
        OrderSummary order = order(Plan.AFTER_DELIVERY, 2, price);
        UUID shipment = ship(pickedTask(order), false, 2);
        String load = vehicle(shipment).path("loadId").asText();
        scan(load, labels(shipment).getFirst()).andExpect(status().isOk());
        handOver(load).andExpect(status().isOk());
        outcome(shipment, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isOk());
        awaitDueAfterDelivery(order);
        return order;
    }

    @Test
    @DisplayName("E2E F1: a pick without its pack row (seeded data) no longer 404s the task list - it reads as packing "
            + "not started, in the list, the PICKING filter and the task itself")
    void aTaskWithoutItsPackRowDoesNotBreakTheList() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID task = UUID.fromString(data(oc(body(post(BASE + "/tasks"), "{\"orderId\":\"" + order.orderId()
                + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated())).path("taskId").asText());
        as(picker, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        Map<String, Object> pack = jdbc.queryForMap("SELECT id, created_at FROM fulfillment.pack WHERE pick_id = ?",
                task);
        tx.executeWithoutResult(s -> jdbc.update("DELETE FROM fulfillment.pack WHERE pick_id = ?", task));
        try {
            for (String query : List.of("", "?status=PICKING", "?size=100")) {
                JsonNode page = data(oc(get(BASE + "/tasks" + query)).andExpect(status().isOk()));
                List<String> packStatuses = new ArrayList<>();
                for (JsonNode item : page.path("items")) {
                    if (item.path("taskId").asText().equals(task.toString())) {
                        packStatuses.add(item.path("packStatus").asText());
                    }
                }
                assertThat(packStatuses).as("the task is listed (%s)", query).containsExactly("PENDING");
            }
            as(picker, "WAREHOUSE_STAFF", get(BASE + "/tasks")).andExpect(status().isOk());
            oc(get(BASE + "/tasks/" + task)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.pickStatus").value("PICKING"))
                    .andExpect(jsonPath("$.data.packStatus").value("PENDING"));
        } finally {
            tx.executeWithoutResult(s -> jdbc.update("INSERT INTO fulfillment.pack (id, pick_id, status, created_at) "
                    + "VALUES (?, ?, 'PENDING', ?)", pack.get("id"), task, pack.get("created_at")));
        }
    }

    @Test
    @DisplayName("E2E: a second cancellation request (the first rejected) closes as EXPIRED, with a note the customer "
            + "reads, when the order is packed - it can no longer be approved; handover and delivery leave it so")
    void aPendingCancellationRequestClosesWhenTheOrderIsPacked() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        String cancel = "/api/v1/orders/" + order.orderId() + "/cancellation";
        String first = data(as(customerUser, "CUSTOMER", body(post(cancel), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}"))
                .andExpect(status().isAccepted())).path("requestId").asText();
        sales(body(post("/api/v1/orders/" + order.orderId() + "/cancellation-requests/" + first + "/rejection"),
                "{\"note\":\"already printed for you\"}")).andExpect(status().isOk());
        String second = data(as(customerUser, "CUSTOMER", body(post(cancel), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}"))
                .andExpect(status().isAccepted())).path("requestId").asText();

        UUID task = pickedTask(order);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.order_cancellation_request WHERE id = ?::uuid",
                String.class, second)).as("still deciding while picked").isEqualTo("PENDING");
        UUID shipment = ship(task, false, 2);
        Map<String, Object> closed = jdbc.queryForMap("SELECT status, decided_by, decided_at, decision_note "
                + "FROM ordering.order_cancellation_request WHERE id = ?::uuid", second);
        assertThat(closed.get("status")).isEqualTo("EXPIRED");
        assertThat(closed.get("decided_by")).isNull();
        assertThat(closed.get("decided_at")).isNotNull();
        assertThat((String) closed.get("decision_note")).contains("PACKED").contains("can no longer be cancelled");
        sales(body(post("/api/v1/orders/" + order.orderId() + "/cancellation-requests/" + second + "/approval"), "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ORDER_CANCELLATION_REQUEST_NOT_PENDING"));

        String load = vehicle(shipment).path("loadId").asText();
        scan(load, labels(shipment).getFirst()).andExpect(status().isOk());
        handOver(load).andExpect(status().isOk());
        outcome(shipment, "{\"outcome\":\"DELIVERED\"}").andExpect(status().isOk());
        as(customerUser, "CUSTOMER", get("/api/v1/orders/me/" + order.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancellationRequest.status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.cancellationRequest.decisionNote").value(
                        org.hamcrest.Matchers.containsString("can no longer be cancelled")));
        assertThat(jdbc.queryForList("SELECT status FROM ordering.order_cancellation_request WHERE order_id = ? "
                + "ORDER BY requested_at", String.class, order.orderId())).containsExactly("REJECTED", "EXPIRED");
    }

    @Test
    @DisplayName("E2E: a request still pending when staff cancel the order closes as EXPIRED; an approved one stays "
            + "APPROVED (the approval is saved before the cancellation that closes pending ones)")
    void cancellingTheOrderClosesAPendingRequestButNotTheApprovedOne() throws Exception {
        OrderSummary approved = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        String request = data(as(customerUser, "CUSTOMER", body(post("/api/v1/orders/" + approved.orderId()
                + "/cancellation"), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}")).andExpect(status().isAccepted()))
                .path("requestId").asText();
        sales(body(post("/api/v1/orders/" + approved.orderId() + "/cancellation-requests/" + request + "/approval"), "{}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.order_cancellation_request WHERE id = ?::uuid",
                String.class, request)).isEqualTo("APPROVED");

        OrderSummary cancelled = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        String pending = data(as(customerUser, "CUSTOMER", body(post("/api/v1/orders/" + cancelled.orderId()
                + "/cancellation"), "{\"reasonCode\":\"CUSTOMER_REQUEST\"}")).andExpect(status().isAccepted()))
                .path("requestId").asText();
        sales(body(post("/api/v1/orders/" + cancelled.orderId() + "/admin-cancellation"),
                "{\"reasonCode\":\"OUT_OF_STOCK\"}")).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT status, decision_note FROM ordering.order_cancellation_request "
                + "WHERE id = ?::uuid", pending)).containsEntry("status", "EXPIRED")
                .containsEntry("decision_note", "Closed: the order was cancelled.");
    }

    @Test
    @DisplayName("E2E (was GET /receivables?orderId=, 4B-10): GET /installments?orderId= returns that order's "
            + "installments only; the accountant reads them, a customer does not")
    void installmentsFilterByOrder() throws Exception {
        OrderSummary one = deliveredOnCredit(1_000_000);
        OrderSummary two = deliveredOnCredit(2_000_000);
        JsonNode page = data(as(accountant, "ACCOUNTANT", get("/api/v1/installments?orderId=" + one.orderId()))
                .andExpect(status().isOk()));
        assertThat(page.path("items")).hasSize(1);
        assertThat(page.path("items").get(0).path("orderId").asText()).isEqualTo(one.orderId().toString());
        as(accountant, "ACCOUNTANT", get("/api/v1/installments?orderId=" + two.orderId() + "&customerId=" + customer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].orderId").value(two.orderId().toString()));
        as(accountant, "ACCOUNTANT", get("/api/v1/installments?orderId=" + UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(0));
        as(accountant, "ACCOUNTANT", get("/api/v1/installments?orderId=not-a-uuid")).andExpect(status().isBadRequest());
        as(customerUser, "CUSTOMER", get("/api/v1/installments?orderId=" + one.orderId()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("E2E: packing-queue rows carry their status (the value the status filter matches): PENDING until a "
            + "packer takes the order, PACKING after")
    void packingQueueRowsCarryTheirStatus() throws Exception {
        OrderSummary order = order(Plan.PAID_ON_SIGNING, 2, 1_000_000);
        UUID task = pickedTask(order);
        java.util.function.Function<String, JsonNode> row = query -> {
            try {
                for (JsonNode item : data(as(picker, "WAREHOUSE_STAFF", get(BASE + "/packing-queue?size=100" + query))
                        .andExpect(status().isOk())).path("items")) {
                    if (item.path("taskId").asText().equals(task.toString())) {
                        return item;
                    }
                }
                return null;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        assertThat(row.apply("").path("status").asText()).isEqualTo("PENDING");
        assertThat(row.apply("").path("packStatus").asText()).isEqualTo("PENDING");
        as(picker, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/packing-start")).andExpect(status().isOk());
        assertThat(row.apply("&status=PACKING").path("status").asText()).isEqualTo("PACKING");
        assertThat(row.apply("&status=PENDING")).isNull();
    }

    private String created(String token, String plan) throws Exception {
        var response = mvc.perform(body(post(PLANS), plan).header("Authorization", token)).andReturn().getResponse();
        return response.getStatus() + ":" + json.readTree(response.getContentAsString()).path("data")
                .path("loadPlanId").asText();
    }

    private int withToken(String token, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", token)).andReturn().getResponse().getStatus();
    }

    @SafeVarargs
    private static <T> List<T> race(Callable<T>... calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.length);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
