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
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The vehicles of a quote's cartons (HOP-DONG-API-2 SE2; QUYET-DINH C4): one SINGLE_TYPE plan per type, at most the
 * configured number of active types, lightest payload first, all planned at once with the quote estimate's own budget
 * and real time cap - a type that does not come back in time is answered cut off, not waited for. The planner is a
 * fake here, with a clock of the test's own: what is proved is how the service drives it.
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
        when(vehicleTypes.findAll(any(Sort.class))).thenAnswer(call -> List.copyOf(catalogue));
    }

    @AfterEach
    void stopThePool() {
        pool.shutdownNow();
    }

    private VehicleTypeJpaEntity type(String code, String payload, String status, String rentalPrice) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply("Truck " + code, "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal(payload), 10,
                rentalPrice == null ? null : new BigDecimal(rentalPrice), status);
        catalogue.add(t);
        return t;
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
    @DisplayName("at most the configured number of types, active ones only, in the catalogue's order by payload then "
            + "code; each plan SINGLE_TYPE on its one type with the quote estimate's budget and real time cap, every "
            + "carton rotatable")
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
        ArgumentCaptor<Sort> sort = ArgumentCaptor.forClass(Sort.class);
        verify(vehicleTypes).findAll(sort.capture());
        assertThat(sort.getValue()).isEqualTo(Sort.by("maxPayloadKg", "code"));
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
