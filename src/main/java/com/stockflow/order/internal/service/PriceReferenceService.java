package com.stockflow.order.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.QuoteFloorCheck;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The floor and suggested price of each break Sales are typing, before anything is saved (B2.3; KE-HOACH 3.5, 3.6;
 * BR-Q10): the form and the send make one computation - both read {@link QuoteFloorCheck} over the costs and margin
 * policy in force today - so Sales see where a price stands before they send it.
 *
 * <p>Read-only, staff only, and never the cost, a margin or a percent: a price under cost reads BELOW_FLOOR here
 * ({@link QuoteFloorCheck.Verdict#forSales}); the Sales Manager reads the rest on the review.</p>
 */
@Service
public class PriceReferenceService {

    /** More lines than a quote is ever drawn up with is a request to refuse, not to read prices for. */
    public static final int MAX_LINES = 100;
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final CustomerSkus customerSkus;
    private final CustomerService customers;
    private final UomConversionService units;
    private final MarginPolicyReader marginPolicies;
    private final Clock clock;

    private final com.stockflow.order.internal.domain.PricingRequestRepository requests;

    PriceReferenceService(CustomerSkus customerSkus, CustomerService customers, UomConversionService units,
                          MarginPolicyReader marginPolicies, Clock clock,
                          com.stockflow.order.internal.domain.PricingRequestRepository requests) {
        this.requests = requests;
        this.customerSkus = customerSkus;
        this.customers = customers;
        this.units = units;
        this.marginPolicies = marginPolicies;
        this.clock = clock;
    }

    /** One break typed: from {@code cartons} cartons, {@code cartonPrice} VND a carton excl. VAT (null: none yet). */
    public record TierQuery(int cartons, BigDecimal cartonPrice) {
    }

    /**
     * One line as Sales typed it: its cartons and either its breaks or one carton price at its cartons.
     *
     * @param cartonPrice the price of one carton typed, VND excl. VAT (D108); null while none is
     * @param tiers       the breaks typed; empty reads one break at {@code cartons} priced {@code cartonPrice}
     */
    public record LineQuery(String sku, int cartons, BigDecimal cartonPrice, List<TierQuery> tiers) {

        public LineQuery(String sku, int cartons, BigDecimal cartonPrice) {
            this(sku, cartons, cartonPrice, List.of());
        }
    }

    /**
     * One break checked, per carton as Sales type it.
     *
     * @param costValidUntil the last day of the cost the band was read from; null without one
     * @param verdict        as Sales read it - never BELOW_COST
     */
    public record TierResult(int lineNo, String sku, int cartons, int unitsPerCarton, BigDecimal cartonPrice,
                             BigDecimal floorCartonPrice, BigDecimal suggestedCartonPrice, LocalDate costValidUntil,
                             QuoteFloorCheck.Verdict verdict, boolean needsApproval) {
    }

    /** One line of a pricing request at the carton price Sales typed (null: none yet). */
    public record RequestLinePrice(UUID lineId, BigDecimal cartonPrice) {
    }

    /**
     * Quote rework 18/12 (HOP-DONG-API 6.8): the price check of a quote drawn from {@code pricingRequestId} - each of its
     * lines, at its own cartons, read against the request's own sheets; a line not named is read unpriced.
     *
     * @throws BusinessException 404 for an unknown request; {@code QUOTE_LINE_FROM_PRICING_REQUEST} for a line not of it
     */
    @Transactional(readOnly = true)
    public Result checkRequest(UUID pricingRequestId, List<RequestLinePrice> prices) {
        com.stockflow.order.internal.domain.PricingRequest request = requests.findById(pricingRequestId)
                .orElseThrow(() -> new com.stockflow.common.error.NotFoundException("pricing-request",
                        pricingRequestId));
        Map<UUID, BigDecimal> byLine = new HashMap<>();
        for (RequestLinePrice price : prices == null ? List.<RequestLinePrice>of() : prices) {
            if (request.lines().stream().noneMatch(line -> line.id().equals(price.lineId()))) {
                throw com.stockflow.order.internal.domain.Quote.lineNotFromRequest(price.lineId(), "Line "
                        + price.lineId() + " is not a line of pricing request " + request.requestNumber());
            }
            byLine.put(price.lineId(), price.cartonPrice());
        }
        return check(request.customerId(), request.lines().stream()
                .map(line -> new LineQuery(line.sku(), line.cartons(), byLine.get(line.id()))).toList(), request.id());
    }

    /**
     * @param needsApproval a break is below its floor: sending would wait for the Sales Manager
     * @param ready         every break has a cost to price it from: sending would not be refused for it
     */
    public record Result(UUID customerId, boolean needsApproval, boolean ready, List<TierResult> tiers) {
    }

    /**
     * @throws BusinessException {@code VALIDATION_FAILED} (no line, too many, cartons below 1, a negative price);
     *         {@code CUSTOMER_NOT_FOUND}; {@code VARIANT_NOT_FOUND} for another customer's SKU (13 BR-02);
     *         {@code CARTON_SPEC_MISSING} for a SKU with no single carton unit
     */
    private Result check(UUID customerId, List<LineQuery> lines, UUID pricingRequestId) {
        Objects.requireNonNull(customerId, "customerId");
        if (lines == null || lines.isEmpty() || lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Between 1 and " + MAX_LINES + " lines");
        }
        for (LineQuery line : lines) {
            boolean badTier = line.tiers() != null && line.tiers().stream().anyMatch(t -> t == null || t.cartons() < 1
                    || t.cartonPrice() != null && t.cartonPrice().signum() < 0);
            if (line.sku() == null || line.sku().isBlank() || line.cartons() < 1 || badTier
                    || line.cartonPrice() != null && line.cartonPrice().signum() < 0) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Each line names a SKU, at least one carton and a price of 0 or more");
            }
        }
        if (customers.findById(customerId).isEmpty()) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        }
        List<String> skus = lines.stream().map(line -> line.sku().strip()).distinct().toList();
        customerSkus.requireVisibleTo(skus, customerId);
        Map<String, UomConversion> cartons = cartonUnits(skus);
        CostBands bands = marginPolicies.bandsOfRequest(pricingRequestId, skus,
                LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE));
        // SOAT-CODE-6 #3: the break a SKU's cartons over every line fall in is read there, as the send reads it.
        Map<String, Integer> skuCartons = new HashMap<>();
        lines.forEach(line -> skuCartons.merge(line.sku().strip(), line.cartons(), Math::addExact));
        List<TierResult> results = new ArrayList<>();
        int lineNo = 1;
        for (LineQuery line : lines) {
            String sku = line.sku().strip();
            int perCarton = cartons.get(sku).factor();
            List<TierQuery> tiers = line.tiers() == null || line.tiers().isEmpty()
                    ? List.of(new TierQuery(line.cartons(), line.cartonPrice())) : line.tiers();
            List<Integer> starts = tiers.stream().map(TierQuery::cartons).toList();
            for (TierQuery tier : tiers) {
                QuoteFloorCheck.TierCheck check = QuoteFloorCheck.check(null, lineNo, sku, perCarton, tier.cartons(),
                        QuoteFloorCheck.measuredAt(starts, tier.cartons(), skuCartons.get(sku)),
                        unitPrice(tier.cartonPrice(), perCarton), bands);
                BigDecimal pieces = BigDecimal.valueOf(perCarton);
                results.add(new TierResult(lineNo, sku, tier.cartons(), perCarton, tier.cartonPrice(),
                        check.band() == null ? null : check.band().floorUnitPrice().multiply(pieces),
                        check.band() == null ? null : check.band().suggestedUnitPrice().multiply(pieces),
                        check.costValidUntil(), check.verdict().forSales(), check.needsApproval()));
            }
            lineNo++;
        }
        return new Result(customerId, results.stream().anyMatch(TierResult::needsApproval),
                results.stream().noneMatch(r -> r.verdict().notReady()), List.copyOf(results));
    }

    /** The price of one piece a carton price stands for; four decimals when it does not divide (the save refuses it). */
    private static BigDecimal unitPrice(BigDecimal cartonPrice, int perCarton) {
        if (cartonPrice == null) {
            return null;
        }
        BigDecimal pieces = BigDecimal.valueOf(perCarton);
        BigDecimal[] split = cartonPrice.divideAndRemainder(pieces);
        return split[1].signum() == 0 ? cartonPrice.divide(pieces) : cartonPrice.divide(pieces, 4, RoundingMode.HALF_UP);
    }

    private Map<String, UomConversion> cartonUnits(List<String> skus) {
        Map<String, List<UomConversion>> declared = units.conversionsOf(skus.stream().map(Sku::new).toList());
        Map<String, UomConversion> found = new HashMap<>();
        List<String> missing = new ArrayList<>();
        for (String sku : skus) {
            UomConversion.cartonOf(declared.getOrDefault(sku, List.of()))
                    .ifPresentOrElse(carton -> found.put(sku, carton), () -> missing.add(sku));
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.CARTON_SPEC_MISSING, ("%s has no single carton unit (01 BR-03): set "
                    + "its carton specification").formatted(String.join(", ", missing)))
                    .localized("refusal.quote.cartonSpecMissing", String.join(", ", missing));
        }
        return found;
    }
}
