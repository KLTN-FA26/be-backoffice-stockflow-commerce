package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.FreightBudgetSettings;
import com.stockflow.order.internal.domain.DeliveryBatchSplit;
import com.stockflow.order.internal.domain.FreightBudgetMath;
import com.stockflow.order.internal.domain.QuoteDeliveryAddress;
import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository;
import com.stockflow.order.internal.service.CartonMeasures.Measured;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.Budget;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.BudgetBatch;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.ChosenVehicle;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.LineBudget;
import com.stockflow.order.spi.QuoteFreightPricing;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The shipping budget of a quote (shipping fee plan 2026-12-01, VC-3, VC-4, VC-5, VC-10, VC-14; HOP-DONG-API §1.3 -
 * §1.5, §3.3 Q3): Sales name the route - the origin warehouse and the delivery address (or, on a draft, a province) -
 * and how each line's cartons go in the delivery batches; each batch's vehicles are planned and priced by fulfillment
 * ({@link QuoteFreightPricing}), the budget is their cost plus the contingency in force, and each line gets its share by
 * volume and a suggested surcharge per carton.
 *
 * <p><b>Nothing is held while it prices.</b> The quote's head, the address, the warehouse, the cartons and the settings
 * are read in one short read-only transaction; the planning (seconds) and the carrier call run with none open; the row is
 * written after in a short one ({@link Propagation#NOT_SUPPORTED}).</p>
 *
 * <p><b>Never refused for what cannot be priced</b> (§1.4): a line that cannot be measured, a batch above 3000 cartons,
 * no vehicle type, a plan that timed out - the answer says {@code NOT_PRICED} and why, and Sales type the surcharges and
 * still send. Refused only for a request that names nothing to price (no address and no province), something that does
 * not exist, or a customer the caller may not act for (14 BR-25).</p>
 *
 * <p><b>One address with the send.</b> A saved quote is priced from the delivery address snapshot it holds, not from
 * the address book entry it came from: the entry may have been edited in place since, keeping its id. The v3
 * fingerprint names the route itself (province, ward, lines, point), so a budget priced for another route never
 * matches the send (review fix 2026-12-01).</p>
 *
 * <p><b>Stored per quote.</b> With a quote, every answer - priced or not - is kept as the quote's ON_DEMAND budget row
 * of its current revision, with the v3 fingerprint of what was estimated, so a send can find the budget of exactly the
 * offer (§1.8). Without one (a quote being drawn up) nothing is stored.</p>
 */
@Service
public class QuoteShippingBudgetService {

    /** The planner places at most this many cartons at once (O-20): a larger batch is not estimated. */
    static final int MAX_BATCH_CARTONS = QuoteShippingEstimateService.MAX_CARTONS;

    /** What the carrier is told a draft not saved yet is for. */
    static final String DRAFT_REFERENCE = "QUOTE-DRAFT";

    public static final String PRICED = "PRICED";
    public static final String NOT_PRICED = "NOT_PRICED";
    public static final String NOTHING_ESTIMABLE = "NOTHING_ESTIMABLE";

    /**
     * What Sales ask for.
     *
     * @param quoteId              the quote to store the answer on (its current revision); null stores nothing
     * @param customerId           whose address book {@code deliveryAddressId} is in, when no quote is named; with one,
     *                             absent or the quote's
     * @param deliveryAddressId    one of the customer's SHIPPING addresses - with a quote whose snapshot was taken from
     *                             it, that snapshot (review fix 2026-12-01); or else ...
     * @param deliveryProvinceCode ... a province alone (a draft, VC-7)
     */
    public record Request(UUID quoteId, UUID customerId, UUID originWarehouseId, UUID deliveryAddressId,
                          String deliveryProvinceCode, int plannedDeliveryBatches, List<RequestLine> lines) {
    }

    /** @param batchCartons null: the even split (VC-10) */
    public record RequestLine(String sku, int cartons, List<Integer> batchCartons) {
    }

    private final QuoteShippingEstimateService estimates;
    private final QuoteFreightPricing pricing;
    private final FreightBudgetSettings settings;
    private final CustomerService customers;
    private final WarehouseService warehouses;
    private final CustomerOwnership ownership;
    private final Clock clock;

    QuoteShippingBudgetService(QuoteShippingEstimateService estimates, QuoteFreightPricing pricing,
                               FreightBudgetSettings settings, CustomerService customers, WarehouseService warehouses,
                               CustomerOwnership ownership, Clock clock) {
        this.estimates = estimates;
        this.pricing = pricing;
        this.settings = settings;
        this.customers = customers;
        this.warehouses = warehouses;
        this.ownership = ownership;
        this.clock = clock;
    }

    /** Everything priced from, read in one short transaction. */
    private record Read(QuoteShippingEstimateJpaRepository.QuoteHead head, QuoteDeliveryAddress address,
                        String provinceCode, List<Measured> measured, BigDecimal contingencyPercent) {
    }

    /**
     * Q3: estimates the budget, storing it on the quote when one is named.
     *
     * @throws BusinessException 404 ({@code NOT_FOUND} quote, {@code ADDRESS_NOT_FOUND}, {@code WAREHOUSE_NOT_FOUND}),
     *         409 {@code CUSTOMER_OWNED_BY_OTHER_SALES}, 400 {@code VALIDATION_FAILED} (no address and no province, a
     *         split that does not add up, another customer or province than the quote's or the address's), 422
     *         {@code QUOTE_DELIVERY_ADDRESS_INCOMPLETE}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Budget estimate(CurrentUser user, Request request) {
        int batches = request.plannedDeliveryBatches();
        List<List<Integer>> splits = splits(request.lines(), batches);
        Read read = estimates.read(() -> read(user, request));
        List<Measured> measured = read.measured();
        // Each batch's cartons of the lines that can be measured; identical batches share one plan.
        Map<Integer, List<QuoteShippingEstimator.Carton>> perBatch = new LinkedHashMap<>();
        Map<Integer, Long> batchCartons = new LinkedHashMap<>();
        for (int k = 0; k < batches; k++) {
            List<Measured> inBatch = batchMeasured(measured, splits, k);
            batchCartons.put(k + 1, inBatch.stream().mapToLong(Measured::cartons).sum());
            perBatch.put(k + 1, CartonMeasures.cartons(inBatch));
        }
        Map<String, Integer> firstOfComposition = new LinkedHashMap<>();
        List<QuoteFreightPricing.Batch> asked = new ArrayList<>();
        Map<Integer, Integer> pricedAs = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<QuoteShippingEstimator.Carton>> batch : perBatch.entrySet()) {
            if (batch.getValue().isEmpty() || batchCartons.get(batch.getKey()) > MAX_BATCH_CARTONS) {
                continue;
            }
            String key = composition(batch.getValue());
            Integer first = firstOfComposition.putIfAbsent(key, batch.getKey());
            pricedAs.put(batch.getKey(), first == null ? batch.getKey() : first);
            if (first == null) {
                asked.add(new QuoteFreightPricing.Batch(batch.getKey(), batch.getValue()));
            }
        }
        QuoteDeliveryAddress address = read.address();
        String reference = read.head() == null ? DRAFT_REFERENCE : read.head().getQuoteNumber();
        QuoteFreightPricing.Route route = new QuoteFreightPricing.Route(request.originWarehouseId(),
                read.provinceCode(), address == null ? null : new QuoteFreightPricing.DropOff(address.addressLine(),
                address.recipientName(), address.phone(), address.geo()), reference);
        QuoteFreightPricing.Answer answer = pricing.price(route, List.copyOf(asked));
        Map<Integer, QuoteFreightPricing.BatchPrice> byBatch = new LinkedHashMap<>();
        if (answer != null && answer.batches() != null) {
            answer.batches().forEach(b -> byBatch.put(b.batchNo(), b));
        }
        List<BudgetBatch> priced = new ArrayList<>();
        String reason = null;
        BigDecimal cost = BigDecimal.ZERO;
        for (int k = 1; k <= batches; k++) {
            List<Measured> inBatch = batchMeasured(measured, splits, k - 1);
            QuoteShippingEstimateService.Totals totals = QuoteShippingEstimateService.totalsOf(inBatch);
            BudgetBatch batch;
            if (inBatch.isEmpty()) {
                // Only cartons that cannot be measured go in this batch: its truck is unknown, not free. Costing it 0
                // would put a budget on the quote that leaves this trip out (review fix 2026-12-01, §1.4).
                batch = notPriced(k, totals, List.of(), NOTHING_ESTIMABLE);
            } else if (batchCartons.get(k) > MAX_BATCH_CARTONS) {
                batch = notPriced(k, totals, List.of(), QuoteFreightPricing.NotPriced.TOO_MANY_CARTONS.name());
            } else {
                QuoteFreightPricing.BatchPrice price = byBatch.get(pricedAs.get(k));
                if (price == null) {
                    batch = notPriced(k, totals, List.of(), QuoteFreightPricing.NotPriced.NO_PRICED_VEHICLE.name());
                } else if (price.notPriced() != null) {
                    batch = notPriced(k, totals, price.options(), price.notPriced().name());
                } else {
                    batch = new BudgetBatch(k, Math.toIntExact(totals.cartons()), totals.volumeM3(),
                            totals.weightKg(), PRICED, null, price.options(), new ChosenVehicle(
                            price.chosen().vehicleTypeId(), price.chosen().code(), price.chosen().name(),
                            price.chosen().vehicles(), price.chosen().lastVehicleFillPercent()),
                            price.priceSource().name(),
                            price.carrierPriceMissing() == null ? null : price.carrierPriceMissing().name(),
                            price.carrierCode(), price.carrierEnvironment(), price.carrierRefusalCode(),
                            price.serviceCode(), price.unitPriceInclVat(), price.unitVat(), price.unitPriceExclVat(),
                            price.costExclVat());
                }
            }
            if (NOT_PRICED.equals(batch.status()) && reason == null) {
                reason = batch.notPricedReason();
            }
            if (batch.costExclVat() != null) {
                cost = cost.add(batch.costExclVat());
            }
            priced.add(batch);
        }
        boolean anyEstimable = measured.stream().anyMatch(m -> m.missing() == null);
        if (!anyEstimable) {
            reason = NOTHING_ESTIMABLE;
        }
        BigDecimal estimatedCost = reason == null ? cost.setScale(4, RoundingMode.HALF_UP) : null;
        FreightBudgetMath.Result math = FreightBudgetMath.of(estimatedCost, read.contingencyPercent(),
                measured.stream().map(m -> new FreightBudgetMath.LineInput(m.sku(), m.cartons(),
                        m.missing() == null ? cartonVolume(m) : null)).toList());
        List<LineBudget> lines = new ArrayList<>();
        for (int i = 0; i < measured.size(); i++) {
            Measured m = measured.get(i);
            FreightBudgetMath.LineBudget b = math.lines().get(i);
            lines.add(new LineBudget(m.sku(), m.cartons(), splits.get(i), b.cartonVolumeM3(), b.volumeM3(),
                    b.estimable(), m.missing() == null ? null : m.missing().name(), b.budgetShare(),
                    b.budgetPerCarton(), b.suggestedSurchargePerCarton()));
        }
        String routeKind = answer != null && answer.routeKind() != null ? answer.routeKind()
                : (address == null ? QuoteFreightPricing.RouteKind.PROVINCE_ONLY
                        : QuoteFreightPricing.RouteKind.UNKNOWN).name();
        String fingerprint = QuoteShippingEstimateService.budgetFingerprint(request.originWarehouseId(),
                QuoteShippingEstimateService.addressKey(address, read.provinceCode()), batches,
                sentLines(measured, splits));
        String status = reason == null ? PRICED : NOT_PRICED;
        QuoteShippingEstimateService.Totals totals = QuoteShippingEstimateService.totalsOf(measured);
        Instant now = clock.instant();
        UUID estimateId = null;
        if (read.head() != null) {
            QuoteShippingEstimateJpaEntity row = new QuoteShippingEstimateJpaEntity(Identifiers.newId(),
                    request.quoteId(), read.head().getRevision(), QuoteShippingEstimateJpaEntity.ON_DEMAND, fingerprint,
                    batches, Math.toIntExact(totals.cartons()), totals.volumeM3(), totals.weightKg(),
                    estimates.json().valueToTree(totals.missing()), null, null, user.userId(), now)
                    .budget(request.originWarehouseId(), read.provinceCode(), routeKind, read.contingencyPercent(),
                            status, reason, estimatedCost, math.budget(), estimates.json().valueToTree(priced),
                            estimates.json().valueToTree(lines), null, null);
            estimateId = estimates.store(row);
        }
        return new Budget(estimateId, request.quoteId(), now, estimates.displayName(user.userId()),
                request.originWarehouseId(), read.provinceCode(), routeKind, read.contingencyPercent(), status, reason,
                new QuoteShippingEstimateService.Totals(totals.cartons(), totals.volumeM3(), totals.weightKg(),
                        List.of(), totals.missing()), List.copyOf(priced), estimatedCost, math.budget(),
                List.copyOf(lines), math.suggestedFee(), math.suggestedDifference(), fingerprint);
    }

    /** VC-10: each line's split as given, else even; the three rules of §1.2 (400 on a breach). */
    static List<List<Integer>> splits(List<RequestLine> lines, int batches) {
        if (batches < 1 || batches > DeliveryBatchSplit.MAX_BATCHES) {
            throw invalid("plannedDeliveryBatches", "1 to " + DeliveryBatchSplit.MAX_BATCHES + " planned deliveries",
                    "refusal.quote.plannedBatchesRange", DeliveryBatchSplit.MAX_BATCHES);
        }
        List<List<Integer>> splits = new ArrayList<>();
        List<DeliveryBatchSplit.LineSplit> rules = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            RequestLine line = lines.get(i);
            List<Integer> split = line.batchCartons() == null ? DeliveryBatchSplit.even(line.cartons(), batches)
                    : line.batchCartons();
            splits.add(split);
            rules.add(new DeliveryBatchSplit.LineSplit(i, i + 1, line.cartons(), split));
        }
        DeliveryBatchSplit.require(rules, batches);
        return splits;
    }

    private Read read(CurrentUser user, Request request) {
        QuoteShippingEstimateJpaRepository.QuoteHead head = request.quoteId() == null ? null
                : estimates.mayActOn(user, request.quoteId());
        UUID customerId = request.customerId();
        if (head != null) {
            if (customerId != null && !customerId.equals(head.getCustomerId())) {
                throw invalid("customerId", "The customer is the quote's", "refusal.quote.budgetCustomerIsQuotes");
            }
            customerId = head.getCustomerId();
        } else if (customerId != null) {
            // 14 BR-25: reading a customer's address book to price their goods is acting for them.
            ownership.requireMayActFor(user, customerId);
        }
        QuoteDeliveryAddress address = null;
        String province = blankToNull(request.deliveryProvinceCode());
        if (request.deliveryAddressId() != null) {
            if (customerId == null) {
                throw invalid("customerId", "Name the customer whose address it is",
                        "refusal.quote.budgetCustomerRequired");
            }
            QuoteDeliveryAddress saved = head == null ? null : estimates.savedDelivery(request.quoteId());
            // A saved quote is priced from the snapshot it holds, not the book: the customer may have edited the entry
            // in place since (same id, another street), and the send fingerprints the snapshot (§1.8, review fix
            // 2026-12-01). Another entry named is one Sales are about to choose: read from the book, as a save would.
            address = saved != null && request.deliveryAddressId().equals(saved.addressId()) ? saved
                    : deliveryAddress(customers, customerId, request.deliveryAddressId());
            if (province != null && !province.equals(address.provinceCode())) {
                throw invalid("deliveryProvinceCode", "The province is the address's",
                        "refusal.quote.deliveryProvinceOfAddress", address.provinceCode());
            }
            province = address.provinceCode();
        } else if (province == null) {
            throw invalid("deliveryAddressId", "Name the delivery address, or at least the province",
                    "refusal.quote.budgetRouteRequired");
        }
        warehouses.findWarehouse(request.originWarehouseId())
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        List<Measured> measured = estimates.measure(request.lines().stream()
                .map(l -> new QuoteShippingEstimateService.Line(l.sku(), l.cartons())).toList());
        return new Read(head, address, province, measured, settings.current().contingencyPercent());
    }

    /**
     * One of the customer's SHIPPING addresses as the quote keeps it (VC-7): 404 when it is not this customer's, 400
     * when it is not a shipping address, 422 when it lacks a recipient, a phone or a ward (O-22).
     */
    static QuoteDeliveryAddress deliveryAddress(CustomerService customers, UUID customerId, UUID addressId) {
        CustomerAddressSummary found = customers.listAddresses(customerId, null, true).stream()
                .filter(a -> a.addressId().equals(addressId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.ADDRESS_NOT_FOUND));
        if (!"SHIPPING".equals(found.type())) {
            throw invalid("deliveryAddressId", "The delivery address is a SHIPPING address",
                    "refusal.quote.deliveryAddressNotShipping");
        }
        return new QuoteDeliveryAddress(found.addressId(), found.recipientName(), found.phone(), found.line1(),
                found.line2(), found.wardCode(), found.wardName(), found.provinceCode(), found.provinceName(),
                found.countryCode(), found.postalCode(), found.geo());
    }

    /**
     * A 400 on {@code field}, read by people in their own language from {@code key} (the refusal and the field alike);
     * {@code english} is for the log.
     */
    private static BusinessException invalid(String field, String english, String key, Object... arguments) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, english,
                List.of(FieldError.localized(field, english, null, key, arguments))).localized(key, arguments);
    }

    private static List<Measured> batchMeasured(List<Measured> measured, List<List<Integer>> splits, int k) {
        List<Measured> inBatch = new ArrayList<>();
        for (int i = 0; i < measured.size(); i++) {
            int count = splits.get(i).get(k);
            if (measured.get(i).missing() == null && count > 0) {
                inBatch.add(new Measured(measured.get(i).sku(), count, measured.get(i).carton(), null));
            }
        }
        return inBatch;
    }

    private static BudgetBatch notPriced(int batchNo, QuoteShippingEstimateService.Totals totals,
                                         List<QuoteShippingEstimator.VehicleOption> options, String reason) {
        return new BudgetBatch(batchNo, Math.toIntExact(totals.cartons()), totals.volumeM3(), totals.weightKg(),
                NOT_PRICED, reason, options, null, null, null, null, null, null, null, null, null, null, null);
    }

    /** One carton's m³: L x W x H cm over a million, unrounded (§1.1 {@code v_i}). */
    private static BigDecimal cartonVolume(Measured m) {
        return m.carton().lengthCm().multiply(m.carton().widthCm()).multiply(m.carton().heightCm()).movePointLeft(6);
    }

    /** The same cartons in any order: each SKU and its count, sorted. */
    private static String composition(List<QuoteShippingEstimator.Carton> cartons) {
        return cartons.stream().map(c -> c.ref() + "|" + c.count()).sorted().collect(Collectors.joining("\n"));
    }

    private static List<QuoteShippingSnapshots.SentLine> sentLines(List<Measured> measured,
                                                                 List<List<Integer>> splits) {
        List<QuoteShippingSnapshots.SentLine> lines = new ArrayList<>();
        for (int i = 0; i < measured.size(); i++) {
            lines.add(new QuoteShippingSnapshots.SentLine(measured.get(i).sku(), measured.get(i).cartons(),
                    splits.get(i), null));
        }
        lines.sort(Comparator.comparing(QuoteShippingSnapshots.SentLine::sku));
        return lines;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
