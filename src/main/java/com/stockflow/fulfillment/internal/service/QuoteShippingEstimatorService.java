package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.config.ThreadContext;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.loadplanning.CargoPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.KitDistribution;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.loadplanning.PlannedVehicle;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleSpec;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Fulfillment's answer to {@link QuoteShippingEstimator} (HOP-DONG-API-2 SE2): how many vehicles of each of the active
 * vehicle types likely to cost the business least a quote's cartons fill, cheapest first. The same planner as a load
 * plan, asked a smaller question: one {@link SelectionMode#SINGLE_TYPE} plan per type, so Sales see "N trucks of 5 t or
 * M of 8 t" rather than the one best type a single plan picks.
 *
 * <p><b>Cheapest first</b> (owner decision, QUYET-DINH B9): the business hires its own vehicles, so the figure Sales
 * price shipping with must be what costs it least - the lightest types alone made a large quote's figure meaningless
 * (dozens of pickups). Which types are planned is decided before any search, from the cartons' totals: each active
 * type's lower bound of vehicles (the cargo's volume over the type's inner volume, its weight over the payload, the
 * larger, rounded up) times its rental price ({@link #candidates}). The answer is then ordered by its real cost
 * ({@link #cheapestFirst}), so its first option, when complete and priced, is the suggestion. Still a reference: the
 * warehouse's load plan on the real goods is the official one, and the customer never sees it.</p>
 *
 * <p>Fast enough to ask while pricing (QUYET-DINH C4): at most {@code quote-estimate-max-vehicle-types} types, each
 * with its own small work budget and real time cap, all planned at once on a bounded pool of this service's own - so
 * the answer takes about the time of one type, and a burst of requests queues on the pool instead of taking every
 * core. A caller that asks for two sets of cartons at once (the whole quote and one even batch) shares the same pool;
 * each set ranks its own candidates from its own totals. A type's time is counted from when its plan starts running,
 * not from when it was queued (BE-2 review m1): under a burst, a plan that waited for a thread still gets its whole
 * cap, rather than being answered cut off for time it spent queued.</p>
 *
 * <p>At most {@link EstimateCartons#MAX_BOXES} cartons: the SPI is a public entry point, and one package is built per
 * carton before any budget applies, so a count past the cap is refused before anything is allocated (BE-2 review
 * S2-1).</p>
 *
 * <p>No transaction is open while it plans ({@link Propagation#NOT_SUPPORTED}): the vehicle types are read in a short
 * read-only transaction first, and the seconds of search hold no connection.</p>
 */
@Service
class QuoteShippingEstimatorService implements QuoteShippingEstimator, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(QuoteShippingEstimatorService.class);

    /** The planner's seed, as every estimate's: the same cartons give the same answer unless the budget ran out. */
    static final long SEED = LoadEstimateService.SEED;

    /**
     * Beyond the real time cap, how long a type's plan may still take to come back before it is given up: the planner
     * stops at its cap by itself, so this only covers a plan that waited for a free thread of the pool.
     */
    static final Duration GRACE = Duration.ofSeconds(5);

    /**
     * How long a plan may wait in the pool's queue before it is given up unstarted (and answered cut off). Its own cap
     * starts only when it runs, so without this a plan behind a long queue - or in a pool shut down under it - would
     * keep its caller waiting without bound.
     */
    static final Duration QUEUE_PATIENCE = Duration.ofSeconds(30);

    /** A plan not yet running: its own deadline is not set until it starts. */
    private static final long NOT_STARTED = Long.MIN_VALUE;

    private final VehicleTypeJpaRepository vehicleTypes;
    private final QuoteEstimateProperties properties;
    private final TransactionTemplate reads;
    private final Function<LoadPlanRequest, LoadPlanResult> planner;
    private final ExecutorService pool;
    private final Duration grace;
    private final Duration queuePatience;

    @Autowired
    QuoteShippingEstimatorService(VehicleTypeJpaRepository vehicleTypes, QuoteEstimateProperties properties,
                                  PlatformTransactionManager transactionManager) {
        this(vehicleTypes, properties, transactionManager, new LoadPlanner()::plan,
                boundedPool(2 * properties.quoteEstimateMaxVehicleTypes()), GRACE, QUEUE_PATIENCE);
    }

    /** For the tests: a planner of their own (its clock, its pace), the pool to run it on and the grace it gets. */
    QuoteShippingEstimatorService(VehicleTypeJpaRepository vehicleTypes, QuoteEstimateProperties properties,
                                  PlatformTransactionManager transactionManager,
                                  Function<LoadPlanRequest, LoadPlanResult> planner, ExecutorService pool,
                                  Duration grace) {
        this(vehicleTypes, properties, transactionManager, planner, pool, grace, QUEUE_PATIENCE);
    }

    /** For the tests: as above, with how long a plan may wait unstarted in the queue. */
    QuoteShippingEstimatorService(VehicleTypeJpaRepository vehicleTypes, QuoteEstimateProperties properties,
                                  PlatformTransactionManager transactionManager,
                                  Function<LoadPlanRequest, LoadPlanResult> planner, ExecutorService pool,
                                  Duration grace, Duration queuePatience) {
        this.vehicleTypes = vehicleTypes;
        this.properties = properties;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.planner = planner;
        this.pool = pool;
        this.grace = grace;
        this.queuePatience = queuePatience;
    }

    /**
     * Two sets of every type may run at once (the whole quote and an even batch); a request beyond that waits in a
     * bounded queue, and past the queue runs on its caller's thread rather than being refused - unless the caller is a
     * virtual thread ({@link CallerRunsUnlessVirtual}).
     */
    private static ExecutorService boundedPool(int threads) {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory named = task -> {
            Thread thread = new Thread(task, "quote-shipping-estimate-" + n.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64), named,
                new CallerRunsUnlessVirtual());
    }

    /**
     * Past the queue, a plan runs on its caller's thread when that is a platform thread (a request thread: the request
     * waits, nothing is refused), and is refused when it is a virtual one (review fix 2026-12-01). The quote budget and
     * the even batch wait on virtual threads; seconds of CPU-bound search on one would hold its carrier - on a two-core
     * server one of two or three - and every other virtual thread of the application behind it. The refused type is
     * answered as not planned in time, so its batch reads {@code TIMED_OUT}. A pool shut down refuses too.
     */
    static final class CallerRunsUnlessVirtual implements RejectedExecutionHandler {
        @Override
        public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
            if (Thread.currentThread().isVirtual() || executor.isShutdown()) {
                throw new RejectedExecutionException("The quote estimate pool is full");
            }
            task.run();
        }
    }

    @Override
    public void destroy() {
        pool.shutdownNow();
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<VehicleOption> estimate(List<Carton> cartons) {
        requireWithinCap(cartons);
        List<VehicleTypeJpaEntity> types = candidates(reads.execute(s -> activeTypes()), cartons,
                properties.quoteEstimateMaxVehicleTypes());
        List<CargoPackage> packages = packages(cartons);
        List<Running> plans = new ArrayList<>();
        for (VehicleTypeJpaEntity type : types) {
            LoadPlanRequest request = new LoadPlanRequest(packages, List.of(spec(type)), SelectionMode.SINGLE_TYPE,
                    List.of(), KitDistribution.AUTO, false, null, SEED, properties.quoteEstimateBudget(),
                    properties.quoteEstimateWallLimit());
            AtomicLong startedAt = new AtomicLong(NOT_STARTED);
            Future<LoadPlanResult> plan;
            try {
                // The caller's MDC (correlation id) and trace go with the plan to the pool's thread.
                plan = pool.submit(ThreadContext.carry(() -> {
                    startedAt.compareAndSet(NOT_STARTED, System.nanoTime());
                    return planner.apply(request);
                }));
            } catch (RejectedExecutionException full) {
                log.warn("Quote shipping estimate on {} turned away: the pool is full", type.getCode());
                plan = CompletableFuture.failedFuture(full);
            }
            plans.add(new Running(type, plan, startedAt));
        }
        long submitted = System.nanoTime();
        long cap = properties.quoteEstimateWallLimit().plus(grace).toNanos();
        List<Answered> answered = new ArrayList<>();
        for (Running running : plans) {
            answered.add(new Answered(running.type(), option(running.type(), await(running, submitted, cap),
                    packages.size())));
        }
        return cheapestFirst(answered);
    }

    /** A type's plan submitted to the pool, and when it started running ({@link #NOT_STARTED} until it does). */
    private record Running(VehicleTypeJpaEntity type, Future<LoadPlanResult> plan, AtomicLong startedAt) {
    }

    /** A type's option beside the type, for the tie-breaks the option itself does not carry (payload, id). */
    record Answered(VehicleTypeJpaEntity type, VehicleOption option) {
    }

    /**
     * Refuses more cartons than an estimate places, before a single package is built: the sum is taken in
     * {@code long}, so counts whose {@code int} sum would wrap round cannot slip under the cap.
     *
     * @throws BusinessException {@code QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS} above {@link EstimateCartons#MAX_BOXES}
     */
    static void requireWithinCap(List<Carton> cartons) {
        long total = 0;
        for (Carton c : cartons) {
            total += Math.max(0, c.count());
        }
        if (total > EstimateCartons.MAX_BOXES) {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS, "The lines make " + total
                    + " cartons; an estimate places at most " + EstimateCartons.MAX_BOXES);
        }
    }

    /** The active types. Read whole and filtered here: the catalogue is a handful of rows. */
    private List<VehicleTypeJpaEntity> activeTypes() {
        List<VehicleTypeJpaEntity> active = vehicleTypes.findAll().stream().filter(VehicleTypeJpaEntity::isActive)
                .toList();
        if (active.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE,
                    "No vehicle type is in use to estimate with");
        }
        return active;
    }

    /** How far a type can go with the cartons, told without planning. */
    enum Reach {
        /** Every carton fits it alone, and the lower bound is within the vehicles of the type the catalogue allows. */
        ALL,
        /** Some cartons only, or more vehicles than allowed: its plan is bound to leave cartons out. */
        SOME,
        /** No carton fits it, or none of it may be used: its plan places nothing. */
        NONE
    }

    /**
     * An active type as a candidate for these cartons.
     *
     * @param lowerBound fewer vehicles than this cannot carry the cartons even packed solid
     * @param cost       the lower bound times the type's rental price; null without a price
     */
    record Candidate(VehicleTypeJpaEntity type, Reach reach, long lowerBound, BigDecimal cost) {
    }

    /**
     * The types to plan for these cartons, the likely cheapest first, at most {@code max} of them. Each type's lower
     * bound of vehicles comes from the cartons' totals and the capacity the planner works with - the inner volume
     * (length x width x height of the cargo box) and {@code maxPayloadKg}: the larger of {@code ceil(volume / inner
     * volume)} and {@code ceil(weight / payload)}. Ranked by:
     * <ol>
     *   <li>reach: a type that can take every carton before one bound to leave some out; a type that takes none is
     *       dropped - unless no type takes any, when all are kept and answered as they plan;</li>
     *   <li>lower-bound cost ascending, a type with no price after every priced one;</li>
     *   <li>then the lower bound, {@code maxPayloadKg} and {@code code}, ascending.</li>
     * </ol>
     */
    static List<VehicleTypeJpaEntity> candidates(List<VehicleTypeJpaEntity> active, List<Carton> cartons, int max) {
        List<Candidate> all = active.stream().map(t -> candidate(t, cartons)).toList();
        boolean anyTakes = all.stream().anyMatch(c -> c.reach() != Reach.NONE);
        return all.stream().filter(c -> !anyTakes || c.reach() != Reach.NONE)
                .sorted(Comparator.comparing(Candidate::reach)
                        .thenComparing(Candidate::cost, Comparator.nullsLast(Comparator.<BigDecimal>naturalOrder()))
                        .thenComparingLong(Candidate::lowerBound)
                        .thenComparing(c -> c.type().getMaxPayloadKg())
                        .thenComparing(c -> c.type().getCode()))
                .limit(max).map(Candidate::type).toList();
    }

    static Candidate candidate(VehicleTypeJpaEntity type, List<Carton> cartons) {
        VehicleSpec spec = spec(type);
        long volumeMm3 = 0;
        BigDecimal weightKg = BigDecimal.ZERO;
        int taken = 0;
        for (Carton c : cartons) {
            volumeMm3 += (long) c.lengthMm() * c.widthMm() * c.heightMm() * c.count();
            weightKg = weightKg.add(c.weightKg().multiply(BigDecimal.valueOf(c.count())));
            if (takes(spec, c)) {
                taken++;
            }
        }
        long innerMm3 = (long) type.getInnerLengthMm() * type.getInnerWidthMm() * type.getInnerHeightMm();
        long byVolume = (volumeMm3 + innerMm3 - 1) / innerMm3;
        long byWeight = weightKg.divide(type.getMaxPayloadKg(), 0, RoundingMode.CEILING).longValueExact();
        long lowerBound = Math.max(byVolume, byWeight);
        Reach reach = taken == 0 || type.getAvailableCount() == 0 ? Reach.NONE
                : taken < cartons.size() || lowerBound > type.getAvailableCount() ? Reach.SOME : Reach.ALL;
        BigDecimal cost = type.getRentalPrice() == null ? null
                : type.getRentalPrice().multiply(BigDecimal.valueOf(lowerBound));
        return new Candidate(type, reach, lowerBound, cost);
    }

    /**
     * Whether one carton, turned any way (every carton may turn, SE rule), fits the empty cargo box through its door
     * and is not over the payload. Cheap and only necessary: the corner clearance is left to the planner, which reports
     * a carton it still cannot place.
     */
    static boolean takes(VehicleSpec type, Carton carton) {
        if (carton.weightKg().compareTo(type.maxPayloadKg()) > 0) {
            return false;
        }
        int l = carton.lengthMm();
        int w = carton.widthMm();
        int h = carton.heightMm();
        int[][] turns = {{l, w, h}, {l, h, w}, {w, l, h}, {w, h, l}, {h, l, w}, {h, w, l}};
        for (int[] e : turns) {
            // e[0] across, e[1] up, e[2] along the length: the door sees e[0] x e[1].
            if (e[0] <= type.innerWidthMm() && e[1] <= type.innerHeightMm() && e[2] <= type.innerLengthMm()
                    && type.passesDoor(e[0], e[1])) {
                return true;
            }
        }
        return false;
    }

    /**
     * The options by what they would really cost, so the first complete and priced one is the suggestion: a complete
     * option - every carton placed - before an incomplete one, and among incomplete ones fewer cartons left out first;
     * then a priced option before one with no price, the total ({@code vehicles x rentalPrice}) ascending; then fewer
     * vehicles, the lighter payload, the code and the id. The order is total: the same cartons on the same catalogue
     * answer their options in the same order, whatever order the plans came back in.
     *
     * <p>A plan whose search ran out of its budget but placed every carton is complete (BE-2 review, business Q1 /
     * technical Q1): it holds every carton and is a real figure, at worst a vehicle above the tightest - and the large
     * quote B9 is for is exactly the one whose search is likely to run out. Only cartons left out make an option
     * incomplete; a type not planned in time leaves them all out.</p>
     */
    static List<VehicleOption> cheapestFirst(List<Answered> options) {
        List<Answered> sorted = new ArrayList<>(options);
        sorted.sort(Comparator.comparing((Answered a) -> a.option().unplacedCartons() > 0)
                .thenComparingInt(a -> a.option().unplacedCartons())
                .thenComparing(a -> totalCost(a.option()), Comparator.nullsLast(Comparator.<BigDecimal>naturalOrder()))
                .thenComparingInt(a -> a.option().vehicles())
                .thenComparing(a -> a.type().getMaxPayloadKg(),
                        Comparator.nullsLast(Comparator.<BigDecimal>naturalOrder()))
                .thenComparing(a -> a.type().getCode(), Comparator.nullsLast(Comparator.<String>naturalOrder()))
                .thenComparing(a -> a.type().getId(), Comparator.nullsLast(Comparator.<UUID>naturalOrder())));
        return sorted.stream().map(Answered::option).toList();
    }

    /** What the option's vehicles would cost: {@code vehicles x rentalPrice}, or null without a price. */
    private static BigDecimal totalCost(VehicleOption option) {
        return option.rentalPrice() == null ? null
                : option.rentalPrice().multiply(BigDecimal.valueOf(option.vehicles()));
    }

    /**
     * One package per carton; a line's cartons share their line as source. Every carton may turn (SE rule). Called only
     * after {@link #requireWithinCap}: it builds what it is asked for.
     */
    static List<CargoPackage> packages(List<Carton> cartons) {
        List<CargoPackage> out = new ArrayList<>();
        for (int i = 0; i < cartons.size(); i++) {
            Carton c = cartons.get(i);
            String line = "Q" + (i + 1);
            for (int n = 1; n <= c.count(); n++) {
                out.add(new CargoPackage(line + "#" + n, line, c.lengthMm(), c.widthMm(), c.heightMm(), c.weightKg(),
                        true, c.ref(), null, null, false));
            }
        }
        return out;
    }

    private static VehicleSpec spec(VehicleTypeJpaEntity t) {
        return new VehicleSpec(t.getId(), t.getCode(), VehicleKind.valueOf(t.getKind()), t.getInnerLengthMm(),
                t.getInnerWidthMm(), t.getInnerHeightMm(), t.getMaxPayloadKg(), t.getAvailableCount(),
                t.getGussetMm(), t.getDoorWidthMm(), t.getDoorHeightMm());
    }

    /**
     * The type's plan, or null when it did not come back in time or failed: that type is answered as not planned. Its
     * time runs from when it started running ({@code cap}: the real time cap and the grace); while it waits in the
     * queue only {@link #queuePatience} from {@code submitted} bounds it, and a plan given up unstarted is cancelled
     * before it runs.
     */
    private LoadPlanResult await(Running running, long submitted, long cap) {
        Future<LoadPlanResult> plan = running.plan();
        long patience = queuePatience.toNanos();
        long poll = Math.min(cap, TimeUnit.MILLISECONDS.toNanos(50));
        try {
            while (true) {
                long now = System.nanoTime();
                long started = running.startedAt().get();
                // Unstarted: look again shortly, to set its own deadline once it runs.
                long deadline = started == NOT_STARTED ? Math.min(submitted + patience, now + poll) : started + cap;
                try {
                    return plan.get(Math.max(0, deadline - now), TimeUnit.NANOSECONDS);
                } catch (TimeoutException late) {
                    long after = System.nanoTime();
                    long startedNow = running.startedAt().get();
                    boolean outOfTime = startedNow == NOT_STARTED ? after - submitted >= patience
                            : after - startedNow >= cap;
                    if (outOfTime) {
                        plan.cancel(true);
                        log.warn("Quote shipping estimate on {} did not come back in time{}",
                                running.type().getCode(), startedNow == NOT_STARTED ? " (it never started)" : "");
                        return null;
                    }
                }
            }
        } catch (ExecutionException failed) {
            log.warn("Quote shipping estimate on {} failed", running.type().getCode(), failed.getCause());
            return null;
        } catch (CancellationException cancelled) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            plan.cancel(true);
            return null;
        }
    }

    /** A type not planned in time places nothing: every carton unplaced, flagged as cut off and not planned. */
    static VehicleOption option(VehicleTypeJpaEntity type, LoadPlanResult result, int cartons) {
        BigDecimal price = type.getRentalPrice() == null ? null
                : type.getRentalPrice().setScale(0, RoundingMode.HALF_UP);
        String currency = price == null ? null : "VND";
        if (result == null) {
            return new VehicleOption(type.getId(), type.getCode(), type.getName(), 0, 0, cartons, price, currency,
                    true, true);
        }
        List<PlannedVehicle> vehicles = result.vehicles();
        int lastFill = vehicles.isEmpty() ? 0 : fillPercent(vehicles.getLast());
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), vehicles.size(), lastFill,
                result.unplaced().size(), price, currency, result.meta().budgetExhausted(), false);
    }

    /** The larger of the vehicle's volume and weight fill, whole percent, 0..100. */
    static int fillPercent(PlannedVehicle vehicle) {
        BigDecimal volume = vehicle.volumeFillPct() == null ? BigDecimal.ZERO : vehicle.volumeFillPct();
        BigDecimal weight = vehicle.weightFillPct() == null ? BigDecimal.ZERO : vehicle.weightFillPct();
        int pct = volume.max(weight).setScale(0, RoundingMode.HALF_UP).intValue();
        return Math.max(0, Math.min(100, pct));
    }
}
