package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanMeta;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.PlannedVehicle;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.domain.loadplanning.UnplacedPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.UnplacedReason;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The vehicles of a quote's cartons (HOP-DONG-API-2 SE2; QUYET-DINH C4, B9): one SINGLE_TYPE plan per type, at most the
 * configured number of active types - those likely to cost the business least for these cartons - all planned at once
 * with the quote estimate's own budget and real time cap, a type that does not come back in time answered cut off, not
 * waited for; the answer cheapest first, incomplete options last. The planner is a fake here, with a clock of the
 * test's own: what is proved is how the service drives it.
 */
class QuoteShippingEstimatorServiceTest {

    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    /** Every request the fake planner was asked, by vehicle code. */
    private final Map<String, LoadPlanRequest> asked = new ConcurrentHashMap<>();
    private final List<VehicleTypeJpaEntity> catalogue = new ArrayList<>();

    @BeforeEach
    void aCatalogue() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(vehicleTypes.findAll()).thenAnswer(call -> List.copyOf(catalogue));
    }

    @AfterEach
    void stopThePool() {
        pool.shutdownNow();
    }

    private VehicleTypeJpaEntity type(String code, String payload, String status, String rentalPrice) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply("Truck " + code, "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal(payload), status);
        org.springframework.test.util.ReflectionTestUtils.setField(t, "availableCount", 10);
        org.springframework.test.util.ReflectionTestUtils.setField(t, "rentalPrice", rentalPrice == null ? null : new BigDecimal(rentalPrice));
        catalogue.add(t);
        return t;
    }

    /** A type of its own size, ten of it allowed, with a door no smaller than its cargo box. */
    private VehicleTypeJpaEntity type(String code, String kind, int lengthMm, int widthMm, int heightMm, String payload,
                                      String rentalPrice) {
        return type(code, kind, lengthMm, widthMm, heightMm, payload, 10, rentalPrice);
    }

    private VehicleTypeJpaEntity type(String code, String kind, int lengthMm, int widthMm, int heightMm, String payload,
                                      int available, String rentalPrice) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply("Vehicle " + code, kind, lengthMm, widthMm, heightMm, 0, null, null, new BigDecimal(payload), "ACTIVE");
        org.springframework.test.util.ReflectionTestUtils.setField(t, "availableCount", available);
        org.springframework.test.util.ReflectionTestUtils.setField(t, "rentalPrice", rentalPrice == null ? null : new BigDecimal(rentalPrice));
        catalogue.add(t);
        return t;
    }

    /** The preset catalogue's sizes and payloads (baseline migration), each with a rental price of its own. */
    private void thePresetSizesPriced() {
        type("PICKUP", "PICKUP", 1500, 1140, 500, "800", "500000");
        type("TRUCK-1T25", "TRUCK", 3100, 1600, 1600, "1250", "800000");
        type("TRUCK-2T5", "TRUCK", 4300, 1800, 1800, "2500", "1200000");
        type("TRUCK-5T", "TRUCK", 5200, 2050, 2050, "5000", "1800000");
        type("TRUCK-8T", "TRUCK", 7400, 2350, 2300, "8000", "2500000");
        type("TRUCK-15T", "TRUCK", 9300, 2350, 2400, "15000", "3200000");
        type("40HC", "CONTAINER", 12032, 2352, 2698, "26500", "4000000");
    }

    /** {@code count} cartons of 50 x 40 x 30 cm, 6.5 kg: 0.06 m³ each. */
    private static List<QuoteShippingEstimator.Carton> cups(int count) {
        return List.of(new QuoteShippingEstimator.Carton("CUP-A", 500, 400, 300, new BigDecimal("6.5"), count));
    }

    /** A planner whose every type comes back complete with the vehicles given for it. */
    private static Function<LoadPlanRequest, LoadPlanResult> needs(Map<String, Integer> vehicles) {
        return request -> plan(request, vehicles.get(request.vehicleTypes().getFirst().code()), "80", 0, false);
    }

    private QuoteShippingEstimatorService service(Duration budget, Duration wall, int maxTypes,
                                                  Function<LoadPlanRequest, LoadPlanResult> planner, Duration grace) {
        return new QuoteShippingEstimatorService(vehicleTypes, new QuoteEstimateProperties(budget, wall, maxTypes),
                transactions, request -> {
                    asked.put(request.vehicleTypes().getFirst().code(), request);
                    return planner.apply(request);
                }, pool, grace);
    }

    /** {@code vehicles} vehicles, the last {@code lastFillPct} full by volume and half that by weight. */
    private static LoadPlanResult plan(LoadPlanRequest request, int vehicles, String lastFillPct, int unplaced,
                                       boolean exhausted) {
        List<PlannedVehicle> planned = new ArrayList<>();
        for (int i = 1; i <= vehicles; i++) {
            BigDecimal fill = i == vehicles ? new BigDecimal(lastFillPct) : new BigDecimal("100.00");
            planned.add(new PlannedVehicle(request.vehicleTypes().getFirst().typeId(),
                    request.vehicleTypes().getFirst().code(), i, List.of(), 0, BigDecimal.ONE, fill,
                    fill.divide(BigDecimal.TWO)));
        }
        List<UnplacedPackage> left = new ArrayList<>();
        for (int i = 0; i < unplaced; i++) {
            left.add(new UnplacedPackage("u" + i, null, UnplacedReason.NO_VEHICLE_AVAILABLE));
        }
        return new LoadPlanResult(planned, left, new LoadPlanMeta("test", 0, vehicles, null, false, "AUTO", List.of(),
                List.of(), null, false, exhausted, 0, 1, 1));
    }

    private static List<QuoteShippingEstimator.Carton> cartons() {
        return List.of(new QuoteShippingEstimator.Carton("CUP-A", 500, 400, 300, new BigDecimal("6.5"), 3),
                new QuoteShippingEstimator.Carton("LID-B", 300, 300, 200, new BigDecimal("1"), 2));
    }

    @Test
    @DisplayName("every type is planned at once: four plans that each wait for the other three all finish")
    void plansEveryTypeInParallel() {
        for (int i = 1; i <= 4; i++) {
            type("T" + i, String.valueOf(1000 * i), "ACTIVE", null);
        }
        CountDownLatch together = new CountDownLatch(4);
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4, request -> {
            together.countDown();
            try {
                // Planned one after the other, the first would wait here for the others in vain.
                if (!together.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the plans did not run at once");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return plan(request, 1, "40", 0, false);
        }, Duration.ofSeconds(10));

        List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cartons());

        assertThat(options).extracting(QuoteShippingEstimator.VehicleOption::code)
                .containsExactly("T1", "T2", "T3", "T4");
        assertThat(options).allSatisfy(o -> {
            assertThat(o.vehicles()).isEqualTo(1);
            assertThat(o.budgetExhausted()).isFalse();
        });
    }

    @Test
    @DisplayName("at most the configured number of types, active ones only - a small load fits one of each, so the one "
            + "priced type first, then the unpriced by payload; each plan SINGLE_TYPE on its one type with the quote "
            + "estimate's budget and real time cap, every carton rotatable")
    void capAndBudgetPerType() {
        type("PICKUP", "800", "ACTIVE", "450000.4");
        type("RETIRED", "900", "INACTIVE", null);
        type("TRUCK-1T25", "1250", "ACTIVE", null);
        type("TRUCK-2T5", "2500", "ACTIVE", null);
        type("TRUCK-5T", "5000", "ACTIVE", null);
        type("TRUCK-8T", "8000", "ACTIVE", null);
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4,
                request -> plan(request, 2, "37.5", 1, false), Duration.ofSeconds(10));

        List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cartons());

        assertThat(options).extracting(QuoteShippingEstimator.VehicleOption::code)
                .containsExactly("PICKUP", "TRUCK-1T25", "TRUCK-2T5", "TRUCK-5T");
        assertThat(asked).containsOnlyKeys("PICKUP", "TRUCK-1T25", "TRUCK-2T5", "TRUCK-5T");
        assertThat(asked.values()).allSatisfy(request -> {
            assertThat(request.mode()).isEqualTo(SelectionMode.SINGLE_TYPE);
            assertThat(request.vehicleTypes()).hasSize(1);
            assertThat(request.budget()).isEqualTo(Duration.ofSeconds(2));
            assertThat(request.wallLimit()).isEqualTo(Duration.ofSeconds(3));
            assertThat(request.cartons()).hasSize(5).allSatisfy(c -> assertThat(c.rotatable()).isTrue());
            assertThat(request.cartons()).extracting(c -> c.sourceRef()).containsOnly("Q1", "Q2");
        });
        QuoteShippingEstimator.VehicleOption pickup = options.getFirst();
        assertThat(pickup.vehicles()).isEqualTo(2);
        assertThat(pickup.lastVehicleFillPercent()).as("the larger of 37.5 % by volume and 18.75 % by weight")
                .isEqualTo(38);
        assertThat(pickup.unplacedCartons()).isEqualTo(1);
        assertThat(pickup.rentalPrice()).isEqualByComparingTo("450000").hasScaleOf(0);
        assertThat(pickup.currency()).isEqualTo("VND");
        assertThat(options.get(1).rentalPrice()).isNull();
        assertThat(options.get(1).currency()).isNull();
    }

    @Test
    @DisplayName("the real time cap is honoured: a plan that does not come back within it (and the grace) is "
            + "answered cut off - nothing placed, budgetExhausted - while the other types answer as planned")
    void aPlanPastItsCapIsCutOff() {
        type("FAST", "1000", "ACTIVE", null);
        type("SLOW", "2000", "ACTIVE", null);
        CountDownLatch released = new CountDownLatch(1);
        var service = service(Duration.ofSeconds(2), Duration.ofMillis(100), 4, request -> {
            if ("SLOW".equals(request.vehicleTypes().getFirst().code())) {
                try {
                    // The fake clock: this plan runs on past its cap until the test lets it go.
                    released.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return plan(request, 1, "60", 0, true);
        }, Duration.ofMillis(200));

        long start = System.nanoTime();
        List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cartons());
        released.countDown();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(options.get(0).code()).isEqualTo("FAST");
        assertThat(options.get(0).vehicles()).isEqualTo(1);
        assertThat(options.get(0).budgetExhausted()).as("as the planner reported").isTrue();
        assertThat(options.get(1).code()).isEqualTo("SLOW");
        assertThat(options.get(1).vehicles()).isZero();
        assertThat(options.get(1).unplacedCartons()).isEqualTo(5);
        assertThat(options.get(1).budgetExhausted()).isTrue();
        assertThat(options.get(1).timedOut()).isTrue();
        assertThat(options.get(0).timedOut()).isFalse();
    }

    @Test
    @DisplayName("a type's time runs from when its plan starts, not from when it was queued: on a pool of one thread, "
            + "a plan that waited behind another still gets its whole cap (BE-2 review m1)")
    void aQueuedPlanGetsItsWholeCap() {
        type("FIRST", "1000", "ACTIVE", "100");
        type("SECOND", "2000", "ACTIVE", "200");
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            // Each plan takes 300 ms; the cap and grace are 400 ms. SECOND starts ~300 ms after it was queued and ends
            // ~600 ms after: past a deadline taken at submission, within one taken when it starts.
            var service = new QuoteShippingEstimatorService(vehicleTypes, new QuoteEstimateProperties(
                    Duration.ofSeconds(2), Duration.ofMillis(300), 4), transactions, request -> {
                        try {
                            Thread.sleep(300);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return plan(request, 1, "50", 0, false);
                    }, one, Duration.ofMillis(100));

            List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cartons());

            assertThat(options).extracting(QuoteShippingEstimator.VehicleOption::code)
                    .containsExactly("FIRST", "SECOND");
            assertThat(options).allSatisfy(o -> {
                assertThat(o.timedOut()).as(o.code()).isFalse();
                assertThat(o.vehicles()).as(o.code()).isEqualTo(1);
            });
        } finally {
            one.shutdownNow();
        }
    }

    @Test
    @DisplayName("review fix 2026-12-01: past a full queue, a virtual caller is turned away (the type answered timed "
            + "out, never planned on the virtual thread); a platform caller still runs the plan itself; the caller's "
            + "MDC goes with the plan")
    void aFullPoolTurnsAVirtualCallerAway() throws Exception {
        type("ONLY", "1000", "ACTIVE", "100");
        CountDownLatch busy = new CountDownLatch(1);
        java.util.concurrent.ThreadPoolExecutor full = new java.util.concurrent.ThreadPoolExecutor(1, 1, 30,
                TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(),
                new QuoteShippingEstimatorService.CallerRunsUnlessVirtual());
        full.submit(() -> {
            busy.await(10, TimeUnit.SECONDS);
            return null;
        });
        List<Thread> plannedOn = java.util.Collections.synchronizedList(new ArrayList<>());
        List<String> correlation = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            var service = new QuoteShippingEstimatorService(vehicleTypes, new QuoteEstimateProperties(
                    Duration.ofSeconds(2), Duration.ofSeconds(1), 4), transactions, request -> {
                        plannedOn.add(Thread.currentThread());
                        correlation.add(org.slf4j.MDC.get("correlationId"));
                        return plan(request, 1, "50", 0, false);
                    }, full, Duration.ofMillis(100));

            List<QuoteShippingEstimator.VehicleOption> fromVirtual;
            try (ExecutorService virtual = Executors.newVirtualThreadPerTaskExecutor()) {
                fromVirtual = virtual.submit(() -> service.estimate(cartons())).get(5, TimeUnit.SECONDS);
            }
            assertThat(fromVirtual).singleElement().satisfies(o -> assertThat(o.timedOut()).isTrue());
            assertThat(plannedOn).as("nothing planned on the virtual thread").isEmpty();

            org.slf4j.MDC.put("correlationId", "corr-7");
            try {
                List<QuoteShippingEstimator.VehicleOption> fromPlatform = service.estimate(cartons());
                assertThat(fromPlatform).singleElement().satisfies(o -> assertThat(o.timedOut()).isFalse());
            } finally {
                org.slf4j.MDC.remove("correlationId");
            }
            assertThat(plannedOn).singleElement().satisfies(t -> assertThat(t.isVirtual()).isFalse());
            assertThat(correlation).containsExactly("corr-7");
        } finally {
            busy.countDown();
            full.shutdownNow();
        }
    }

    @Test
    @DisplayName("review fix 2026-12-01: a plan run on the pool carries the caller's MDC")
    void thePoolCarriesTheCallersMdc() {
        type("ONLY", "1000", "ACTIVE", "100");
        List<String> correlation = java.util.Collections.synchronizedList(new ArrayList<>());
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4, request -> {
            correlation.add(org.slf4j.MDC.get("correlationId"));
            return plan(request, 1, "50", 0, false);
        }, Duration.ofSeconds(1));
        org.slf4j.MDC.put("correlationId", "corr-9");
        try {
            service.estimate(cartons());
        } finally {
            org.slf4j.MDC.remove("correlationId");
        }
        assertThat(correlation).containsExactly("corr-9");
    }

    @Test
    @DisplayName("a plan that never gets a thread is given up after the queue's patience, unstarted, and answered "
            + "timed out - the caller is not kept waiting without bound")
    void aPlanThatNeverStartsIsGivenUp() throws Exception {
        type("STUCK", "1000", "ACTIVE", "100");
        ExecutorService one = Executors.newSingleThreadExecutor();
        CountDownLatch busy = new CountDownLatch(1);
        one.submit(() -> {
            busy.await(10, TimeUnit.SECONDS);
            return null;
        });
        try {
            var service = new QuoteShippingEstimatorService(vehicleTypes, new QuoteEstimateProperties(
                    Duration.ofSeconds(2), Duration.ofMillis(100), 4), transactions, request -> {
                        throw new AssertionError("never runs");
                    }, one, Duration.ofMillis(50), Duration.ofMillis(300));

            long start = System.nanoTime();
            List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cartons());

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(options).singleElement().satisfies(o -> {
                assertThat(o.timedOut()).isTrue();
                assertThat(o.unplacedCartons()).isEqualTo(5);
            });
        } finally {
            busy.countDown();
            one.shutdownNow();
        }
    }

    @Test
    @DisplayName("more than 3000 cartons in all are refused before a package is built or a type is read - two lines "
            + "of 1,500,000,000, whose int sum wraps to a negative, included (BE-2 review S2-1)")
    void tooManyCartonsAreRefusedBeforeAnything() {
        type("ANY", "1000", "ACTIVE", "100");
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4, request -> {
            throw new AssertionError("nothing to plan");
        }, Duration.ofSeconds(1));

        for (List<QuoteShippingEstimator.Carton> load : List.of(
                List.of(new QuoteShippingEstimator.Carton("A", 500, 400, 300, BigDecimal.ONE, 1_500_000_000),
                        new QuoteShippingEstimator.Carton("B", 500, 400, 300, BigDecimal.ONE, 1_500_000_000)),
                cups(3001))) {
            BusinessException refusal = catchThrowableOfType(BusinessException.class, () -> service.estimate(load));
            assertThat(refusal.errorCode()).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS);
        }
        assertThat(asked).isEmpty();
        org.mockito.Mockito.verify(vehicleTypes, org.mockito.Mockito.never()).findAll();
        assertThat(service.estimate(cups(3000))).as("3000 is within the cap").hasSize(1);
    }

    @Test
    @DisplayName("a large load is planned on the types that cost least for it - big trucks and the container, whose "
            + "few vehicles cost less than many small ones - never on the lightest four; the answer cheapest first")
    void aLargeLoadGetsTheTypesThatCostLeast() {
        thePresetSizesPriced();
        // 2000 cartons: 120 m³ and 13 t. Lower bounds: PICKUP 141 and TRUCK-1T25 16 (more than the 10 allowed),
        // TRUCK-2T5 9 (10.8 M), TRUCK-5T 6 (10.8 M), TRUCK-8T 4 (10 M), TRUCK-15T 3 (9.6 M), 40HC 2 (8 M).
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4,
                needs(Map.of("40HC", 2, "TRUCK-15T", 3, "TRUCK-8T", 5, "TRUCK-5T", 6)), Duration.ofSeconds(10));

        List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cups(2000));

        assertThat(asked).as("the four cheapest by their lower bound; TRUCK-2T5 ties TRUCK-5T on cost, more vehicles")
                .containsOnlyKeys("40HC", "TRUCK-15T", "TRUCK-8T", "TRUCK-5T");
        assertThat(options).extracting(QuoteShippingEstimator.VehicleOption::code).as("by what the plans cost: 8 M, "
                + "9.6 M, then six 5 t trucks (10.8 M) before the five 8 t ones the planner needed (12.5 M)")
                .containsExactly("40HC", "TRUCK-15T", "TRUCK-5T", "TRUCK-8T");
    }

    @Test
    @DisplayName("a type with no price is ranked after every priced one, however few vehicles it needs; among them the "
            + "fewer vehicles first, then the lighter payload, then the code")
    void typesWithNoPriceComeLast() {
        type("BIG-NOPRICE", "TRUCK", 9300, 2350, 2400, "15000", null);
        type("SMALL-NOPRICE-B", "TRUCK", 5200, 2050, 2050, "5000", null);
        type("SMALL-NOPRICE-A", "TRUCK", 5200, 2050, 2050, "5000", null);
        type("SMALL-PRICED", "TRUCK", 4300, 1800, 1800, "2500", "1200000");
        type("MID-PRICED", "TRUCK", 5200, 2050, 2050, "5000", "1800000");
        List<QuoteShippingEstimator.Carton> load = cups(500); // 30 m³: lower bounds 1, 2, 2, 3 and 2

        assertThat(QuoteShippingEstimatorService.candidates(List.copyOf(catalogue), load, 5))
                .extracting(VehicleTypeJpaEntity::getCode).as("3.6 M before 3.6 M on fewer vehicles, then the "
                        + "unpriced: 1 vehicle, then 2 of the same payload by code")
                .containsExactly("MID-PRICED", "SMALL-PRICED", "BIG-NOPRICE", "SMALL-NOPRICE-A", "SMALL-NOPRICE-B");
        assertThat(QuoteShippingEstimatorService.candidates(List.copyOf(catalogue), load, 2))
                .extracting(VehicleTypeJpaEntity::getCode).containsExactly("MID-PRICED", "SMALL-PRICED");
    }

    @Test
    @DisplayName("a type no carton fits, or of which none may be used, is not planned even when cheapest; one that "
            + "takes only some cartons, or would need more vehicles than allowed, after those that can take them all")
    void typesThatCannotTakeTheCartonsAreNotPlannedFirst() {
        type("TOO-LOW", "TRUCK", 6000, 2400, 250, "5000", "1");
        type("NONE-LEFT", "TRUCK", 6000, 2400, 2400, "5000", 0, "1");
        type("TOO-SHORT-FOR-PIPE", "TRUCK", 1500, 2400, 2400, "5000", "100");
        type("TOO-FEW", "TRUCK", 3100, 400, 400, "5000", 2, "200"); // takes both, but 1.47 m³ needs 3
        type("FITS-ALL", "TRUCK", 6000, 2400, 2400, "5000", "1000000");
        List<QuoteShippingEstimator.Carton> load = List.of(
                new QuoteShippingEstimator.Carton("CUP-A", 500, 400, 300, new BigDecimal("6.5"), 20),
                new QuoteShippingEstimator.Carton("PIPE", 3000, 300, 300, new BigDecimal("40"), 1));

        assertThat(QuoteShippingEstimatorService.candidates(List.copyOf(catalogue), load, 4))
                .extracting(VehicleTypeJpaEntity::getCode)
                .containsExactly("FITS-ALL", "TOO-SHORT-FOR-PIPE", "TOO-FEW");
    }

    @Test
    @DisplayName("when no type takes any carton, every type is still planned and answered as it plans: cartons left "
            + "out, not a refusal")
    void noTypeTakesAnyCarton() {
        type("A", "TRUCK", 1500, 1140, 500, "800", "500000");
        type("B", "TRUCK", 3100, 1600, 1600, "1250", null);
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4,
                request -> plan(request, 0, "0", 1, false), Duration.ofSeconds(10));

        List<QuoteShippingEstimator.VehicleOption> options = service.estimate(List.of(
                new QuoteShippingEstimator.Carton("SLAB", 5000, 3000, 3000, new BigDecimal("10"), 1)));

        assertThat(options).extracting(QuoteShippingEstimator.VehicleOption::code).containsExactly("A", "B");
        assertThat(options).allSatisfy(o -> assertThat(o.unplacedCartons()).isEqualTo(1));
    }

    @Test
    @DisplayName("each set ranks its own candidates from its own totals: the whole quote gets the big types, one even "
            + "batch of it the small ones")
    void theBatchRanksItsOwnCandidates() {
        thePresetSizesPriced();
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4, request -> plan(request, 1, "50", 0,
                false), Duration.ofSeconds(10));

        service.estimate(cups(2000));
        Set<String> whole = Set.copyOf(asked.keySet());
        asked.clear();
        // One batch of 20: ceil(2000 / 20) = 100 cartons, 6 m³ and 650 kg. Lower bounds: PICKUP 8 (4 M), the trucks
        // and the container 1 each (0.8 M, 1.2 M, 1.8 M, 2.5 M, 3.2 M, 4 M).
        service.estimate(cups(100));

        assertThat(whole).containsExactlyInAnyOrder("40HC", "TRUCK-15T", "TRUCK-8T", "TRUCK-5T");
        assertThat(asked).containsOnlyKeys("TRUCK-1T25", "TRUCK-2T5", "TRUCK-5T", "TRUCK-8T");
    }

    @Test
    @DisplayName("the answer by real cost: complete options first - every carton placed, even when the search ran out "
            + "of its budget (B9) - by vehicles x rental price, a type with no price after the priced ones and then "
            + "fewer vehicles; an option with cartons left out after every complete one, fewer cartons left out first")
    void theAnswerIsSortedByCostIncompleteLast() {
        type("CHEAP-EACH", "TRUCK", 6000, 2400, 2400, "5000", "1000000");
        type("CHEAPEST-TOTAL", "TRUCK", 6000, 2400, 2400, "5000", "2500000");
        type("LEAVES-TWO", "TRUCK", 6000, 2400, 2400, "5000", "100");
        type("CUT-SHORT", "TRUCK", 6000, 2400, 2400, "5000", "200");
        type("NO-PRICE-3", "TRUCK", 6000, 2400, 2400, "5000", null);
        type("NO-PRICE-2", "TRUCK", 6000, 2400, 2400, "5000", null);
        type("LEAVES-ONE", "TRUCK", 6000, 2400, 2400, "5000", null);
        Function<LoadPlanRequest, LoadPlanResult> planner = request -> switch (
                request.vehicleTypes().getFirst().code()) {
            case "CHEAP-EACH" -> plan(request, 3, "50", 0, false);      // 3 M
            case "CHEAPEST-TOTAL" -> plan(request, 1, "90", 0, false);  // 2.5 M
            case "LEAVES-TWO" -> plan(request, 1, "100", 2, false);
            case "CUT-SHORT" -> plan(request, 1, "100", 0, true);
            case "NO-PRICE-3" -> plan(request, 3, "30", 0, false);
            case "NO-PRICE-2" -> plan(request, 2, "30", 0, false);
            default -> plan(request, 1, "100", 1, false);
        };
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 7, planner, Duration.ofSeconds(10));

        List<QuoteShippingEstimator.VehicleOption> options = service.estimate(cups(20));

        assertThat(options).extracting(QuoteShippingEstimator.VehicleOption::code).as("CUT-SHORT placed every carton: "
                + "complete, and the cheapest").containsExactly(
                "CUT-SHORT", "CHEAPEST-TOTAL", "CHEAP-EACH", "NO-PRICE-2", "NO-PRICE-3", "LEAVES-ONE", "LEAVES-TWO");
    }

    @Test
    @DisplayName("the order is total: options of equal cost are by fewer vehicles, then the lighter payload, then the "
            + "code, then the id - the same answer whatever order the plans come back in")
    void tiesAreBrokenTotally() {
        // Equal cost 2 M each: two 1 M vehicles, or one 2 M vehicle on payloads 9000 and 5000, two of them alike but
        // for the code, two alike but for the id.
        type("TWO-SMALL", "TRUCK", 6000, 2400, 2400, "3000", "1000000");
        type("ONE-HEAVY", "TRUCK", 6000, 2400, 2400, "9000", "2000000");
        type("ONE-LIGHT-B", "TRUCK", 6000, 2400, 2400, "5000", "2000000");
        type("ONE-LIGHT-A", "TRUCK", 6000, 2400, 2400, "5000", "2000000");
        VehicleTypeJpaEntity twinLow = new VehicleTypeJpaEntity(new UUID(0, 1), "TWIN");
        VehicleTypeJpaEntity twinHigh = new VehicleTypeJpaEntity(new UUID(0, 2), "TWIN");
        for (VehicleTypeJpaEntity twin : List.of(twinHigh, twinLow)) {
            twin.apply("Twin", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("7000"), "ACTIVE");
            org.springframework.test.util.ReflectionTestUtils.setField(twin, "availableCount", 10);
            org.springframework.test.util.ReflectionTestUtils.setField(twin, "rentalPrice", new BigDecimal("2000000"));
            catalogue.add(twin);
        }
        // The plans come back in an order of their own: the later in the catalogue, the sooner.
        Map<String, Integer> delayMs = Map.of("TWO-SMALL", 120, "ONE-HEAVY", 100, "ONE-LIGHT-B", 80,
                "ONE-LIGHT-A", 60, "TWIN", 10);
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 6, request -> {
            String code = request.vehicleTypes().getFirst().code();
            try {
                Thread.sleep(delayMs.get(code));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return plan(request, "TWO-SMALL".equals(code) ? 2 : 1, "50", 0, false);
        }, Duration.ofSeconds(10));

        List<QuoteShippingEstimator.VehicleOption> first = service.estimate(cups(10));
        java.util.Collections.reverse(catalogue);
        List<QuoteShippingEstimator.VehicleOption> again = service.estimate(cups(10));

        assertThat(first).extracting(QuoteShippingEstimator.VehicleOption::code).containsExactly(
                "ONE-LIGHT-A", "ONE-LIGHT-B", "TWIN", "TWIN", "ONE-HEAVY", "TWO-SMALL");
        assertThat(first.get(2).vehicleTypeId()).as("the lower id first").isEqualTo(twinLow.getId());
        assertThat(again).as("the catalogue read in another order answers the same")
                .extracting(QuoteShippingEstimator.VehicleOption::vehicleTypeId)
                .containsExactlyElementsOf(first.stream().map(QuoteShippingEstimator.VehicleOption::vehicleTypeId)
                        .toList());
    }

    @Test
    @DisplayName("no active vehicle type: 409 QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE, nothing planned")
    void noActiveType() {
        type("RETIRED", "900", "INACTIVE", null);
        var service = service(Duration.ofSeconds(2), Duration.ofSeconds(3), 4, request -> {
            throw new AssertionError("nothing to plan");
        }, Duration.ofSeconds(1));

        BusinessException refusal = catchThrowableOfType(BusinessException.class,
                () -> service.estimate(cartons()));

        assertThat(refusal.errorCode()).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("the configuration refuses a budget, a cap or a type count that is not positive")
    void propertiesArePositive() {
        Set<Runnable> wrong = Set.of(
                () -> new QuoteEstimateProperties(Duration.ZERO, Duration.ofSeconds(3), 4),
                () -> new QuoteEstimateProperties(Duration.ofSeconds(2), Duration.ofSeconds(-1), 4),
                () -> new QuoteEstimateProperties(Duration.ofSeconds(2), Duration.ofSeconds(3), 0));
        wrong.forEach(r -> assertThat(catchThrowableOfType(IllegalArgumentException.class, r::run)).isNotNull());
    }
}
