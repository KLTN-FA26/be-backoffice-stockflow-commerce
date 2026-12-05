package com.stockflow.order.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What each warehouse could do for a quote's lines, while Sales draw the quote up and choose its "Kho dự kiến xuất"
 * (owner decision 2026-12-06): since the order ships from that warehouse unless Sales change it, the choice is better
 * made knowing the cartons each warehouse can promise and whether its projected free room takes what it lacks.
 *
 * <p>A hint, never a hold or a promise: the figures are {@link ShippingWarehouseService#optionsFor} - the computation
 * the order's own options make ({@code GET /orders/{id}/shipping-warehouse/options}), so the two say the same for the
 * same lines until something is held for the order.</p>
 */
@Service
@Transactional(readOnly = true)
public class QuoteWarehouseAvailability {

    /** At most this many lines in a draft asked about: a quote has no more (one per SKU of a project). */
    public static final int MAX_LINES = 200;

    /** A line of a draft not saved yet: cartons of a SKU, in its carton unit of now (14 BR-08). */
    public record Line(String sku, int cartons) {
    }

    /**
     * The warehouses for the lines, ranked as an order's options are.
     *
     * @param quoteId         the quote asked about; null for a draft's lines
     * @param originWarehouse the warehouse the quote names now (its freight is priced from it); null when none or for a
     *                        draft's lines
     */
    public record Availability(UUID quoteId, ShippingWarehouseService.WarehouseRef originWarehouse,
                               List<ShippingWarehouseService.Option> warehouses) {

        /** The same, each option without the capacity board's m³ figures (the warnings stay). */
        public Availability withoutRoom() {
            return new Availability(quoteId, originWarehouse,
                    warehouses.stream().map(ShippingWarehouseService.Option::withoutRoom).toList());
        }
    }

    private final QuoteRepository quotes;
    private final UomConversionService units;
    private final WarehouseDirectory warehouses;
    private final ShippingWarehouseService shippingWarehouses;

    QuoteWarehouseAvailability(QuoteRepository quotes, UomConversionService units, WarehouseDirectory warehouses,
                               ShippingWarehouseService shippingWarehouses) {
        this.quotes = quotes;
        this.units = units;
        this.warehouses = warehouses;
        this.shippingWarehouses = shippingWarehouses;
    }

    /**
     * The quote's carton lines - the cartons accepted once accepted, else those proposed, as the order is placed with
     * - at its own carton count each.
     *
     * @throws BusinessException {@code NOT_FOUND}
     */
    public Availability ofQuote(UUID quoteId) {
        Quote quote = quotes.findById(quoteId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No quote " + quoteId));
        List<ShippingWarehouseService.Demand> demand = new ArrayList<>();
        for (QuoteLine line : quote.offer().lines()) {
            if (line.measure() != QuoteLine.Measure.CARTON || line.sku() == null) {
                continue;   // QD-16: a legacy line of blanks and designs is no carton of stock
            }
            int cartons = line.acceptedQuantity() != null ? line.acceptedQuantity() : line.quantity();
            demand.add(new ShippingWarehouseService.Demand(line.id(), line.sku(), cartons, line.unitsPerCarton(), 0));
        }
        UUID origin = quote.offer().originWarehouseId();
        return new Availability(quote.id(), origin == null ? null
                : warehouses.find(origin).map(ShippingWarehouseService.WarehouseRef::of).orElse(null),
                shippingWarehouses.optionsFor(demand));
    }

    /**
     * A draft's lines, before it is saved: each SKU in its carton unit of now, as saving the draft would write it.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for no line, more than {@value #MAX_LINES}, a line without a
     *         SKU or with fewer than one carton; {@code CARTON_SPEC_MISSING} for a SKU without a single carton unit - the
     *         draft could not be saved either
     */
    public Availability ofLines(List<Line> lines) {
        if (lines == null || lines.isEmpty() || lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Between 1 and " + MAX_LINES + " lines are asked "
                    + "about");
        }
        List<Sku> skus = new ArrayList<>();
        for (Line line : lines) {
            if (line == null || line.sku() == null || line.sku().isBlank() || line.cartons() < 1) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Each line names a SKU and at least one "
                        + "carton");
            }
            skus.add(new Sku(line.sku()));
        }
        Map<String, List<UomConversion>> declared = units.conversionsOf(skus.stream().distinct().toList());
        List<String> missing = new ArrayList<>();
        List<ShippingWarehouseService.Demand> demand = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Sku sku = skus.get(i);
            UomConversion carton = UomConversion.cartonOf(declared.getOrDefault(sku.code(), List.of())).orElse(null);
            if (carton == null) {
                if (!missing.contains(sku.code())) {
                    missing.add(sku.code());
                }
                continue;
            }
            demand.add(new ShippingWarehouseService.Demand(null, sku, lines.get(i).cartons(), carton.factor(), 0));
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.CARTON_SPEC_MISSING, ("%s has no single carton unit (01 BR-03): set "
                    + "its carton specification").formatted(String.join(", ", missing)))
                    .localized("refusal.quote.cartonSpecMissing", String.join(", ", missing));
        }
        return new Availability(null, null, shippingWarehouses.optionsFor(demand));
    }
}
