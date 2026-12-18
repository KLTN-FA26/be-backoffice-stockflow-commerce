package com.stockflow.support;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.domain.DeliveryBatchSplit;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.service.QuoteFromPricingRequestService;
import com.stockflow.order.internal.service.Quotes;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * A draft quote as the tests of before wrote it ({@link Quotes.Draft}: SKUs, cartons, a price per line, plate fees),
 * drawn the only way a quote is born since the quote rework of 18/12 (ADR-0022): a pricing request of those lines
 * confirmed, routed from the demo HCM warehouse and costed ({@link PricingRequests}), the quote drawn from it
 * ({@link QuoteFromPricingRequestService}) and priced by Sales' edit. Each SKU is costed at two thirds of the lowest
 * piece price the draft asks for it, rounded down - as the demo costs are - so the prices stand above the suggested
 * price; a line the draft leaves unpriced keeps the price suggested from that cost.
 *
 * <p>A test-sources component, as {@link ProductionReceivables} is: every integration context has it.</p>
 */
@Component
public class DrawnQuotes {

    private final Quotes quotes;
    private final QuoteFromPricingRequestService drawing;
    private final PricingRequests requests;
    private final JdbcTemplate jdbc;

    DrawnQuotes(Quotes quotes, QuoteFromPricingRequestService drawing,
                com.stockflow.order.internal.domain.PricingRequestRepository requestRows,
                com.stockflow.order.internal.repository.SkuCostSheetJpaRepository sheets,
                org.springframework.transaction.support.TransactionTemplate tx, JdbcTemplate jdbc,
                jakarta.persistence.EntityManager em) {
        this.quotes = quotes;
        this.drawing = drawing;
        this.requests = new PricingRequests(requestRows, sheets, tx, jdbc, em);
        this.jdbc = jdbc;
    }

    /** The COSTED pricing request of {@code draft}'s lines, in its batches, for the project of its first SKU. */
    public PricingRequest costedRequest(UUID customerId, Quotes.Draft draft) {
        int batches = draft.plannedDeliveryBatches() == null ? 1 : draft.plannedDeliveryBatches();
        List<PricingRequests.Line> lines = new ArrayList<>();
        Map<String, UUID> producers = new LinkedHashMap<>();
        Map<String, Long> costs = new LinkedHashMap<>();
        UUID producer = requests.producer();
        for (Quotes.Line line : draft.lines()) {
            List<Integer> split = line.batchCartons() != null && line.batchCartons().size() == batches
                    ? line.batchCartons() : DeliveryBatchSplit.even(line.cartons(), batches);
            lines.add(new PricingRequests.Line(line.sku(), line.cartons(), split));
            producers.put(line.sku(), producer);
            BigDecimal piece = piecePrice(line, unitsPerCarton(line.sku()));
            long cost = piece == null ? CostSheetRows.UNIT_COST : Math.max(1, piece.multiply(BigDecimal.valueOf(2))
                    .divide(BigDecimal.valueOf(3), 0, RoundingMode.FLOOR).longValue());
            costs.merge(line.sku(), cost, Math::min);
        }
        UUID project = QuoteProjects.ofSku(jdbc, customerId, draft.lines().getFirst().sku());
        PricingRequest confirmed = requests.confirmed(customerId, project, lines, batches, PricingRequests.address());
        PricingRequest routed = requests.routed(confirmed, DemoData.WAREHOUSE_HCM, producers);
        return requests.costed(routed, costs, LocalDate.now(BusinessCalendar.ZONE).plusYears(1));
    }

    /** The quote of {@code draft}, drawn and priced: a DRAFT, its version the one returned. */
    public Quotes.QuoteView create(CurrentUser sales, UUID customerId, Quotes.Draft draft) {
        PricingRequest request = costedRequest(customerId, draft);
        Quotes.QuoteView drawn = drawing.draw(sales, request.id(), draft.validUntil()).quote();
        return price(sales, drawn, draft);
    }

    /** {@code drawn} priced as {@code draft} asks, line by line by SKU; its plate fees as the draft gives them. */
    public Quotes.QuoteView price(CurrentUser sales, Quotes.QuoteView drawn, Quotes.Draft draft) {
        Map<String, Quotes.Line> asked = new LinkedHashMap<>();
        draft.lines().forEach(line -> asked.putIfAbsent(line.sku(), line));
        List<Quotes.PricedLine> priced = new ArrayList<>();
        for (Quotes.LineView line : drawn.lines()) {
            Quotes.Line wanted = asked.get(line.sku());
            BigDecimal piece = wanted == null ? null : piecePrice(wanted, line.unitsPerCarton());
            BigDecimal carton = wanted != null && wanted.cartonPrice() != null ? wanted.cartonPrice()
                    : piece != null ? piece.multiply(BigDecimal.valueOf(line.unitsPerCarton()))
                    : line.proposedUnitPrice() == null ? null
                    : line.proposedUnitPrice().multiply(BigDecimal.valueOf(line.unitsPerCarton()));
            priced.add(new Quotes.PricedLine(line.id(), carton,
                    wanted == null ? null : wanted.cartonSurchargePerCarton(),
                    wanted == null ? null : wanted.cartonSurchargeReason()));
        }
        List<Quotes.Fee> fees = draft.fees() == null ? List.of() : draft.fees().stream()
                .filter(fee -> fee.kind() == FeeKind.PLATE_FEE).toList();
        return quotes.edit(sales, drawn.id(), drawn.version(), new Quotes.PricedEdit(
                draft.validUntil() != null ? draft.validUntil() : drawn.validUntil(), draft.terms(), priced, fees,
                List.of()));
    }

    /** The price of one piece a draft line asks at its cartons: its carton price, else its break at those cartons. */
    private static BigDecimal piecePrice(Quotes.Line line, Integer unitsPerCarton) {
        if (line.cartonPrice() != null && unitsPerCarton != null && unitsPerCarton > 0) {
            return line.cartonPrice().divide(BigDecimal.valueOf(unitsPerCarton), 0, RoundingMode.FLOOR);
        }
        if (line.tiers() == null || line.tiers().isEmpty()) {
            return null;
        }
        return line.tiers().stream().filter(t -> t.minQuantity() <= line.cartons())
                .max(Comparator.comparingInt(Quotes.Tier::minQuantity))
                .or(() -> line.tiers().stream().min(Comparator.comparingInt(Quotes.Tier::minQuantity)))
                .map(Quotes.Tier::unitPrice).orElse(null);
    }

    private Integer unitsPerCarton(String sku) {
        List<Integer> found = jdbc.queryForList("""
                SELECT u.factor FROM product.customer_skus c
                  JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active
                 WHERE c.sku = ? ORDER BY u.factor DESC LIMIT 1""", Integer.class, sku);
        return found.isEmpty() ? null : found.getFirst();
    }
}
