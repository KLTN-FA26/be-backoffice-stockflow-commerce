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

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Booking through the carrier's API against the trip's budget (VC-11, VC-12; HOP-DONG-API §1.10, O-7), on the fake
 * Ahamove: the price is the carrier's estimate of the planned vehicle at booking time - the figure the dialog showed -
 * less its VAT, checked before anything is claimed or sent to the carrier, and recorded with the booking.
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
class CarrierBookingFreightIntegrationTest extends FreightBookingSupport {

    /** The dialog's price table: the planned row's price excluding VAT. */
    private BigDecimal plannedPrice(String loadId) throws Exception {
        JsonNode table = data(dispatch(get(LOADS + "/" + loadId + "/carrier-estimate").param("carrierId",
                ahamove.toString())).andExpect(status().isOk()));
        for (JsonNode row : table.path("rows")) {
            if (row.path("planned").asBoolean()) {
                return row.path("priceExclVat").decimalValue();
            }
        }
        throw new AssertionError("no planned row: " + table);
    }

    private long claims(String loadId) {
        return jdbc.queryForObject("SELECT count(*) FROM fulfillment.carrier_booking WHERE load_id = ?::uuid",
                Long.class, loadId);
    }

    @Test
    @DisplayName("under the threshold: booked at the carrier's estimate of the planned vehicle, recorded with its VAT, "
            + "the source and the trip budget; the price table says the same price and that no approval is needed")
    void bookedAtTheEstimate() throws Exception {
        String loadId = budgetedLoad(1, "500000");
        BigDecimal price = plannedPrice(loadId);
        JsonNode table = data(dispatch(get(LOADS + "/" + loadId + "/carrier-estimate").param("carrierId",
                ahamove.toString())).andExpect(status().isOk()));
        assertThat(table.path("freight").path("freightBudget").decimalValue()).isEqualByComparingTo("500000");
        assertThat(table.path("rows").findValues("needsApproval")).isNotEmpty();
        JsonNode planned = null;
        for (JsonNode row : table.path("rows")) {
            if (row.path("planned").asBoolean()) {
                planned = row;
            }
        }
        assertThat(planned.path("needsApproval").asBoolean()).isFalse();
        assertThat(planned.path("priceExclVat").decimalValue()).isEqualByComparingTo(planned.path("totalPrice")
                .decimalValue().subtract(planned.path("vatFee").decimalValue()));

        bookAtAhamove(loadId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bookedPriceSource").value("CARRIER_ESTIMATE"));
        Map<String, Object> row = bookedPrice(loadId);
        assertThat(number(row.get("booked_price"))).isEqualByComparingTo(price);
        assertThat(row.get("booked_price_vat")).as("the carrier's VAT, kept").isNotNull();
        assertThat(row.get("booked_price_source")).isEqualTo("CARRIER_ESTIMATE");
        assertThat(number(row.get("freight_budget"))).isEqualByComparingTo("500000");
        assertThat(row.get("freight_budget_status")).isEqualTo("FULL");
    }

    @Test
    @DisplayName("O-7: over the threshold, 409 FREIGHT_OVERRUN_APPROVAL_REQUIRED - nothing claimed, no order at the "
            + "carrier; asked with no typed price, approved, then booked through the API with the approval")
    void overTheThresholdNothingIsClaimed() throws Exception {
        String loadId = budgetedLoad(1, "100000");
        BigDecimal price = plannedPrice(loadId);
        assertThat(price).isGreaterThan(new BigDecimal("110000"));

        bookAtAhamove(loadId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FREIGHT_OVERRUN_APPROVAL_REQUIRED"));
        assertThat(claims(loadId)).as("nothing claimed, nothing sent").isZero();

        dispatch(body(post(LOADS + "/" + loadId + "/freight-overrun-reviews"), "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"carrierId\":\"" + ahamove + "\",\"agreedPrice\":500000,\"note\":\"x\"}"))
                .andExpect(status().isBadRequest());
        JsonNode review = data(ask(loadId, ahamove, null, "Chỉ Ahamove có xe hôm nay").andExpect(status().isCreated()));
        assertThat(review.path("priceSource").asText()).isEqualTo("CARRIER_ESTIMATE");
        assertThat(review.path("serviceCode").asText()).isNotBlank();
        assertThat(review.path("priceExclVat").decimalValue()).isEqualByComparingTo(price);
        approve(review);

        bookAtAhamove(loadId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overrunReviewId").value(review.path("id").asText()));
        assertThat(number(bookedPrice(loadId).get("booked_price"))).isEqualByComparingTo(price);
    }

    @Test
    @DisplayName("no estimate for the planned vehicle: a trip with a budget is refused (409 FREIGHT_PRICE_UNAVAILABLE, "
            + "nothing claimed); a trip with none books as before with no price, recorded UNAVAILABLE; a typed price is "
            + "refused for an API carrier")
    void noEstimate() throws Exception {
        String budgeted = budgetedLoad(1, "500000");
        String legacy = plannedLoad(packed(order(1)));
        dispatch(body(post(LOADS + "/" + budgeted + "/booking"), "{\"carrierId\":\"" + ahamove
                + "\",\"agreedPrice\":400000}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("agreedPrice"));
        // The fake refuses a code ending in -REFUSE: the planned vehicle type's code made so for this test.
        String code = jdbc.queryForObject("""
                SELECT service_code FROM fulfillment.carrier_service_code
                 WHERE carrier_id = ? AND vehicle_type_id = ? AND province_code = '79'""", String.class, ahamove, truck);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.carrier_service_code SET service_code = ? "
                + "WHERE carrier_id = ? AND vehicle_type_id = ? AND province_code = '79'", code + "-REFUSE", ahamove,
                truck));
        try {
            bookAtAhamove(budgeted).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("FREIGHT_PRICE_UNAVAILABLE"));
            assertThat(claims(budgeted)).isZero();

            // Review fix 2026-12-01: booked with no price, recorded as such (UNAVAILABLE) - not as a booking of before.
            bookAtAhamove(legacy).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.bookedPriceSource").value("UNAVAILABLE"))
                    .andExpect(jsonPath("$.data.bookedPrice").doesNotExist())
                    .andExpect(jsonPath("$.data.freightCheck").value("SKIPPED_NO_BUDGET"));
            Map<String, Object> row = bookedPrice(legacy);
            assertThat(row.get("status")).isEqualTo("VEHICLE_BOOKED");
            assertThat(row.get("booked_price")).isNull();
            assertThat(row.get("booked_price_vat")).isNull();
            assertThat(row.get("booked_price_source")).isEqualTo("UNAVAILABLE");
            assertThat(row.get("freight_budget_status")).isEqualTo("NONE");
            assertThat(row.get("overrun_threshold_percent")).isNotNull();
        } finally {
            tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.carrier_service_code SET service_code = ? "
                    + "WHERE carrier_id = ? AND vehicle_type_id = ? AND province_code = '79'", code, ahamove, truck));
        }
    }
}
