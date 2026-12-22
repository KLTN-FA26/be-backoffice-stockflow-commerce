package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.security.DataScope;
import com.stockflow.contracts.OrderReduced;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.MoveReference;
import com.stockflow.inventory.api.ReclassifyStockPackagesCommand;
import com.stockflow.inventory.api.StockAdjustmentReason;
import com.stockflow.inventory.api.StockDisposition;
import com.stockflow.inventory.internal.domain.AdjustmentDirection;
import com.stockflow.inventory.internal.service.StockOperations;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.order.internal.service.ShippingWarehouseService;
import com.stockflow.order.internal.service.ShortfallCardService;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.support.Await;
import com.stockflow.support.ConfirmedDesigns;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.OutcomeEvidenceUploads;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TripCrews;
import com.stockflow.support.WarehousePrints;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Giao thiếu N thùng" cards end to end (P7b, P7c; kltn-docs 17 §4.6 step 20, §4.16 steps 68-74, §5.5, §5.8, BR-40,
 * BR-41; GT-12, GT-18 ... GT-28, GT-43; contract P7-api-contract C, P8-api-contract "Thay đổi 14/12/2026"), through the
 * driver app, the real filter chain, the release, the pick, the carton check, the load plan and the handover: the card
 * is drawn from the driver's delivery with exceptions on its own; at or under the contract's tolerance it is answered
 * REDUCE, above it it waits for Sales (or the day passes and REDUCE is pre-selected); Sales choose and carry it out in
 * one step - the customer only reads it (GT-43). A reduction takes the missing cartons off what the order owes - the
 * order and its batch are delivered - and is final; a make-up delivers them on a shipment of the old batch, on its own
 * or with the next batch, and the order is delivered once that shipment is. A correction of the delivery supersedes the
 * card, and never gives back what was reduced.
 *
 * <p>Fixtures are {@link FailureCaseIntegrationTest}'s (the trip as the driver finds it), kept here so the classes can
 * change apart. Its own context, hence its own database.</p>
 */
@DisplayName("Shortfall cards, reductions and make-up deliveries (P7b, P7c; 17 §4.16, §5.8)")
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S", "stockflow.test.context=shortfall-cards",
        "stockflow.upload-inspection.enabled=false"})
class ShortfallCardIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    /** The demo customer's own account (DemoData.CUSTOMER_ID): the owner who chooses on the portal. */
    private static final UUID CUSTOMER_USER = UUID.fromString("82c2b7d7-c0ae-51e1-4414-23e2e625febb");
    private static final String ORDERS = "/api/v1/orders";
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PLANS = BASE + "/load-plans";
    private static final String LOADS = BASE + "/loads";
    private static final String PRODUCTION = "/api/v1/production-orders";
    private static final String TRIPS = "/api/v1/driver/trips";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.stockflow.common.storage.StagedUploads staged;
    @Autowired com.stockflow.common.storage.FileTransfers transfers;
    @Autowired com.stockflow.common.storage.FileStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired RecordedEvents.Recorder recorded;
    @Autowired ProductionOrderService productionOrders;
    @Autowired ShippingWarehouseService shippingWarehouses;
    @Autowired GoodsReceipts receipts;
    @Autowired InventoryService inventory;
    @Autowired StockOperations operations;
    @Autowired com.stockflow.inventory.internal.service.CycleCounts cycleCounts;

    private UUID manager;
    private UUID picker;
    private UUID dispatcher;
    private UUID sales;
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
        // An 8-tonne box (7 400 x 2 350 x 2 300 mm) carries the twelve 2 150 x 950 x 900 mm cartons a test ships at most
        // on one vehicle; a 5-tonne one carries eight, and the plan would split a ten-carton shipment over two (BR-56).
        truck8t = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-8T'", UUID.class);
        confirmedOrders = new ConfirmedOrders(context);
        // The test's own cup, so the stock it ships and makes up is nobody else's.
        cup = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID, DemoData.SKU_STOCKED, 2);
        CartonStationSupport.giveCartonsASize(tx, jdbc, cup.sku());
    }

    // ---- scenarios ---------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("GT-18, GT-28, BR-40: 1 of 10 cartons refused under a 10% tolerance - the card is drawn ANSWERED, REDUCE "
            + "(UNDER_THRESHOLD); the order waits SHIPPED, its batch IN_DELIVERY; carried out, the reduction (OrderReduced) "
            + "settles the carton - the order DELIVERED, the batch DELIVERED; GT-43: final - another choice is refused, "
            + "and so is a correction giving the carton back")
    void underTheThresholdReducedIsFinal() throws Exception {
        Out out = arrived(10);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 10);
        deliverWithRefused(out, 1);

        JsonNode card = awaitCard(orderId, "ANSWERED");
        assertThat(card.path("choice").asText()).isEqualTo("REDUCE");
        assertThat(card.path("choiceSource").asText()).isEqualTo("UNDER_THRESHOLD");
        assertThat(card.path("aboveThreshold").asBoolean()).isFalse();
        assertThat(card.path("thresholdPercent").asInt()).isEqualTo(10);
        assertThat(card.path("thresholdCartons").asInt()).as("10% of 10 cartons, rounded down").isEqualTo(1);
        assertThat(card.path("missingCartons").asInt()).isEqualTo(1);
        assertThat(card.path("lines")).singleElement().satisfies(line -> {
            assertThat(line.path("shipmentCartons").asInt()).isEqualTo(10);
            assertThat(line.path("receivedCartons").asInt()).isEqualTo(9);
            assertThat(line.path("reasons").toString()).contains("WRONG_ITEM");
        });
        assertThat(orderStatus(orderId)).as("BR-40: delivered with exceptions, not delivered").isEqualTo("SHIPPED");
        assertThat(batchStates(orderId)).containsExactly("IN_DELIVERY");

        // GT-43: an answered card is carried out as it is - another direction is refused.
        execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHORTFALL_CARD_NOT_ACTIONABLE"));

        UUID cardId = UUID.fromString(card.path("cardId").asText());
        JsonNode executed = data(execute(orderId, card, "\"choice\":\"REDUCE\"").andExpect(status().isOk()));
        assertThat(executed.path("status").asText()).isEqualTo("EXECUTED");
        assertThat(executed.path("choiceSource").asText()).as("the threshold chose it").isEqualTo("UNDER_THRESHOLD");
        UUID reductionId = UUID.fromString(executed.path("reductionId").asText());
        assertThat(recorded.matching(OrderReduced.class, e -> e.reductionId().equals(reductionId))).singleElement()
                .satisfies(e -> {
                    assertThat(e.sourceId()).isEqualTo(cardId);
                    assertThat(e.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(1));
                });
        assertThat(orderStatus(orderId)).as("every carton received or reduced (17 §4.6 step 20)")
                .isEqualTo("DELIVERED");
        assertThat(batchStates(orderId)).containsExactly("DELIVERED");
        assertThat(settled(out.shipment())).containsEntry("reduced", 1).containsEntry("made_up", 0);
        assertThat(jdbc.queryForObject("SELECT quantity FROM ordering.order_line WHERE order_id = ?", Integer.class,
                orderId)).as("the lines keep their counts").isEqualTo(10 * cup.unitsPerCarton());
        assertThat(executed.hasNonNull("reductionReversedAt")).isFalse();

        // GT-43: the reduction is final - carried out once, and a correction giving the carton back is refused.
        execute(orderId, executed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHORTFALL_CARD_NOT_ACTIONABLE"));
        correct(out, 10, "khách nhận đủ 10 thùng").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHORTFALL_REDUCTION_IN_PLACE"));
        assertThat(orderStatus(orderId)).isEqualTo("DELIVERED");
        assertThat(settled(out.shipment())).containsEntry("reduced", 1);
    }

    @Test
    @DisplayName("§5.8: above the threshold the card is SENT; a correction finding one more carton refused SUPERSEDES "
            + "it; past the day to choose REDUCE is pre-selected (EXPIRED) and Sales carry it out; a correction "
            + "giving the cartons back is refused - a reduction is final (SHORTFALL_REDUCTION_IN_PLACE, GT-43)")
    void supersededThenExpiredThenReduced() throws Exception {
        Out out = arrived(3);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 1);
        JsonNode first = awaitCard(orderId, "SENT");
        assertThat(first.path("aboveThreshold").asBoolean()).isTrue();
        assertThat(first.path("chooseDueOn").asText()).as("GT-19: the delivery day + the contract's 7 days")
                .isEqualTo(LocalDate.parse(first.path("deliveredOn").asText()).plusDays(7).toString());
        assertThat(options(first)).containsEntry("MAKE_UP_SEPARATE", true).containsEntry("REDUCE", true)
                .containsEntry("MAKE_UP_WITH_NEXT_BATCH", false);

        correct(out, 1, "thêm 1 thùng sai hàng").andExpect(status().isOk());
        Await.until("the card redrawn", ASYNC, () -> cardRows(orderId).size() == 2);
        JsonNode cards = cards(orderId);
        assertThat(cards.get(0).path("status").asText()).isEqualTo("SUPERSEDED");
        JsonNode second = cards.get(1);
        assertThat(second.path("status").asText()).isEqualTo("SENT");
        assertThat(second.path("missingCartons").asInt()).isEqualTo(2);
        assertThat(second.path("chooseDueOn").asText()).as("still from the delivery day")
                .isEqualTo(first.path("chooseDueOn").asText());

        UUID cardId = UUID.fromString(second.path("cardId").asText());
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_shortfall_card SET choose_due_on = current_date - 2 WHERE id = ?",
                    cardId);
        });
        context.getBean(ShortfallCardService.class).expireOverdue();
        JsonNode expired = cards(orderId).get(1);
        assertThat(expired.path("status").asText()).isEqualTo("ANSWERED");
        assertThat(expired.path("choice").asText()).isEqualTo("REDUCE");
        assertThat(expired.path("choiceSource").asText()).isEqualTo("EXPIRED");

        JsonNode executed = data(execute(orderId, expired).andExpect(status().isOk()));
        assertThat(orderStatus(orderId)).isEqualTo("DELIVERED");
        assertThat(settled(out.shipment())).containsEntry("reduced", 2);
        correct(out, 3, "khách nhận đủ").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SHORTFALL_REDUCTION_IN_PLACE"));
        assertThat(executed.path("status").asText()).isEqualTo("EXECUTED");
        assertThat(orderStatus(orderId)).as("the refused correction changed nothing").isEqualTo("DELIVERED");
    }

    @Test
    @DisplayName("GT-20, GT-43, step 74: Sales choose a separate make-up and carry it out in one step (the customer only "
            + "reads the card) - the carton owed again (PARTIALLY_FULFILLED) and held at the warehouse; released on "
            + "its own, picked as a second pick of the old batch, checked, planned, handed over (the card names the "
            + "shipment) and delivered - the order and its batch DELIVERED")
    void aSeparateMakeUpIsDelivered() throws Exception {
        Out out = arrived(2);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 1);
        JsonNode card = awaitCard(orderId, "SENT");
        UUID cardId = UUID.fromString(card.path("cardId").asText());

        // GT-43: the customer reads the card and no longer chooses on it.
        JsonNode theirs = data(customer(get(ORDERS + "/me/" + orderId + "/shortfall-cards")).andExpect(status().isOk()));
        assertThat(theirs).singleElement().satisfies(c -> assertThat(c.path("status").asText()).isEqualTo("SENT"));
        customer(body(post(ORDERS + "/me/" + orderId + "/shortfall-cards/" + cardId + "/choice"),
                "{\"choice\":\"REDUCE\",\"version\":" + card.path("version").asLong() + "}"))
                .andExpect(status().is4xxClientError());
        assertThat(cardRow(cardId)).containsEntry("status", "SENT");
        // A card waiting for Sales is carried out with a direction; a batch only with the next batch.
        execute(orderId, card).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\",\"targetBatchId\":\"" + UUID.randomUUID() + "\"")
                .andExpect(status().isBadRequest());

        // 17 §4.16 step 74: the carton comes from the SKU's stock at the shipping warehouse.
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cup.unitsPerCarton());
        JsonNode executed = data(execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"")
                .andExpect(status().isOk()));
        assertThat(executed.path("status").asText()).isEqualTo("EXECUTED");
        assertThat(executed.path("choice").asText()).isEqualTo("MAKE_UP_SEPARATE");
        assertThat(executed.path("choiceSource").asText()).isEqualTo("SALES");
        assertThat(executed.path("chosenByName").asText()).as("who chose: the Sales user").isNotBlank();
        assertThat(executed.path("chosenAt").asText()).isEqualTo(executed.path("executedAt").asText());
        // Null fields are left out of the JSON (spring.jackson.default-property-inclusion: non_null): absent, not null.
        assertThat(executed.hasNonNull("makeUpShipmentId")).as("named once handed over").isFalse();
        assertThat(executed.hasNonNull("makeUpReleasedAt")).as("released by the release").isFalse();
        assertThat(orderStatus(orderId)).as("the carton is owed again").isEqualTo("PARTIALLY_FULFILLED");
        assertThat(settled(out.shipment())).containsEntry("made_up", 1).containsEntry("reduced", 0);
        assertThat(heldForCard(cardId)).as("held from the warehouse's stock").isEqualTo(cup.unitsPerCarton());

        OrderSummary released = release(orderId);
        assertThat(released.status().name()).isEqualTo("PARTIALLY_FULFILLED");
        assertThat(cardRow(cardId).get("make_up_released_at")).isNotNull();
        assertThat(releaseRefused(orderId)).as("nothing more of the order until the make-up is handed over")
                .isEqualTo("SHORTFALL_MAKE_UP_IN_FLIGHT");

        UUID makeUpShipment = packed(orderId);
        assertThat(jdbc.queryForObject("SELECT make_up_card_id FROM fulfillment.pick p JOIN fulfillment.pack k "
                + "ON k.pick_id = p.id JOIN fulfillment.shipment s ON s.pack_id = k.id WHERE s.id = ?", UUID.class,
                makeUpShipment)).as("a second pick of the old batch, for the card").isEqualTo(cardId);
        Out again = arrivedOnTrip(makeUpShipment);
        assertThat(cardRow(cardId).get("make_up_shipment_id")).isEqualTo(makeUpShipment);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                makeUpShipment)).as("a shipment of the old batch").isEqualTo(jdbc.queryForObject(
                "SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class, out.shipment()));
        assertThat(orderStatus(orderId)).isEqualTo("SHIPPED");
        assertThat(batchStates(orderId)).as("the old batch waits for its make-up").containsExactly("IN_DELIVERY");

        record(again, "{\"result\":\"DELIVERED\",\"version\":$version,\"podUploadIds\":[" + file() + "]}")
                .andExpect(status().isOk());
        assertThat(orderStatus(orderId)).as("every carton received or made up").isEqualTo("DELIVERED");
        assertThat(batchStates(orderId)).containsExactly("DELIVERED");
        JsonNode done = cards(orderId).get(0);
        assertThat(done.path("makeUpShipmentId").asText()).isEqualTo(makeUpShipment.toString());
        assertThat(done.path("makeUpShipmentCode").asText()).isNotBlank();
    }

    @Test
    @DisplayName("GT-12, step 74: a make-up with the next batch rides with batch 2 - carried out it waits; the release "
            + "of batch 2 releases it in the same step; the make-up is picked first, on its own pick of batch 1")
    void aMakeUpRidesWithTheNextBatch() throws Exception {
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), 4 * cup.unitsPerCarton());
        ConfirmedOrders.Signed signed = confirmedOrders.signedInBatches(DemoData.CUSTOMER_ID, 2,
                ConfirmedOrders.Line.cartons(cup, 4, 6_000_000));
        UUID orderId = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, manager).orderId();
        List<UUID> batches = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        assertThat(batches).hasSize(2);
        tolerance(orderId, 0);
        Out out = arrivedOnTrip(packed(orderId));
        deliverWithRefused(out, 1);
        JsonNode card = awaitCard(orderId, "SENT");
        assertThat(options(card)).containsEntry("MAKE_UP_WITH_NEXT_BATCH", true);
        UUID cardId = UUID.fromString(card.path("cardId").asText());
        JsonNode nextBatch = null;
        for (JsonNode option : card.path("options")) {
            if ("MAKE_UP_WITH_NEXT_BATCH".equals(option.path("choice").asText())) {
                nextBatch = option;
            }
        }
        assertThat(nextBatch).isNotNull();
        assertThat(nextBatch.path("targetBatchSeq").asInt()).isEqualTo(2);
        assertThat(nextBatch.path("targetBatchId").asText()).isEqualTo(batches.get(1).toString());
        // GT-43: Sales name the batch the option names - none, or another, is refused.
        execute(orderId, card, "\"choice\":\"MAKE_UP_WITH_NEXT_BATCH\"").andExpect(status().isBadRequest());
        execute(orderId, card, "\"choice\":\"MAKE_UP_WITH_NEXT_BATCH\",\"targetBatchId\":\"" + batches.get(0) + "\"")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("DELIVERY_BATCH_NOT_NEXT"));

        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cup.unitsPerCarton());
        JsonNode executed = data(execute(orderId, card, "\"choice\":\"MAKE_UP_WITH_NEXT_BATCH\",\"targetBatchId\":\""
                + batches.get(1) + "\"").andExpect(status().isOk()));
        assertThat(executed.path("choiceSource").asText()).isEqualTo("SALES");
        assertThat(executed.path("makeUpTravelsWithBatchSeq").asInt()).isEqualTo(2);
        assertThat(cardRow(cardId)).containsEntry("make_up_travels_with_batch_id", batches.get(1));
        assertThat(cardRow(cardId).get("make_up_released_at")).as("it waits for batch 2").isNull();

        release(orderId);
        assertThat(jdbc.queryForList("SELECT delivery_batch_id FROM ordering.delivery_batch_release WHERE order_id = ? "
                + "ORDER BY seq", UUID.class, orderId)).containsExactlyElementsOf(batches);
        assertThat(cardRow(cardId).get("make_up_released_at")).as("in the same release as batch 2")
                .isEqualTo(jdbc.queryForObject("SELECT released_at FROM ordering.delivery_batch_release "
                        + "WHERE order_id = ? AND delivery_batch_id = ?", java.sql.Timestamp.class, orderId,
                        batches.get(1)));

        UUID makeUpShipment = packed(orderId);
        assertThat(jdbc.queryForMap("SELECT p.make_up_card_id, p.delivery_batch_id FROM fulfillment.pick p "
                + "JOIN fulfillment.pack k ON k.pick_id = p.id JOIN fulfillment.shipment s ON s.pack_id = k.id "
                + "WHERE s.id = ?", makeUpShipment)).containsEntry("make_up_card_id", cardId)
                .containsEntry("delivery_batch_id", batches.get(0));
    }

    @Test
    @DisplayName("owner 22/12/2026: at a warehouse with two workshops the make-up of 2 missing cartons is not drawn up by "
            + "the system - the coordinator is told and draws it up by hand, a carton at each; one cancelled is drawn up "
            + "again, and never more than is missing")
    void aMakeUpWaitsForTheCoordinatorToChooseTheWorkshop() throws Exception {
        UUID coordinator = staff("PRODUCTION_COORDINATOR");
        printable(cup.sku());
        Out out = arrived(3);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 2);
        JsonNode card = awaitCard(orderId, "SENT");
        UUID cardId = UUID.fromString(card.path("cardId").asText());
        UUID first = WarehousePrints.workshopOf(jdbc, HCM);
        UUID second = tx.execute(s -> WarehousePrints.another(jdbc, HCM, "Xưởng " + cardId, "SCREEN"));
        try {
            execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isOk());
            Await.until("the coordinator told", ASYNC, () -> jdbc.queryForObject("SELECT count(*) FROM "
                    + "notification.user_notification WHERE recipient_id = ? AND dedupe_key LIKE ?", Long.class, coordinator,
                    "make-up-production:" + cardId + ":%") == 1);
            assertThat(makeUpOrders(cardId)).as("the system chooses no workshop").isEmpty();

            UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
            assertThat(data(as(coordinator, "PRODUCTION_COORDINATOR", get(PRODUCTION + "/workshop-options")
                    .param("cardId", cardId.toString())).andExpect(status().isOk())))
                    .anySatisfy(o -> assertThat(o.path("workshopId").asText()).isEqualTo(second.toString()))
                    .allSatisfy(o -> assertThat(o.path("lines").get(0).path("lackingCartons").asInt()).isEqualTo(2));
            makeUp(coordinator, cardId, null, line, 2).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("WORKSHOP_CHOICE_REQUIRED"));
            makeUp(coordinator, cardId, second, line, 3).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_EXCEEDS_SHORTAGE"));
            JsonNode one = data(makeUp(coordinator, cardId, second, line, 1).andExpect(status().isCreated()));
            assertThat(one.path("workshopId").asText()).isEqualTo(second.toString());
            makeUp(coordinator, cardId, first, line, 2).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_EXCEEDS_SHORTAGE"));
            makeUp(coordinator, cardId, first, line, 1).andExpect(status().isCreated());
            makeUp(coordinator, cardId, first, line, 1).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));

            as(coordinator, "PRODUCTION_COORDINATOR", body(post(PRODUCTION + "/" + one.path("id").asText()
                    + "/cancellation"), "{\"version\":" + one.path("version").asLong() + ",\"reason\":\"Máy hỏng\"}"))
                    .andExpect(status().isOk());
            makeUp(coordinator, cardId, first, line, 1).andExpect(status().isCreated());
            assertThat(makeUpOrders(cardId)).containsExactlyInAnyOrder("CANCELLED", "DRAFT", "DRAFT");
        } finally {
            // The demo warehouse is every test's: it has one workshop in use again.
            tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.workshop SET status = 'INACTIVE' WHERE id = ?",
                    second));
        }
    }

    @Test
    @DisplayName("owner 22/12/2026: a make-up's 2 cartons printed and received, one written off as damaged - the coordinator "
            + "draws up that one again and no more; not while the cartons wait to be put away, nor before the write-off is "
            + "approved, whatever other carton of the SKU was damaged meanwhile")
    void aDamagedCartonOfAMakeUpIsPrintedAgain() throws Exception {
        UUID coordinator = staff("PRODUCTION_COORDINATOR");
        printable(cup.sku());
        Out out = arrived(3);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 2);
        JsonNode card = awaitCard(orderId, "SENT");
        UUID cardId = UUID.fromString(card.path("cardId").asText());
        execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isOk());
        Await.until("the make-up's production order drawn up", ASYNC, () -> makeUpOrders(cardId).size() == 1);
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);

        List<String> made = scoped(() -> received(cardId, 2, coordinator));
        CustomerSkuRows.stock(jdbc, tx, cup.sku(), cup.unitsPerCarton());
        String another = jdbc.queryForObject("SELECT p.lpn FROM inventory.stock_package p JOIN inventory.inventory_items i "
                + "ON i.id = p.inventory_item_id WHERE i.sku = ? AND p.stock_status = 'AVAILABLE'", String.class, cup.sku());
        scoped(() -> operations.approve(writeOff(another), manager));
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));

        scoped(() -> putAway(made));
        assertThat(heldForCard(cardId)).as("both cartons held for the make-up").isEqualTo(2L * cup.unitsPerCarton());
        UUID pending = scoped(() -> writeOff(made.getFirst()));
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));
        scoped(() -> operations.approve(pending, manager));
        Await.until("the hold the damaged carton covered given up", ASYNC,
                () -> heldForCard(cardId) == cup.unitsPerCarton());

        makeUp(coordinator, cardId, null, line, 2).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_EXCEEDS_SHORTAGE"));
        JsonNode again = data(makeUp(coordinator, cardId, null, line, 1).andExpect(status().isCreated()));
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));

        // Printed again, received and put away: the make-up holds its two cartons and leaves.
        scoped(() -> putAway(received(cardId, 1, coordinator)));
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.production_order WHERE id = ?", String.class,
                UUID.fromString(again.path("id").asText()))).isEqualTo("RECEIVED");
        assertThat(heldForCard(cardId)).isEqualTo(2L * cup.unitsPerCarton());
        release(orderId);
        assertThat(cardRow(cardId).get("make_up_released_at")).isNotNull();
    }

    @Test
    @DisplayName("issue #689: a make-up's carton found damaged at the check station after the release is printed again, kept "
            + "for the make-up and picked in its place - twice over; the make-up ships, comes short again, and its own "
            + "shortfall is made up the same way")
    void aCartonDamagedAfterTheReleaseIsPrintedAgainAsOftenAsItTakes() throws Exception {
        UUID coordinator = staff("PRODUCTION_COORDINATOR");
        printable(cup.sku());
        Out out = arrived(3);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 2);
        JsonNode card = awaitCard(orderId, "SENT");
        UUID cardId = UUID.fromString(card.path("cardId").asText());
        execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isOk());
        Await.until("the make-up's production order drawn up", ASYNC, () -> makeUpOrders(cardId).size() == 1);
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
        scoped(() -> putAway(received(cardId, 2, coordinator)));
        release(orderId);
        UUID task = task(orderId);
        pickOpen(task);
        CartonStationSupport.startAndScanAll(this::packer, jdbc, task);

        for (int round = 1; round <= 2; round++) {
            String damaged = CartonStationSupport.pickedLpns(jdbc, task).getLast();
            UUID removed = jdbc.queryForObject("SELECT id FROM fulfillment.pick_line WHERE pick_id = ? AND lpn = ?",
                    UUID.class, task, damaged);
            packer(body(post(BASE + "/tasks/" + task + "/cartons/" + damaged + "/removal"), "{\"note\":\"móp góc\"}"))
                    .andExpect(status().isOk());
            assertThat(orderStatus(orderId)).as("round %d: held for the carton", round).isEqualTo("ON_HOLD");
            reallocate(task, removed).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("INSUFFICIENT_STOCK"));
            makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));

            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + removed + "/put-back"),
                    "{\"locationCode\":\"HCM-QC01\",\"lpn\":\"" + damaged + "\"}")).andExpect(status().isOk());
            scoped(() -> operations.approve(writeOff(damaged), manager));
            makeUp(coordinator, cardId, null, line, 2).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_EXCEEDS_SHORTAGE"));
            makeUp(coordinator, cardId, null, line, 1).andExpect(status().isCreated());
            scoped(() -> putAway(received(cardId, 1, coordinator)));
            assertThat(inventory.availableToPromise(new Sku(cup.sku()))).as("no other order takes it").isZero();
            makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));

            assertThat(data(reallocate(task, removed).andExpect(status().isOk()))).hasSize(1);
            assertThat(orderStatus(orderId)).as("round %d: replaced, the hold lifted", round).isNotEqualTo("ON_HOLD");
            pickOpen(task);
        }
        assertThat(makeUpOrders(cardId)).containsExactly("RECEIVED", "RECEIVED", "RECEIVED");

        // Shipped, and one of its two cartons refused in turn: a card of its own, made up again.
        CartonStationSupport.labelAll(this::packer, jdbc, task);
        UUID makeUpShipment = UUID.fromString(CartonStationSupport.completeOnly(this::packer, json, task, null)
                .path("shipmentId").asText());
        Out again = arrivedOnTrip(makeUpShipment);
        assertThat(cardRow(cardId).get("make_up_shipment_id")).isEqualTo(makeUpShipment);
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOT_ALLOWED"));
        deliverWithRefused(again, 1);
        Await.until("the make-up's own card", ASYNC, () -> cardRows(orderId).size() == 2);
        JsonNode second = cards(orderId).get(1);
        UUID secondId = UUID.fromString(second.path("cardId").asText());
        assertThat(second.path("missingCartons").asInt()).isEqualTo(1);
        execute(orderId, second, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isOk());
        Await.until("its production order drawn up", ASYNC, () -> makeUpOrders(secondId).size() == 1);
        scoped(() -> putAway(received(secondId, 1, coordinator)));
        release(orderId);
        record(arrivedOnTrip(packed(orderId)), "{\"result\":\"DELIVERED\",\"version\":$version,\"podUploadIds\":["
                + file() + "]}").andExpect(status().isOk());
        assertThat(orderStatus(orderId)).as("three cartons sold, three received in the end").isEqualTo("DELIVERED");
    }

    @Test
    @DisplayName("issue #690: a make-up's carton lost at the warehouse is printed again once the coordinator says why it will "
            + "not be found; lost again after the release - the picker does not find it, the count neither - it takes a new "
            + "note, and the replacement ships")
    void aLostCartonIsPrintedAgainOnceTheCoordinatorConfirms() throws Exception {
        UUID coordinator = staff("PRODUCTION_COORDINATOR");
        printable(cup.sku());
        Out out = arrived(2);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 1);
        JsonNode card = awaitCard(orderId, "SENT");
        UUID cardId = UUID.fromString(card.path("cardId").asText());
        execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isOk());
        Await.until("the make-up's production order drawn up", ASYNC, () -> makeUpOrders(cardId).size() == 1);
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
        List<String> made = scoped(() -> received(cardId, 1, coordinator));
        scoped(() -> putAway(made));

        scoped(() -> operations.approve(writeOff(made.getFirst(), StockAdjustmentReason.LOST), manager));
        Await.until("the coordinator told", ASYNC, () -> told(coordinator, cardId) == 1);
        JsonNode option = data(as(coordinator, "PRODUCTION_COORDINATOR", get(PRODUCTION + "/workshop-options")
                .param("cardId", cardId.toString())).andExpect(status().isOk())).get(0).path("lines").get(0);
        assertThat(option.path("lackingCartons").asInt()).isEqualTo(1);
        assertThat(option.path("lostCartons").asInt()).isEqualTo(1);
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("MAKE_UP_LOST_CARTONS_NOTE_REQUIRED"));
        makeUp(coordinator, cardId, null, line, 1, "  ").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("MAKE_UP_LOST_CARTONS_NOTE_REQUIRED"));
        JsonNode again = data(makeUp(coordinator, cardId, null, line, 1, "Đã tìm cả kho hai lần")
                .andExpect(status().isCreated()));
        assertThat(again.path("lostCartonsNote").asText()).isEqualTo("Đã tìm cả kho hai lần");
        // Cancelled and drawn up again: what was confirmed stays confirmed.
        as(coordinator, "PRODUCTION_COORDINATOR", body(post(PRODUCTION + "/" + again.path("id").asText()
                + "/cancellation"), "{\"version\":" + again.path("version").asLong() + ",\"reason\":\"Máy hỏng\"}"))
                .andExpect(status().isOk());
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isCreated());
        scoped(() -> putAway(received(cardId, 1, coordinator)));
        release(orderId);

        UUID task = task(orderId);
        Map<String, Object> pick = jdbc.queryForMap("SELECT id, lpn, location_code FROM fulfillment.pick_line "
                + "WHERE pick_id = ? AND status = 'OPEN'", task);
        String beforeTheHold = orderStatus(orderId);
        packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + pick.get("id") + "/short"), "{\"locationCode\":\""
                + pick.get("location_code") + "\",\"reason\":\"NOT_FOUND\"}")).andExpect(status().isOk());
        assertThat(orderStatus(orderId)).isEqualTo("ON_HOLD");
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRODUCTION_ORDER_NOTHING_SHORT"));
        countedMissing((String) pick.get("lpn"));
        Await.until("the coordinator told again", ASYNC, () -> told(coordinator, cardId) == 2);
        makeUp(coordinator, cardId, null, line, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("MAKE_UP_LOST_CARTONS_NOTE_REQUIRED"));
        makeUp(coordinator, cardId, null, line, 1, "Kiểm kê không thấy, đã tìm lại").andExpect(status().isCreated());
        scoped(() -> putAway(received(cardId, 1, coordinator)));
        reallocate(task, (UUID) pick.get("id")).andExpect(status().isOk());
        assertThat(orderStatus(orderId)).as("replaced, the hold lifted").isEqualTo(beforeTheHold);
        pickOpen(task);
        assertThat(arrivedOnTrip(CartonStationSupport.ship(this::packer, jdbc, json, task, null)).shipment())
                .isEqualTo(cardRow(cardId).get("make_up_shipment_id"));
    }

    @Test
    @DisplayName("issue #690: a lost carton found before its replacement is sent - the production order is no longer sent")
    void aLostCartonFoundIsNotPrintedAgain() throws Exception {
        UUID coordinator = staff("PRODUCTION_COORDINATOR");
        printable(cup.sku());
        Out out = arrived(2);
        UUID orderId = orderOf(out.shipment());
        tolerance(orderId, 0);
        deliverWithRefused(out, 1);
        JsonNode card = awaitCard(orderId, "SENT");
        UUID cardId = UUID.fromString(card.path("cardId").asText());
        execute(orderId, card, "\"choice\":\"MAKE_UP_SEPARATE\"").andExpect(status().isOk());
        Await.until("the make-up's production order drawn up", ASYNC, () -> makeUpOrders(cardId).size() == 1);
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
        List<String> made = scoped(() -> received(cardId, 1, coordinator));
        scoped(() -> putAway(made));
        scoped(() -> operations.approve(writeOff(made.getFirst(), StockAdjustmentReason.LOST), manager));
        Await.until("the hold the lost carton covered given up", ASYNC, () -> heldForCard(cardId) == 0);
        makeUp(coordinator, cardId, null, line, 1, "Tìm không ra").andExpect(status().isCreated());

        // Found where it was: what an approved recount posts.
        scoped(() -> operations.approve(operations.requestPackageAdjustment(new StockOperations.PackageAdjustmentRequest(
                made.getFirst(), AdjustmentDirection.RESTOCK, StockAdjustmentReason.FOUND, null, picker)).adjustmentId(),
                manager));
        Throwable refused = catchThrowable(() -> scoped(() -> received(cardId, 1, coordinator)));
        assertThat(refused).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) refused).errorCode().name()).isEqualTo("PRODUCTION_ORDER_EXCEEDS_SHORTAGE");
    }

    private long told(UUID coordinator, UUID cardId) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key LIKE ?", Long.class, coordinator, "make-up-production:" + cardId + ":%");
    }

    private ResultActions reallocate(UUID task, UUID line) throws Exception {
        return as(manager, "WAREHOUSE_MANAGER", post(BASE + "/tasks/" + task + "/pick-lines/" + line + "/reallocation"));
    }

    /** The blind count a short pick asked for: not seen, submitted, its variance approved - the carton is written off. */
    private void countedMissing(String lpn) {
        Map<String, Object> counted = jdbc.queryForMap("SELECT l.id, l.cycle_count_id, p.id AS carton FROM "
                + "inventory.cycle_count_line l JOIN inventory.stock_package p ON p.id = l.stock_package_id "
                + "WHERE p.lpn = ?", lpn);
        UUID count = (UUID) counted.get("cycle_count_id");
        scoped(() -> {
            cycleCounts.count(count, (UUID) counted.get("id"), false, null, picker, false);
            cycleCounts.submit(count, picker, false);
            return operations.approve(jdbc.queryForObject("SELECT id FROM inventory.stock_adjustment "
                    + "WHERE stock_package_id = ? AND status = 'PENDING_APPROVAL'", UUID.class, counted.get("carton")),
                    manager);
        });
    }

    /** The make-up's DRAFT production order sent and its {@code cartons} cartons received, not put away: their LPNs. */
    private List<String> received(UUID cardId, int cartons, UUID coordinator) {
        ProductionOrder draft = productionOrders.detail(jdbc.queryForObject("SELECT id FROM ordering.production_order "
                + "WHERE shortfall_card_id = ? AND status = 'DRAFT'", UUID.class, cardId)).order();
        draft = productionOrders.edit(draft.id(), draft.version(), new ProductionOrder.Draft(draft.needByDate(),
                draft.note(), false, "The customer approved the same print on paper", null));
        ProductionOrder sent = productionOrders.send(draft.id(), draft.version(), coordinator);
        GoodsReceipts.ReceiptView receipt = receipts.createForProductionOrder(new GoodsReceipts.CreateForProductionOrder(
                sent.id(), "DN-" + sent.code(), null), manager);
        receipts.replaceLines(receipt.id(), List.of(GoodsReceipts.NewLine.ofProductionOrderLine(
                sent.lines().getFirst().id(), "HCM-RCV01", ProductionReceivables.newCartons(cartons))));
        return receipts.confirm(receipt.id(), manager).lines().getFirst().packages().stream()
                .map(GoodsReceipts.PackageView::lpn).toList();
    }

    /** The cartons moved to a bin by hand, their putaway tasks closed, and the orders waiting for them topped up. */
    private int putAway(List<String> lpns) {
        Await.until("the putaway tasks opened", ASYNC, () -> jdbc.queryForObject("SELECT count(*) FROM "
                + "warehouse.putaway_task t JOIN inventory.stock_package p ON p.id = t.stock_package_id WHERE p.lpn = ANY (?)",
                Integer.class, (Object) lpns.toArray(new String[0])) == lpns.size());
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE warehouse.putaway_task SET status = 'CANCELLED' WHERE stock_package_id IN (SELECT id FROM "
                    + "inventory.stock_package WHERE lpn = ANY (?))", (Object) lpns.toArray(new String[0]));
            inventory.reclassifyStockPackages(new ReclassifyStockPackagesCommand(lpns, "HCM-B01-1-A",
                    StockDisposition.AVAILABLE, MoveReference.PUTAWAY_TASK, UUID.randomUUID(), manager, "putaway"));
        });
        shippingWarehouses.topUpWaiting(cup.sku());
        return lpns.size();
    }

    /** A write-off of the carton as DAMAGED, asked by the picker and not approved yet; its id. */
    private UUID writeOff(String lpn) {
        return writeOff(lpn, StockAdjustmentReason.DAMAGED);
    }

    private UUID writeOff(String lpn, StockAdjustmentReason reason) {
        return operations.requestPackageAdjustment(new StockOperations.PackageAdjustmentRequest(lpn,
                AdjustmentDirection.WRITE_OFF, reason, null, picker)).adjustmentId();
    }

    private <T> T scoped(java.util.function.Supplier<T> action) {
        return WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, action);
    }

    private List<String> makeUpOrders(UUID cardId) {
        return jdbc.queryForList("SELECT status FROM ordering.production_order WHERE shortfall_card_id = ?",
                String.class, cardId);
    }

    private ResultActions makeUp(UUID coordinator, UUID cardId, UUID workshop, UUID line, int cartons) throws Exception {
        return makeUp(coordinator, cardId, workshop, line, cartons, null);
    }

    private ResultActions makeUp(UUID coordinator, UUID cardId, UUID workshop, UUID line, int cartons, String lostNote)
            throws Exception {
        return as(coordinator, "PRODUCTION_COORDINATOR", body(post(PRODUCTION + "/make-ups"), "{\"cardId\":\"" + cardId
                + "\"," + (workshop == null ? "" : "\"workshopId\":\"" + workshop + "\",")
                + (lostNote == null ? "" : "\"lostCartonsNote\":\"" + lostNote + "\",") + "\"lines\":[{\"orderLineId\":\""
                + line + "\",\"cartons\":" + cartons + "}]}"));
    }

    /** SKU {@code sku} on a design with real print files, so that a production order is drawn up for it. */
    private void printable(String sku) throws Exception {
        ConfirmedDesigns.Design design = ConfirmedDesigns.confirmedFor(storage, jdbc, tx, entityManager,
                DemoData.CUSTOMER_ID, jdbc.queryForObject("SELECT product_id FROM product.customer_skus WHERE sku = ?",
                        UUID.class, sku));
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE product.customer_skus SET design_snapshot_id = ? WHERE sku = ?", design.snapshotId(), sku);
        });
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

    private JsonNode cards(UUID orderId) throws Exception {
        return data(sales(get(ORDERS + "/" + orderId + "/shortfall-cards")).andExpect(status().isOk()));
    }

    private List<Map<String, Object>> cardRows(UUID orderId) {
        return jdbc.queryForList("SELECT id, status FROM ordering.delivery_shortfall_card WHERE order_id = ?", orderId);
    }

    private Map<String, Object> cardRow(UUID cardId) {
        return jdbc.queryForMap("SELECT status, make_up_released_at, make_up_shipment_id, make_up_travels_with_batch_id "
                + "FROM ordering.delivery_shortfall_card WHERE id = ?", cardId);
    }

    /** The order's one card, drawn after the delivery's commit, once it is {@code status}. */
    private JsonNode awaitCard(UUID orderId, String status) throws Exception {
        Await.until("the shortfall card drawn up", ASYNC, () -> cardRows(orderId).stream()
                .anyMatch(row -> status.equals(row.get("status"))));
        JsonNode all = cards(orderId);
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    private ResultActions execute(UUID orderId, JsonNode card) throws Exception {
        return execute(orderId, card, null);
    }

    /** GT-43: Sales choose and carry out in one step; {@code fields} the JSON fields beside the version, if any. */
    private ResultActions execute(UUID orderId, JsonNode card, String fields) throws Exception {
        return sales(body(post(ORDERS + "/" + orderId + "/shortfall-cards/" + card.path("cardId").asText()
                + "/execution"), "{\"version\":" + card.path("version").asLong()
                + (fields == null ? "" : "," + fields) + "}"));
    }

    private static Map<String, Boolean> options(JsonNode card) {
        Map<String, Boolean> offered = new java.util.HashMap<>();
        card.path("options").forEach(o -> offered.put(o.path("choice").asText(), o.path("available").asBoolean()));
        return offered;
    }

    /** The cartons reduced and made up on the shipment's one line (V20270401000800). */
    private Map<String, Object> settled(UUID shipment) {
        return jdbc.queryForMap("SELECT reduced_cartons AS reduced, made_up_cartons AS made_up "
                + "FROM ordering.order_shipment_line WHERE shipment_id = ?", shipment);
    }

    private long heldForCard(UUID cardId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.cartons * r.units_per_carton), 0) FROM "
                + "ordering.delivery_shortfall_card_hold h JOIN inventory.stock_reservation r ON r.id = h.reservation_id "
                + "WHERE h.card_id = ? AND r.status = 'HELD'", Long.class, cardId);
    }

    private List<String> batchStates(UUID orderId) throws Exception {
        List<String> states = new ArrayList<>();
        data(sales(get(ORDERS + "/" + orderId + "/delivery-batches")).andExpect(status().isOk())).path("batches")
                .forEach(batch -> states.add(batch.path("state").asText()));
        return states;
    }

    private String orderStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class, orderId);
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
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(cup, cartons, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, manager);
        return arrivedOnTrip(packed(order.orderId()));
    }

    /** The order's next task - a batch, or a make-up - picked and checked: its one shipment. */
    private UUID packed(UUID orderId) throws Exception {
        UUID task = task(orderId);
        pickOpen(task);
        return CartonStationSupport.ship(this::packer, jdbc, json, task, null);
    }

    /** The order's next task, assigned and started. */
    private UUID task(UUID orderId) throws Exception {
        UUID task = UUID.fromString(data(as(manager, "WAREHOUSE_MANAGER", body(post(BASE + "/tasks"),
                "{\"orderId\":\"" + orderId + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated())).path("taskId").asText());
        packer(post(BASE + "/tasks/" + task + "/picking-start")).andExpect(status().isOk());
        return task;
    }

    /** Every open line of the task picked by its LPN, and its picking completed. */
    private void pickOpen(UUID task) throws Exception {
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ? AND status = 'OPEN'",
                task)) {
            packer(body(post(BASE + "/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan")
                            + "\"}")).andExpect(status().isOk());
        }
        packer(post(BASE + "/tasks/" + task + "/picking-completion")).andExpect(status().isOk());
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
