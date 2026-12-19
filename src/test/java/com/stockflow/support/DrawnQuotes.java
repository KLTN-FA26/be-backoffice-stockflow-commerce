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
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    private final com.stockflow.order.internal.service.QuoteSupplementService supplements;
    private final PricingRequests requests;
    private final com.stockflow.order.internal.domain.PricingRequestRepository requestRows;
    private final JdbcTemplate jdbc;

    DrawnQuotes(Quotes quotes, QuoteFromPricingRequestService drawing,
                com.stockflow.order.internal.service.QuoteSupplementService supplements,
                com.stockflow.order.internal.domain.PricingRequestRepository requestRows,
                com.stockflow.order.internal.repository.SkuCostSheetJpaRepository sheets,
                org.springframework.transaction.support.TransactionTemplate tx, JdbcTemplate jdbc,
                jakarta.persistence.EntityManager em) {
        this.quotes = quotes;
        this.drawing = drawing;
        this.supplements = supplements;
        this.requests = new PricingRequests(requestRows, sheets, tx, jdbc, em);
        this.requestRows = requestRows;
        this.jdbc = jdbc;
    }

    /** The COSTED pricing request of {@code draft}'s lines, in its batches, for the project of its first SKU. */
    public PricingRequest costedRequest(UUID customerId, Quotes.Draft draft) {
        return costedRequest(customerId, draft, Map.of());
    }

    /**
     * {@link #costedRequest(UUID, Quotes.Draft)} with the unit cost of the SKUs {@code unitCosts} names as given (the
     * others at two thirds of their price, as there).
     */
    public PricingRequest costedRequest(UUID customerId, Quotes.Draft draft, Map<String, Long> unitCosts) {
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
        costs.putAll(unitCosts);
        UUID project = QuoteProjects.ofSku(jdbc, customerId, draft.lines().getFirst().sku());
        PricingRequest confirmed = requests.confirmed(customerId, project, lines, batches, addressOf(customerId));
        PricingRequest routed = requests.routed(confirmed, DemoData.WAREHOUSE_HCM, producers);
        return requests.costed(routed, costs, LocalDate.now(BusinessCalendar.ZONE).plusYears(1));
    }

    /** The quote of {@code draft}, drawn and priced: a DRAFT, its version the one returned. */
    public Quotes.QuoteView create(CurrentUser sales, UUID customerId, Quotes.Draft draft) {
        PricingRequest request = costedRequest(customerId, draft);
        Quotes.QuoteView drawn = drawing.draw(sales, request.id(), draft.validUntil()).quote();
        return price(sales, drawn, draft);
    }

    /** {@link #create(CurrentUser, UUID, Quotes.Draft)} with the unit costs {@code unitCosts} names. */
    public Quotes.QuoteView create(CurrentUser sales, UUID customerId, Quotes.Draft draft,
                                   Map<String, Long> unitCosts) {
        PricingRequest request = costedRequest(customerId, draft, unitCosts);
        Quotes.QuoteView drawn = drawing.draw(sales, request.id(), draft.validUntil()).quote();
        return price(sales, drawn, draft);
    }

    /**
     * The COSTED SUPPLEMENT request (D16) of the order quote {@code baseQuoteId} became: {@code lines} add SKUs or change
     * the order lines they name, split over the order's batches (evenly where a line gives no split), routed from the
     * warehouse the order ships from and costed at {@code unitCostPerSku} (else {@link CostSheetRows#UNIT_COST}).
     */
    public PricingRequest costedSupplement(CurrentUser sales, UUID baseQuoteId, List<PricingRequests.Line> lines,
                                           Map<String, Long> unitCostPerSku) {
        Quotes.QuoteView base = quotes.get(sales, baseQuoteId);
        UUID orderId = base.convertedOrder() != null ? base.convertedOrder().orderId()
                : base.supplement().amendsOrderId();
        List<Integer> sizes = jdbc.queryForList("SELECT DISTINCT cardinality(batch_cartons) FROM ordering.order_line "
                + "WHERE order_id = ? AND batch_cartons IS NOT NULL", Integer.class, orderId);
        int batches = sizes.size() == 1 ? sizes.getFirst() : 1;
        UUID warehouse = jdbc.queryForObject("""
                SELECT coalesce(base_route.warehouse_id, o.shipping_warehouse_id)
                  FROM ordering.customer_order o
                  LEFT JOIN ordering.pricing_request base ON base.id = o.pricing_request_id
                  LEFT JOIN ordering.pricing_request_route base_route ON base_route.id = base.current_route_id
                 WHERE o.id = ?""", UUID.class, orderId);
        if (warehouse == null) {
            warehouse = DemoData.WAREHOUSE_HCM;   // an order that has chosen none yet (the demo's): the demo warehouse
        }
        List<PricingRequests.Line> split = lines.stream().map(line -> line.batchCartons() != null
                && line.batchCartons().size() == batches ? line : new PricingRequests.Line(line.sku(), line.cartons(),
                DeliveryBatchSplit.even(line.cartons(), batches), line.amendsOrderLineId())).toList();
        UUID producer = requests.producer();
        Map<String, UUID> producers = new LinkedHashMap<>();
        Map<String, Long> costs = new LinkedHashMap<>();
        for (PricingRequests.Line line : split) {
            producers.put(line.sku(), producer);
            costs.put(line.sku(), unitCostPerSku.getOrDefault(line.sku(), CostSheetRows.UNIT_COST));
        }
        PricingRequest confirmed = requests.supplementConfirmed(base.customerId(), orderId, split, batches,
                PricingRequests.address());
        PricingRequest routed = requests.routed(confirmed, warehouse, producers);
        return requests.costed(routed, costs, LocalDate.now(BusinessCalendar.ZONE).plusYears(1));
    }

    /**
     * The supplementary quote of the order {@code baseQuoteId} became, opened (6.5) from a costed SUPPLEMENT request of
     * {@code lines} ({@link #costedSupplement}), under the client's {@code requestId}: a DRAFT, every other order line
     * kept, the request's lines at the price agreed (a changed line) or suggested (an added one).
     */
    public Quotes.QuoteView openSupplement(CurrentUser sales, UUID baseQuoteId, UUID requestId, Instant validUntil,
                                           List<PricingRequests.Line> lines) {
        PricingRequest request = costedSupplement(sales, baseQuoteId, lines, Map.of());
        return supplements.open(sales, baseQuoteId, requestId, validUntil, request.id());
    }

    /**
     * The supplement of before in one call: {@code asked} (lines a supplement adds, or changes when they name an order
     * line) become a costed SUPPLEMENT request, the supplementary quote is opened from it and priced as the lines ask
     * (a carton price, else the piece price of their break at their cartons, else the price the line opened with), with
     * {@code removed} order lines taken off and {@code fees}' plate fees. A pricing request has a line (D16): a
     * supplement only removing lines names the first order line it keeps, unchanged.
     */
    public Quotes.QuoteView supplement(CurrentUser sales, UUID baseQuoteId, List<Quotes.Line> asked,
                                       List<UUID> removed, List<Quotes.Fee> fees) {
        return supplement(sales, baseQuoteId, asked, removed, fees, Map.of());
    }

    /** {@link #supplement(CurrentUser, UUID, List, List, List)} with the request's SKUs costed at {@code unitCosts}. */
    public Quotes.QuoteView supplement(CurrentUser sales, UUID baseQuoteId, List<Quotes.Line> asked,
                                       List<UUID> removed, List<Quotes.Fee> fees, Map<String, Long> unitCosts) {
        List<PricingRequests.Line> lines = new ArrayList<>();
        for (Quotes.Line line : asked) {
            lines.add(new PricingRequests.Line(line.sku(), line.cartons(), line.batchCartons(),
                    line.amendsOrderLineId()));
        }
        if (lines.isEmpty()) {
            Quotes.QuoteView base = quotes.get(sales, baseQuoteId);
            UUID orderId = base.convertedOrder() != null ? base.convertedOrder().orderId()
                    : base.supplement().amendsOrderId();
            Map<String, Object> kept = jdbc.queryForList("SELECT id, sku, cartons FROM ordering.order_line "
                    + "WHERE order_id = ? ORDER BY id", orderId).stream()
                    .filter(row -> !removed.contains((UUID) row.get("id"))).findFirst().orElseThrow();
            lines.add(new PricingRequests.Line((String) kept.get("sku"), (Integer) kept.get("cartons"), null,
                    (UUID) kept.get("id")));
        }
        PricingRequest request = costedSupplement(sales, baseQuoteId, lines, unitCosts);
        Quotes.QuoteView opened = supplements.open(sales, baseQuoteId, UUID.randomUUID(), null, request.id());
        java.util.Set<UUID> kept = new java.util.HashSet<>();
        opened.supplement().lines().stream().filter(line -> "KEEP".equals(line.role()))
                .forEach(line -> kept.add(line.lineId()));
        Map<String, Quotes.Line> bySku = new LinkedHashMap<>();
        asked.forEach(line -> bySku.putIfAbsent(line.sku(), line));
        List<Quotes.PricedLine> priced = new ArrayList<>();
        for (Quotes.LineView line : opened.lines()) {
            if (kept.contains(line.id())) {
                continue;
            }
            Quotes.Line wanted = bySku.get(line.sku());
            BigDecimal piece = wanted == null ? null : piecePrice(wanted, line.unitsPerCarton());
            BigDecimal carton = wanted != null && wanted.cartonPrice() != null ? wanted.cartonPrice()
                    : piece != null ? piece.multiply(BigDecimal.valueOf(line.unitsPerCarton()))
                    : line.proposedUnitPrice() == null ? null
                    : line.proposedUnitPrice().multiply(BigDecimal.valueOf(line.unitsPerCarton()));
            priced.add(new Quotes.PricedLine(line.id(), carton,
                    wanted == null ? null : wanted.cartonSurchargePerCarton(),
                    wanted == null ? null : wanted.cartonSurchargeReason()));
        }
        return quotes.edit(sales, opened.id(), opened.version(), new Quotes.PricedEdit(opened.validUntil(),
                opened.terms(), priced, fees == null ? List.of() : fees.stream()
                .filter(fee -> fee.kind() == FeeKind.PLATE_FEE).toList(), removed));
    }

    /**
     * The edit of before on a quote drawn from a pricing request: its lines are the request's, so only the price of each
     * changes - {@code draft}'s, by SKU ({@link #price}) - with the draft's plate fees, validity and terms.
     */
    public Quotes.QuoteView edit(CurrentUser sales, UUID quoteId, long version, Quotes.Draft draft) {
        Quotes.QuoteView current = quotes.get(sales, quoteId);
        if (current.version() != version) {
            throw new IllegalStateException("quote " + quoteId + " is at version " + current.version() + ", not "
                    + version);
        }
        return price(sales, current, draft);
    }

    /**
     * The quote {@code quoteId} rebased (6.3) on the newer revision of its pricing request it waits for - a merge ask
     * absorbed, changes asked - once that revision is routed from the demo HCM warehouse and costed at
     * {@link CostSheetRows#UNIT_COST} a piece (or {@code unitCosts}' figure for the SKUs it names).
     */
    public Quotes.QuoteView rebased(CurrentUser sales, UUID quoteId, Map<String, Long> unitCosts) {
        Quotes.QuoteView waiting = quotes.get(sales, quoteId);
        UUID revisionId = Objects.requireNonNull(waiting.pricingRequest().pendingRevision(),
                "no revision waits for quote " + waiting.quoteNumber()).id();
        PricingRequest costed = cost(revisionId, DemoData.WAREHOUSE_HCM, unitCosts);
        return quotes.rebase(sales, quoteId, quotes.get(sales, quoteId).version(), costed.id());
    }

    /**
     * The request {@code requestId}, waiting for its route (a revision, a supplement request a merge ask made), routed
     * from {@code warehouseId} to this fixture's producer and costed at {@link CostSheetRows#UNIT_COST} a piece (or
     * {@code unitCosts}' figure for the SKUs it names): COSTED.
     */
    public PricingRequest cost(UUID requestId, UUID warehouseId, Map<String, Long> unitCosts) {
        PricingRequest waiting = requestRows.findById(requestId).orElseThrow();
        UUID producer = requests.producer();
        Map<String, UUID> producers = new LinkedHashMap<>();
        Map<String, Long> costs = new LinkedHashMap<>();
        waiting.lines().forEach(line -> {
            producers.put(line.sku(), producer);
            costs.put(line.sku(), unitCosts.getOrDefault(line.sku(), CostSheetRows.UNIT_COST));
        });
        PricingRequest routed = requests.routed(waiting, warehouseId, producers);
        return requests.costed(routed, costs, LocalDate.now(BusinessCalendar.ZONE).plusYears(1));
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

    /**
     * Where the request delivers: the customer's SHIPPING book entry, the default first, as a request from the
     * customer's quote request names it (so a merge ask or a supplement naming that entry fits the quote); a customer
     * with none gets {@link PricingRequests#address()}, an address typed by hand.
     */
    private com.stockflow.order.internal.domain.PricingDeliveryAddress addressOf(UUID customerId) {
        return jdbc.query("""
                SELECT id, recipient_name, phone, line1, line2, ward_code, ward, province_code, province, country,
                       postal_code
                  FROM customer.address
                 WHERE customer_id = ? AND type = 'SHIPPING' AND ward_code IS NOT NULL AND province_code IS NOT NULL
                 ORDER BY is_default DESC, created_at, id LIMIT 1""", (row, n) ->
                new com.stockflow.order.internal.domain.PricingDeliveryAddress(row.getObject("id", UUID.class),
                        row.getString("recipient_name"), row.getString("phone"), row.getString("line1"),
                        row.getString("line2"), row.getString("ward_code"), row.getString("ward"),
                        row.getString("province_code"), row.getString("province"), row.getString("country"),
                        row.getString("postal_code"), null), customerId)
                .stream().findFirst().orElseGet(PricingRequests::address);
    }

    private Integer unitsPerCarton(String sku) {
        List<Integer> found = jdbc.queryForList("""
                SELECT u.factor FROM product.customer_skus c
                  JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active
                 WHERE c.sku = ? ORDER BY u.factor DESC LIMIT 1""", Integer.class, sku);
        return found.isEmpty() ? null : found.getFirst();
    }
}
