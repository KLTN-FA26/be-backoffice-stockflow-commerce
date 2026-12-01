package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ThreadStatements;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Booking a vehicle by hand against its trip's budget, and the freight overrun reviews (VC-11, VC-12; HOP-DONG-API
 * §1.9, §1.10, F1, F3-F10), through the real filter chain, permission aspect, locks and database. The numbers are those
 * of §1.10: one carton budgeted 1 760 000 makes a trip of 1 760 000; at a 10 % threshold the limit is 1 936 000. (A
 * carton of the cup fills a 1.25 t truck's room: two cartons are two vehicles, each budgeted for its own carton.)
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S",
        "stockflow.test.context=freight-booking",
        "stockflow.fulfillment.ahamove.mode=fake",
        "stockflow.security.secrets.key=",
        "stockflow.upload-inspection.enabled=false",
        "stockflow.fulfillment.carrier-booking-sweep-interval=PT24H", ThreadStatements.PROPERTY})
class FreightBookingIntegrationTest extends FreightBookingSupport {

    private static final String PER_CARTON = "1760000";

    private String trip() throws Exception {
        return budgetedLoad(1, PER_CARTON);
    }

    private long notices(UUID recipient, String dedupeKey) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key = ?", Long.class, recipient, dedupeKey);
    }

    @Test
    @DisplayName("§1.10: under the threshold the booking goes through and records the price, the trip budget, its "
            + "status and the threshold; the same booking with a new price replaces it")
    void underTheThresholdBooksAndRecords() throws Exception {
        String loadId = trip();

        bookByHand(loadId, "1935999").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VEHICLE_BOOKED"))
                .andExpect(jsonPath("$.data.bookedPrice").value(1935999))
                .andExpect(jsonPath("$.data.bookedPriceSource").value("DISPATCHER"))
                .andExpect(jsonPath("$.data.freightBudget").value(1760000))
                .andExpect(jsonPath("$.data.freightBudgetStatus").value("FULL"));
        Map<String, Object> row = bookedPrice(loadId);
        assertThat(number(row.get("booked_price"))).isEqualByComparingTo("1935999");
        assertThat(number(row.get("overrun_threshold_percent"))).isEqualByComparingTo("10");
        assertThat(row.get("booked_price_vat")).isNull();
        assertThat(row.get("overrun_review_id")).isNull();

        bookByHand(loadId, "1800000").andExpect(status().isOk()).andExpect(jsonPath("$.data.bookedPrice").value(1800000));
        assertThat(number(bookedPrice(loadId).get("booked_price"))).isEqualByComparingTo("1800000");
    }

    @Test
    @DisplayName("§1.10: equality at the threshold blocks - 409 FREIGHT_OVERRUN_APPROVAL_REQUIRED with the price, the "
            + "budget, the overrun and the threshold; nothing is booked; a missing or fractional price is 400")
    void atTheThresholdNeedsApproval() throws Exception {
        String loadId = trip();

        bookByHand(loadId, "1936000").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_APPROVAL_REQUIRED"))
                .andExpect(jsonPath("$.fieldErrors[?(@.field == 'price')].message").value("1936000"))
                .andExpect(jsonPath("$.fieldErrors[?(@.field == 'budget')].message").value("1760000"))
                .andExpect(jsonPath("$.fieldErrors[?(@.field == 'overrunPercent')].message").value("10.00"))
                .andExpect(jsonPath("$.fieldErrors[?(@.field == 'thresholdPercent')].message").value("10"));
        assertThat(bookedPrice(loadId).get("status")).isEqualTo("PLANNED");
        assertThat(bookedPrice(loadId).get("booked_price")).isNull();

        bookByHand(loadId, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("agreedPrice"));
        bookByHand(loadId, "1500000.5").andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("request → approve → book: the approvers are told, not the requester; the approval covers the same "
            + "carrier and budget up to its price, a re-book replaces the price, a cancelled booking keeps it in the "
            + "history and clears the load, and the approval still covers the trip booked again (O-11)")
    void requestApproveBook() throws Exception {
        String loadId = trip();

        JsonNode review = data(ask(loadId, manual, "2300000", "Mưa bão, chỉ còn xe này").andExpect(status().isCreated()));
        assertThat(review.path("status").asText()).isEqualTo("REQUESTED");
        assertThat(review.path("overrunPercent").decimalValue()).isEqualByComparingTo("30.68");
        assertThat(review.path("approvalLimit").decimalValue()).isEqualByComparingTo("1936000");
        assertThat(review.path("priceSource").asText()).isEqualTo("DISPATCHER");
        assertThat(review.path("orders")).hasSize(1);
        String requested = "freight-overrun:" + review.path("id").asText() + ":requested";
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(notices(salesManager, requested)).isEqualTo(1));
        assertThat(notices(dispatcher, requested)).as("the requester is not an approver").isZero();

        ask(loadId, manual, "2400000", "again").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_REVIEW_PENDING"));
        bookByHand(loadId, "2300000").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_APPROVAL_REQUIRED"));
        assertThat(data(dispatch(get(LOADS + "/" + loadId + "/freight-budget")).andExpect(status().isOk()))
                .path("pendingReview").path("id").asText()).isEqualTo(review.path("id").asText());

        JsonNode approved = approve(review);
        assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.path("usable").asBoolean()).isTrue();
        String decided = "freight-overrun:" + review.path("id").asText() + ":decided";
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(notices(dispatcher, decided)).isEqualTo(1));

        bookByHand(loadId, "2400000").andExpect(status().isConflict());   // above the approved price
        bookByHand(loadId, "2300000").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overrunReviewId").value(review.path("id").asText()));
        bookByHand(loadId, "2000000").andExpect(status().isOk()).andExpect(jsonPath("$.data.bookedPrice").value(2000000));

        cancelBooking(loadId).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PLANNED"))
                .andExpect(jsonPath("$.data.bookedPrice").doesNotExist());
        assertThat(bookedPrice(loadId).get("booked_price")).isNull();
        Map<String, Object> kept = jdbc.queryForMap("SELECT booked_price, booked_price_source, freight_budget FROM "
                + "fulfillment.load_booking_cancellation WHERE load_id = ?::uuid", loadId);
        assertThat(number(kept.get("booked_price"))).isEqualByComparingTo("2000000");
        assertThat(kept.get("booked_price_source")).isEqualTo("DISPATCHER");
        assertThat(number(kept.get("freight_budget"))).isEqualByComparingTo("1760000");

        bookByHand(loadId, "2300000").andExpect(status().isOk());
        JsonNode budget = data(dispatch(get(LOADS + "/" + loadId + "/freight-budget")).andExpect(status().isOk()));
        assertThat(budget.path("freightBudget").decimalValue()).isEqualByComparingTo("1760000");
        assertThat(budget.path("budgetStatus").asText()).isEqualTo("FULL");
        assertThat(budget.path("cartons").asInt()).isEqualTo(1);
        assertThat(budget.path("approvedReviews")).hasSize(1);
    }

    @Test
    @DisplayName("the goods on the vehicle changed: the approval no longer covers the trip, a new one is needed")
    void changedGoodsNeedANewApproval() throws Exception {
        String loadId = trip();
        approve(data(ask(loadId, manual, "2300000", "Xe hiếm").andExpect(status().isCreated())));
        UUID orderId = jdbc.queryForObject("""
                SELECT s.order_id FROM fulfillment.dispatch_load_shipment ds
                  JOIN fulfillment.shipment s ON s.id = ds.shipment_id WHERE ds.load_id = ?::uuid AND ds.active""",
                UUID.class, loadId);
        budget(orderId, "1600000");   // the trip is now budgeted 1 600 000

        bookByHand(loadId, "2300000").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_APPROVAL_REQUIRED"));
        JsonNode budget = data(dispatch(get(LOADS + "/" + loadId + "/freight-budget")).andExpect(status().isOk()));
        assertThat(budget.path("approvedReviews")).isEmpty();
        ask(loadId, manual, "2300000", "Hàng đổi, xin lại").andExpect(status().isCreated());
    }

    @Test
    @DisplayName("rejected with its reason on the request; the requester is told by a system notice that never copies "
            + "the typed reason (review fix 2026-12-01); the booking stays refused; asking again is a new review")
    void rejectThenAskAgain() throws Exception {
        String loadId = trip();
        JsonNode review = data(ask(loadId, manual, "2300000", "Mưa").andExpect(status().isCreated()));

        manager(body(post(REVIEWS + "/" + review.path("id").asText() + "/rejection"), "{\"version\":"
                + review.path("version").asLong() + "}")).andExpect(status().isBadRequest());
        JsonNode rejected = data(manager(body(post(REVIEWS + "/" + review.path("id").asText() + "/rejection"),
                "{\"version\":" + review.path("version").asLong() + ",\"reason\":\"Đặt hãng khác rẻ hơn\"}"))
                .andExpect(status().isOk()));
        assertThat(rejected.path("status").asText()).isEqualTo("REJECTED");
        assertThat(rejected.path("decisionNote").asText()).isEqualTo("Đặt hãng khác rẻ hơn");
        String decided = "freight-overrun:" + review.path("id").asText() + ":decided";
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(notices(dispatcher, decided)).isEqualTo(1));
        String notice = jdbc.queryForObject("SELECT body FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key = ?", String.class, dispatcher, decided);
        assertThat(notice).as("Inbox contract: no text a user typed").doesNotContain("Đặt hãng khác rẻ hơn")
                .contains("Lý do xem trên yêu cầu");

        bookByHand(loadId, "2300000").andExpect(status().isConflict());
        JsonNode budget = data(dispatch(get(LOADS + "/" + loadId + "/freight-budget")).andExpect(status().isOk()));
        assertThat(budget.path("lastRejected").path("id").asText()).isEqualTo(review.path("id").asText());
        JsonNode again = data(ask(loadId, manual, "2100000", "Giá mới thấp hơn").andExpect(status().isCreated()));
        assertThat(again.path("id").asText()).isNotEqualTo(review.path("id").asText());
    }

    @Test
    @DisplayName("four eyes: whoever asked does not decide (403 FREIGHT_OVERRUN_REVIEW_SELF), not even an administrator; "
            + "another approver may; a stale version is 409 OPTIMISTIC_LOCK; a withdrawal ends it")
    void fourEyesVersionAndWithdrawal() throws Exception {
        String loadId = trip();
        JsonNode own = data(as(admin, "SYSTEM_ADMIN", body(post(LOADS + "/" + loadId + "/freight-overrun-reviews"),
                "{\"requestId\":\"" + UUID.randomUUID() + "\",\"carrierId\":\"" + manual
                        + "\",\"agreedPrice\":2300000,\"note\":\"Gấp\"}")).andExpect(status().isCreated()));
        as(admin, "SYSTEM_ADMIN", body(post(REVIEWS + "/" + own.path("id").asText() + "/approval"),
                "{\"version\":" + own.path("version").asLong() + "}")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_REVIEW_SELF"));
        manager(body(post(REVIEWS + "/" + own.path("id").asText() + "/approval"),
                "{\"version\":" + (own.path("version").asLong() + 7) + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        JsonNode withdrawn = data(as(otherDispatcher, "WAREHOUSE_STAFF", body(post(REVIEWS + "/"
                + own.path("id").asText() + "/withdrawal"), "{\"version\":" + own.path("version").asLong() + "}"))
                .andExpect(status().isOk()));
        assertThat(withdrawn.path("status").asText()).isEqualTo("WITHDRAWN");
        manager(body(post(REVIEWS + "/" + own.path("id").asText() + "/approval"),
                "{\"version\":" + withdrawn.path("version").asLong() + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_REVIEW_NOT_PENDING"));
        manager(body(post(REVIEWS + "/" + UUID.randomUUID() + "/approval"), "{\"version\":0}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode")
                        .value("FREIGHT_OVERRUN_REVIEW_NOT_FOUND"));
    }

    @Test
    @DisplayName("not asked when not needed: under the threshold, or a trip with no budget - which books by hand at any "
            + "price, recorded with status NONE and no budget")
    void notNeededAndNoBudget() throws Exception {
        String loadId = trip();
        ask(loadId, manual, "1900000", "x").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_NOT_NEEDED"));

        String legacy = plannedLoad(packed(order(1)));
        ask(legacy, manual, "9000000", "x").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_NOT_NEEDED"));
        bookByHand(legacy, "9000000").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.freightBudgetStatus").value("NONE"))
                .andExpect(jsonPath("$.data.freightBudget").doesNotExist());
        Map<String, Object> row = bookedPrice(legacy);
        assertThat(row.get("freight_budget_status")).isEqualTo("NONE");
        assertThat(row.get("freight_budget")).isNull();
        assertThat(number(row.get("booked_price"))).isEqualByComparingTo("9000000");
    }

    @Test
    @DisplayName("the queue: REQUESTED oldest first and its count for the home tile; one request read alone")
    void theQueue() throws Exception {
        String first = trip();
        String second = trip();
        JsonNode a = data(ask(first, manual, "2300000", "một").andExpect(status().isCreated()));
        JsonNode b = data(ask(second, manual, "2300000", "hai").andExpect(status().isCreated()));

        JsonNode page = data(manager(get(REVIEWS).param("status", "REQUESTED").param("size", "200"))
                .andExpect(status().isOk()));
        List<String> ids = page.path("items").findValuesAsText("id");
        assertThat(ids).contains(a.path("id").asText(), b.path("id").asText());
        assertThat(ids.indexOf(a.path("id").asText())).isLessThan(ids.indexOf(b.path("id").asText()));
        assertThat(data(manager(get(REVIEWS).param("status", "REQUESTED").param("page", "0").param("size", "1")))
                .path("totalElements").asLong()).isEqualTo(page.path("totalElements").asLong());
        manager(get(REVIEWS).param("status", "LOST")).andExpect(status().isBadRequest());
        dispatch(get(REVIEWS + "/" + a.path("id").asText())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.loadId").value(first));
    }

    @Test
    @DisplayName("permissions: asking and withdrawing are the dispatcher's, deciding the approver's, reading theirs "
            + "and the dispatcher's; Sales staff hold none of it")
    void permissions() throws Exception {
        String loadId = trip();
        JsonNode review = data(ask(loadId, manual, "2300000", "x").andExpect(status().isCreated()));
        String id = review.path("id").asText();
        String v = "{\"version\":" + review.path("version").asLong() + "}";

        as(salesStaff, "SALES_STAFF", body(post(LOADS + "/" + loadId + "/freight-overrun-reviews"), "{\"requestId\":\""
                + UUID.randomUUID() + "\",\"carrierId\":\"" + manual + "\",\"agreedPrice\":2300000,\"note\":\"x\"}"))
                .andExpect(status().isForbidden());
        manager(get(LOADS + "/" + loadId + "/freight-budget")).andExpect(status().isForbidden());
        dispatch(body(post(REVIEWS + "/" + id + "/approval"), v)).andExpect(status().isForbidden());
        dispatch(body(post(REVIEWS + "/" + id + "/rejection"), "{\"version\":0,\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        manager(body(post(REVIEWS + "/" + id + "/withdrawal"), v)).andExpect(status().isForbidden());
        as(salesStaff, "SALES_STAFF", get(REVIEWS)).andExpect(status().isForbidden());
        as(salesStaff, "SALES_STAFF", get(REVIEWS + "/" + id)).andExpect(status().isForbidden());
        manager(get(REVIEWS + "/" + id)).andExpect(status().isOk());
        dispatch(get(REVIEWS)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("concurrency: two approvers on one request - one decides, the other is refused cleanly")
    void twoApproversAtOnce() throws Exception {
        String loadId = trip();
        JsonNode review = data(ask(loadId, manual, "2300000", "x").andExpect(status().isCreated()));
        String v = "{\"version\":" + review.path("version").asLong() + "}";
        String first = token(salesManager, "SALES_MANAGER");
        String second = token(otherManager, "SALES_MANAGER");
        List<Integer> statuses = race(
                () -> mvc.perform(post(REVIEWS + "/" + review.path("id").asText() + "/approval")
                        .header("Authorization", first)
                        .contentType("application/json").content(v)).andReturn().getResponse().getStatus(),
                () -> mvc.perform(post(REVIEWS + "/" + review.path("id").asText() + "/rejection")
                        .header("Authorization", second)
                        .contentType("application/json").content("{\"version\":" + review.path("version").asLong()
                                + ",\"reason\":\"không\"}")).andReturn().getResponse().getStatus());
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.freight_overrun_review WHERE id = ?::uuid",
                String.class, review.path("id").asText())).isIn("APPROVED", "REJECTED");
    }

    @Test
    @DisplayName("concurrency: an approval racing a booking - the booking sees it whole or not at all; a request racing "
            + "a booking on one load - both answer cleanly, no booking without its covering approval")
    void approvalAndRequestRacingABooking() throws Exception {
        String loadId = trip();
        JsonNode review = data(ask(loadId, manual, "2300000", "x").andExpect(status().isCreated()));
        String v = "{\"version\":" + review.path("version").asLong() + "}";
        String approver = token(salesManager, "SALES_MANAGER");
        String booker = token(dispatcher, "WAREHOUSE_STAFF");
        List<Integer> statuses = race(
                () -> mvc.perform(post(REVIEWS + "/" + review.path("id").asText() + "/approval")
                        .header("Authorization", approver)
                        .contentType("application/json").content(v)).andReturn().getResponse().getStatus(),
                () -> mvc.perform(post(LOADS + "/" + loadId + "/booking")
                        .header("Authorization", booker).contentType("application/json")
                        .content("{\"carrierId\":\"" + manual + "\",\"agreedPrice\":2300000}"))
                        .andReturn().getResponse().getStatus());
        assertThat(statuses.get(0)).isEqualTo(200);
        assertThat(statuses.get(1)).isIn(200, 409);
        Map<String, Object> row = bookedPrice(loadId);
        if (statuses.get(1) == 200) {
            assertThat(row.get("overrun_review_id").toString()).isEqualTo(review.path("id").asText());
        } else {
            assertThat(row.get("booked_price")).isNull();
        }

        String other = trip();
        String asker = token(otherDispatcher, "WAREHOUSE_STAFF");
        String booker2 = token(dispatcher, "WAREHOUSE_STAFF");
        List<Integer> both = race(
                () -> mvc.perform(post(LOADS + "/" + other + "/freight-overrun-reviews")
                        .header("Authorization", asker)
                        .contentType("application/json").content("{\"requestId\":\"" + UUID.randomUUID()
                                + "\",\"carrierId\":\"" + manual + "\",\"agreedPrice\":2300000,\"note\":\"x\"}"))
                        .andReturn().getResponse().getStatus(),
                () -> mvc.perform(post(LOADS + "/" + other + "/booking")
                        .header("Authorization", booker2).contentType("application/json")
                        .content("{\"carrierId\":\"" + manual + "\",\"agreedPrice\":1900000}"))
                        .andReturn().getResponse().getStatus());
        assertThat(both).containsExactly(201, 200);
        assertThat(number(bookedPrice(other).get("booked_price"))).isEqualByComparingTo("1900000");
        assertThat(bookedPrice(other).get("overrun_review_id")).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01: an approval already covering the price refuses a new request (409 "
            + "FREIGHT_OVERRUN_NOT_NEEDED) - the booking goes through on it; a price above it may still be asked")
    void anApprovalAlreadyCoversThePrice() throws Exception {
        String loadId = trip();
        approve(data(ask(loadId, manual, "2300000", "Mưa").andExpect(status().isCreated())));

        ask(loadId, manual, "2300000", "lại").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_NOT_NEEDED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.anyOf(
                        org.hamcrest.Matchers.containsString("đã có duyệt"),
                        org.hamcrest.Matchers.containsString("already covers"))));
        ask(loadId, manual, "2200000", "thấp hơn").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_NOT_NEEDED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.freight_overrun_review WHERE load_id = ?::uuid",
                Long.class, loadId)).isEqualTo(1);
        ask(loadId, manual, "2500000", "cao hơn").andExpect(status().isCreated());
        bookByHand(loadId, "2300000").andExpect(status().isOk());
    }

    @Test
    @DisplayName("review fix 2026-12-01: a trip whose cartons only partly carry a budget (an order of before the change "
            + "on the same vehicle) is not checked - booked at any price, recorded PARTIAL with its budget, the response "
            + "saying the check was skipped; no approval may be asked")
    void aPartialBudgetSkipsTheCheck() throws Exception {
        OrderSummaryPair pair = new OrderSummaryPair(order(1), order(1));
        budget(pair.budgeted().orderId(), PER_CARTON);
        UUID first = packed(pair.budgeted());
        UUID second = packed(pair.legacy());
        // A 5 t truck takes both cartons (a 1.25 t truck takes one): one vehicle, one budgeted carton of two.
        UUID truck5 = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-5T'", UUID.class);
        JsonNode plan = data(dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\""
                + HCM + "\",\"shipmentIds\":" + ids(List.of(first, second)) + ",\"vehicleTypeIds\":[\"" + truck5
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")).andExpect(status().isCreated()));
        plan = step(plan, "/calculation", version(plan));
        plan = step(plan, "/confirmation", version(plan));
        assertThat(plan.path("vehicles")).hasSize(1);
        String loadId = plan.path("vehicles").get(0).path("load").path("loadId").asText();

        JsonNode budget = data(dispatch(get(LOADS + "/" + loadId + "/freight-budget")).andExpect(status().isOk()));
        assertThat(budget.path("budgetStatus").asText()).isEqualTo("PARTIAL");
        assertThat(budget.path("freightCheck").asText()).isEqualTo("SKIPPED_INCOMPLETE_BUDGET");
        assertThat(budget.path("approvalLimit").isNull() || budget.path("approvalLimit").isMissingNode())
                .as("no approval limit unless FULL").isTrue();
        ask(loadId, manual, "9000000", "x").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_NOT_NEEDED"));

        bookByHand(loadId, "9000000").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.freightBudgetStatus").value("PARTIAL"))
                .andExpect(jsonPath("$.data.freightBudget").value(1760000))
                .andExpect(jsonPath("$.data.freightCheck").value("SKIPPED_INCOMPLETE_BUDGET"))
                .andExpect(jsonPath("$.data.overrunReviewId").doesNotExist());
        assertThat(bookedPrice(loadId).get("freight_budget_status")).isEqualTo("PARTIAL");
    }

    private record OrderSummaryPair(com.stockflow.order.api.OrderSummary budgeted,
                                    com.stockflow.order.api.OrderSummary legacy) {
    }

    @Test
    @DisplayName("review fix 2026-12-01: the same booking made again is no change - the budget read back from the "
            + "database (four decimals) equals the one just worked out - so the load is not written again")
    void theSameBookingAgainIsNoChange() throws Exception {
        String loadId = trip();
        bookByHand(loadId, "1900000").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.freightCheck").value("CHECKED"));
        Map<String, Object> before = jdbc.queryForMap("SELECT version, booked_at FROM fulfillment.dispatch_load "
                + "WHERE id = ?::uuid", loadId);

        bookByHand(loadId, "1900000").andExpect(status().isOk());

        Map<String, Object> after = jdbc.queryForMap("SELECT version, booked_at FROM fulfillment.dispatch_load "
                + "WHERE id = ?::uuid", loadId);
        assertThat(after).isEqualTo(before);
    }

    @Test
    @DisplayName("review fix 2026-12-01 (jpa-orm-review): the queue reads in a fixed number of statements - a page of "
            + "three approved requests on three trips costs what a page of one does")
    void theQueueReadsFlat() throws Exception {
        for (int i = 0; i < 3; i++) {
            approve(data(ask(trip(), manual, "2300000", "hàng " + i).andExpect(status().isCreated())));
        }
        queuePage(1);   // warm the caches the first read fills
        long one = queuePage(1);
        long three = queuePage(3);
        assertThat(three).as("statements for a page of 3 against a page of 1").isEqualTo(one);
    }

    /** The statements this thread runs for a page of {@code size} approved requests. */
    private long queuePage(int size) throws Exception {
        String auth = token(salesManager, "SALES_MANAGER");
        ThreadStatements.reset();
        mvc.perform(get(REVIEWS).param("status", "APPROVED").param("size", String.valueOf(size))
                .header("Authorization", auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(size));
        return ThreadStatements.count();
    }

    private static List<Integer> race(Callable<Integer> first, Callable<Integer> second) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (Callable<Integer> call : List.of(first, second)) {
                results.add(pool.submit(() -> {
                    go.await();
                    return call.call();
                }));
            }
            go.countDown();
            List<Integer> out = new ArrayList<>();
            for (Future<Integer> f : results) {
                out.add(f.get());
            }
            return out;
        } finally {
            pool.shutdown();
        }
    }
}
