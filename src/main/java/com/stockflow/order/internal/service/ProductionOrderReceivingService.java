package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.ProductionOrderReceiving;
import com.stockflow.order.api.ReceivableProductionOrder;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository.OpenHandover;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository.Registered;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository.Status;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link ProductionOrderReceiving}: receiving against a production order, from the order module's side (4A-5,
 * kltn-docs 03 §4.1, 17 §4.3 step 11). Runs in the caller's transaction - the goods receipt's - so the receipt, the
 * stock it counts in and the production order's progress commit together or not at all.
 *
 * <p>Every write takes the locks itself, the sales order first and the production order after it, as every write to
 * a production order does ({@link ProductionOrderService}): taken again within one transaction they cost a round
 * trip each and decide nothing new, while a caller that forgot {@link #lock} would otherwise decide on a production
 * order another transaction is moving. The registration of each receipt is what keeps a production order with a draft
 * from being cancelled or closed (03 edge cases), and what makes {@link #recordReceipt} count a receipt once.</p>
 */
@Service
@Transactional
public class ProductionOrderReceivingService implements ProductionOrderReceiving {

    private static final Logger log = LoggerFactory.getLogger(ProductionOrderReceivingService.class);

    private final ProductionOrderRepository productionOrders;
    private final ProductionOrderReceiptRepository receipts;
    private final OrderRepository orders;
    private final ProductionOrderDispatch dispatch;
    private final PlateSetService plateSets;
    private final WorkshopRepository workshops;
    private final Clock clock;

    ProductionOrderReceivingService(ProductionOrderRepository productionOrders,
                                    ProductionOrderReceiptRepository receipts, OrderRepository orders,
                                    ProductionOrderDispatch dispatch,
                                    PlateSetService plateSets, WorkshopRepository workshops,
                                    Clock clock) {
        this.productionOrders = productionOrders;
        this.receipts = receipts;
        this.orders = orders;
        this.dispatch = dispatch;
        this.plateSets = plateSets;
        this.workshops = workshops;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ReceivableProductionOrder> find(UUID productionOrderId) {
        return productionOrders.findById(productionOrderId)
                .map(this::view);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, ReceivableProductionOrder> findAll(Collection<UUID> productionOrderIds) {
        Map<UUID, Map<UUID, UUID>> cartonsBySalesOrder = new HashMap<>();
        Map<UUID, ReceivableProductionOrder> found = new LinkedHashMap<>();
        Map<UUID, List<OpenHandover>> handovers = receipts.openHandovers(productionOrderIds).stream()
                .collect(Collectors.groupingBy(OpenHandover::productionOrderId));
        List<ProductionOrder> read = productionOrders.findAllById(productionOrderIds);
        Map<UUID, Workshop> printing = workshops.findAll(read.stream().map(ProductionOrder::workshopId).toList());
        read.forEach(production -> found.put(production.id(), view(production, cartonsBySalesOrder,
                handovers.getOrDefault(production.id(), List.of()), printing.get(production.workshopId()))));
        return found;
    }

    @Override
    public Optional<ReceivableProductionOrder> lock(UUID productionOrderId) {
        return locked(productionOrderId).map(this::view);
    }

    @Override
    public void openReceipt(UUID productionOrderId, UUID receiptId, String receiptNumber) {
        ProductionOrder production = locked(productionOrderId).orElseThrow(() -> notFound(productionOrderId));
        Optional<String> refused = production.whyNotReceivable();
        if (refused.isPresent()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE, refused.get())
                    .localized(production.notReceivableKey(), production.code(), production.status().name());
        }
        if (receipts.find(productionOrderId, receiptId).isPresent()) {
            return;
        }
        receipts.open(productionOrderId, receiptId, receiptNumber, clock.instant());
        log.info("Production order {}: draft receipt {} opened", production.code(), receiptNumber);
    }

    @Override
    public void openHandover(UUID productionOrderId, UUID receiptId, String receiptNumber,
                             Map<UUID, Integer> cartonsByLine) {
        openReceipt(productionOrderId, receiptId, receiptNumber);
        receipts.handOver(receiptId, cartonsByLine);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Integer> handedOver(UUID receiptId) {
        return receipts.handedOver(receiptId);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Integer> cartonsHandedOver(Collection<UUID> receiptIds) {
        return receipts.cartonsHandedOver(receiptIds);
    }

    @Override
    public void dropReceipt(UUID productionOrderId, UUID receiptId, UUID actorId) {
        ProductionOrder production = locked(productionOrderId).orElseThrow(() -> notFound(productionOrderId));
        Registered registered = registered(production, receiptId);
        if (registered.status() == Status.CANCELLED) {
            return;
        }
        if (registered.status() == Status.CONFIRMED) {
            throw new IllegalStateException("Receipt %s of production order %s was counted in: it is not cancelled"
                    .formatted(registered.receiptNumber(), production.code()));
        }
        Instant at = clock.instant();
        receipts.settle(productionOrderId, receiptId, Status.CANCELLED, at);
        log.info("Production order {}: draft receipt {} cancelled", production.code(), registered.receiptNumber());
        stopIfItsOrderWasCancelled(production, actorId, at);
    }

    @Override
    public ReceivableProductionOrder recordReceipt(UUID productionOrderId, UUID receiptId,
                                                   Map<UUID, Integer> cartonsByProductionOrderLine, UUID actorId,
                                                   Instant at) {
        ProductionOrder production = locked(productionOrderId).orElseThrow(() -> notFound(productionOrderId));
        Registered registered = registered(production, receiptId);
        if (registered.status() == Status.CONFIRMED) {
            // Counted in already (a retried confirmation): the production order is answered as it stands.
            return view(production);
        }
        if (registered.status() == Status.CANCELLED) {
            throw new IllegalStateException("Receipt %s of production order %s was cancelled: nothing is counted in"
                    .formatted(registered.receiptNumber(), production.code()));
        }
        if (production.productionStartedAt() == null) {
            // Goods before the start take it into production (SOAT-CODE-2 #1, #8): each line's set settled while it
            // may still change, under the plate locks taken with the production order's.
            plateSets.prepareForProduction(production.id(), production.workshopId());
        }
        production.receive(cartonsByProductionOrderLine, registered.receiptNumber(), actorId, at);
        ProductionOrder saved = productionOrders.save(production);
        receipts.settle(productionOrderId, receiptId, Status.CONFIRMED, at);
        log.info("Production order {}: receipt {} counted in {} carton(s), now {}", saved.code(),
                registered.receiptNumber(), cartonsByProductionOrderLine.values().stream().mapToInt(Integer::intValue)
                        .sum(), saved.status());
        return view(stopIfItsOrderWasCancelled(saved, actorId, at));
    }

    /**
     * A sales order cancelled, or its rest closed, while a goods receipt against one of its production orders was a draft left that
     * production order open: a draft blocks cancelling and closing it (03 edge cases), so
     * {@code SalesOrderCancellationListener} passed it by. The last draft settled, it is stopped here, in the
     * receipt's transaction and under the locks already taken (sales order, then production order): cancelled if mass
     * printing had not started, closed otherwise - what was just received stays as the customer's surplus (17 BR-07,
     * BR-09). Without someone to name, it is left to the coordinator, as the listener leaves it.
     *
     * <p>A production order already sent then tells its warehouse to stop ({@link ProductionOrderDispatch#stopped}, 17
     * §4.3 steps 12-13), in this transaction, as {@code ProductionOrderService.cancel} and {@code close} do on the
     * listener's path: stopped here without it, the warehouse would go on making goods for a cancelled order.</p>
     */
    private ProductionOrder stopIfItsOrderWasCancelled(ProductionOrder production, UUID actorId, Instant at) {
        if (!production.status().open() || !receipts.drafts(production.id()).isEmpty()) {
            return production;
        }
        Order order = orders.findById(new OrderId(production.salesOrderId())).orElseThrow();
        boolean cancelled = order.status() == OrderStatus.CANCELLED;
        if (!cancelled && order.remainderClosedAt() == null) {
            return production;
        }
        if (actorId == null) {
            log.warn("Production order {} of cancelled or closed order {} has no draft receipt left but no one to stop it: left "
                    + "to the coordinator", production.code(), order.orderNumber());
            return production;
        }
        String reason = cancelled ? "Sales order %s was cancelled: %s".formatted(order.orderNumber(),
                order.cancellationReasonCode()) : "Sales order %s had its rest closed".formatted(order.orderNumber());
        if (production.status().cancellable()) {
            production.cancel(reason, actorId, at);
        } else if (production.status().canTransitionTo(ProductionOrderStatus.CLOSED)) {
            production.close(reason, actorId, at);
        } else {
            return production;
        }
        ProductionOrder stopped = productionOrders.save(production);
        dispatch.stopped(stopped);
        log.info("Production order {} stopped with its cancelled or closed order {}: its last draft receipt is settled",
                stopped.code(), order.orderNumber());
        return stopped;
    }

    /** The receipt's registration with the production order; a receipt never opened is a fault of the caller. */
    private Registered registered(ProductionOrder production, UUID receiptId) {
        return receipts.find(production.id(), receiptId).orElseThrow(() -> new IllegalStateException(
                "Receipt %s was never opened against production order %s".formatted(receiptId, production.code())));
    }

    /**
     * The sales order locked, then the production order locked and read fresh: the order every write locks in. A
     * production order not yet in production then has its plate locks taken (SOAT-CODE-2 #3): goods counted in may
     * take it into production, which makes its plates - and the plate locks must come before the goods receipt, the
     * stock and the production order's lines, never after them, or a remake moving its lines would deadlock with the
     * confirmation (customer_order -> production_order -> plate-set:&lt;sku&gt; -> plate_set -> goods receipt -> SKU locks
     * -> stock_package).
     */
    private Optional<ProductionOrder> locked(UUID productionOrderId) {
        Optional<ProductionOrder> read = productionOrders.findById(productionOrderId);
        if (read.isEmpty()) {
            return Optional.empty();
        }
        orders.findByIdForUpdate(new OrderId(read.get().salesOrderId()));
        Optional<ProductionOrder> production = productionOrders.findByIdForUpdate(productionOrderId);
        production.filter(p -> p.productionStartedAt() == null && p.status() != ProductionOrderStatus.CANCELLED
                && p.status() != ProductionOrderStatus.CLOSED).ifPresent(p -> plateSets.lockForProduction(p.id()));
        return production;
    }

    private ReceivableProductionOrder view(ProductionOrder production) {
        return view(production, new HashMap<>(), receipts.openHandovers(List.of(production.id())),
                workshops.find(production.workshopId()).orElseThrow());
    }

    /**
     * The production order as receiving sees it. Each line carries the carton of the sales order line it was made for
     * (Q7, Q10 of 2026-11-26): the goods come back in the carton the contract was signed in, even after the company
     * retired it and declared another, so receiving never takes "the SKU's carton of today".
     *
     * @param cartonsBySalesOrder the order lines' cartons of each sales order already read, by order line id
     */
    private ReceivableProductionOrder view(ProductionOrder production,
                                           Map<UUID, Map<UUID, UUID>> cartonsBySalesOrder,
                                           List<OpenHandover> handovers, Workshop workshop) {
        Map<UUID, UUID> cartons = cartonsBySalesOrder.computeIfAbsent(production.salesOrderId(),
                this::cartonsOfLines);
        List<ReceivableProductionOrder.Line> lines = production.lines().stream()
                .map(line -> new ReceivableProductionOrder.Line(line.id(), line.orderLineId(), line.sku(),
                        line.cartons(), line.unitsPerCarton(), line.receivedCartons(),
                        cartons.get(line.orderLineId())))
                .toList();
        return new ReceivableProductionOrder(production.id(), production.code(), production.status().name(),
                production.receivable(), production.whyNotReceivable().orElse(null),
                production.receivingWarehouseId(), lines, production.notReceivableKey(), handovers.stream()
                .collect(Collectors.toMap(OpenHandover::receiptId, OpenHandover::cartonsByLine)),
                new ReceivableProductionOrder.PrintedAt(workshop.id(), workshop.code(),
                        production.workshopName() != null ? production.workshopName() : workshop.name()));
    }

    /** The carton of each line of the sales order that has one, by order line id. */
    private Map<UUID, UUID> cartonsOfLines(UUID salesOrderId) {
        Map<UUID, UUID> cartons = new HashMap<>();
        orders.findById(new OrderId(salesOrderId)).ifPresent(order -> order.lines().stream()
                .filter(line -> line.uomConversionId() != null)
                .forEach(line -> cartons.put(line.id(), line.uomConversionId())));
        return cartons;
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_FOUND, "No production order " + id);
    }
}
