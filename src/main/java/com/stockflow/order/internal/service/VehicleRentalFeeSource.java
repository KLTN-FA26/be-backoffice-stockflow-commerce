package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The redelivery fee suggestion from the company's own vehicles (WF-05 redelivery spec §3.9.1, A16; kltn-docs 17 §4.15
 * step 64a): what the trip costs the business, which hires its own vehicles - vehicles x the vehicle type's reference
 * {@code rental_price}, from the same load planner as the Sales shipping estimate of a quote
 * ({@link QuoteShippingEstimator}, implemented by fulfillment).
 *
 * <ul>
 *   <li>{@link RedeliveryMode#OWN_TRIP}: the cost of the returned cartons alone.</li>
 *   <li>{@link RedeliveryMode#WITH_NEXT_BATCH}: what the returned cartons add to the next batch's trip - the cost of
 *       both together less the batch alone, never below 0 (cartons that fit the spare room of the batch's vehicles add
 *       nothing, which is the right answer). The two estimates run side by side.</li>
 * </ul>
 *
 * <p>The cost of an estimate is its first option - the spi puts the cheapest complete priced option first and calls it
 * the suggestion - when that option is complete (every carton placed, not timed out) and priced; anything else prices
 * nothing ({@code NO_PRICED_VEHICLE}, or {@code TIMED_OUT} when no type was planned in time). A suggestion, never a
 * rule: Sales enter the fee.</p>
 */
@Component
@Order(100)
class VehicleRentalFeeSource implements RedeliveryFeeSource {

    static final String SOURCE = "VEHICLE_RENTAL_ESTIMATE";
    static final String NO_PRICED_VEHICLE = "NO_PRICED_VEHICLE";
    static final String TIMED_OUT = "TIMED_OUT";

    private final QuoteShippingEstimator estimator;
    /** Runs the next batch's own estimate beside the joint one; it only waits on fulfillment's own pool. */
    private final ExecutorService beside = Executors.newVirtualThreadPerTaskExecutor();

    VehicleRentalFeeSource(QuoteShippingEstimator estimator) {
        this.estimator = estimator;
    }

    @Override
    public Optional<SourcedFee> price(FeeQuestion question) {
        if (question.mode() == RedeliveryMode.OWN_TRIP || question.nextBatch() == null
                || question.nextBatch().isEmpty()) {
            List<VehicleOption> withReturned = estimator.estimate(together(question.returned(),
                    question.mode() == RedeliveryMode.OWN_TRIP ? List.of() : question.nextBatch()));
            BigDecimal cost = cost(withReturned);
            // With a next batch that has nothing to measure, its trip alone costs nothing the estimate knows of.
            return Optional.of(answer(cost, withReturned, List.of(), notPriced(withReturned)));
        }
        CompletableFuture<List<VehicleOption>> aloneLater = CompletableFuture.supplyAsync(
                () -> estimator.estimate(question.nextBatch()), beside);
        List<VehicleOption> withReturned = estimator.estimate(together(question.returned(), question.nextBatch()));
        List<VehicleOption> alone = join(aloneLater);
        BigDecimal both = cost(withReturned);
        BigDecimal batchOnly = cost(alone);
        if (both == null || batchOnly == null) {
            String why = TIMED_OUT.equals(notPriced(withReturned)) || TIMED_OUT.equals(notPriced(alone)) ? TIMED_OUT
                    : NO_PRICED_VEHICLE;
            return Optional.of(answer(null, withReturned, alone, why));
        }
        return Optional.of(answer(both.subtract(batchOnly).max(BigDecimal.ZERO), withReturned, alone, null));
    }

    private static SourcedFee answer(BigDecimal amount, List<VehicleOption> withReturned, List<VehicleOption> alone,
                                     String why) {
        return new SourcedFee(amount, amount == null ? null : "VND", SOURCE, amount == null ? why : null,
                withReturned, alone);
    }

    /**
     * The cost of an estimate: its first option's vehicles x rental price, whole VND half up, when that option is
     * complete and priced; null otherwise.
     */
    static BigDecimal cost(List<VehicleOption> options) {
        if (options == null || options.isEmpty()) {
            return null;
        }
        VehicleOption first = options.getFirst();
        if (first.timedOut() || first.unplacedCartons() > 0 || first.rentalPrice() == null) {
            return null;
        }
        return first.rentalPrice().multiply(BigDecimal.valueOf(first.vehicles())).setScale(0, RoundingMode.HALF_UP);
    }

    /** Why an estimate priced nothing: no type planned in time, or no complete option with a price. */
    private static String notPriced(List<VehicleOption> options) {
        if (cost(options) != null) {
            return null;
        }
        return !options.isEmpty() && options.stream().allMatch(VehicleOption::timedOut) ? TIMED_OUT
                : NO_PRICED_VEHICLE;
    }

    /**
     * Both sets of cartons as one call takes them: a SKU in both is one entry, its counts added - the spi wants each
     * {@code ref} once, and the same SKU has the same carton.
     */
    static List<QuoteShippingEstimator.Carton> together(List<QuoteShippingEstimator.Carton> a,
                                                       List<QuoteShippingEstimator.Carton> b) {
        Map<String, QuoteShippingEstimator.Carton> byRef = new LinkedHashMap<>();
        List<QuoteShippingEstimator.Carton> all = new ArrayList<>(a);
        if (b != null) {
            all.addAll(b);
        }
        for (QuoteShippingEstimator.Carton c : all) {
            byRef.merge(c.ref(), c, (x, y) -> new QuoteShippingEstimator.Carton(x.ref(), x.lengthMm(), x.widthMm(),
                    x.heightMm(), x.weightKg(), x.count() + y.count()));
        }
        return List.copyOf(byRef.values());
    }

    private static List<VehicleOption> join(CompletableFuture<List<VehicleOption>> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }
}
