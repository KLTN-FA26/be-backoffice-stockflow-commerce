package com.stockflow.fulfillment.internal.service;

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
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Fulfillment's answer to {@link QuoteShippingEstimator} (HOP-DONG-API-2 SE2): how many vehicles of each of the first
 * active vehicle types a quote's cartons fill. The same planner as a load plan, asked a smaller question: one
 * {@link SelectionMode#SINGLE_TYPE} plan per type, so Sales see "N trucks of 5 t or M of 8 t" rather than the one best
 * type a single plan picks.
 *
 * <p>Fast enough to ask while pricing (QUYET-DINH C4): at most {@code quote-estimate-max-vehicle-types} types, the
 * lightest payloads first, each with its own small work budget and real time cap, all planned at once on a bounded pool
 * of this service's own - so the answer takes about the time of one type, and a burst of requests queues on the pool
 * instead of taking every core. A caller that asks for two sets of cartons at once (the whole quote and one even
 * batch) shares the same pool.</p>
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

    private final VehicleTypeJpaRepository vehicleTypes;
    private final QuoteEstimateProperties properties;
    private final TransactionTemplate reads;
    private final Function<LoadPlanRequest, LoadPlanResult> planner;
    private final ExecutorService pool;
    private final Duration grace;

    @Autowired
    QuoteShippingEstimatorService(VehicleTypeJpaRepository vehicleTypes, QuoteEstimateProperties properties,
                                  PlatformTransactionManager transactionManager) {
        this(vehicleTypes, properties, transactionManager, new LoadPlanner()::plan,
                boundedPool(2 * properties.quoteEstimateMaxVehicleTypes()), GRACE);
    }

    /** For the tests: a planner of their own (its clock, its pace), the pool to run it on and the grace it gets. */
    QuoteShippingEstimatorService(VehicleTypeJpaRepository vehicleTypes, QuoteEstimateProperties properties,
                                  PlatformTransactionManager transactionManager,
                                  Function<LoadPlanRequest, LoadPlanResult> planner, ExecutorService pool,
                                  Duration grace) {
        this.vehicleTypes = vehicleTypes;
        this.properties = properties;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.planner = planner;
        this.pool = pool;
        this.grace = grace;
    }

    /**
     * Two sets of every type may run at once (the whole quote and an even batch); a request beyond that waits in a
     * bounded queue, and past the queue runs on its caller's thread rather than being refused.
     */
    private static ExecutorService boundedPool(int threads) {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory named = task -> {
            Thread thread = new Thread(task, "quote-shipping-estimate-" + n.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64), named,
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    @Override
    public void destroy() {
        pool.shutdownNow();
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<VehicleOption> estimate(List<Carton> cartons) {
        List<VehicleTypeJpaEntity> types = reads.execute(s -> activeTypes());
        List<CargoPackage> packages = packages(cartons);
        List<Future<LoadPlanResult>> plans = new ArrayList<>();
        for (VehicleTypeJpaEntity type : types) {
            LoadPlanRequest request = new LoadPlanRequest(packages, List.of(spec(type)), SelectionMode.SINGLE_TYPE,
                    List.of(), KitDistribution.AUTO, false, null, SEED, properties.quoteEstimateBudget(),
                    properties.quoteEstimateWallLimit());
            plans.add(pool.submit(() -> planner.apply(request)));
        }
        long deadline = System.nanoTime() + properties.quoteEstimateWallLimit().plus(grace).toNanos();
        List<VehicleOption> options = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            options.add(option(types.get(i), await(plans.get(i), deadline, types.get(i)), packages.size()));
        }
        return options;
    }

    /**
     * The active types, lightest payload first then by code, at most as many as configured. Read whole and filtered
     * here: the catalogue is a handful of rows.
     */
    private List<VehicleTypeJpaEntity> activeTypes() {
        List<VehicleTypeJpaEntity> active = vehicleTypes.findAll(Sort.by("maxPayloadKg", "code")).stream()
                .filter(VehicleTypeJpaEntity::isActive).limit(properties.quoteEstimateMaxVehicleTypes()).toList();
        if (active.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE,
                    "No vehicle type is in use to estimate with");
        }
        return active;
    }

    /** One package per carton; a line's cartons share their line as source. Every carton may turn (SE rule). */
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

    /** The type's plan, or null when it did not come back in time or failed: that type is answered as not planned. */
    private static LoadPlanResult await(Future<LoadPlanResult> plan, long deadline, VehicleTypeJpaEntity type) {
        try {
            return plan.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            plan.cancel(true);
            log.warn("Quote shipping estimate on {} did not come back in time", type.getCode());
            return null;
        } catch (ExecutionException failed) {
            log.warn("Quote shipping estimate on {} failed", type.getCode(), failed.getCause());
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            plan.cancel(true);
            return null;
        }
    }

    /** A type not planned in time places nothing: every carton unplaced, flagged as cut off. */
    static VehicleOption option(VehicleTypeJpaEntity type, LoadPlanResult result, int cartons) {
        BigDecimal price = type.getRentalPrice() == null ? null
                : type.getRentalPrice().setScale(0, RoundingMode.HALF_UP);
        String currency = price == null ? null : "VND";
        if (result == null) {
            return new VehicleOption(type.getId(), type.getCode(), type.getName(), 0, 0, cartons, price, currency,
                    true);
        }
        List<PlannedVehicle> vehicles = result.vehicles();
        int lastFill = vehicles.isEmpty() ? 0 : fillPercent(vehicles.getLast());
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), vehicles.size(), lastFill,
                result.unplaced().size(), price, currency, result.meta().budgetExhausted());
    }

    /** The larger of the vehicle's volume and weight fill, whole percent, 0..100. */
    static int fillPercent(PlannedVehicle vehicle) {
        BigDecimal volume = vehicle.volumeFillPct() == null ? BigDecimal.ZERO : vehicle.volumeFillPct();
        BigDecimal weight = vehicle.weightFillPct() == null ? BigDecimal.ZERO : vehicle.weightFillPct();
        int pct = volume.max(weight).setScale(0, RoundingMode.HALF_UP).intValue();
        return Math.max(0, Math.min(100, pct));
    }
}
