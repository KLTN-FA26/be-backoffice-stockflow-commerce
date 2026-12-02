package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.order.spi.QuoteFreightPricing.Answer;
import com.stockflow.order.spi.QuoteFreightPricing.Batch;
import com.stockflow.order.spi.QuoteFreightPricing.BatchPrice;
import com.stockflow.order.spi.QuoteFreightPricing.DropOff;
import com.stockflow.order.spi.QuoteFreightPricing.NotPriced;
import com.stockflow.order.spi.QuoteFreightPricing.PriceSource;
import com.stockflow.order.spi.QuoteFreightPricing.Route;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.Carton;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The vehicle budget of a quote's delivery batches (HOP-DONG-API §1.3, VC-5): the rental catalogue chooses the
 * vehicle - the first candidate, the one the planner will plan - and its own rental price is the price, taken as
 * excluding VAT; no carrier is asked (owner decision 2026-12-02, CAR-Q13). Identical batches are planned once, on one
 * bound shared by every call, within a deadline, at most a few compositions per call, the caller's MDC carried. The
 * planner is a fake: what is proved is how the service drives it.
 */
class QuoteFreightPricingServiceTest {

    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final String HCM = "79";

    /** Every set of cartons the planner was asked. */
    private final List<List<Carton>> planned = Collections.synchronizedList(new ArrayList<>());
    /** The planner's answer for a set of cartons. */
    private Function<List<Carton>, List<VehicleOption>> planner;

    private VehicleTypeJpaEntity truck5;
    private VehicleTypeJpaEntity truck8;
    private QuoteShippingEstimator estimator;
    private QuoteFreightPricingService service;

    @BeforeEach
    void aWorld() {
        truck5 = type("TRUCK_5T", "1400000");
        truck8 = type("TRUCK_8T", "2000000");
        planner = cartons -> List.of(option(truck5, 1));
        estimator = cartons -> {
            planned.add(cartons);
            return planner.apply(cartons);
        };
        service = new QuoteFreightPricingService(estimator);
    }

    // ------------------------------------------------------------------------------------------------------ fixtures

    private static VehicleTypeJpaEntity type(String code, String rentalPrice) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply("Truck " + code, "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), 10,
                rentalPrice == null ? null : new BigDecimal(rentalPrice), "ACTIVE");
        return t;
    }

    private static VehicleOption option(VehicleTypeJpaEntity type, int vehicles) {
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), vehicles, 80, 0,
                type.getRentalPrice(), type.getRentalPrice() == null ? null : "VND", false, false);
    }

    private static VehicleOption incomplete(VehicleTypeJpaEntity type) {
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), 3, 100, 12, type.getRentalPrice(),
                "VND", false, false);
    }

    private static VehicleOption timedOut(VehicleTypeJpaEntity type) {
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), 0, 0, 10, type.getRentalPrice(),
                "VND", true, true);
    }

    private static Carton carton(String sku, int count) {
        return new Carton(sku, 500, 400, 400, new BigDecimal("8.5"), count);
    }

    private static Batch batch(int no, Carton... cartons) {
        return new Batch(no, List.of(cartons));
    }

    private static Route withAddress() {
        return new Route(WAREHOUSE, HCM, new DropOff("12 Le Loi, Ben Nghe, Ho Chi Minh", "Anh A", "0911111111", null),
                "QT-2026-0001");
    }

    private static Route draft() {
        return new Route(WAREHOUSE, HCM, null, "QUOTE-DRAFT");
    }

    // ------------------------------------------------------------------------------------------------ the rental price

    @Test
    @DisplayName("the first candidate's rental price is the price of one vehicle, times the vehicles; no carrier fields")
    void theRentalPriceOfThePlannedVehicle() {
        planner = cartons -> List.of(option(truck5, 2), option(truck8, 1));

        Answer answer = service.price(withAddress(), List.of(batch(1, carton("A", 150), carton("B", 60))));

        assertThat(answer.routeKind()).isEqualTo("UNKNOWN");
        assertThat(answer.pickupProvinceCode()).isNull();
        assertThat(answer.carrierOrderTime()).isNull();
        BatchPrice b = answer.batches().getFirst();
        assertThat(b.batchNo()).isEqualTo(1);
        assertThat(b.notPriced()).isNull();
        assertThat(b.chosen().vehicleTypeId()).isEqualTo(truck5.getId());
        assertThat(b.chosen().vehicles()).isEqualTo(2);
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isNull();
        assertThat(b.carrierCode()).isNull();
        assertThat(b.carrierEnvironment()).isNull();
        assertThat(b.serviceCode()).isNull();
        assertThat(b.unitPriceInclVat()).isNull();
        assertThat(b.unitVat()).isNull();
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1400000").hasScaleOf(4);
        assertThat(b.costExclVat()).isEqualByComparingTo("2800000");
        assertThat(b.options()).hasSize(2);
    }

    @Test
    @DisplayName("the planned type has no rental price: NO_PRICED_VEHICLE - never the next type's price")
    void neverAnotherTypesPrice() {
        VehicleTypeJpaEntity unpriced = type("VAN_1T", null);
        planner = cartons -> List.of(option(unpriced, 1), option(truck8, 1));

        BatchPrice b = service.price(withAddress(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_PRICED_VEHICLE);
        assertThat(b.options()).hasSize(2);
        assertThat(b.unitPriceExclVat()).isNull();
    }

    @Test
    @DisplayName("an incomplete first option is skipped: the next complete one is the planned vehicle")
    void anIncompleteOptionIsNotACandidate() {
        planner = cartons -> List.of(incomplete(truck5), option(truck8, 1));

        BatchPrice b = service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.chosen().vehicleTypeId()).isEqualTo(truck8.getId());
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("2000000");
    }

    @Test
    @DisplayName("no address: priced by the province only, route PROVINCE_ONLY")
    void aDraftWithoutAnAddress() {
        Answer answer = service.price(draft(), List.of(batch(1, carton("A", 10))));

        assertThat(answer.routeKind()).isEqualTo("PROVINCE_ONLY");
        assertThat(answer.batches().getFirst().priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
    }

    @Test
    @DisplayName("identical batches are planned once, whatever order their cartons are listed in")
    void identicalBatchesArePlannedOnce() {

        Answer answer = service.price(withAddress(), List.of(
                batch(1, carton("A", 150), carton("B", 50)),
                batch(2, carton("B", 50), carton("A", 150)),
                batch(3, carton("A", 150), carton("B", 49))));

        assertThat(planned).hasSize(2);
        assertThat(answer.batches()).hasSize(3);
        assertThat(answer.batches()).extracting(BatchPrice::costExclVat).allSatisfy(cost ->
                assertThat(cost).isEqualByComparingTo("1400000"));
    }

    @Test
    @DisplayName("a carton line with no carton in a batch is not planned: the batches are the same composition")
    void aZeroCountIsNotPlanned() {

        service.price(withAddress(), List.of(batch(1, carton("A", 10), carton("B", 0)), batch(2, carton("A", 10))));

        assertThat(planned).hasSize(1);
        assertThat(planned.getFirst()).extracting(Carton::ref).containsExactly("A");
    }

    @Test
    @DisplayName("no batch to price still answers the route kind")
    void noBatch() {
        Answer answer = service.price(withAddress(), List.of());

        assertThat(answer.routeKind()).isEqualTo("UNKNOWN");
        assertThat(answer.batches()).isEmpty();
        assertThat(answer.carrierOrderTime()).isNull();
    }

    // ------------------------------------------------------------------------------------------------- not priced

    @Test
    @DisplayName("more than 3000 cartons in a batch: TOO_MANY_CARTONS, not planned; the other batches still priced")
    void aBatchAboveTheCapIsNotPlanned() {
        Answer answer = service.price(draft(),
                List.of(batch(1, carton("A", 2000), carton("B", 1001)), batch(2, carton("A", 10))));

        BatchPrice big = answer.batches().get(0);
        assertThat(big.notPriced()).isEqualTo(NotPriced.TOO_MANY_CARTONS);
        assertThat(big.chosen()).isNull();
        assertThat(big.priceSource()).isNull();
        assertThat(big.costExclVat()).isNull();
        assertThat(big.options()).isEmpty();
        assertThat(answer.batches().get(1).priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(planned).hasSize(1);
    }

    @Test
    @DisplayName("the planner's own cap refusal is TOO_MANY_CARTONS for the batch, not an error")
    void thePlannersCapIsTooManyCartons() {
        QuoteFreightPricingService capped = new QuoteFreightPricingService(c -> {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS, "cap");
        });

        assertThat(capped.price(withAddress(), List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.TOO_MANY_CARTONS);
    }

    @Test
    @DisplayName("every option timed out: TIMED_OUT; complete options with no price at all: NO_PRICED_VEHICLE")
    void notPricedReasons() {
        planner = cartons -> List.of(timedOut(truck5), timedOut(truck8));
        assertThat(service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.TIMED_OUT);

        planner = cartons -> List.of(incomplete(truck5), timedOut(truck8));
        assertThat(service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.NO_PRICED_VEHICLE);

        VehicleTypeJpaEntity unpriced = type("VAN_1T", null);
        planner = cartons -> List.of(option(unpriced, 1));
        BatchPrice b = service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst();
        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_PRICED_VEHICLE);
        assertThat(b.options()).hasSize(1);
        assertThat(b.chosen()).isNull();
        assertThat(b.unitPriceExclVat()).isNull();
        assertThat(b.carrierPriceMissing()).isNull();
    }

    @Test
    @DisplayName("no active vehicle type: NO_VEHICLE_TYPE for the batch, not an error")
    void noVehicleType() {
        QuoteFreightPricingService none = new QuoteFreightPricingService(c -> {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE, "none");
        });

        BatchPrice b = none.price(withAddress(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_VEHICLE_TYPE);
    }

    // ------------------------------------------------------------- the shared bound, the deadline, the cap, the MDC

    private QuoteFreightPricingService bounded(int concurrent, java.time.Duration deadline, int maxCompositions) {
        return new QuoteFreightPricingService(estimator,
                new QuoteFreightPricingProperties(concurrent, deadline, maxCompositions));
    }

    @Test
    @DisplayName("review fix 2026-12-01: one bound for every call - several calls at once never plan more compositions "
            + "together than the bound, a call of a single composition included")
    void oneBoundSharedByEveryCall() throws Exception {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        planner = cartons -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                now.decrementAndGet();
            }
            return List.of(option(truck5, 1));
        };
        QuoteFreightPricingService shared = bounded(2, java.time.Duration.ofSeconds(20), 6);
        List<java.util.concurrent.Future<Answer>> calls = new ArrayList<>();
        try (var callers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            for (int call = 0; call < 4; call++) {
                int base = call * 10;
                calls.add(callers.submit(() -> shared.price(draft(), List.of(batch(1, carton("A", base + 1)),
                        batch(2, carton("A", base + 2))))));
            }
            for (var call : calls) {
                assertThat(call.get().batches()).allSatisfy(b -> assertThat(b.notPriced()).isNull());
            }
        }
        assertThat(planned).hasSize(8);
        assertThat(most.get()).as("compositions planning at once, across 4 calls").isLessThanOrEqualTo(2);

        most.set(0);
        planned.clear();
        QuoteFreightPricingService single = bounded(1, java.time.Duration.ofSeconds(20), 6);
        try (var callers = java.util.concurrent.Executors.newFixedThreadPool(3)) {
            List<java.util.concurrent.Future<Answer>> one = new ArrayList<>();
            for (int call = 0; call < 3; call++) {
                int count = call + 1;
                one.add(callers.submit(() -> single.price(draft(), List.of(batch(1, carton("A", count))))));
            }
            for (var call : one) {
                call.get();
            }
        }
        assertThat(most.get()).as("single-composition calls go through the bound too").isEqualTo(1);
    }

    @Test
    @DisplayName("review fix 2026-12-01: past the call's deadline the batches still waiting or planning are "
            + "NOT_PRICED / TIMED_OUT, and the call returns at the deadline")
    void theDeadlineTimesOutWhatIsNotPlanned() {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        planner = cartons -> {
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of(option(truck5, 1));
        };
        QuoteFreightPricingService slow = bounded(1, java.time.Duration.ofMillis(300), 6);
        try {
            long start = System.nanoTime();
            Answer answer = slow.price(draft(), List.of(batch(1, carton("A", 1)), batch(2, carton("A", 2))));

            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(3));
            assertThat(answer.batches()).extracting(BatchPrice::notPriced)
                    .containsExactly(NotPriced.TIMED_OUT, NotPriced.TIMED_OUT);
        } finally {
            release.countDown();
        }
        // The slots came back: a later call plans again.
        planner = cartons -> List.of(option(truck5, 1));
        assertThat(slow.price(draft(), List.of(batch(1, carton("A", 3)))).batches().getFirst().notPriced()).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01: a call plans at most max-compositions distinct compositions; the batches of the "
            + "rest are NOT_PRICED / TOO_MANY_COMPOSITIONS, identical batches still sharing a plan")
    void tooManyCompositions() {
        QuoteFreightPricingService capped = bounded(2, java.time.Duration.ofSeconds(20), 2);

        Answer answer = capped.price(draft(), List.of(batch(1, carton("A", 1)), batch(2, carton("A", 2)),
                batch(3, carton("A", 1)), batch(4, carton("A", 3)), batch(5, carton("A", 4000))));

        assertThat(planned).hasSize(2);
        assertThat(answer.batches()).extracting(BatchPrice::notPriced).containsExactly(null, null, null,
                NotPriced.TOO_MANY_COMPOSITIONS, NotPriced.TOO_MANY_CARTONS);
    }

    @Test
    @DisplayName("review fix 2026-12-01: the waiters carry the caller's MDC, so their log lines keep the correlation id")
    void theCallersMdcIsCarried() {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        planner = cartons -> {
            seen.add(org.slf4j.MDC.get("correlationId"));
            return List.of(option(truck5, 1));
        };
        org.slf4j.MDC.put("correlationId", "corr-42");
        try {
            service.price(draft(), List.of(batch(1, carton("A", 1)), batch(2, carton("A", 2))));
        } finally {
            org.slf4j.MDC.remove("correlationId");
        }
        assertThat(seen).containsExactly("corr-42", "corr-42");
    }
}
