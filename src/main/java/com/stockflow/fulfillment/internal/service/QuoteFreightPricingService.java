package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.CarrierConnectionType;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierPickupPointJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierServiceCodeJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierPickupPointJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierServiceCodeJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.order.spi.QuoteFreightPricing;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.Carton;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Fulfillment's answer to {@link QuoteFreightPricing} (shipping fee plan 2026-12-01, HOP-DONG-API §1.3, VC-5): what
 * the vehicles of each delivery batch of a quote would cost, excluding VAT, so that Sales can put a budget on the
 * shipping before any order exists.
 *
 * <p><b>Which vehicle</b> stays the rental catalogue's choice (QUYET-DINH B9, §8 O-2): the planner's options in its
 * order, cheapest complete by rental price first. Only complete options that came back in time are candidates; a
 * vehicle type that leaves cartons behind cannot carry the batch at any price.</p>
 *
 * <p><b>Which price</b>: a candidate is priced by the carrier when the route allows it - an address to drive to, an
 * active API carrier with a pickup point at the origin warehouse, the drop-off in the pickup's province (Ahamove runs
 * within one, E24), the vehicle type mapped to a service code there, and the carrier pricing that code - because what
 * the business will really pay is the carrier's price, not the catalogue's. Ahamove's price includes VAT, so it is
 * split ({@code totalPrice - vatFee}; a missing {@code vatFee} counts as 0, O-4, which can only raise the budget).
 * Otherwise the candidate takes its rental price, taken as excluding VAT (O-5). The first candidate with a price is
 * chosen, and every batch records where its price came from and why not the carrier, so that a budget built on a
 * catalogue figure is never mistaken for a carrier's.</p>
 *
 * <p><b>One carrier call per estimate</b>, not per batch: the batches share the route, so one vehicle of a type costs
 * the same in each; one call asks every mapped code of every candidate of every batch. The order time is tomorrow 09:00
 * in Vietnam (O-3): Ahamove refuses an order time too far ahead, the delivery date is mostly unknown, and "now" would
 * price a night or rush-hour surcharge depending on when Sales clicked - a fixed day-time slot gives a normal price and
 * the same answer all day. A carrier that refuses or does not answer is never an error (O-19): the batch falls back to
 * the rental price with the reason, so Sales are never blocked by a carrier.</p>
 *
 * <p><b>Planning</b> reuses {@link QuoteShippingEstimatorService} as is. Identical batches - the same cartons of the
 * same SKUs - are planned once, as an even split mostly makes them. Distinct compositions run at most
 * {@link #CONCURRENT_COMPOSITIONS} at a time: the estimator's own pool is sized for two sets of every vehicle type at
 * once, and asking it for more only queues plans past their patience, to be answered cut off. The compositions wait on
 * virtual threads, which do no planning; every plan still runs on the estimator's pool. A batch above
 * {@link EstimateCartons#MAX_BOXES} cartons is not planned (O-20).</p>
 *
 * <p>No transaction is open while it plans or calls the carrier ({@link Propagation#NOT_SUPPORTED}): planning takes
 * seconds and the carrier answers over the network, so the facts it needs are read in short read-only transactions
 * before and between, and neither a connection nor a lock is held while it waits.</p>
 */
@Service
class QuoteFreightPricingService implements QuoteFreightPricing {

    private static final Logger log = LoggerFactory.getLogger(QuoteFreightPricingService.class);

    /** Vietnam's time, in which "tomorrow 09:00" is meant (O-3). */
    static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    /** The carrier is asked for a pickup at this hour of the next day (O-3). */
    static final LocalTime ORDER_HOUR = LocalTime.of(9, 0);

    /** How many distinct batch compositions are planned at once: the estimator's pool takes two sets at a time. */
    static final int CONCURRENT_COMPOSITIONS = 2;

    static final String INTRA_PROVINCE = "INTRA_PROVINCE";
    static final String INTER_PROVINCE = "INTER_PROVINCE";
    static final String PROVINCE_ONLY = "PROVINCE_ONLY";

    /** What {@code carrierEnvironment} says when the fake Ahamove answered: its price is a formula, not a carrier's. */
    static final String FAKE_ENVIRONMENT = "FAKE";

    private static final int SCALE = 4;

    private final QuoteShippingEstimator estimator;
    private final CarrierJpaRepository carriers;
    private final CarrierPickupPointJpaRepository pickupPoints;
    private final CarrierServiceCodeJpaRepository serviceCodes;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final CarrierEstimates estimates;
    private final AhamoveProperties ahamove;
    private final TransactionTemplate reads;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    QuoteFreightPricingService(QuoteShippingEstimator estimator, CarrierJpaRepository carriers,
                               CarrierPickupPointJpaRepository pickupPoints,
                               CarrierServiceCodeJpaRepository serviceCodes,
                               VehicleTypeJpaRepository vehicleTypes, CarrierEstimates estimates,
                               AhamoveProperties ahamove, PlatformTransactionManager transactionManager, Clock clock) {
        this.estimator = estimator;
        this.carriers = carriers;
        this.pickupPoints = pickupPoints;
        this.serviceCodes = serviceCodes;
        this.vehicleTypes = vehicleTypes;
        this.estimates = estimates;
        this.ahamove = ahamove;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Answer price(Route route, List<Batch> batches) {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(route.originWarehouseId(), "route.originWarehouseId");
        Objects.requireNonNull(batches, "batches");
        Map<Integer, List<Carton>> compositionOf = new LinkedHashMap<>();
        for (int i = 0; i < batches.size(); i++) {
            compositionOf.put(i, composition(batches.get(i)));
        }
        Map<List<Carton>, Planned> plans = plan(new LinkedHashSet<>(compositionOf.values()));

        Set<UUID> candidateTypes = new LinkedHashSet<>();
        for (Planned planned : plans.values()) {
            planned.candidates().forEach(o -> candidateTypes.add(o.vehicleTypeId()));
        }
        Facts facts = reads.execute(s -> facts(route, candidateTypes));

        Instant orderTime = orderTime();
        List<String> codes = new ArrayList<>(new LinkedHashSet<>(candidateTypes.stream()
                .map(facts::codeOf).filter(Objects::nonNull).toList()));
        Asked asked = facts.routeMissing() == null && !codes.isEmpty() ? ask(facts, route, codes, orderTime) : null;

        List<BatchPrice> prices = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            prices.add(batchPrice(batches.get(i).batchNo(), plans.get(compositionOf.get(i)), facts, asked));
        }
        // The pickup point is the only place the origin's province is known (a warehouse has none): without one, the
        // route is not known to stay in one province, which is what a carrier needs - so it is not called intra.
        String routeKind = route.dropOff() == null ? PROVINCE_ONLY
                : facts.pickup() != null && facts.pickup().getProvinceCode().equals(route.deliveryProvinceCode())
                ? INTRA_PROVINCE : INTER_PROVINCE;
        log.info("Quote freight for {}: {} batch(es), {} distinct composition(s), route {}, carrier {}",
                route.reference(), batches.size(), plans.size(), routeKind,
                asked == null ? "not asked" : facts.carrier().getCode());
        return new Answer(routeKind, facts.pickup() == null ? null : facts.pickup().getProvinceCode(),
                asked == null ? null : orderTime, prices);
    }

    /** Tomorrow 09:00 in Vietnam, from the clock (O-3). */
    Instant orderTime() {
        return LocalDate.now(clock.withZone(VIETNAM)).plusDays(1).atTime(ORDER_HOUR).atZone(VIETNAM).toInstant();
    }

    // ---------------------------------------------------------------------------------------------------- planning

    /**
     * A batch's cartons as the planner gets them: those with a positive count, in SKU order, so two batches holding the
     * same cartons are the same key whatever order the caller listed them in - and are planned once, the same way.
     */
    static List<Carton> composition(Batch batch) {
        return batch.cartons().stream().filter(c -> c.count() > 0)
                .sorted(Comparator.comparing(Carton::ref, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
                        .thenComparingInt(Carton::count))
                .toList();
    }

    /**
     * The planner's answer for one composition, or why there is none.
     *
     * @param candidates the options that can carry the batch: back in time, every carton placed; in the planner's order
     */
    record Planned(List<VehicleOption> options, List<VehicleOption> candidates, NotPriced notPlanned) {

        static Planned of(List<VehicleOption> options) {
            return new Planned(options, options.stream().filter(o -> !o.timedOut() && o.unplacedCartons() == 0)
                    .toList(), null);
        }

        static Planned not(NotPriced reason) {
            return new Planned(List.of(), List.of(), reason);
        }
    }

    private Map<List<Carton>, Planned> plan(Set<List<Carton>> compositions) {
        Map<List<Carton>, Planned> out = new HashMap<>();
        if (compositions.size() <= 1) {
            compositions.forEach(c -> out.put(c, planOne(c)));
            return out;
        }
        Semaphore slots = new Semaphore(CONCURRENT_COMPOSITIONS);
        Map<List<Carton>, Future<Planned>> running = new LinkedHashMap<>();
        try (ExecutorService waiters = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<Carton> composition : compositions) {
                running.put(composition, waiters.submit(() -> {
                    slots.acquire();
                    try {
                        return planOne(composition);
                    } finally {
                        slots.release();
                    }
                }));
            }
            for (Map.Entry<List<Carton>, Future<Planned>> plan : running.entrySet()) {
                out.put(plan.getKey(), join(plan.getValue()));
            }
        }
        return out;
    }

    private static Planned join(Future<Planned> plan) {
        try {
            return plan.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while the quote's batches were planned", interrupted);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Planning a quote batch failed", failed.getCause());
        }
    }

    /**
     * Plans one composition. The planner's own refusals are a batch's reason, not the caller's error: the estimate of
     * the other batches still comes back, and the caller decides what a batch with no price means for the budget.
     */
    private Planned planOne(List<Carton> cartons) {
        long total = cartons.stream().mapToLong(Carton::count).sum();
        if (total > EstimateCartons.MAX_BOXES) {
            return Planned.not(NotPriced.TOO_MANY_CARTONS);
        }
        if (cartons.isEmpty()) {
            // Nothing measurable to place: no option, so no price - never a vehicle type picked for nothing.
            return Planned.not(NotPriced.NO_PRICED_VEHICLE);
        }
        try {
            return Planned.of(estimator.estimate(cartons));
        } catch (BusinessException refused) {
            if (refused.errorCode() == ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE) {
                return Planned.not(NotPriced.NO_VEHICLE_TYPE);
            }
            if (refused.errorCode() == ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS) {
                return Planned.not(NotPriced.TOO_MANY_CARTONS);
            }
            throw refused;
        }
    }

    // ------------------------------------------------------------------------------------------------------- facts

    /**
     * What the database says about the route and the candidates.
     *
     * @param rentalPrices the rental price of each candidate type that has one
     * @param carrier      the API carrier that would price the route: the first by code with a pickup point at the
     *                     origin warehouse (O-6); null when there is none
     * @param routeMissing why the carrier cannot price this route at all; null when it may be asked
     * @param codes        the carrier's service code of each vehicle type in the pickup's province; empty unless the
     *                     carrier may be asked
     */
    record Facts(Map<UUID, BigDecimal> rentalPrices, CarrierJpaEntity carrier, CarrierPickupPointJpaEntity pickup,
                 CarrierPriceMissing routeMissing, Map<UUID, String> codes) {

        String codeOf(UUID vehicleTypeId) {
            return codes.get(vehicleTypeId);
        }
    }

    private Facts facts(Route route, Set<UUID> candidateTypes) {
        Map<UUID, BigDecimal> rentalPrices = new HashMap<>();
        if (!candidateTypes.isEmpty()) {
            for (VehicleTypeJpaEntity type : vehicleTypes.findAllById(candidateTypes)) {
                if (type.getRentalPrice() != null) {
                    rentalPrices.put(type.getId(), type.getRentalPrice());
                }
            }
        }
        List<CarrierJpaEntity> apiCarriers = carriers.findAll().stream().filter(CarrierJpaEntity::isActive)
                .filter(c -> CarrierConnectionType.API_BOOKING.name().equals(c.getConnectionType()))
                .sorted(Comparator.comparing(CarrierJpaEntity::getCode)).toList();
        Map<UUID, CarrierPickupPointJpaEntity> pointByCarrier = apiCarriers.isEmpty() ? Map.of()
                : pickupPoints.findByWarehouseId(route.originWarehouseId()).stream().collect(Collectors.toMap(
                        CarrierPickupPointJpaEntity::getCarrierId, Function.identity(), (a, b) -> a));
        CarrierJpaEntity carrier = apiCarriers.stream().filter(c -> pointByCarrier.containsKey(c.getId())).findFirst()
                .orElse(null);
        CarrierPickupPointJpaEntity pickup = carrier == null ? null : pointByCarrier.get(carrier.getId());

        CarrierPriceMissing missing;
        if (route.dropOff() == null) {
            missing = CarrierPriceMissing.NO_ADDRESS;
        } else if (apiCarriers.isEmpty()) {
            missing = CarrierPriceMissing.NO_API_CARRIER;
        } else if (pickup == null) {
            missing = CarrierPriceMissing.NO_PICKUP_POINT;
        } else if (!pickup.getProvinceCode().equals(route.deliveryProvinceCode())) {
            missing = CarrierPriceMissing.INTER_PROVINCE;
        } else {
            missing = null;
        }
        Map<UUID, String> codes = new HashMap<>();
        if (missing == null) {
            for (CarrierServiceCodeJpaEntity mapped
                    : serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(carrier.getId())) {
                if (pickup.getProvinceCode().equals(mapped.getProvinceCode())) {
                    codes.putIfAbsent(mapped.getVehicleTypeId(), mapped.getServiceCode());
                }
            }
        }
        return new Facts(rentalPrices, carrier, pickup, missing, codes);
    }

    // ----------------------------------------------------------------------------------------------------- carrier

    /**
     * The carrier's answer for the codes asked.
     *
     * @param byCode      the estimate of each code the carrier answered for
     * @param answered    false when no answer came back (or the call could not be made): every code is "no answer"
     * @param refusalCode the carrier's code when it refused the whole call
     */
    record Asked(String carrierCode, String environment, Map<String, CarrierBookingGateway.ServiceEstimate> byCode,
                 boolean answered, String refusalCode) { }

    /**
     * One call, no transaction open. Never throws: a carrier without its key, a sealed key that no longer opens, or
     * anything else that keeps the call from being made is "no answer" for the budget (O-19); the booking, not the
     * quote, is where such a carrier is fixed.
     */
    private Asked ask(Facts facts, Route route, List<String> codes, Instant orderTime) {
        CarrierJpaEntity carrier = facts.carrier();
        String environment = ahamove != null && ahamove.fake() ? FAKE_ENVIRONMENT : carrier.getApiEnvironment();
        CarrierPickupPointJpaEntity pickup = facts.pickup();
        DropOff dropOff = route.dropOff();
        List<CarrierBookingGateway.Stop> stops = List.of(
                new CarrierBookingGateway.Stop(pickup.getAddress(), pickup.getContactName(), pickup.getContactPhone(),
                        null, pickup.getGeo()),
                new CarrierBookingGateway.Stop(dropOff.addressLine(), dropOff.recipientName(), dropOff.phone(),
                        route.reference(), dropOff.geo()));
        CarrierEstimates.Result result;
        try {
            result = estimates.estimate(carrier, stops, codes, orderTime, null);
        } catch (RuntimeException failed) {
            log.warn("Quote freight for {}: carrier {} could not be asked ({}); rental prices are used",
                    route.reference(), carrier.getCode(), failed.toString());
            return new Asked(carrier.getCode(), environment, Map.of(), false, null);
        }
        if (!result.available()) {
            CarrierBookingGateway.CarrierCallFailed failed = result.callFailed();
            boolean answered = failed != null && failed.answered();
            return new Asked(carrier.getCode(), environment, Map.of(), answered,
                    answered ? failed.code() : null);
        }
        Map<String, CarrierBookingGateway.ServiceEstimate> byCode = new HashMap<>();
        for (CarrierBookingGateway.ServiceEstimate e : result.estimates()) {
            byCode.putIfAbsent(e.serviceCode(), e);
        }
        String wholeCall = result.callFailed() == null ? null : result.callFailed().code();
        return new Asked(carrier.getCode(), environment, byCode, true, wholeCall);
    }

    // ------------------------------------------------------------------------------------------------------ prices

    /** A candidate's price of one vehicle, or none, and why the carrier did not give it. */
    private record Unit(PriceSource source, BigDecimal inclVat, BigDecimal vat, BigDecimal exclVat,
                        CarrierPriceMissing missing, String refusalCode, String serviceCode) {

        boolean priced() {
            return source != null;
        }
    }

    private BatchPrice batchPrice(int batchNo, Planned planned, Facts facts, Asked asked) {
        if (planned.notPlanned() != null) {
            return notPriced(batchNo, planned.options(), planned.notPlanned());
        }
        for (VehicleOption candidate : planned.candidates()) {
            Unit unit = unitOf(candidate, facts, asked);
            if (unit.priced()) {
                BigDecimal cost = unit.exclVat().multiply(BigDecimal.valueOf(candidate.vehicles()))
                        .setScale(SCALE, RoundingMode.HALF_UP);
                Chosen chosen = new Chosen(candidate.vehicleTypeId(), candidate.code(), candidate.name(),
                        candidate.vehicles(), candidate.lastVehicleFillPercent());
                return new BatchPrice(batchNo, planned.options(), chosen, unit.source(), unit.missing(),
                        asked == null ? null : asked.carrierCode(), asked == null ? null : asked.environment(),
                        unit.refusalCode(), unit.serviceCode(), unit.inclVat(), unit.vat(), unit.exclVat(), cost,
                        null);
            }
        }
        boolean allTimedOut = !planned.options().isEmpty() && planned.options().stream()
                .allMatch(VehicleOption::timedOut);
        return notPriced(batchNo, planned.options(), allTimedOut ? NotPriced.TIMED_OUT : NotPriced.NO_PRICED_VEHICLE);
    }

    private static BatchPrice notPriced(int batchNo, List<VehicleOption> options, NotPriced reason) {
        return new BatchPrice(batchNo, options, null, null, null, null, null, null, null, null, null, null, null,
                reason);
    }

    /**
     * The carrier's price of the candidate when the route, the mapping and the carrier allow it; else its rental
     * price, with why the carrier did not price it; else no price at all (the walk goes on to the next candidate).
     */
    private static Unit unitOf(VehicleOption candidate, Facts facts, Asked asked) {
        String code = facts.codeOf(candidate.vehicleTypeId());
        CarrierPriceMissing missing;
        String refusal = null;
        if (facts.routeMissing() != null) {
            missing = facts.routeMissing();
        } else if (code == null) {
            missing = CarrierPriceMissing.NO_SERVICE_CODE;
        } else if (asked == null || !asked.answered()) {
            missing = CarrierPriceMissing.CARRIER_NO_ANSWER;
        } else {
            CarrierBookingGateway.ServiceEstimate e = asked.byCode().get(code);
            if (e != null && e.priced()) {
                BigDecimal vat = e.vatFee() == null ? BigDecimal.ZERO : e.vatFee();
                return new Unit(PriceSource.AHAMOVE_ESTIMATE, e.totalPrice().setScale(SCALE, RoundingMode.HALF_UP),
                        vat.setScale(SCALE, RoundingMode.HALF_UP),
                        e.totalPrice().subtract(vat).setScale(SCALE, RoundingMode.HALF_UP), null, null, code);
            }
            missing = CarrierPriceMissing.CARRIER_REFUSED;
            refusal = e != null && e.refusalCode() != null ? e.refusalCode() : asked.refusalCode();
        }
        BigDecimal rental = facts.rentalPrices().get(candidate.vehicleTypeId());
        if (rental == null) {
            return new Unit(null, null, null, null, missing, refusal, code);
        }
        return new Unit(PriceSource.RENTAL_PRICE, null, null, rental.setScale(SCALE, RoundingMode.HALF_UP), missing,
                refusal, code);
    }
}
