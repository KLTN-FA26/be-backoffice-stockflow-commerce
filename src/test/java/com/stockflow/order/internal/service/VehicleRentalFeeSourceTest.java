package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.Carton;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-05 redelivery spec §3.9.1 (A16): the suggestion from the company's own vehicles - the first option when complete
 * and priced; for a ride with the next batch, what the returned cartons add, never below 0.
 */
class VehicleRentalFeeSourceTest {

    private static final Carton RETURNED = new Carton("CUP-A", 400, 300, 300, BigDecimal.TEN, 4);
    private static final Carton NEXT = new Carton("CUP-A", 400, 300, 300, BigDecimal.TEN, 20);
    private static final Carton OTHER = new Carton("LID-B", 300, 300, 100, BigDecimal.ONE, 5);

    private static VehicleOption priced(int vehicles, String price) {
        return new VehicleOption(UUID.randomUUID(), "T1", "Truck 1t", vehicles, 50, 0,
                price == null ? null : new BigDecimal(price), price == null ? null : "VND", false, false);
    }

    private static VehicleOption timedOut() {
        return new VehicleOption(UUID.randomUUID(), "T1", "Truck 1t", 0, 0, 4, null, null, false, true);
    }

    /** An estimator answering by the total count of cartons asked. */
    private static QuoteShippingEstimator byCount(int threshold, List<VehicleOption> small, List<VehicleOption> big) {
        return cartons -> cartons.stream().mapToInt(Carton::count).sum() > threshold ? big : small;
    }

    private static RedeliveryFeeSource.FeeQuestion question(RedeliveryMode mode, List<Carton> next) {
        return new RedeliveryFeeSource.FeeQuestion(UUID.randomUUID(), UUID.randomUUID(), mode, UUID.randomUUID(),
                List.of(RETURNED), next);
    }

    @Test
    @DisplayName("OWN_TRIP: vehicles x the first option's rental price")
    void ownTripIsVehiclesTimesPrice() {
        var source = new VehicleRentalFeeSource(cartons -> List.of(priced(2, "900000.4"), priced(1, "2000000")));

        var fee = source.price(question(RedeliveryMode.OWN_TRIP, null)).orElseThrow();

        assertThat(fee.amount()).isEqualByComparingTo("1800001");
        assertThat(fee.currency()).isEqualTo("VND");
        assertThat(fee.source()).isEqualTo("VEHICLE_RENTAL_ESTIMATE");
        assertThat(fee.notPricedBecause()).isNull();
    }

    @Test
    @DisplayName("No price on the first option, or cartons left out: nothing priced (NO_PRICED_VEHICLE); all timed out: "
            + "TIMED_OUT")
    void unpricedOrTimedOut() {
        var noPrice = new VehicleRentalFeeSource(cartons -> List.of(priced(1, null)))
                .price(question(RedeliveryMode.OWN_TRIP, null)).orElseThrow();
        assertThat(noPrice.amount()).isNull();
        assertThat(noPrice.notPricedBecause()).isEqualTo("NO_PRICED_VEHICLE");

        var timed = new VehicleRentalFeeSource(cartons -> List.of(timedOut()))
                .price(question(RedeliveryMode.OWN_TRIP, null)).orElseThrow();
        assertThat(timed.amount()).isNull();
        assertThat(timed.notPricedBecause()).isEqualTo("TIMED_OUT");
    }

    @Test
    @DisplayName("WITH_NEXT_BATCH: the difference the returned cartons make; 0 when they fit the spare room")
    void withNextBatchIsTheDifference() {
        // More than 20 cartons need a second truck.
        var source = new VehicleRentalFeeSource(byCount(20, List.of(priced(1, "1500000")),
                List.of(priced(2, "1500000"))));
        var fee = source.price(question(RedeliveryMode.WITH_NEXT_BATCH, List.of(NEXT))).orElseThrow();
        assertThat(fee.amount()).isEqualByComparingTo("1500000");
        assertThat(fee.withReturnedGoods()).hasSize(1);
        assertThat(fee.nextBatchAlone()).hasSize(1);

        var fits = new VehicleRentalFeeSource(byCount(100, List.of(priced(1, "1500000")),
                List.of(priced(2, "1500000"))));
        assertThat(fits.price(question(RedeliveryMode.WITH_NEXT_BATCH, List.of(NEXT))).orElseThrow().amount())
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("WITH_NEXT_BATCH: never below 0, and one side unpriced prices nothing")
    void neverBelowZeroAndBothSidesPriced() {
        // A cheaper type for the bigger load: the difference would be negative.
        var cheaper = new VehicleRentalFeeSource(byCount(20, List.of(priced(1, "2000000")),
                List.of(priced(1, "1500000"))));
        assertThat(cheaper.price(question(RedeliveryMode.WITH_NEXT_BATCH, List.of(NEXT))).orElseThrow().amount())
                .isEqualByComparingTo("0");

        var half = new VehicleRentalFeeSource(byCount(20, List.of(priced(1, "1500000")), List.of(priced(2, null))));
        var fee = half.price(question(RedeliveryMode.WITH_NEXT_BATCH, List.of(NEXT))).orElseThrow();
        assertThat(fee.amount()).isNull();
        assertThat(fee.notPricedBecause()).isEqualTo("NO_PRICED_VEHICLE");
    }

    @Test
    @DisplayName("Cartons of one SKU in both sets go to the planner once, their counts added")
    void cartonsOfOneSkuAreMerged() {
        assertThat(VehicleRentalFeeSource.together(List.of(RETURNED), List.of(NEXT, OTHER)))
                .containsExactly(new Carton("CUP-A", 400, 300, 300, BigDecimal.TEN, 24), OTHER);
    }
}
