package com.stockflow.order.internal.service;

import com.stockflow.catalog.api.CatalogService;
import com.stockflow.catalog.api.PriceSchedule;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.PriceApprovalSetting;
import com.stockflow.order.internal.domain.PriceFloorCheck;
import com.stockflow.order.internal.domain.QuotePriceCheck;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The reference and floor price of each line Sales are typing, before anything is saved (pricing plan 2026-12-03
 * section 1; kltn-docs 14 BR-10, D40, D111): the form and the send then make one computation, and Sales see why a price
 * needs the Sales Manager instead of a bare "needs approval".
 *
 * <p>Reads the same prices as the quote's own check at send - the customer's own price for the SKU (13 BR-05), else the
 * standard price of the variant it was drawn on (13 BR-04) - at the line's cartons (D111), against the threshold the Sales
 * Manager keeps (Q6). The two readings are written twice for now: this one stands apart from {@code QuoteService} while
 * the quote module is being changed elsewhere, and {@code QuoteService.priceCheck} can later ask this service for its
 * references instead (one integration point, named in the report of 2026-12-03).</p>
 *
 * <p>Read-only, staff only: a customer never learns its reference or its floor (13 §4.2: staff read them).</p>
 */
@Service
public class PriceReferenceService {

    /** More lines than a quote is ever drawn up with is a request to refuse, not to read prices for. */
    public static final int MAX_LINES = 100;

    private final CatalogService catalog;
    private final CustomerSkus customerSkus;
    private final CustomerService customers;
    private final UomConversionService units;
    private final PriceApprovalSettingService threshold;

    PriceReferenceService(CatalogService catalog, CustomerSkus customerSkus, CustomerService customers,
                          UomConversionService units, PriceApprovalSettingService threshold) {
        this.catalog = catalog;
        this.customerSkus = customerSkus;
        this.customers = customers;
        this.units = units;
        this.threshold = threshold;
    }

    /**
     * One line as Sales typed it.
     *
     * @param cartonPrice the price of one carton typed, VND excl. VAT (D108); null while none is
     */
    public record LineQuery(String sku, int cartons, BigDecimal cartonPrice) {
    }

    /**
     * One line checked: the figures per piece from {@link PriceFloorCheck}, and per carton.
     *
     * @param cartonPriceDivisible false when the carton price typed does not divide by the carton's pieces - the quote
     *                             refuses it on save (QUOTE_CARTON_PRICE_NOT_DIVISIBLE); the verdict then reads the price
     *                             per piece to four decimals
     */
    public record LineResult(PriceFloorCheck.Line check, BigDecimal referenceCartonPrice, BigDecimal floorCartonPrice,
                             BigDecimal enteredCartonPrice, boolean cartonPriceDivisible) {
    }

    public record Result(UUID customerId, BigDecimal thresholdPercent, boolean needsApproval, List<LineResult> lines) {
    }

    /**
     * @throws BusinessException {@code VALIDATION_FAILED} (no line, too many, cartons below 1, a negative price);
     *         {@code CUSTOMER_NOT_FOUND}; {@code VARIANT_NOT_FOUND} for another customer's SKU (13 BR-02);
     *         {@code CARTON_SPEC_MISSING} for a SKU with no single carton unit
     */
    @Transactional(readOnly = true)
    public Result check(UUID customerId, List<LineQuery> lines) {
        Objects.requireNonNull(customerId, "customerId");
        if (lines == null || lines.isEmpty() || lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Between 1 and " + MAX_LINES + " lines");
        }
        for (LineQuery line : lines) {
            if (line.sku() == null || line.sku().isBlank() || line.cartons() < 1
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
        Map<String, String> sources = customerSkus.sourceSkusOf(skus);
        Map<String, QuotePriceCheck.Reference> own = new HashMap<>();
        Map<String, QuotePriceCheck.Reference> standard = new HashMap<>();
        for (String sku : skus) {
            catalog.customerPrice(customerId, sku).ifPresent(schedule ->
                    own.put(sku, reference(QuotePriceCheck.Source.CUSTOMER_PRICE, schedule)));
            String source = sources.get(sku);
            if (source != null) {
                catalog.standardPrice(source).ifPresent(schedule ->
                        standard.put(sku, reference(QuotePriceCheck.Source.STANDARD_PRICE, schedule)));
            }
        }
        PriceApprovalSetting setting = threshold.current();
        List<LineResult> results = new ArrayList<>();
        for (LineQuery line : lines) {
            String sku = line.sku().strip();
            int perCarton = cartons.get(sku).factor();
            BigDecimal pieces = BigDecimal.valueOf(perCarton);
            BigDecimal enteredUnit = null;
            boolean divisible = true;
            if (line.cartonPrice() != null) {
                BigDecimal[] split = line.cartonPrice().divideAndRemainder(pieces);
                divisible = split[1].signum() == 0;
                enteredUnit = divisible ? line.cartonPrice().divide(pieces)
                        : line.cartonPrice().divide(pieces, 4, RoundingMode.HALF_UP);
            }
            PriceFloorCheck.Line check = PriceFloorCheck.of(sku, line.cartons(), perCarton, own.get(sku),
                    standard.get(sku), enteredUnit, setting);
            results.add(new LineResult(check, times(check.referenceUnitPrice(), pieces),
                    times(check.floorUnitPrice(), pieces), line.cartonPrice(), divisible));
        }
        boolean needsApproval = results.stream().anyMatch(r -> r.check().needsApproval());
        return new Result(customerId, setting.thresholdPercent(), needsApproval, List.copyOf(results));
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

    private static QuotePriceCheck.Reference reference(QuotePriceCheck.Source source, PriceSchedule schedule) {
        return new QuotePriceCheck.Reference(source, schedule.tiers().stream()
                .map(tier -> new QuotePriceCheck.Break(tier.minQuantity(), tier.unitPrice().amount())).toList());
    }

    private static BigDecimal times(BigDecimal unit, BigDecimal pieces) {
        return unit == null ? null : unit.multiply(pieces);
    }
}
