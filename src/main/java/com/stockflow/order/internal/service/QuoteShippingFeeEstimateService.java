package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.internal.domain.DeliveryBatchSplit;
import com.stockflow.order.internal.domain.FreightDistancePricing;
import com.stockflow.order.internal.domain.QuoteDeliveryAddress;
import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository;
import com.stockflow.order.internal.service.CartonMeasures.Measured;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.FeeEstimate;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.LineBudget;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * The shipping estimate of a quote's offer (shipping fee plan 2026-12-01, VC-7, VC-10, VC-14; pricing plan 2026-12-03
 * section 2; HOP-DONG-API §1.3, §1.8, §3.3 Q3): Sales name the route - the origin warehouse and the delivery address
 * (or, on a draft, a province) - and how each line's cartons go in the delivery batches; each batch's m3 is priced by
 * the band of the road distance (or the band Sales choose when there is none), and each line gets a suggested surcharge
 * per carton, the fee shared by volume.
 *
 * <p><b>No vehicle budget</b> (owner decision 2026-12-05): nothing is planned on vehicles and no contingency is added.
 * The class was the vehicle budget's ({@code QuoteShippingBudgetService}); its URL ({@code /budget}) and the answer's
 * JSON names stay, so the back office keeps calling it as it did.</p>
 *
 * <p><b>Nothing is held while it prices.</b> The quote's head, the address, the warehouse and the cartons are read in
 * one short read-only transaction; the road distance (Goong) is asked with none open; the row is written after in a
 * short one ({@link Propagation#NOT_SUPPORTED}).</p>
 *
 * <p><b>Never refused for what cannot be priced</b> (§1.4): a line that cannot be measured, an address without a point,
 * no road distance - the fee's status says why, and Sales type the surcharges and still send. Refused only for a request
 * that names nothing to price (no address and no province), something that does not exist, a band chosen by hand where
 * the road has a distance, or a customer the caller may not act for (14 BR-25).</p>
 *
 * <p><b>One address with the send.</b> A saved quote is priced from the delivery address snapshot it holds, not from
 * the address book entry it came from: the entry may have been edited in place since, keeping its id. The v3
 * fingerprint names the route itself (province, ward, lines, point), so an estimate made for another route never
 * matches the send (review fix 2026-12-01).</p>
 *
 * <p><b>Stored per quote.</b> With a quote, every answer - priced or not - is kept as the quote's ON_DEMAND
 * {@code DISTANCE} row of its current revision, with the v3 fingerprint of what was estimated, so a send can find the
 * estimate of exactly the offer (§1.8). Without one (a quote being drawn up) nothing is stored.</p>
 */
@Service
public class QuoteShippingFeeEstimateService {

    /** The fee's status when a batch holds no carton that can be measured: its m3, so its trip, is unknown. */
    static final String NOTHING_ESTIMABLE = "NOTHING_ESTIMABLE";

    /**
     * What Sales ask for.
     *
     * @param quoteId              the quote to store the answer on (its current revision); null stores nothing
     * @param customerId           whose address book {@code deliveryAddressId} is in, when no quote is named; with one,
     *                             absent or the quote's
     * @param deliveryAddressId    one of the customer's SHIPPING addresses - with a quote whose snapshot was taken from
     *                             it, that snapshot (review fix 2026-12-01); or else ...
     * @param deliveryProvinceCode ... a province alone (a draft, VC-7)
     * @param distanceBandCode     pricing plan 2026-12-03 section 2: the band Sales choose when there is no road distance
     *                             (an address without a point, Goong not answering); null to ask the distance
     */
    public record Request(UUID quoteId, UUID customerId, UUID originWarehouseId, UUID deliveryAddressId,
                          String deliveryProvinceCode, int plannedDeliveryBatches, List<RequestLine> lines,
                          String distanceBandCode) {

        /** Asking the road distance, no band chosen by hand. */
        public Request(UUID quoteId, UUID customerId, UUID originWarehouseId, UUID deliveryAddressId,
                       String deliveryProvinceCode, int plannedDeliveryBatches, List<RequestLine> lines) {
            this(quoteId, customerId, originWarehouseId, deliveryAddressId, deliveryProvinceCode,
                    plannedDeliveryBatches, lines, null);
        }
    }

    /** @param batchCartons null: the even split (VC-10) */
    public record RequestLine(String sku, int cartons, List<Integer> batchCartons) {
    }

    private final QuoteShippingEstimateService estimates;
    private final CustomerService customers;
    private final WarehouseService warehouses;
    private final CustomerOwnership ownership;
    private final Clock clock;

    QuoteShippingFeeEstimateService(QuoteShippingEstimateService estimates, CustomerService customers,
                                    WarehouseService warehouses, CustomerOwnership ownership, Clock clock) {
        this.estimates = estimates;
        this.customers = customers;
        this.warehouses = warehouses;
        this.ownership = ownership;
        this.clock = clock;
    }

    /** The shipping fee policy in force and the road distances; set after construction (pricing plan section 2). */
    private FreightDistancePolicyService freightPolicies;
    private FreightDistanceService freightDistances;

    @Autowired
    void distanceFreight(FreightDistancePolicyService freightPolicies, FreightDistanceService freightDistances) {
        this.freightPolicies = freightPolicies;
        this.freightDistances = freightDistances;
    }

    /** What the distance pricing gives the row: the figures the customer reads, as stored. */
    private record Freight(UUID policyId, int policyVersionNo, String status, BigDecimal km, String bandCode,
                           List<FreightDistancePricing.BatchFee> batches, BigDecimal fee, String originKey,
                           FreightDistancePolicyService.PolicyView policy) {
    }

    /**
     * Pricing plan 2026-12-03 section 2, formula 2.1: each batch's m3 of the cartons that can be measured, priced by the
     * band of the road distance from the warehouse (or the band Sales chose), never refused for what cannot be priced:
     * the status says why. Asked with no transaction open - the distance may call Goong.
     */
    private Freight priceByDistance(Request request, QuoteDeliveryAddress address, List<BigDecimal> volumes,
                                    List<String> unmeasured) {
        if (freightPolicies == null) {
            return null;
        }
        FreightDistancePolicyService.PolicyView policy = freightPolicies.current();
        String originKey = freightDistances.originKey(request.originWarehouseId());
        String chosen = blankToNull(request.distanceBandCode());
        FreightDistanceService.Distance road = address == null || address.geo() == null ? null
                : freightDistances.roadDistance(request.originWarehouseId(), address.geo());
        FreightDistancePricing.Distance distance = null;
        String status;
        if (chosen != null) {
            // Pricing round 2 item 6: a band by hand only where the route has no road distance.
            if (road != null && road.status() == FreightDistanceService.Status.ROAD) {
                throw FreightDistancePolicyService.bandByHandWithRoad(road.km());
            }
            distance = FreightDistancePricing.Distance.chosenBand(chosen);
            status = QuoteShippingEstimateService.BAND_BY_HAND;
        } else if (road == null) {
            status = FreightDistanceService.Status.NO_DESTINATION.name();
        } else {
            status = road.status().name();
            if (road.status() == FreightDistanceService.Status.ROAD) {
                distance = FreightDistancePricing.Distance.road(road.km());
            }
        }
        if (volumes.stream().anyMatch(v -> v == null || v.signum() <= 0)) {
            // A batch of cartons none of which can be measured: its trip cannot be priced, and pricing the others
            // alone would put a fee on the quote that leaves it out (review fix 2026-12-01).
            return new Freight(policy.id(), policy.versionNo(), NOTHING_ESTIMABLE, null, null, null, null, originKey,
                    policy);
        }
        if (!unmeasured.isEmpty()) {
            // Pricing round 2 item 5: a line that cannot be measured has no m3, and pricing the rest would put a fee on
            // the quote that leaves its cartons out without a word. Not priced; the SKUs are named (unmeasuredSkus).
            if (distance != null) {
                // A band chosen by hand is still checked against the policy, so a wrong or open band is said now.
                FreightDistancePricing.price(policy.policy(), distance, volumes);
            }
            return new Freight(policy.id(), policy.versionNo(), QuoteShippingEstimateService.INCOMPLETE, null, null,
                    null, null, originKey, policy);
        }
        if (distance == null) {
            return new Freight(policy.id(), policy.versionNo(), status, null, null, null, null, originKey, policy);
        }
        FreightDistancePricing.Estimate priced = FreightDistancePricing.price(policy.policy(), distance, volumes);
        return new Freight(policy.id(), policy.versionNo(), status, priced.km(), priced.bandCode(), priced.batches(),
                priced.total(), originKey, policy);
    }

    /** Everything priced from, read in one short transaction. */
    private record Read(QuoteShippingEstimateJpaRepository.QuoteHead head, QuoteDeliveryAddress address,
                        String provinceCode, List<Measured> measured) {
    }

    /**
     * Q3: estimates the offer's shipping, storing it on the quote when one is named.
     *
     * @throws BusinessException 404 ({@code NOT_FOUND} quote, {@code ADDRESS_NOT_FOUND}, {@code WAREHOUSE_NOT_FOUND}),
     *         409 {@code CUSTOMER_OWNED_BY_OTHER_SALES}, 400 {@code VALIDATION_FAILED} (no address and no province, a
     *         split that does not add up, another customer or province than the quote's or the address's, a band by
     *         hand where the road has a distance), 422 {@code QUOTE_DELIVERY_ADDRESS_INCOMPLETE}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public FeeEstimate estimate(CurrentUser user, Request request) {
        int batches = request.plannedDeliveryBatches();
        List<List<Integer>> splits = splits(request.lines(), batches);
        Read read = estimates.read(() -> read(user, request));
        List<Measured> measured = read.measured();
        QuoteDeliveryAddress address = read.address();
        List<BigDecimal> volumes = new ArrayList<>();
        for (int k = 0; k < batches; k++) {
            // Item 10: priced on the unrounded m3 (the totals round to three decimals for showing).
            volumes.add(CartonMeasures.volumeOf(batchMeasured(measured, splits, k)));
        }
        List<String> unmeasured = QuoteShippingEstimateService.unmeasuredSkus(measured);
        Freight freight = priceByDistance(request, address, volumes, unmeasured);
        List<LineBudget> lines = new ArrayList<>();
        for (int i = 0; i < measured.size(); i++) {
            Measured m = measured.get(i);
            BigDecimal cartonVolume = m.missing() == null ? cartonVolume(m) : null;
            lines.add(new LineBudget(m.sku(), m.cartons(), splits.get(i), cartonVolume,
                    cartonVolume == null ? null : cartonVolume.multiply(BigDecimal.valueOf(m.cartons())),
                    cartonVolume != null, m.missing() == null ? null : m.missing().name(), null));
        }
        // Pricing round 2 item 4: the per-carton suggestion is the distance fee shared by volume.
        lines = QuoteShippingEstimateService.withDistanceSuggestions(lines, freight == null ? null : freight.fee());
        String fingerprint = QuoteShippingEstimateService.budgetFingerprint(request.originWarehouseId(),
                QuoteShippingEstimateService.addressKey(address, read.provinceCode()), batches,
                sentLines(measured, splits));
        QuoteShippingEstimateService.Totals totals = QuoteShippingEstimateService.totalsOf(measured);
        Instant now = clock.instant();
        UUID estimateId = null;
        if (read.head() != null) {
            QuoteShippingEstimateJpaEntity row = new QuoteShippingEstimateJpaEntity(Identifiers.newId(),
                    request.quoteId(), read.head().getRevision(), QuoteShippingEstimateJpaEntity.ON_DEMAND, fingerprint,
                    batches, Math.toIntExact(totals.cartons()), totals.volumeM3(), totals.weightKg(),
                    estimates.json().valueToTree(totals.missing()), null, null, user.userId(), now)
                    .distance(request.originWarehouseId(), read.provinceCode(), estimates.json().valueToTree(lines),
                            null, null);
            if (freight != null) {
                row.freight(freight.policyId(), freight.policyVersionNo(), freight.status(), freight.km(),
                        freight.bandCode(), freight.batches() == null ? null
                                : estimates.json().valueToTree(freight.batches()), freight.fee());
                row.freightOrigin(freight.originKey());
            }
            estimateId = estimates.store(row);
        }
        QuoteShippingEstimateService.DistanceFreight distanceFreight = freight == null ? null
                : new QuoteShippingEstimateService.DistanceFreight(freight.policyId(), freight.policyVersionNo(),
                        freight.status(), freight.km(), freight.bandCode(),
                        QuoteShippingEstimateService.BAND_BY_HAND.equals(freight.status()),
                        freight.batches() == null ? List.of() : freight.batches(), freight.fee(),
                        QuoteShippingEstimateService.suggestedPerCarton(freight.fee(), lines), unmeasured,
                        QuoteShippingEstimateService.bandsOf(freight.policy().policy()));
        return new FeeEstimate(estimateId, request.quoteId(), now, estimates.displayName(user.userId()),
                request.originWarehouseId(), read.provinceCode(),
                new QuoteShippingEstimateService.Totals(totals.cartons(), totals.volumeM3(), totals.weightKg(),
                        List.of(), totals.missing()), List.copyOf(lines),
                QuoteShippingEstimateService.suggestedFeeOf(lines), fingerprint, distanceFreight);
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
        return new Read(head, address, province, measured);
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

    /** One carton's m³: L x W x H cm over a million, unrounded (§1.1 {@code v_i}). */
    private static BigDecimal cartonVolume(Measured m) {
        return m.carton().lengthCm().multiply(m.carton().widthCm()).multiply(m.carton().heightCm()).movePointLeft(6);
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
