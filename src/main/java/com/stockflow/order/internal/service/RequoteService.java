package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.CustomerSalesHistory;
import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.RequoteSourceQueries;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.Purchasability;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * "Báo giá lại" (B3.1; BR-Q23; KE-HOACH 4.3; LUONG-NGHIEP-VU 3.4): a returning customer's earlier quote or order drawn up
 * again as a new DRAFT of the same customer and design project, every line at the same cartons, each priced at what
 * the customer agreed last time - the latest signed contract's price of the SKU ({@link CustomerSalesHistory#lastSold},
 * P4), else what the source itself agreed.
 *
 * <p><b>The source.</b> A quote ACCEPTED or CONVERTED, or an order not CANCELLED, of a customer the caller acts for
 * (14 BR-25), every SKU still the customer's own, ACTIVE and on sale; anything else is 409
 * {@code REQUOTE_SOURCE_INVALID} with {@code details.reason} NOT_ACCEPTED, CANCELLED, OTHER_CUSTOMER or SKU_INACTIVE -
 * asked before anything is written, so a refusal changes nothing. Nothing of the source is locked: it is only read.</p>
 *
 * <p><b>The draft</b> is made by {@link QuoteService#requote}, the same rules and invariants as any draft
 * ({@code Quote.draft}): it names its source ({@code quote.requoted_from_*}), carries no fee line of its own - the
 * plate fee is what the draft path decides for its SKUs, never copied from the source - and keeps the source's terms,
 * planned deliveries, delivery address and warehouse while they are still the customer's and in use. A line whose SKU
 * has no cost in force for its cartons (none, expired, or below the lowest break) is left unpriced and a pricing request
 * is opened for those cartons in the same transaction (KE-HOACH 3.6 "Báo giá lại gặp SKU hết hạn"); asked again, the
 * SKU's open request takes the new draft's cartons - never a second request. A price agreed last time that is now below
 * the floor is kept, not raised: it is named in {@code belowFloorLines} and reads BELOW_FLOOR in the draft's price
 * check, and sending it waits for the Sales Manager (KE-HOACH 4.3 step 6).</p>
 *
 * <p><b>Locks</b> (KE-HOACH 5.2): the request id's advisory lock (as any draft), then the pricing requests' own order -
 * the draft's, then {@code cost-sheet:<sku>} sorted. A request id already used answers its draft again and opens
 * nothing.</p>
 */
@Service
public class RequoteService {

    /** Why a source is refused ({@code REQUOTE_SOURCE_INVALID}, THIET-KE i). */
    public enum Refusal { NOT_ACCEPTED, CANCELLED, OTHER_CUSTOMER, SKU_INACTIVE }

    /**
     * What Sales ask: exactly one of {@code fromQuoteId}, {@code fromOrderId}.
     *
     * @param customerId the customer the screen is about, optional: a source of another customer is refused
     */
    public record Command(UUID fromQuoteId, UUID fromOrderId, UUID requestId, UUID customerId) {
    }

    /** A pricing request the draft waits for: its SKU, the cartons it asks now and when it is due. */
    public record OpenedCostRequest(UUID id, String sku, List<Integer> cartons, Instant dueAt, String status) {
    }

    /**
     * A line priced at what was agreed last time and now below its floor (prices of one piece, VND): flagged, kept.
     */
    public record BelowFloorLine(int lineNo, String sku, int cartons, BigDecimal unitPrice, BigDecimal floorUnitPrice,
                                 BigDecimal suggestedUnitPrice) {
    }

    /**
     * @param replayed true when the request id had drawn the draft already: nothing was opened this time
     */
    public record Requoted(Quotes.QuoteView quote, List<OpenedCostRequest> openedCostRequests,
                           List<BelowFloorLine> belowFloorLines, boolean replayed) {
    }

    /** One line to draw up: a SKU, its cartons and the price agreed last time (null: none to carry). */
    private record Carried(String sku, int cartons, BigDecimal agreedUnitPrice, List<Integer> batchCartons) {
    }

    /** Where the draft starts from, read from the source. */
    private record Source(Quote.RequotedFrom from, UUID customerId, UUID projectId, List<Carried> lines,
                          Quote template) {
    }

    private final QuoteService quoteService;
    private final QuoteRepository quotes;
    private final RequoteSourceQueries orders;
    private final CustomerSalesHistory history;
    private final MarginPolicyReader marginPolicies;
    private final CostRequestService costRequests;
    private final CustomerOwnership ownership;
    private final CustomerSkus customerSkus;
    private final ProductService products;
    private final CustomerService customers;
    private final WarehouseService warehouses;
    private final Clock clock;
    private final Duration validity;

    RequoteService(QuoteService quoteService, QuoteRepository quotes, RequoteSourceQueries orders,
                   CustomerSalesHistory history, MarginPolicyReader marginPolicies, CostRequestService costRequests,
                   CustomerOwnership ownership, CustomerSkus customerSkus, ProductService products,
                   CustomerService customers, WarehouseService warehouses, Clock clock,
                   @Value("${stockflow.order.quote.requote-validity:P14D}") Duration validity) {
        if (validity == null || validity.isNegative() || validity.isZero()) {
            throw new IllegalArgumentException("stockflow.order.quote.requote-validity must be positive");
        }
        this.quoteService = quoteService;
        this.quotes = quotes;
        this.orders = orders;
        this.history = history;
        this.marginPolicies = marginPolicies;
        this.costRequests = costRequests;
        this.ownership = ownership;
        this.customerSkus = customerSkus;
        this.products = products;
        this.customers = customers;
        this.warehouses = warehouses;
        this.clock = clock;
        this.validity = validity;
    }

    /**
     * Draws the source up again (see the class).
     *
     * @throws BusinessException 403 {@code FORBIDDEN} for a portal customer; 400 {@code VALIDATION_FAILED} without
     *         exactly one source or a request id; 404 {@code NOT_FOUND} for no such quote or order; 409
     *         {@code REQUOTE_SOURCE_INVALID}; and whatever drawing up a draft refuses ({@code QUOTE_PROJECT_REQUIRED}
     *         for an order placed from no quote, {@code CUSTOMER_NOT_ACTIVE}, ...)
     */
    @Transactional
    public Requoted requote(CurrentUser user, Command command) {
        ScopeGuards.requireBackOffice(user);
        if (command.requestId() == null || (command.fromQuoteId() == null) == (command.fromOrderId() == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Name a request id and exactly one source: fromQuoteId or fromOrderId");
        }
        // A retry first (SOAT-CODE-11 #2): the request id's draft is answered as it is, whatever became of the source
        // since - cancelled, a SKU blocked - so a client whose answer was lost still learns its draft.
        quotes.lockRequest(command.requestId());
        Optional<Quote> earlier = quotes.findByRequestId(command.requestId());
        if (earlier.isPresent()) {
            return replay(user, command, earlier.get());
        }
        Source source = command.fromQuoteId() != null ? fromQuote(command.fromQuoteId())
                : fromOrder(command.fromOrderId());
        if (command.customerId() != null && !command.customerId().equals(source.customerId())) {
            throw refused(Refusal.OTHER_CUSTOMER, "The source is another customer's", Map.of());
        }
        if (!ownership.mayActFor(user, source.customerId())) {
            throw refused(Refusal.OTHER_CUSTOMER, "The source's customer is looked after by another salesperson",
                    Map.of());
        }
        List<String> skus = source.lines().stream().map(Carried::sku).distinct().toList();
        requireSellable(source.customerId(), skus);

        LocalDate today = BusinessCalendar.date(clock.instant());
        CostBands bands = marginPolicies.bandsOf(skus, today);
        Map<String, CustomerSalesHistory.LastSold> lastSold = history.lastSold(source.customerId(), skus);

        List<Quotes.Line> lines = new ArrayList<>();
        List<BelowFloorLine> belowFloor = new ArrayList<>();
        Map<String, SortedSet<Integer>> unpriced = new TreeMap<>();
        int lineNo = 1;
        for (Carried line : source.lines()) {
            CostBands.Reading reading = bands.read(line.sku(), line.cartons());
            BigDecimal agreed = agreedPrice(line, lastSold.get(line.sku()));
            if (!reading.priced() || agreed == null) {
                // No cost in force to measure a price by: left for Sales, priced when the Accountant saves the cost
                // (CostSheetPublishedListener prices such a line at its suggested price).
                if (!reading.priced()) {
                    unpriced.computeIfAbsent(line.sku(), k -> new TreeSet<>()).add(line.cartons());
                }
                lines.add(new Quotes.Line(line.sku(), line.cartons(), List.of(), true, line.batchCartons(), null));
            } else {
                lines.add(new Quotes.Line(line.sku(), line.cartons(),
                        List.of(new Quotes.Tier(line.cartons(), agreed)), false, line.batchCartons(), null));
                if (agreed.compareTo(reading.band().floorUnitPrice()) < 0) {
                    belowFloor.add(new BelowFloorLine(lineNo, line.sku(), line.cartons(), agreed,
                            reading.band().floorUnitPrice(), reading.band().suggestedUnitPrice()));
                }
            }
            lineNo++;
        }
        Quote template = source.template();
        Integer batches = template == null ? null : template.offer().plannedDeliveryBatches();
        Quotes.Draft draft = new Quotes.Draft(clock.instant().plus(validity),
                template == null ? null : template.offer().terms(), lines, null, List.of(), batches, null, null,
                stillShipping(source.customerId(), template), stillInUse(template));
        Quotes.QuoteView created = quoteService.requote(user, new Quotes.Create(command.requestId(),
                source.customerId(), source.projectId(), draft), source.from());
        List<OpenedCostRequest> opened = new ArrayList<>();
        // One ask per SKU, in SKU order: the cost-sheet locks taken sorted, as every writer of pricing requests does.
        unpriced.forEach((sku, cartons) -> {
            CostRequestService.RequestView request = costRequests.askForRequote(user,
                    new CostRequestService.AskCommand(sku, List.copyOf(cartons), created.id()));
            opened.add(new OpenedCostRequest(request.id(), request.sku(), request.missingCartons(), request.dueAt(),
                    request.status().name()));
        });
        return new Requoted(created, List.copyOf(opened), List.copyOf(belowFloor), false);
    }

    /**
     * The draft a request id already drew up, answered again: it must name the same source (and the customer asked, if
     * any), else {@code IDEMPOTENCY_KEY_REUSED} as any draft's request id reused. Nothing is opened again; the lines
     * below the floor are the draft's own, as its price check reads them now (Sales may have edited it since).
     */
    private Requoted replay(CurrentUser user, Command command, Quote earlier) {
        Quote.RequotedFrom asked = command.fromQuoteId() != null ? Quote.RequotedFrom.quote(command.fromQuoteId())
                : Quote.RequotedFrom.order(command.fromOrderId());
        if (!asked.equals(earlier.requotedFrom())
                || (command.customerId() != null && !command.customerId().equals(earlier.customerId()))) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        Quotes.QuoteView view = quoteService.get(user, earlier.id());
        List<BelowFloorLine> belowFloor = new ArrayList<>();
        if (view.priceCheck() != null) {
            for (Quotes.PriceCheckLine line : view.priceCheck().lines()) {
                for (Quotes.PriceCheckTier tier : line.tiers()) {
                    if ("BELOW_FLOOR".equals(tier.verdict())) {
                        belowFloor.add(new BelowFloorLine(line.lineNo(), line.sku(), line.cartons(), tier.unitPrice(),
                                tier.floorUnitPrice(), tier.suggestedUnitPrice()));
                    }
                }
            }
        }
        return new Requoted(view, List.of(), List.copyOf(belowFloor), true);
    }

    /**
     * A quote ACCEPTED or CONVERTED of the carton era (BR-Q23), drawn up from the lines in force (SOAT-CODE-11 #3):
     * <ul>
     *   <li>an ACCEPTED standard quote (no order yet): its own lines at the cartons accepted;</li>
     *   <li>a CONVERTED standard quote that is still its order's latest: the same, with its delivery batches;</li>
     *   <li>a CONVERTED quote whose order was amended since, or a CONVERTED supplement itself: the order's lines in
     *       force ({@code Order.amend} rewrote them), terms and project from the order's standard quote - what the
     *       customer agreed last, never the lines as they were before the amendment;</li>
     *   <li>a supplement not applied (not CONVERTED): NOT_ACCEPTED, naming its base quote.</li>
     * </ul>
     */
    private Source fromQuote(UUID quoteId) {
        Quote quote = quotes.findById(quoteId).orElseThrow(() -> new NotFoundException("quote", quoteId));
        if (quote.status() == QuoteStatus.CANCELLED) {
            throw refused(Refusal.CANCELLED, "Quote " + quote.quoteNumber() + " is cancelled", Map.of());
        }
        if (quote.isSupplement() && quote.status() != QuoteStatus.CONVERTED) {
            String base = quotes.findById(quote.supplement().baseQuoteId()).map(Quote::quoteNumber)
                    .orElse(String.valueOf(quote.supplement().baseQuoteId()));
            throw refused(Refusal.NOT_ACCEPTED, "Supplementary quote " + quote.quoteNumber() + " is "
                    + quote.status() + ", not applied to its order; draw up again from quote " + base
                    + " or from the order", Map.of("baseQuoteId", quote.supplement().baseQuoteId()));
        }
        if (quote.status() != QuoteStatus.ACCEPTED && quote.status() != QuoteStatus.CONVERTED) {
            throw refused(Refusal.NOT_ACCEPTED, "Quote " + quote.quoteNumber() + " is " + quote.status()
                    + "; only an accepted quote is drawn up again", Map.of());
        }
        if (quote.offer().legacy()) {
            throw refused(Refusal.SKU_INACTIVE, "Quote " + quote.quoteNumber() + " was drawn up on blanks, not on the "
                    + "customer's own SKUs", Map.of());
        }
        if (quote.status() == QuoteStatus.CONVERTED && quote.convertedOrderId() != null) {
            RequoteSourceQueries.OrderSource order = orders.order(quote.convertedOrderId()).orElse(null);
            if (order != null && (quote.isSupplement() || !quote.id().equals(order.latestQuoteId()))) {
                // Amended since, or the amendment itself: the order's lines are what the customer agreed last.
                requireCartonLines(order);
                Quote standard = quote.isSupplement() ? quotes.findById(quote.supplement().baseQuoteId())
                        .orElse(null) : quote;
                Quote template = standard != null ? standard : quote;
                UUID project = quote.projectId() != null ? quote.projectId() : template.projectId();
                return new Source(Quote.RequotedFrom.quote(quote.id()), quote.customerId(), project,
                        inForce(order), template);
            }
        }
        List<Carried> lines = new ArrayList<>();
        for (QuoteLine line : quote.offer().lines()) {
            int cartons = line.acceptedQuantity() != null ? line.acceptedQuantity() : line.quantity();
            BigDecimal agreed = line.acceptedUnitPrice() != null ? line.acceptedUnitPrice().amount() : null;
            List<Integer> split = cartons == line.quantity() && line.batchCartons() != null
                    && quote.offer().plannedDeliveryBatches() != null
                    && line.batchCartons().size() == quote.offer().plannedDeliveryBatches()
                    ? List.copyOf(line.batchCartons()) : null;
            lines.add(new Carried(line.sku().code(), cartons, agreed, split));
        }
        return new Source(Quote.RequotedFrom.quote(quote.id()), quote.customerId(), quote.projectId(), lines, quote);
    }

    /** An order not CANCELLED (BR-Q23): its lines in force; the standard quote it came from names the project. */
    private Source fromOrder(UUID orderId) {
        RequoteSourceQueries.OrderSource order = orders.order(orderId)
                .orElseThrow(() -> new NotFoundException("order", orderId));
        if ("CANCELLED".equals(order.status())) {
            throw refused(Refusal.CANCELLED, "Order " + order.orderNumber() + " is cancelled", Map.of());
        }
        requireCartonLines(order);
        Quote quote = order.quoteId() == null ? null : quotes.findById(order.quoteId()).orElse(null);
        return new Source(Quote.RequotedFrom.order(order.orderId()), order.customerId(),
                quote == null ? null : quote.projectId(), inForce(order), quote);
    }

    private static void requireCartonLines(RequoteSourceQueries.OrderSource order) {
        if (order.lines().isEmpty() || order.lines().stream().anyMatch(line -> line.cartons() == null)) {
            throw refused(Refusal.SKU_INACTIVE, "Order " + order.orderNumber() + " was placed on blanks, not by the "
                    + "carton of the customer's own SKUs", Map.of());
        }
    }

    /** The order's lines in force, as ordered (no delivery split: the batches belong to the order's own plan). */
    private static List<Carried> inForce(RequoteSourceQueries.OrderSource order) {
        return order.lines().stream().map(line -> new Carried(new Sku(line.sku()).code(), line.cartons(),
                line.unitPrice(), null)).toList();
    }

    /**
     * BR-Q23: every SKU of the source is still the customer's own, ACTIVE, and on sale (BR-PRD-005) - asked here so the
     * refusal names the source, before anything is written; the draft asks again under its locks.
     */
    private void requireSellable(UUID customerId, List<String> skus) {
        Map<String, CustomerSku> own = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        own.putAll(customerSkus.findAll(skus));
        Map<String, Purchasability> verdicts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        verdicts.putAll(products.purchasability(skus));
        List<String> stopped = new ArrayList<>();
        for (String sku : skus) {
            CustomerSku found = own.get(sku);
            Purchasability verdict = verdicts.get(sku);
            if (found == null || !customerId.equals(found.ownerCustomerId()) || !"ACTIVE".equals(found.status())
                    || (verdict != null && !verdict.isPurchasable())) {
                stopped.add(sku);
            }
        }
        if (!stopped.isEmpty()) {
            throw refused(Refusal.SKU_INACTIVE, "SKU(s) no longer sold: " + String.join(", ", stopped),
                    Map.of("skus", List.copyOf(stopped)));
        }
    }

    /**
     * P4 (KE-HOACH 9): what the customer agreed last time is the latest signed contract's price of the SKU; a SKU never
     * signed for is priced as the source agreed it.
     */
    private static BigDecimal agreedPrice(Carried line, CustomerSalesHistory.LastSold last) {
        BigDecimal signed = last == null ? null : whole(last.unitPrice());
        return signed != null ? signed : whole(line.agreedUnitPrice());
    }

    /** A price a tier may carry - a positive whole number of dong - else null (the line starts from its suggestion). */
    private static BigDecimal whole(BigDecimal price) {
        if (price == null || price.signum() <= 0 || price.stripTrailingZeros().scale() > 0) {
            return null;
        }
        return price.setScale(0, java.math.RoundingMode.UNNECESSARY);
    }

    /** The source's delivery address while it is still one of the customer's SHIPPING addresses; else none yet. */
    private UUID stillShipping(UUID customerId, Quote template) {
        if (template == null || template.offer().deliveryAddress() == null) {
            return null;
        }
        UUID addressId = template.offer().deliveryAddress().addressId();
        return customers.listAddresses(customerId, null, true).stream()
                .anyMatch(a -> a.addressId().equals(addressId) && "SHIPPING".equals(a.type())) ? addressId : null;
    }

    /** The source's warehouse while it is still in use (VC-9); else none yet. */
    private UUID stillInUse(Quote template) {
        UUID warehouseId = template == null ? null : template.offer().originWarehouseId();
        return warehouseId == null ? null : warehouses.findWarehouse(warehouseId)
                .filter(com.stockflow.warehouse.api.WarehouseView::active).map(w -> warehouseId).orElse(null);
    }

    private static BusinessException refused(Refusal reason, String message, Map<String, Object> more) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reason", reason.name());
        details.putAll(more);
        return new BusinessException(ErrorCode.REQUOTE_SOURCE_INVALID, message, List.of(), details);
    }
}
