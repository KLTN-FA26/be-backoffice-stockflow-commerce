package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.config.ThreadContext;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.spi.QuoteFreightPricing;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.Carton;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Fulfillment's answer to {@link QuoteFreightPricing} (shipping fee plan 2026-12-01, VC-5; HOP-DONG-API §1.3): for each
 * delivery batch of a quote, the vehicles the load planner would fill and the price of one, excluding VAT, so that
 * Sales can put a budget on the shipping before any order exists.
 *
 * <p><b>Vehicles</b> come from the same estimate Sales had ({@link QuoteShippingEstimator}): the few active types likely
 * to cost least, cheapest complete by rental price first (QUYET-DINH B9). Only complete options that came back in time
 * are candidates: a type that leaves cartons behind cannot carry the batch at any price.</p>
 *
 * <p><b>Price: the vehicle the planner will plan</b> (review fix 2026-12-01, replacing O-2). The batch is priced on its
 * FIRST candidate in rental order - the type a load plan of these cartons would choose - and on no other, by its own
 * rental price, taken as excluding VAT (O-5). No carrier is asked (decision 2026-12-02, CAR-Q13: the system calls no
 * carrier; the formula is the local one), so the source is always {@code RENTAL_PRICE} with no carrier fields, and the
 * route is {@code PROVINCE_ONLY} for a draft without an address and {@code UNKNOWN} (neither known to stay within the
 * province nor to leave it) for a batch with one. It never walks on to another type to find a price: a budget priced on
 * a truck the warehouse will not book is not the cost of the trip.</p>
 *
 * <p><b>Planning</b> reuses {@link QuoteShippingEstimatorService} as is. Identical batches - the same cartons of the
 * same SKUs, in any order - are planned once, as an even split mostly makes them. The estimator's pool is one for every
 * salesperson and holds two sets of every vehicle type at once; asking it for more only queues plans past their
 * patience, to be answered cut off. So (review fix 2026-12-01, {@link QuoteFreightPricingProperties}):
 * <ul>
 *   <li>one bound, shared by every call - not one per call - says how many compositions plan at once;</li>
 *   <li>a call has a deadline: a composition still waiting for a slot, or still planning, when it passes is
 *       {@code TIMED_OUT};</li>
 *   <li>a call plans at most {@code max-compositions} distinct compositions; the batches of the others are
 *       {@code TOO_MANY_COMPOSITIONS}.</li>
 * </ul>
 * The compositions wait on virtual threads, which do no planning (every plan runs on the estimator's pool, which turns a
 * virtual caller away rather than run a plan on it, see {@link QuoteShippingEstimatorService}), and carry the caller's
 * MDC so their log lines keep the request's correlation id. A batch above {@link EstimateCartons#MAX_BOXES} cartons is
 * not planned (O-20), and a batch with nothing to place has no price.</p>
 *
 * <p>No transaction is open while it plans ({@link Propagation#NOT_SUPPORTED}), so no connection or lock is held while
 * the planner works.</p>
 */
@Service
class QuoteFreightPricingService implements QuoteFreightPricing {

    private static final Logger log = LoggerFactory.getLogger(QuoteFreightPricingService.class);

    static final String PROVINCE_ONLY = RouteKind.PROVINCE_ONLY.name();
    static final String UNKNOWN = RouteKind.UNKNOWN.name();

    private static final int SCALE = 4;

    private final QuoteShippingEstimator estimator;
    /** Compositions planning now, across every call (review fix 2026-12-01): one bound, not one per call. */
    private final Semaphore compositions;
    private final Duration deadline;
    private final int maxCompositions;

    @Autowired
    QuoteFreightPricingService(QuoteShippingEstimator estimator, QuoteFreightPricingProperties properties) {
        this.estimator = estimator;
        this.compositions = new Semaphore(properties.concurrentCompositions(), true);
        this.deadline = properties.deadline();
        this.maxCompositions = properties.maxCompositions();
    }

    /** For the tests: the default bounds. */
    QuoteFreightPricingService(QuoteShippingEstimator estimator) {
        this(estimator, QuoteFreightPricingProperties.DEFAULTS);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Answer price(Route route, List<Batch> batches) {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(route.originWarehouseId(), "route.originWarehouseId");
        Objects.requireNonNull(batches, "batches");
        Map<String, Planned> plans = plan(batches);
        List<BatchPrice> priced = new ArrayList<>(batches.size());
        for (Batch batch : batches) {
            priced.add(choose(batch.batchNo(), plans.get(key(composition(batch)))));
        }
        String routeKind = route.dropOff() == null ? PROVINCE_ONLY : UNKNOWN;
        log.info("Quote freight for {}: {} batch(es), {} distinct composition(s), route {}",
                route.reference(), batches.size(), plans.size(), routeKind);
        return new Answer(routeKind, null, null, List.copyOf(priced));
    }

    // ---- the vehicles -----------------------------------------------------------------------------------------------

    /** A distinct batch's plan, or why it has none. */
    private record Planned(List<VehicleOption> options, NotPriced notPriced) {
    }

    /**
     * A batch's cartons as the planner gets them: those with a positive count, in SKU order, so two batches holding the
     * same cartons are the same composition whatever order the caller listed them in - and are planned once.
     */
    static List<Carton> composition(Batch batch) {
        return batch.cartons() == null ? List.of() : batch.cartons().stream().filter(c -> c.count() > 0)
                .sorted(Comparator.comparing(Carton::ref, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
                        .thenComparingInt(Carton::count))
                .toList();
    }

    /** The same cartons: each SKU's count and measures, in composition order. */
    static String key(List<Carton> composition) {
        return composition.stream()
                .map(c -> c.ref() + "|" + c.count() + "|" + c.lengthMm() + "x" + c.widthMm() + "x" + c.heightMm()
                        + "|" + (c.weightKg() == null ? "" : c.weightKg().stripTrailingZeros().toPlainString()))
                .collect(Collectors.joining("\n"));
    }

    /**
     * Each distinct composition planned once, keyed by {@link #key}, by the shared bound and within the call's deadline
     * (review fix 2026-12-01): a composition without a slot or a plan by the deadline is {@code TIMED_OUT}; past
     * {@code maxCompositions} distinct ones that need planning, {@code TOO_MANY_COMPOSITIONS}. Compositions that need no
     * plan (none to place, above the cap) are answered at once and count against nothing.
     */
    private Map<String, Planned> plan(List<Batch> batches) {
        Map<String, List<Carton>> distinct = new LinkedHashMap<>();
        for (Batch batch : batches) {
            List<Carton> composition = composition(batch);
            distinct.putIfAbsent(key(composition), composition);
        }
        long deadlineAt = System.nanoTime() + deadline.toNanos();
        Map<String, Planned> plans = new LinkedHashMap<>();
        Map<String, Future<Planned>> running = new LinkedHashMap<>();
        ExecutorService waiters = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (Map.Entry<String, List<Carton>> composition : distinct.entrySet()) {
                Planned unplannable = unplannable(composition.getValue());
                if (unplannable != null) {
                    plans.put(composition.getKey(), unplannable);
                } else if (running.size() >= maxCompositions) {
                    plans.put(composition.getKey(), new Planned(List.of(), NotPriced.TOO_MANY_COMPOSITIONS));
                } else {
                    List<Carton> cartons = composition.getValue();
                    // The caller's MDC (correlation id), user and trace go with the waiter, and from it to the pool.
                    running.put(composition.getKey(), waiters.submit(ThreadContext.carry(
                            () -> planInSlot(cartons, deadlineAt))));
                }
            }
            running.forEach((key, future) -> plans.put(key, join(future, deadlineAt)));
        } finally {
            // Not closed (close waits for every task): a waiter given up at the deadline is interrupted and leaves on
            // its own, releasing its slot.
            waiters.shutdownNow();
        }
        long refused = plans.values().stream().filter(p -> p.notPriced() == NotPriced.TOO_MANY_COMPOSITIONS).count();
        if (refused > 0) {
            log.warn("Quote freight: {} distinct batch compositions over the {} one call may plan are not priced",
                    refused, maxCompositions);
        }
        return plans;
    }

    /** Waits for a slot of the shared bound until the deadline, then plans. */
    private Planned planInSlot(List<Carton> cartons, long deadlineAt) throws InterruptedException {
        long wait = deadlineAt - System.nanoTime();
        if (wait <= 0 || !compositions.tryAcquire(wait, TimeUnit.NANOSECONDS)) {
            log.warn("Quote freight: no planning slot free before the deadline ({}); the batch is not priced",
                    deadline);
            return new Planned(List.of(), NotPriced.TIMED_OUT);
        }
        try {
            return planOne(cartons);
        } finally {
            compositions.release();
        }
    }

    /** What needs no plan: no carton to place (no price), or more than the planner places (O-20). */
    private static Planned unplannable(List<Carton> cartons) {
        long total = cartons.stream().mapToLong(Carton::count).sum();
        if (total > EstimateCartons.MAX_BOXES) {
            return new Planned(List.of(), NotPriced.TOO_MANY_CARTONS);
        }
        if (cartons.isEmpty()) {
            // Nothing measurable to place: no option, so no price - never a vehicle type picked for nothing.
            return new Planned(List.of(), NotPriced.NO_PRICED_VEHICLE);
        }
        return null;
    }

    /**
     * Plans one composition. The planner's own refusals are a batch's reason, not the caller's error: the estimate of
     * the other batches still comes back, and the caller decides what a batch with no price means for the budget.
     */
    private Planned planOne(List<Carton> cartons) {
        try {
            return new Planned(estimator.estimate(cartons), null);
        } catch (BusinessException refused) {
            if (refused.errorCode() == ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS) {
                return new Planned(List.of(), NotPriced.TOO_MANY_CARTONS);
            }
            if (refused.errorCode() == ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE) {
                return new Planned(List.of(), NotPriced.NO_VEHICLE_TYPE);
            }
            throw refused;
        }
    }

    /** A composition's plan by the deadline; past it, {@code TIMED_OUT} and the waiter interrupted. */
    private Planned join(Future<Planned> plan, long deadlineAt) {
        try {
            return plan.get(Math.max(0, deadlineAt - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            plan.cancel(true);
            log.warn("Quote freight: a batch was not planned within the call's deadline ({})", deadline);
            return new Planned(List.of(), NotPriced.TIMED_OUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            plan.cancel(true);
            return new Planned(List.of(), NotPriced.TIMED_OUT);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Planning a quote batch failed", failed.getCause());
        }
    }

    /** The options a batch may go on: planned in time, every carton placed. */
    private static List<VehicleOption> candidates(Planned planned) {
        return planned.options().stream().filter(o -> !o.timedOut() && o.unplacedCartons() == 0).toList();
    }

    // ---- the choice -------------------------------------------------------------------------------------------------

    private BatchPrice choose(int batchNo, Planned planned) {
        if (planned.notPriced() != null) {
            return notPriced(batchNo, planned.options(), planned.notPriced());
        }
        List<VehicleOption> options = planned.options();
        List<VehicleOption> candidates = candidates(planned);
        if (candidates.isEmpty()) {
            boolean allTimedOut = !options.isEmpty() && options.stream().allMatch(VehicleOption::timedOut);
            return notPriced(batchNo, options, allTimedOut ? NotPriced.TIMED_OUT : NotPriced.NO_PRICED_VEHICLE);
        }
        // The vehicle the planner will plan: the first candidate in rental order, and only it (review fix 2026-12-01).
        VehicleOption first = candidates.getFirst();
        // Its own rental price, never another type's: the budget is of the truck that will be booked.
        if (first.rentalPrice() != null) {
            return rental(batchNo, options, first);
        }
        return notPriced(batchNo, options, NotPriced.NO_PRICED_VEHICLE);
    }

    private static BatchPrice notPriced(int batchNo, List<VehicleOption> options, NotPriced reason) {
        return new BatchPrice(batchNo, options, null, null, null, null, null, null, null, null, null, null, null,
                reason);
    }

    /** The type's rental price of one vehicle, taken as excluding VAT (O-5). */
    private static BatchPrice rental(int batchNo, List<VehicleOption> options, VehicleOption option) {
        BigDecimal excl = option.rentalPrice().setScale(SCALE, RoundingMode.HALF_UP);
        return new BatchPrice(batchNo, options, chosen(option), PriceSource.RENTAL_PRICE, null, null, null, null, null,
                null, null, excl, cost(option, excl), null);
    }

    private static Chosen chosen(VehicleOption option) {
        return new Chosen(option.vehicleTypeId(), option.code(), option.name(), option.vehicles(),
                option.lastVehicleFillPercent());
    }

    private static BigDecimal cost(VehicleOption option, BigDecimal unitExclVat) {
        return unitExclVat.multiply(BigDecimal.valueOf(option.vehicles())).setScale(SCALE, RoundingMode.HALF_UP);
    }
}
