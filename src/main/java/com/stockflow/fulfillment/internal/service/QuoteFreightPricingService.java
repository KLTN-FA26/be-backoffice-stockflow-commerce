package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.config.ThreadContext;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.CarrierConnectionType;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierPickupPointJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierServiceCodeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierBookingJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierServiceCodeJpaRepository;
import com.stockflow.order.spi.QuoteFreightPricing;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.Carton;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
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
 * FIRST candidate in rental order - the type a load plan of these cartons would choose - and on no other. That type is
 * priced by the carrier (Ahamove) when the route allows it - an address (not a province alone), an active API carrier
 * with a pickup point at the origin warehouse, in the delivery's province (Ahamove runs within one, E24), the type
 * mapped to a service code there, and the carrier priced that code - and by its own rental price otherwise, taken as
 * excluding VAT (O-5), with why the carrier did not price it ({@code CARRIER_REFUSED} and the carrier's code,
 * {@code NO_SERVICE_CODE}, ...), so that a budget built on a catalogue figure is never mistaken for a carrier's. It never
 * walks on to another type to find a carrier price: a budget priced on a truck the warehouse will not book is not the
 * cost of the trip. A carrier that does not answer, or a key that cannot be opened, is not an error either (O-19): the
 * rental price, with the reason. Sales are never blocked.</p>
 *
 * <p><b>One carrier call per estimate</b>, not per batch: every batch shares the route, so one vehicle of a type costs
 * the same in each. The call asks the mapped code of every batch's first candidate at once, through
 * {@link CarrierEstimates} (the booking dialog's estimate and its cache). Ahamove's price includes VAT
 * ({@code vat_fee}), so the price kept is {@code total - vat} (VC-4); an answer without {@code vat_fee} counts it 0
 * (O-4, which can only raise the budget). The order time asked is tomorrow 09:00 in Vietnam (O-3): Ahamove refuses a
 * time more than about a month ahead, the delivery day is usually unknown or later, and "now" would price night or
 * rush-hour surcharges depending on when Sales clicked - a fixed day-time slot gives a normal price, the same all day.
 * Ahamove keeps no price: the contingency covers what moves (VC-4).</p>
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
 * <p>No transaction is open while it plans or calls the carrier ({@link Propagation#NOT_SUPPORTED}): the carrier, its
 * pickup point and its codes are read first in a short read-only transaction, so neither a connection nor a lock is
 * held while the planner works or the carrier answers.</p>
 */
@Service
class QuoteFreightPricingService implements QuoteFreightPricing {

    private static final Logger log = LoggerFactory.getLogger(QuoteFreightPricingService.class);

    /** O-3: the day after the estimate, at nine in the morning in Vietnam. */
    static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    static final LocalTime ORDER_TIME = LocalTime.of(9, 0);

    /** What the estimate says of a fake carrier ({@code stockflow.fulfillment.ahamove.mode=fake}): its own formula. */
    static final String FAKE_ENVIRONMENT = "FAKE";

    static final String INTRA_PROVINCE = RouteKind.INTRA_PROVINCE.name();
    static final String INTER_PROVINCE = RouteKind.INTER_PROVINCE.name();
    static final String PROVINCE_ONLY = RouteKind.PROVINCE_ONLY.name();
    static final String UNKNOWN = RouteKind.UNKNOWN.name();

    private static final int SCALE = 4;

    private final QuoteShippingEstimator estimator;
    private final CarrierJpaRepository carriers;
    private final CarrierBookingJpaRepository bookings;
    private final CarrierServiceCodeJpaRepository serviceCodes;
    private final CarrierEstimates estimates;
    private final boolean fakeCarrier;
    private final Clock clock;
    private final TransactionTemplate reads;
    /** Compositions planning now, across every call (review fix 2026-12-01): one bound, not one per call. */
    private final Semaphore compositions;
    private final Duration deadline;
    private final int maxCompositions;

    @Autowired
    QuoteFreightPricingService(QuoteShippingEstimator estimator, CarrierJpaRepository carriers,
                               CarrierBookingJpaRepository bookings, CarrierServiceCodeJpaRepository serviceCodes,
                               CarrierEstimates estimates, AhamoveProperties ahamove, Clock clock,
                               PlatformTransactionManager transactionManager, QuoteFreightPricingProperties properties) {
        this(estimator, carriers, bookings, serviceCodes, estimates, ahamove != null && ahamove.fake(), clock,
                transactionManager, properties);
    }

    /** For the tests: whether the carrier is the fake one, without its properties; the default bounds. */
    QuoteFreightPricingService(QuoteShippingEstimator estimator, CarrierJpaRepository carriers,
                               CarrierBookingJpaRepository bookings, CarrierServiceCodeJpaRepository serviceCodes,
                               CarrierEstimates estimates, boolean fakeCarrier, Clock clock,
                               PlatformTransactionManager transactionManager) {
        this(estimator, carriers, bookings, serviceCodes, estimates, fakeCarrier, clock, transactionManager,
                QuoteFreightPricingProperties.DEFAULTS);
    }

    /** For the tests: as above, with the bounds given. */
    QuoteFreightPricingService(QuoteShippingEstimator estimator, CarrierJpaRepository carriers,
                               CarrierBookingJpaRepository bookings, CarrierServiceCodeJpaRepository serviceCodes,
                               CarrierEstimates estimates, boolean fakeCarrier, Clock clock,
                               PlatformTransactionManager transactionManager, QuoteFreightPricingProperties properties) {
        this.estimator = estimator;
        this.carriers = carriers;
        this.bookings = bookings;
        this.serviceCodes = serviceCodes;
        this.estimates = estimates;
        this.fakeCarrier = fakeCarrier;
        this.clock = clock;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.compositions = new Semaphore(properties.concurrentCompositions(), true);
        this.deadline = properties.deadline();
        this.maxCompositions = properties.maxCompositions();
    }

    /**
     * Who prices the route: the carrier, its pickup point and its service codes per vehicle type in the delivery's
     * province, or why nobody does ({@code missing}).
     *
     * @param mapped vehicle type id to the carrier's service code, in the pickup's province; empty when not eligible
     */
    private record Carrier(String routeKind, String pickupProvinceCode, CarrierJpaEntity carrier,
                           CarrierPickupPointJpaEntity pickup, Map<UUID, String> mapped, CarrierPriceMissing missing) {

        boolean eligible() {
            return missing == null;
        }
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Answer price(Route route, List<Batch> batches) {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(route.originWarehouseId(), "route.originWarehouseId");
        Objects.requireNonNull(batches, "batches");
        Carrier carrier = reads.execute(s -> carrierOf(route));
        Map<String, Planned> plans = plan(batches);
        // One call for every batch: the codes of every candidate type of every batch that are mapped in the province.
        Asked asked = carrier.eligible() ? ask(carrier, route, plans.values()) : null;
        List<BatchPrice> priced = new ArrayList<>(batches.size());
        for (Batch batch : batches) {
            priced.add(choose(batch.batchNo(), plans.get(key(composition(batch))), carrier, asked));
        }
        log.info("Quote freight for {}: {} batch(es), {} distinct composition(s), route {}, carrier {}",
                route.reference(), batches.size(), plans.size(), carrier.routeKind(),
                asked == null ? "not asked" : carrier.carrier().getCode());
        return new Answer(carrier.routeKind(), carrier.pickupProvinceCode(), asked == null ? null : asked.orderTime(),
                List.copyOf(priced));
    }

    // ---- the route --------------------------------------------------------------------------------------------------

    /**
     * VC-5 in its order: an address; an active API carrier (the first by code, O-6) with a pickup point at the origin
     * warehouse; the pickup in the delivery's province. The route kind follows the pickup point when there is one; a
     * warehouse no API carrier picks up at has no province on record, so its route is {@code UNKNOWN} - neither known
     * to stay within the province nor to leave it (review fix 2026-12-01: it used to be recorded INTER_PROVINCE).
     */
    private Carrier carrierOf(Route route) {
        List<CarrierJpaEntity> api = carriers.findAll().stream()
                .filter(c -> c.isActive() && CarrierConnectionType.API_BOOKING.name().equals(c.getConnectionType()))
                .sorted(Comparator.comparing(CarrierJpaEntity::getCode)).toList();
        CarrierJpaEntity chosen = null;
        CarrierPickupPointJpaEntity pickup = null;
        for (CarrierJpaEntity candidate : api) {
            CarrierPickupPointJpaEntity point = bookings.pickupPoint(candidate.getId(), route.originWarehouseId())
                    .orElse(null);
            if (point != null) {
                chosen = candidate;
                pickup = point;
                break;
            }
        }
        String pickupProvince = pickup == null ? null : pickup.getProvinceCode();
        if (route.dropOff() == null) {
            return new Carrier(PROVINCE_ONLY, pickupProvince, null, null, Map.of(), CarrierPriceMissing.NO_ADDRESS);
        }
        if (api.isEmpty()) {
            return new Carrier(UNKNOWN, null, null, null, Map.of(), CarrierPriceMissing.NO_API_CARRIER);
        }
        if (pickup == null) {
            return new Carrier(UNKNOWN, null, null, null, Map.of(), CarrierPriceMissing.NO_PICKUP_POINT);
        }
        boolean intra = pickupProvince != null && pickupProvince.equals(route.deliveryProvinceCode());
        String kind = intra ? INTRA_PROVINCE : INTER_PROVINCE;
        if (!intra) {
            return new Carrier(kind, pickupProvince, null, pickup, Map.of(), CarrierPriceMissing.INTER_PROVINCE);
        }
        Map<UUID, String> mapped = new LinkedHashMap<>();
        for (CarrierServiceCodeJpaEntity code : serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(
                chosen.getId())) {
            if (pickupProvince.equals(code.getProvinceCode())) {
                mapped.putIfAbsent(code.getVehicleTypeId(), code.getServiceCode());
            }
        }
        return new Carrier(kind, pickupProvince, chosen, pickup, Map.copyOf(mapped), null);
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

    // ---- the carrier ------------------------------------------------------------------------------------------------

    /**
     * The carrier's answer for every code asked, or why there is none.
     *
     * @param noAnswer the call did not come back (or could not be made): every mapped type falls back
     */
    private record Asked(Instant orderTime, Map<String, CarrierBookingGateway.ServiceEstimate> byCode,
                         boolean noAnswer, String refusalCode, String environment) {
    }

    /**
     * One call, no transaction open. Never throws: a carrier without its key, a sealed key that no longer opens, or
     * anything else that keeps the call from being made is "no answer" for the budget (O-19); the booking, not the
     * quote, is where such a carrier is fixed.
     */
    private Asked ask(Carrier carrier, Route route, Collection<Planned> plans) {
        Set<String> codes = new LinkedHashSet<>();
        for (Planned planned : plans) {
            List<VehicleOption> candidates = planned.notPriced() == null ? candidates(planned) : List.of();
            String code = candidates.isEmpty() ? null : carrier.mapped().get(candidates.getFirst().vehicleTypeId());
            if (code != null) {
                codes.add(code);
            }
        }
        if (codes.isEmpty()) {
            return null;
        }
        Instant orderTime = orderTime();
        CarrierPickupPointJpaEntity pickup = carrier.pickup();
        DropOff dropOff = route.dropOff();
        List<CarrierBookingGateway.Stop> stops = List.of(
                new CarrierBookingGateway.Stop(pickup.getAddress(), pickup.getContactName(), pickup.getContactPhone(),
                        null, pickup.getGeo()),
                new CarrierBookingGateway.Stop(dropOff.addressLine(), dropOff.recipientName(), dropOff.phone(),
                        route.reference(), dropOff.geo()));
        String environment = fakeCarrier ? FAKE_ENVIRONMENT : carrier.carrier().getApiEnvironment();
        CarrierEstimates.Result result;
        try {
            result = estimates.estimate(carrier.carrier(), stops, List.copyOf(codes), orderTime, null);
        } catch (RuntimeException unavailable) {
            // No key to call with (secrets unavailable, the settings gone): for Sales, the same as no answer (O-19).
            log.warn("Quote freight for {}: carrier {} could not be asked ({}); rental prices are used",
                    route.reference(), carrier.carrier().getCode(), unavailable.toString());
            return new Asked(orderTime, Map.of(), true, null, environment);
        }
        if (result == null || !result.available()) {
            if (result == null) {
                return new Asked(orderTime, Map.of(), true, null, environment);
            }
            CarrierBookingGateway.CarrierCallFailed failed = result.callFailed();
            boolean answered = failed != null && failed.answered();
            return new Asked(orderTime, Map.of(), !answered, answered ? failed.code() : null, environment);
        }
        Map<String, CarrierBookingGateway.ServiceEstimate> byCode = new LinkedHashMap<>();
        result.estimates().forEach(e -> byCode.putIfAbsent(e.serviceCode(), e));
        String wholeCall = result.callFailed() == null ? null : result.callFailed().code();
        return new Asked(orderTime, byCode, false, wholeCall, environment);
    }

    /** O-3: tomorrow 09:00 in Vietnam. */
    Instant orderTime() {
        return clock.instant().atZone(ZONE).toLocalDate().plusDays(1).atTime(ORDER_TIME).atZone(ZONE).toInstant();
    }

    // ---- the choice -------------------------------------------------------------------------------------------------

    private BatchPrice choose(int batchNo, Planned planned, Carrier carrier, Asked asked) {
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
        String code = carrier.mapped().get(first.vehicleTypeId());
        CarrierPriceMissing missing;
        String refusal = null;
        if (!carrier.eligible()) {
            missing = carrier.missing();
        } else if (code == null || asked == null) {
            missing = CarrierPriceMissing.NO_SERVICE_CODE;
        } else if (asked.noAnswer()) {
            missing = CarrierPriceMissing.CARRIER_NO_ANSWER;
        } else {
            CarrierBookingGateway.ServiceEstimate estimate = asked.byCode().get(code);
            if (estimate != null && estimate.priced()) {
                return carrierPriced(batchNo, options, first, estimate, carrier, asked, code);
            }
            missing = CarrierPriceMissing.CARRIER_REFUSED;
            refusal = estimate != null && estimate.refusalCode() != null ? estimate.refusalCode() : asked.refusalCode();
        }
        // Its own rental price, never another type's carrier price: the budget is of the truck that will be booked.
        if (first.rentalPrice() != null) {
            return rental(batchNo, options, first, missing, carrier, asked, code, refusal);
        }
        return notPriced(batchNo, options, NotPriced.NO_PRICED_VEHICLE);
    }

    private static BatchPrice notPriced(int batchNo, List<VehicleOption> options, NotPriced reason) {
        return new BatchPrice(batchNo, options, null, null, null, null, null, null, null, null, null, null, null,
                reason);
    }

    /** The carrier's price of one vehicle, without its VAT (VC-4; a missing VAT is 0, O-4). */
    private static BatchPrice carrierPriced(int batchNo, List<VehicleOption> options, VehicleOption option,
                                            CarrierBookingGateway.ServiceEstimate estimate, Carrier carrier,
                                            Asked asked, String code) {
        BigDecimal incl = estimate.totalPrice();
        BigDecimal vat = estimate.vatFee() == null ? BigDecimal.ZERO : estimate.vatFee();
        BigDecimal excl = incl.subtract(vat).setScale(SCALE, RoundingMode.HALF_UP);
        return new BatchPrice(batchNo, options, chosen(option), PriceSource.AHAMOVE_ESTIMATE, null,
                carrier.carrier().getCode(), asked.environment(), null, code,
                incl.setScale(SCALE, RoundingMode.HALF_UP), vat.setScale(SCALE, RoundingMode.HALF_UP), excl,
                cost(option, excl), null);
    }

    /** The type's rental price of one vehicle, taken as excluding VAT (O-5), with why the carrier did not price it. */
    private static BatchPrice rental(int batchNo, List<VehicleOption> options, VehicleOption option,
                                     CarrierPriceMissing missing, Carrier carrier, Asked asked, String code,
                                     String refusalCode) {
        BigDecimal excl = option.rentalPrice().setScale(SCALE, RoundingMode.HALF_UP);
        boolean called = asked != null && carrier.carrier() != null;
        // carrierEnvironment says whose price it is (PRODUCTION, STAGING, FAKE): a rental price is no carrier's, so null.
        return new BatchPrice(batchNo, options, chosen(option), PriceSource.RENTAL_PRICE, missing,
                called ? carrier.carrier().getCode() : null, null, refusalCode, code,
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
