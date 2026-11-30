package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B9 on the real {@code LoadPlanner}, no fake (BE-2 review, business Q1 / technical Q1): does a large quote get a
 * suggestion at all? The estimator's other tests drive a fake planner; this one asks the real one, with the configured
 * budgets ({@code quote-estimate-budget} 2 s of work, {@code quote-estimate-wall-limit} 3 s, four types - the defaults
 * of {@link QuoteEstimateProperties}, as {@code application.yml} sets them) and the service's own bounded pool, the
 * question SE2 asks of a 2,000-carton quote in two planned batches: the whole quote and one even batch, at once.
 *
 * <p>The catalogue is the seed's ten vehicle types as the baseline migration inserts them - sizes, payloads, gussets
 * and container doors - with a reference rental price each, since the seed has none and only a priced option can be
 * the suggestion. The carton is a cup carton of 50 x 40 x 30 cm, 6.5 kg.</p>
 */
class QuoteShippingEstimatorRealPlannerTest {

    private static final Logger log = LoggerFactory.getLogger(QuoteShippingEstimatorRealPlannerTest.class);

    /** The configured search: what {@code application.yml} sets and {@link QuoteEstimateProperties} defaults to. */
    private static final QuoteEstimateProperties CONFIGURED = new QuoteEstimateProperties(Duration.ofSeconds(2),
            Duration.ofSeconds(3), 4);

    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final List<VehicleTypeJpaEntity> catalogue = new ArrayList<>();
    private QuoteShippingEstimatorService service;

    @BeforeEach
    void theSeedCatalogue() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(vehicleTypes.findAll()).thenAnswer(call -> List.copyOf(catalogue));
        // V20261111000000__baseline.sql, fulfillment.vehicle_type: code, kind, inner L x W x H, gusset, payload, doors.
        seed("PICKUP", "PICKUP", 1500, 1140, 500, 0, "800", null, null, "500000");
        seed("TRUCK-1T25", "TRUCK", 3100, 1600, 1600, 0, "1250", null, null, "800000");
        seed("TRUCK-2T5", "TRUCK", 4300, 1800, 1800, 0, "2500", null, null, "1200000");
        seed("TRUCK-5T", "TRUCK", 5200, 2050, 2050, 0, "5000", null, null, "1800000");
        seed("TRUCK-8T", "TRUCK", 7400, 2350, 2300, 0, "8000", null, null, "2500000");
        seed("TRUCK-15T", "TRUCK", 9300, 2350, 2400, 0, "15000", null, null, "3200000");
        seed("20DC", "CONTAINER", 5898, 2352, 2393, 150, "28200", 2340, 2280, "3500000");
        seed("40DC", "CONTAINER", 12032, 2352, 2393, 150, "26700", 2340, 2280, "4500000");
        seed("40HC", "CONTAINER", 12032, 2352, 2698, 150, "26500", 2340, 2585, "4800000");
        seed("45HC", "CONTAINER", 13556, 2352, 2698, 150, "27700", 2340, 2585, "5500000");
        // The production constructor: the real LoadPlanner and the service's own bounded pool.
        service = new QuoteShippingEstimatorService(vehicleTypes, CONFIGURED, transactions);
    }

    @AfterEach
    void stopThePool() {
        service.destroy();
    }

    private void seed(String code, String kind, int l, int w, int h, int gusset, String payload, Integer doorW,
                      Integer doorH, String price) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply(code, kind, l, w, h, gusset, doorW, doorH, new BigDecimal(payload), 10, new BigDecimal(price),
                "ACTIVE");
        catalogue.add(t);
    }

    private static List<QuoteShippingEstimator.Carton> cups(int count) {
        return List.of(new QuoteShippingEstimator.Carton("CUP-12OZ", 500, 400, 300, new BigDecimal("6.5"), count));
    }

    /** What SE2 asks of a 2,000-carton quote in two planned batches, at once, timed from the first plan asked. */
    private record Answer(List<QuoteShippingEstimator.VehicleOption> whole,
                          List<QuoteShippingEstimator.VehicleOption> perBatch, Duration took) {
    }

    private Answer se2() {
        // The server Sales ask is warm: one small estimate first, so the class loading and the planner's first
        // compilation are not counted as the search's time.
        service.estimate(cups(40));
        long start = System.nanoTime();
        CompletableFuture<List<QuoteShippingEstimator.VehicleOption>> batch = CompletableFuture.supplyAsync(
                () -> service.estimate(cups(1000)));
        List<QuoteShippingEstimator.VehicleOption> whole = service.estimate(cups(2000));
        List<QuoteShippingEstimator.VehicleOption> perBatch = batch.join();
        Answer answer = new Answer(whole, perBatch, Duration.ofNanos(System.nanoTime() - start));
        log.info("SE2 on the real planner, 2000 cartons + an even batch of 1000, took {} ms", answer.took().toMillis());
        whole.forEach(o -> log.info("whole: {}", o));
        perBatch.forEach(o -> log.info("batch: {}", o));
        return answer;
    }

    @Test
    @DisplayName("2,000 cartons in two batches on the real planner: the whole quote and the even batch each lead with a "
            + "complete, priced option - the suggestion - even where the search ran out of its budget")
    void aLargeQuoteGetsASuggestion() {
        Answer answer = se2();

        for (List<QuoteShippingEstimator.VehicleOption> options : List.of(answer.whole(), answer.perBatch())) {
            QuoteShippingEstimator.VehicleOption suggestion = options.getFirst();
            assertThat(suggestion.unplacedCartons()).as("the first option holds every carton: %s", suggestion)
                    .isZero();
            assertThat(suggestion.timedOut()).as("planned in time: %s", suggestion).isFalse();
            assertThat(suggestion.vehicles()).isPositive();
            assertThat(suggestion.rentalPrice()).as("priced: %s", suggestion).isNotNull();
        }
    }

    @Test
    @DisplayName("2,000 cartons in two batches on the real planner answer within the configured wall limit")
    void aLargeQuoteIsAnsweredWithinTheWallLimit() {
        Answer answer = se2();

        // The planner stops at its own real time cap; both sets run at once on the pool, so the answer comes in about
        // the time of one type.
        assertThat(answer.took()).as("within the wall limit (%s), measured %s ms",
                CONFIGURED.quoteEstimateWallLimit(), answer.took().toMillis())
                .isLessThanOrEqualTo(CONFIGURED.quoteEstimateWallLimit());
    }
}
