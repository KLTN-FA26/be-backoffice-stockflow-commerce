package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.CarrierConnectionType;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.FreightOverrunReview;
import com.stockflow.fulfillment.internal.domain.FreightOverrunRule;
import com.stockflow.fulfillment.internal.domain.LoadFreightBudget;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.FreightOverrunReviewJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanVehicleJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.FreightOverrunReviewJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.FreightBudgetSettings;
import com.stockflow.order.api.FreightCharges;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * See {@link FreightOverrunReviews}. The rule is {@link FreightOverrunRule}'s and the review's states are
 * {@link FreightOverrunReview}'s; this keeps the rows, takes the locks and builds the views.
 *
 * <p>Lock order, as {@link FreightOverrunReviews} says: a request takes the load row only ({@code FOR UPDATE}), the
 * last of the locks a booking takes (plan vehicle → load row); a decision takes the review row only; a booking reads
 * the reviews without a lock. No path holds a review's lock and then asks for a load's, so none can wait in a circle.</p>
 */
@Service
class FreightOverrunReviewService implements FreightOverrunReviews {

    private static final Logger log = LoggerFactory.getLogger(FreightOverrunReviewService.class);

    private final FreightOverrunReviewJpaRepository reviews;
    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadShipmentJpaRepository loadMembers;
    private final ShipmentJpaRepository shipments;
    private final LoadPlanVehicleJpaRepository planVehicles;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final CarrierJpaRepository carriers;
    private final LoadFreightBudgets budgets;
    private final FreightBudgetSettings settings;
    private final CarrierEstimatePreview estimates;
    private final FreightCharges orders;
    private final CustomerService customers;
    private final IdentityService identities;
    private final WarehouseService warehouses;
    private final ApplicationEventPublisher events;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    FreightOverrunReviewService(FreightOverrunReviewJpaRepository reviews, DispatchLoadJpaRepository loads,
                                DispatchLoadShipmentJpaRepository loadMembers, ShipmentJpaRepository shipments,
                                LoadPlanVehicleJpaRepository planVehicles, VehicleTypeJpaRepository vehicleTypes,
                                CarrierJpaRepository carriers, LoadFreightBudgets budgets,
                                FreightBudgetSettings settings, CarrierEstimatePreview estimates, FreightCharges orders,
                                CustomerService customers, IdentityService identities, WarehouseService warehouses,
                                ApplicationEventPublisher events, TransactionOperations tx, Clock clock) {
        this.reviews = reviews;
        this.loads = loads;
        this.loadMembers = loadMembers;
        this.shipments = shipments;
        this.planVehicles = planVehicles;
        this.vehicleTypes = vehicleTypes;
        this.carriers = carriers;
        this.budgets = budgets;
        this.settings = settings;
        this.estimates = estimates;
        this.orders = orders;
        this.customers = customers;
        this.identities = identities;
        this.warehouses = warehouses;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ the check of a booking (§1.10)

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchLoad.BookedPrice priceForBooking(UUID loadId, String loadCode, UUID carrierId, Price price,
                                                    Instant at) {
        LoadFreightBudget budget = budgets.of(loadId);
        BigDecimal threshold = settings.current().overrunThresholdPercent();
        if (!price.available()) {
            if (budget.checked()) {
                // O-7: a trip with a budget is never booked unchecked; nothing is claimed, nothing sent to the carrier.
                throw new BusinessException(ErrorCode.FREIGHT_PRICE_UNAVAILABLE, ("Trip %s: the carrier gave no "
                        + "price for the planned vehicle just now").formatted(loadCode))
                        .localized("refusal.freight.priceUnavailable", loadCode);
            }
            // Coordinator 2026-12-01: a trip that is not checked books as before, its price unknown - recorded as such
            // (UNAVAILABLE), so the P&L tells it from a booking of before the change (review fix 2026-12-01).
            return new DispatchLoad.BookedPrice(null, null, FreightOverrunRule.PriceSource.UNAVAILABLE, at,
                    budget.budget(), budget.status(), threshold, null);
        }
        UUID reviewId = null;
        if (FreightOverrunRule.needsApproval(budget.status(), budget.budget(), threshold, price.exclVat())) {
            List<FreightOverrunRule.Approval> approved = reviews.findUsable(loadId, carrierId, budget.budget())
                    .stream().map(r -> r.toDomain().approval().orElseThrow()).toList();
            reviewId = FreightOverrunRule.covering(approved, carrierId, budget.budget(), price.exclVat())
                    .map(FreightOverrunRule.Approval::reviewId)
                    .orElseThrow(() -> approvalRequired(loadCode, price.exclVat(), budget.budget(), threshold));
        }
        return new DispatchLoad.BookedPrice(price.exclVat(), price.vat(), price.source(), at, budget.budget(),
                budget.status(), threshold, reviewId);
    }

    private static BusinessException approvalRequired(String loadCode, BigDecimal price, BigDecimal budget,
                                                      BigDecimal threshold) {
        BigDecimal overrun = FreightOverrunRule.overrunPercent(price, budget);
        String overrunText = overrun == null ? "-" : overrun.toPlainString();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("price", price);
        details.put("budget", budget);
        if (overrun != null) {
            details.put("overrunPercent", overrun);
        }
        details.put("thresholdPercent", threshold);
        details.put("approvalLimit", FreightOverrunRule.approvalLimit(budget, threshold));
        return new BusinessException(ErrorCode.FREIGHT_OVERRUN_APPROVAL_REQUIRED, ("Trip %s: %s is %s%% over its "
                + "budget of %s (threshold %s%%): the Sales Manager must approve it").formatted(loadCode,
                plain(price), overrunText, plain(budget), plain(threshold)),
                List.of(new FieldError("price", plain(price), "FREIGHT_OVERRUN"),
                        new FieldError("budget", plain(budget), "FREIGHT_OVERRUN"),
                        new FieldError("overrunPercent", overrunText, "FREIGHT_OVERRUN"),
                        new FieldError("thresholdPercent", plain(threshold), "FREIGHT_OVERRUN")),
                details, "refusal.freight.overrunApprovalRequired", loadCode, plain(price), plain(budget),
                overrunText, plain(threshold));
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Price carrierPrice(UUID loadId, UUID carrierId, Instant pickupAt, List<UUID> stopShipmentIds) {
        CarrierEstimatePreview.Preview preview;
        try {
            preview = estimates.preview(loadId, carrierId, pickupAt, stopShipmentIds);
        } catch (BusinessException notFound) {
            throw notFound;
        } catch (RuntimeException unexpected) {
            // Never an error for the carrier's sake: no price, which a trip with a budget refuses (O-7) and a trip
            // with none books without (coordinator, 2026-12-01).
            log.warn("Load {}: the carrier's estimate could not be read ({}); no price", loadId, unexpected.toString());
            return new Price(null, null, FreightOverrunRule.PriceSource.CARRIER_ESTIMATE, null);
        }
        return preview.rows().stream().filter(CarrierEstimatePreview.Row::planned)
                .filter(r -> r.totalPrice() != null).findFirst()
                .map(r -> new Price(r.totalPrice().subtract(r.vatFee() == null ? BigDecimal.ZERO : r.vatFee())
                        .setScale(4, RoundingMode.HALF_UP), r.vatFee(), FreightOverrunRule.PriceSource.CARRIER_ESTIMATE,
                        r.serviceCode()))
                .orElseGet(() -> new Price(null, null, FreightOverrunRule.PriceSource.CARRIER_ESTIMATE, null));
    }

    // ------------------------------------------------------------------ F3

    @Override
    @Transactional(readOnly = true)
    public BudgetView budget(UUID loadId) {
        DispatchLoadJpaEntity load = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(load.getWarehouseId());
        LoadFreightBudget budget = budgets.of(loadId);
        BigDecimal threshold = settings.current().overrunThresholdPercent();
        List<FreightOverrunReviewJpaEntity> ofLoad = reviews.findByLoadIdOrderByRequestedAtDescIdDesc(loadId);
        List<ReviewView> views = views(ofLoad, Map.of(loadId, budget));
        Map<UUID, ReviewView> byId = views.stream().collect(Collectors.toMap(ReviewView::id, Function.identity()));
        ReviewView pending = ofLoad.stream().filter(r -> r.getStatus() == FreightOverrunReview.Status.REQUESTED)
                .findFirst().map(r -> byId.get(r.getId())).orElse(null);
        List<ReviewView> usable = views.stream().filter(ReviewView::usable).toList();
        ReviewView rejected = ofLoad.stream().filter(r -> r.getStatus() == FreightOverrunReview.Status.REJECTED)
                .findFirst().map(r -> byId.get(r.getId())).orElse(null);
        Map<UUID, FreightCharges.Charge> sold = ordersOf(budget.orders().stream()
                .map(LoadFreightBudget.OrderBudget::orderId).toList());
        Map<UUID, String> names = customerNames(sold.values());
        List<OrderBudget> ofOrders = budget.orders().stream().map(o -> {
            FreightCharges.Charge order = sold.get(o.orderId());
            return new OrderBudget(o.orderId(), order == null ? null : order.orderNumber(),
                    order == null ? null : names.get(order.customerId()), o.cartons(), o.budget());
        }).toList();
        return new BudgetView(loadId, load.getCode(), budget.budget(), budget.status().name(), threshold,
                budget.checked() ? FreightOverrunRule.approvalLimit(budget.budget(), threshold) : null,
                budget.cartons(),
                budget.cartonsWithoutBudget(), ofOrders, pending, usable, rejected);
    }

    // ------------------------------------------------------------------ F5

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Requested request(UUID loadId, Request request, CurrentUser actor) {
        Objects.requireNonNull(request.requestId(), "requestId");
        FreightOverrunReviewJpaEntity replay = tx.execute(s -> reviews.findByRequestId(request.requestId())
                .orElse(null));
        if (replay != null) {
            return replayed(replay, loadId);
        }
        CarrierJpaEntity carrier = tx.execute(s -> {
            DispatchLoadJpaEntity header = loads.findById(loadId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
            WarehouseScope.requireWarehouse(header.getWarehouseId());
            return carriers.findById(request.carrierId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.CARRIER_NOT_FOUND));
        });
        Price price;
        if (CarrierConnectionType.API_BOOKING.name().equals(carrier.getConnectionType())) {
            if (request.agreedPrice() != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Carrier %s is priced by its own estimate: "
                        + "no price is typed").formatted(carrier.getCode()),
                        List.of(FieldError.localized("agreedPrice", "not given for a carrier booked through its API",
                                null, "refusal.freight.agreedPriceNotTyped", carrier.getCode())))
                        .localized("refusal.freight.agreedPriceNotTyped", carrier.getCode());
            }
            // §1.10: the carrier's estimate of the planned vehicle, with nothing open while it answers.
            price = carrierPrice(loadId, carrier.getId(), request.pickupAt(), request.stopShipmentIds());
            if (!price.available()) {
                throw new BusinessException(ErrorCode.FREIGHT_PRICE_UNAVAILABLE, ("Carrier %s gave no price for the "
                        + "planned vehicle just now").formatted(carrier.getCode()))
                        .localized("error.FREIGHT_PRICE_UNAVAILABLE");
            }
        } else {
            price = Price.agreed(requireAgreedPrice(request.agreedPrice()));
        }
        try {
            return tx.execute(s -> insert(loadId, carrier, price, request, actor));
        } catch (DataIntegrityViolationException raced) {
            String cause = String.valueOf(raced.getMostSpecificCause().getMessage());
            if (cause.contains("uk_freight_overrun_review_request")) {
                return replayed(tx.execute(s -> reviews.findByRequestId(request.requestId()).orElseThrow()), loadId);
            }
            if (cause.contains("uk_freight_overrun_review_pending")) {
                throw pending(loadId);
            }
            throw raced;
        }
    }

    private Requested insert(UUID loadId, CarrierJpaEntity carrier, Price price, Request request, CurrentUser actor) {
        DispatchLoadJpaEntity load = loads.lockById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(load.getWarehouseId());
        if (load.getStatus() != LoadStatus.PLANNED && load.getStatus() != LoadStatus.VEHICLE_BOOKED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: its price is approved "
                    + "before loading starts").formatted(load.getCode(), load.getStatus()))
                    .localized("refusal.freight.reviewLoadStarted", load.getCode());
        }
        LoadFreightBudget budget = budgets.of(loadId);
        BigDecimal threshold = settings.current().overrunThresholdPercent();
        Instant now = clock.instant();
        FreightOverrunReview review = FreightOverrunReview.request(Identifiers.newId(), request.requestId(), loadId,
                load.getCode(), carrier.getId(), price.exclVat(), price.source(), price.serviceCode(),
                request.pickupAt(), budget, threshold, request.note(), actor.userId(), now);
        // Review fix 2026-12-01: an approval of this load, carrier and budget at this price or above already lets the
        // booking through (the covering rule a booking runs): a second one would only queue work for the approver.
        List<FreightOverrunRule.Approval> approved = reviews.findUsable(loadId, carrier.getId(), budget.budget())
                .stream().map(r -> r.toDomain().approval().orElseThrow()).toList();
        FreightOverrunRule.covering(approved, carrier.getId(), budget.budget(), price.exclVat()).ifPresent(a -> {
            throw new BusinessException(ErrorCode.FREIGHT_OVERRUN_NOT_NEEDED, ("Trip %s: an approval already covers "
                    + "%s at carrier %s").formatted(load.getCode(), plain(price.exclVat()), carrier.getCode()))
                    .localized("refusal.freight.overrunAlreadyApproved", load.getCode());
        });
        if (reviews.findPending(loadId).isPresent()) {
            throw pending(loadId);
        }
        FreightOverrunReviewJpaEntity row = reviews.saveAndFlush(new FreightOverrunReviewJpaEntity(review.snapshot()));
        events.publishEvent(new FreightOverrunReviewRequested(row.getId(), loadId, load.getCode(), actor.userId(),
                review.priceExclVat(), review.overrunPercent()));
        log.info("Load {}: overrun approval asked for {} at carrier {} ({}% over a budget of {})", load.getCode(),
                plain(review.priceExclVat()), carrier.getCode(), review.overrunPercent(), plain(budget.budget()));
        return new Requested(views(List.of(row), Map.of(loadId, budget)).getFirst(), true);
    }

    private Requested replayed(FreightOverrunReviewJpaEntity row, UUID loadId) {
        if (!row.getLoadId().equals(loadId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "That request id asked about another load")
                    .localized("refusal.freight.requestIdOtherLoad");
        }
        return new Requested(tx.execute(s -> {
            DispatchLoadJpaEntity load = loads.findById(loadId).orElseThrow();
            WarehouseScope.requireWarehouse(load.getWarehouseId());
            return views(List.of(row), Map.of()).getFirst();
        }), false);
    }

    private static BigDecimal requireAgreedPrice(BigDecimal agreed) {
        if (agreed == null || agreed.signum() < 0 || agreed.stripTrailingZeros().scale() > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A carrier booked by hand needs the agreed price, "
                    + "whole VND excluding VAT", List.of(FieldError.localized("agreedPrice",
                    "required: the price agreed with the carrier, whole VND excluding VAT", null,
                    "refusal.freight.agreedPriceRequired"))).localized("refusal.freight.agreedPriceRequired");
        }
        return agreed.setScale(4, RoundingMode.UNNECESSARY);
    }

    private BusinessException pending(UUID loadId) {
        return new BusinessException(ErrorCode.FREIGHT_OVERRUN_REVIEW_PENDING,
                "Load %s already has a request waiting for approval".formatted(loadId))
                .localized("error.FREIGHT_OVERRUN_REVIEW_PENDING");
    }

    // ------------------------------------------------------------------ F6-F8

    @Override
    @Transactional
    public ReviewView approve(UUID reviewId, long version, String note, CurrentUser actor) {
        FreightOverrunReviewJpaEntity row = lockReview(reviewId, version);
        FreightOverrunReview review = row.toDomain();
        review.approve(actor.userId(), note, clock.instant());
        return decided(row, review);
    }

    @Override
    @Transactional
    public ReviewView reject(UUID reviewId, long version, String reason, CurrentUser actor) {
        FreightOverrunReviewJpaEntity row = lockReview(reviewId, version);
        FreightOverrunReview review = row.toDomain();
        review.reject(actor.userId(), reason, clock.instant());
        return decided(row, review);
    }

    @Override
    @Transactional
    public ReviewView withdraw(UUID reviewId, long version, CurrentUser actor) {
        FreightOverrunReviewJpaEntity row = lockReview(reviewId, version);
        FreightOverrunReview review = row.toDomain();
        review.withdraw(actor.userId(), clock.instant());
        row.apply(review.snapshot());
        row = reviews.saveAndFlush(row);
        return views(List.of(row), Map.of()).getFirst();
    }

    /**
     * The review row {@code FOR UPDATE}, once the caller may see it: a review whose load is of a warehouse outside the
     * caller's scope is answered as unknown, as {@link #get} answers it (BR-SEC-002; review fix 2026-12-01 - approve and
     * reject used to decide any warehouse's request). The load is read without a lock, after the review's: no path
     * takes a load's lock while holding a review's.
     */
    private FreightOverrunReviewJpaEntity lockReview(UUID reviewId, long version) {
        FreightOverrunReviewJpaEntity row = reviews.lockById(reviewId)
                .orElseThrow(() -> new BusinessException(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_FOUND));
        requireInScope(row);
        if (row.getVersion() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The request changed since it was read")
                    .localized("error.OPTIMISTIC_LOCK");
        }
        return row;
    }

    private ReviewView decided(FreightOverrunReviewJpaEntity row, FreightOverrunReview review) {
        row.apply(review.snapshot());
        FreightOverrunReviewJpaEntity saved = reviews.saveAndFlush(row);
        String loadCode = loads.findById(saved.getLoadId()).map(DispatchLoadJpaEntity::getCode).orElse(null);
        events.publishEvent(new FreightOverrunReviewDecided(saved.getId(), saved.getLoadId(), loadCode,
                review.status().name(), saved.getRequestedBy(), review.decidedBy(), saved.getPriceExclVat(),
                review.decisionNote()));
        log.info("Freight overrun review {} of load {}: {}", saved.getId(), loadCode, review.status());
        return views(List.of(saved), Map.of()).getFirst();
    }

    // ------------------------------------------------------------------ F9, F10

    @Override
    @Transactional(readOnly = true)
    public PageResponse<ReviewView> list(String status, UUID warehouseId, int page, int size) {
        FreightOverrunReview.Status wanted = status(status);
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
        }
        List<Specification<FreightOverrunReviewJpaEntity>> filters = new ArrayList<>();
        filters.add(loadIn(warehouseId));
        if (wanted != null) {
            filters.add(Specs.eq("status", wanted));
        }
        // The queue is worked oldest first; the history is read newest first.
        Sort sort = wanted == FreightOverrunReview.Status.REQUESTED
                ? Sort.by(Sort.Direction.ASC, "requestedAt", "id") : Sort.by(Sort.Direction.DESC, "requestedAt", "id");
        var found = reviews.findAll(Specification.allOf(filters), Pages.of(page, size, sort));
        Map<UUID, ReviewView> byId = views(found.getContent(), Map.of()).stream()
                .collect(Collectors.toMap(ReviewView::id, Function.identity()));
        return Pages.toResponse(found, row -> byId.get(row.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public ReviewView get(UUID reviewId) {
        FreightOverrunReviewJpaEntity row = reviews.findById(reviewId)
                .orElseThrow(() -> new BusinessException(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_FOUND));
        requireInScope(row);
        return views(List.of(row), Map.of()).getFirst();
    }

    /** BR-SEC-002: a request of a load of another warehouse than the caller's is answered as unknown (404). */
    private void requireInScope(FreightOverrunReviewJpaEntity row) {
        DispatchLoadJpaEntity load = loads.findById(row.getLoadId()).orElseThrow();
        if (WarehouseScope.restriction().map(a -> !a.ids().contains(load.getWarehouseId())).orElse(false)) {
            throw new BusinessException(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_FOUND);
        }
    }

    /** The reviews whose load is of the caller's warehouses (and of {@code warehouseId} when named). */
    private static Specification<FreightOverrunReviewJpaEntity> loadIn(UUID warehouseId) {
        Set<UUID> allowed = WarehouseScope.restriction().map(a -> Set.copyOf(a.ids())).orElse(null);
        if (allowed == null && warehouseId == null) {
            return Specs.all();
        }
        return (root, query, cb) -> {
            Subquery<UUID> ofWarehouses = query.subquery(UUID.class);
            Root<DispatchLoadJpaEntity> load = ofWarehouses.from(DispatchLoadJpaEntity.class);
            List<jakarta.persistence.criteria.Predicate> where = new ArrayList<>();
            if (allowed != null) {
                where.add(allowed.isEmpty() ? cb.disjunction() : load.get("warehouseId").in(allowed));
            }
            if (warehouseId != null) {
                where.add(cb.equal(load.get("warehouseId"), warehouseId));
            }
            ofWarehouses.select(load.get("id")).where(where.toArray(jakarta.persistence.criteria.Predicate[]::new));
            return root.get("loadId").in(ofWarehouses);
        };
    }

    private static FreightOverrunReview.Status status(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return FreightOverrunReview.Status.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "status: REQUESTED, APPROVED, REJECTED or "
                    + "WITHDRAWN", List.of(FieldError.localized("status", "REQUESTED, APPROVED, REJECTED or WITHDRAWN",
                    null, "refusal.freight.reviewStatusFilter"))).localized("refusal.freight.reviewStatusFilter");
        }
    }

    // ------------------------------------------------------------------ views

    /**
     * The views of these reviews, batched by kind of fact: loads, warehouses, carriers, vehicles, people, orders.
     *
     * @param known trip budgets already worked out, by load; the others are worked out for the approved reviews
     */
    private List<ReviewView> views(List<FreightOverrunReviewJpaEntity> rows, Map<UUID, LoadFreightBudget> known) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<UUID> loadIds = rows.stream().map(FreightOverrunReviewJpaEntity::getLoadId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<UUID, DispatchLoadJpaEntity> loadById = loads.findByIdIn(loadIds).stream()
                .collect(Collectors.toMap(DispatchLoadJpaEntity::getId, Function.identity()));
        Map<UUID, WarehouseView> warehouseById = warehouses.findWarehouses(loadById.values().stream()
                .map(DispatchLoadJpaEntity::getWarehouseId).collect(Collectors.toSet()));
        Map<UUID, CarrierJpaEntity> carrierById = carriers.findAllById(rows.stream()
                .map(FreightOverrunReviewJpaEntity::getCarrierId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(CarrierJpaEntity::getId, Function.identity()));
        Map<UUID, LoadPlanVehicleJpaEntity> vehicleById = planVehicles.findAllById(loadById.values().stream()
                .map(DispatchLoadJpaEntity::getLoadPlanVehicleId).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(LoadPlanVehicleJpaEntity::getId, Function.identity()));
        Map<UUID, VehicleTypeJpaEntity> typeById = vehicleTypes.findAllById(vehicleById.values().stream()
                .map(LoadPlanVehicleJpaEntity::getVehicleTypeId).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(VehicleTypeJpaEntity::getId, Function.identity()));
        Set<UUID> people = new LinkedHashSet<>();
        rows.forEach(r -> {
            people.add(r.getRequestedBy());
            if (r.getDecidedBy() != null) {
                people.add(r.getDecidedBy());
            }
        });
        Map<UUID, String> names = identities.displayNames(people);
        Map<UUID, List<OrderRef>> ordersByLoad = ordersOnLoads(loadIds);
        Map<UUID, LoadFreightBudget> budgetByLoad = new HashMap<>(known);
        // The budgets of the approved reviews' loads not known yet, in one batch (review fix 2026-12-01: was per load).
        Set<UUID> unknown = rows.stream().filter(r -> r.getStatus() == FreightOverrunReview.Status.APPROVED)
                .map(FreightOverrunReviewJpaEntity::getLoadId).filter(id -> !budgetByLoad.containsKey(id))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        budgetByLoad.putAll(budgets.ofLoads(unknown));
        List<ReviewView> out = new ArrayList<>(rows.size());
        for (FreightOverrunReviewJpaEntity r : rows) {
            DispatchLoadJpaEntity load = loadById.get(r.getLoadId());
            WarehouseView warehouse = load == null ? null : warehouseById.get(load.getWarehouseId());
            CarrierJpaEntity carrier = carrierById.get(r.getCarrierId());
            LoadPlanVehicleJpaEntity vehicle = load == null || load.getLoadPlanVehicleId() == null ? null
                    : vehicleById.get(load.getLoadPlanVehicleId());
            VehicleTypeJpaEntity type = vehicle == null ? null : typeById.get(vehicle.getVehicleTypeId());
            LoadFreightBudget now = budgetByLoad.get(r.getLoadId());
            FreightOverrunReview review = r.toDomain();
            out.add(new ReviewView(r.getId(), r.getStatus().name(), r.getLoadId(), load == null ? null : load.getCode(),
                    load == null ? null : load.getStatus().name(), load == null ? null : load.getWarehouseId(),
                    warehouse == null ? null : warehouse.name(), r.getCarrierId(),
                    carrier == null ? null : carrier.getName(), vehicle == null ? null : vehicle.getVehicleCode(),
                    type == null ? null : type.getName(), r.getPriceExclVat(), r.getPriceSource().name(),
                    r.getServiceCode(), r.getPickupAt(), r.getFreightBudget(), r.getBudgetStatus().name(),
                    r.getThresholdPercent(), r.getOverrunPercent(), review.approvalLimit(),
                    ordersByLoad.getOrDefault(r.getLoadId(), List.of()), r.getRequestNote(), r.getRequestedAt(),
                    r.getRequestedBy(), names.get(r.getRequestedBy()), r.getDecidedAt(), r.getDecidedBy(),
                    r.getDecidedBy() == null ? null : names.get(r.getDecidedBy()), r.getDecisionNote(),
                    now != null && review.usable(now.budget()), r.getVersion()));
        }
        return out;
    }

    /** The orders on each load's manifest (its active shipments), with their numbers and customers. */
    private Map<UUID, List<OrderRef>> ordersOnLoads(Set<UUID> loadIds) {
        List<DispatchLoadShipmentJpaEntity> members = loadMembers.findByLoadIdInAndActiveTrue(loadIds);
        if (members.isEmpty()) {
            return Map.of();
        }
        Map<UUID, ShipmentJpaEntity> shipmentById = shipments.findByIdIn(members.stream()
                .map(DispatchLoadShipmentJpaEntity::getShipmentId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, FreightCharges.Charge> sold = ordersOf(shipmentById.values().stream()
                .map(ShipmentJpaEntity::getOrderId).toList());
        Map<UUID, String> customerNames = customerNames(sold.values());
        Map<UUID, LinkedHashMap<UUID, OrderRef>> out = new LinkedHashMap<>();
        for (DispatchLoadShipmentJpaEntity m : members) {
            ShipmentJpaEntity shipment = shipmentById.get(m.getShipmentId());
            if (shipment == null) {
                continue;
            }
            FreightCharges.Charge order = sold.get(shipment.getOrderId());
            out.computeIfAbsent(m.getLoadId(), k -> new LinkedHashMap<>()).putIfAbsent(shipment.getOrderId(),
                    new OrderRef(shipment.getOrderId(), order == null ? null : order.orderNumber(),
                            order == null ? null : customerNames.get(order.customerId())));
        }
        Map<UUID, List<OrderRef>> lists = new HashMap<>();
        out.forEach((load, refs) -> lists.put(load, List.copyOf(refs.values())));
        return lists;
    }

    /**
     * The orders' numbers and customers in one batch call of a fixed number of statements (review fix 2026-12-01: was
     * one {@code findById} per order, an N+1 on the queue). {@link FreightCharges} answers both, set-based.
     */
    private Map<UUID, FreightCharges.Charge> ordersOf(java.util.Collection<UUID> orderIds) {
        Set<UUID> ids = new LinkedHashSet<>(orderIds);
        return ids.isEmpty() ? Map.of() : orders.of(ids);
    }

    private Map<UUID, String> customerNames(java.util.Collection<FreightCharges.Charge> sold) {
        Set<UUID> ids = sold.stream().map(FreightCharges.Charge::customerId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return ids.isEmpty() ? Map.of() : customers.fullNames(ids);
    }

    private static String plain(BigDecimal amount) {
        return amount == null ? "-" : amount.stripTrailingZeros().toPlainString();
    }
}
