package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DelayAlert;
import com.stockflow.order.internal.domain.DelayAlertType;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.ProductionScheduleQuery;
import com.stockflow.order.internal.domain.ProductionScheduleQuery.FollowedOrder;
import com.stockflow.order.internal.domain.ProductionScheduleQuery.ScheduledProduction;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The production schedule (4A-7, kltn-docs 17 §4.12 step 47): a screen that follows production, not a plan of anyone's capacity.
 *
 * <ul>
 *   <li><b>Production orders still open</b> (DRAFT to PARTIALLY_RECEIVED), by the day the goods are needed:
 *       order and delivery batch with its window, receiving warehouse, cartons ordered and received, status, expected
 *       completion day and the delay flags - its own (AT_RISK, PRODUCTION_LATE) and its batch's DELIVERY_LATE.</li>
 *   <li><b>Short delivery batches</b> no open production order covers - where the coordinator starts drawing one up
 *       (§4.3 step 6): every batch of an order of a contract whose shortage is followed (confirmed, and on past release
 *       while later batches are short) that still lacks cartons once held and picked stock and open production orders
 *       are counted, with what each line lacks and the batch's flags (PO_NEEDED, DELIVERY_LATE).</li>
 * </ul>
 *
 * <p>Filters: warehouse (receiving, or the
 * order's shipping warehouse), a range of days (the need-by day, or the window's first day; a batch with no window yet
 * passes only when no range is asked for) and only what carries an open alert. A warehouse-bound caller (the warehouse
 * manager) sees only their warehouses (step 47: "Quản lý kho chỉ thấy kho mình").</p>
 *
 * <p>Read live, not from a stored projection: the short batches come from the same count a production order is drawn up
 * from ({@link ProductionOrderService#shortages}, counted as {@link ProductionOrderService#shortage} counts one), so
 * the screen and the draw-up never disagree. That count reads every candidate at once, in a fixed number of statements
 * (#525), and runs only for candidates SQL already narrowed (a batch in the range of days, with an
 * alert when only those are asked for), the one changed last first, and at most {@code limit} of them; the open production
 * orders are cut at {@code limit} too. Every day shown or filtered on is a batch's window in force (17 BR-28), the one
 * draw-up takes the need-by day from, not the window signed. {@link Schedule#truncated} says a list was cut, so the screen asks to narrow the
 * filters rather than showing a partial list as whole.</p>
 */
@Service
@Transactional(readOnly = true)
public class ProductionScheduleService {

    /** A delay flag on a schedule line. */
    public record Flag(UUID alertId, DelayAlertType type, Instant openedAt) {

        static List<Flag> of(Collection<DelayAlert> alerts) {
            return alerts.stream().map(a -> new Flag(a.id(), a.type(), a.openedAt())).toList();
        }
    }

    /** An open production order on the schedule, with its customer's name and code (null when the customer is gone). */
    public record Entry(ScheduledProduction production, String warehouseCode, String customerName,
                        String customerCode, List<Flag> alerts) {
    }

    /**
     * What one line of a short batch lacks, in cartons, and how that was counted (17 §4.3 step 6):
     * {@code cartons == max(0, neededCartons - heldCartons - arrivingCartons)}, what a production order drawn up now
     * would carry; {@code units} is {@code cartons} in units. The product name and design say what is printed on it
     * (null for a SKU that is not a customer's own, or a design that is gone).
     */
    public record ShortLine(UUID orderLineId, String sku, String productName, String designName, String previewUrl,
                            Integer unitsPerCarton, int units, int neededCartons, int heldCartons, int arrivingCartons,
                            int cartons) {
    }

    /**
     * A delivery batch that lacks cartons no open production order brings, with what says whose it is: the customer's
     * name and code, the order's contact and the province it ships to. Its window is the one in force (17 BR-28).
     */
    public record ShortBatch(UUID salesOrderId, String orderNumber, UUID customerId, String customerName,
                             String customerCode, String contactName, String shippingProvince,
                             UUID shippingWarehouseId, String warehouseCode, UUID deliveryBatchId, int seq,
                             LocalDate windowStart, LocalDate windowEnd, int shortCartons, List<ShortLine> lines,
                             List<Flag> alerts, String holdReason) {
    }

    /** The schedule: open production orders and short batches, each the one changed last first; truncated when cut. */
    public record Schedule(List<Entry> productionOrders, List<ShortBatch> shortBatches, boolean truncated) {
    }

    /** How many rows each list holds when no limit is asked for. */
    public static final int DEFAULT_LIMIT = 100;
    /** The most each list may hold. */
    public static final int MAX_LIMIT = 200;

    private final ProductionScheduleQuery query;
    private final ProductionOrderService productionOrders;
    private final WarehouseDirectory warehouses;
    private final DelayAlertService alerts;
    private final CustomerService customers;
    private final SkuDesigns designs;
    private final CustomerSkus customerSkus;

    ProductionScheduleService(ProductionScheduleQuery query, ProductionOrderService productionOrders,
                              WarehouseDirectory warehouses, DelayAlertService alerts, CustomerService customers,
                              SkuDesigns designs, CustomerSkus customerSkus) {
        this.query = query;
        this.productionOrders = productionOrders;
        this.warehouses = warehouses;
        this.alerts = alerts;
        this.customers = customers;
        this.designs = designs;
        this.customerSkus = customerSkus;
    }

    /** {@link #schedule(UUID, UUID, LocalDate, LocalDate, boolean, int)} of any workshop, with the default limit. */
    public Schedule schedule(UUID warehouseId, LocalDate from, LocalDate to, boolean alertsOnly) {
        return schedule(warehouseId, null, from, to, alertsOnly, DEFAULT_LIMIT);
    }

    /**
     * Names are read once for the whole answer, whatever its size: one customer-label read, one design read and one
     * customer-SKU read.
     *
     * @param workshopId only the production orders of this workshop; the short batches, which no workshop has been given,
     *                   are listed all the same. Null: any
     * @param limit      the most rows each list holds, 1 to {@link #MAX_LIMIT}
     * @throws BusinessException {@code VALIDATION_FAILED} when {@code from} is after {@code to}, or the limit is out of
     *         range
     */
    public Schedule schedule(UUID warehouseId, UUID workshopId, LocalDate from, LocalDate to, boolean alertsOnly,
                             int limit) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "from is after to");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and " + MAX_LIMIT);
        }
        Collection<UUID> scope = WarehouseScope.restriction().map(AssignedWarehouses::ids).orElse(null);
        List<ScheduledProduction> open = new ArrayList<>(query.openProductionOrders(warehouseId, workshopId, from,
                to, scope, alertsOnly, limit + 1));
        boolean truncated = open.size() > limit;
        if (truncated) {
            open = new ArrayList<>(open.subList(0, limit));
        }
        Cut<Counted> cut = shortBatches(warehouseId, from, to, scope, alertsOnly, limit);
        truncated |= cut.truncated();

        Map<UUID, UUID> batchOf = new LinkedHashMap<>();
        open.forEach(p -> batchOf.put(p.productionOrderId(), p.deliveryBatchId()));
        Map<UUID, List<DelayAlert>> productionFlags = alerts.flagsOfProductionOrders(batchOf);
        Map<UUID, List<Flag>> batchFlags = new HashMap<>();
        for (DelayAlert alert : alerts.openOn(cut.items().stream().map(c -> c.batch().id()).toList())) {
            batchFlags.computeIfAbsent(alert.subjectId(), id -> new ArrayList<>())
                    .add(new Flag(alert.id(), alert.type(), alert.openedAt()));
        }
        Set<UUID> customerIds = new HashSet<>();
        open.forEach(p -> customerIds.add(p.customerId()));
        cut.items().forEach(c -> customerIds.add(c.order().customerId()));
        customerIds.remove(null);
        Map<UUID, CustomerLabel> labels = customerIds.isEmpty() ? Map.of() : customers.labels(customerIds);
        List<String> skus = cut.items().stream().flatMap(c -> c.order().lines().stream())
                .map(line -> line.sku().code()).distinct().toList();
        Map<String, SkuDesign> designOf = skus.isEmpty() ? Map.of() : designs.ofSkus(skus);
        Map<String, CustomerSku> skuOf = skus.isEmpty() ? Map.of() : customerSkus.findAll(skus);
        Map<UUID, String> codes = new HashMap<>();

        List<Entry> entries = new ArrayList<>();
        for (ScheduledProduction production : open) {
            List<Flag> own = Flag.of(productionFlags.getOrDefault(production.productionOrderId(), List.of()));
            if (!alertsOnly || !own.isEmpty()) {
                CustomerLabel customer = labels.get(production.customerId());
                entries.add(new Entry(production, code(codes, production.receivingWarehouseId()),
                        customer == null ? null : customer.name(), customer == null ? null : customer.code(), own));
            }
        }
        List<ShortBatch> batches = new ArrayList<>();
        for (Counted counted : cut.items()) {
            List<Flag> own = batchFlags.getOrDefault(counted.batch().id(), List.of());
            if (!alertsOnly || !own.isEmpty()) {
                batches.add(counted.toBatch(labels.get(counted.order().customerId()), designOf, skuOf,
                        code(codes, counted.order().shippingWarehouseId()), List.copyOf(own)));
            }
        }
        return new Schedule(entries, batches, truncated);
    }

    /**
     * Flow audit L5: the Production Coordinator's work row "Cần lập đơn sản xuất" - the short batches of the schedule
     * ({@link #schedule}, the same rows and order), counted over at most {@link #MAX_LIMIT} of them.
     *
     * @param total                     the short batches found ({@code truncated}: there were more)
     * @param awaitingShippingWarehouse of them, those whose order has no shipping warehouse yet - not drawn up until
     *                                  the coordinator chooses it (L6)
     * @param onHold                    of them, those with a shipping warehouse whose order is on hold - followed for
     *                                  their delays, but not drawn up until the hold is resolved ({@code PRODUCIBLE});
     *                                  so {@code total - awaitingShippingWarehouse - onHold} is what can be drawn up now
     * @param items                     the first {@code limit} of them
     */
    public record ShortBatchSummary(int total, int awaitingShippingWarehouse, int onHold, boolean truncated,
                                    List<ShortBatch> items) {
    }

    /** {@link ShortBatchSummary}, the first {@code limit} rows (1 to {@link #MAX_LIMIT}). */
    public ShortBatchSummary shortBatchSummary(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and " + MAX_LIMIT);
        }
        Schedule all = schedule(null, null, null, null, false, MAX_LIMIT);
        List<ShortBatch> found = all.shortBatches();
        int waiting = (int) found.stream().filter(batch -> batch.shippingWarehouseId() == null).count();
        int held = (int) found.stream()
                .filter(batch -> batch.shippingWarehouseId() != null && batch.holdReason() != null).count();
        return new ShortBatchSummary(found.size(), waiting, held, all.truncated(),
                List.copyOf(found.subList(0, Math.min(limit, found.size()))));
    }

    /** At most a limit of rows, and whether there were more. */
    private record Cut<T>(List<T> items, boolean truncated) {
    }

    /** A short batch as counted, before the names of what it lists are read for the whole answer at once. */
    private record Counted(FollowedOrder followed, Order order, DeliveryBatch batch,
                           DeliveryBatchRecords.Window window, Map<UUID, ProductionOrderService.LineShortage> lines) {

        int shortCartons() {
            return lines.values().stream().mapToInt(ProductionOrderService.LineShortage::lacking).sum();
        }

        ShortBatch toBatch(CustomerLabel customer, Map<String, SkuDesign> designs, Map<String, CustomerSku> skus,
                           String warehouseCode, List<Flag> alerts) {
            List<ShortLine> shortLines = order.lines().stream()
                    .filter(line -> lines.containsKey(line.id()) && lines.get(line.id()).lacking() > 0)
                    .map(line -> {
                        ProductionOrderService.LineShortage counted = lines.get(line.id());
                        String sku = line.sku().code();
                        SkuDesign design = designs.get(sku);
                        CustomerSku own = skus.get(sku);
                        Integer perCarton = line.unitsPerCarton();
                        return new ShortLine(line.id(), sku, own == null ? null : own.name(),
                                design == null ? null : design.name(), design == null ? null : design.previewUrl(),
                                perCarton, perCarton == null ? 0 : counted.lacking() * perCarton, counted.needed(),
                                counted.held(), counted.arriving(), counted.lacking());
                    }).toList();
            OrderAddressSnapshot address = order.shippingAddress();
            return new ShortBatch(followed.salesOrderId(), followed.orderNumber(), followed.customerId(),
                    customer == null ? null : customer.name(), customer == null ? null : customer.code(),
                    order.contactName(), address == null ? null : address.provinceName(),
                    followed.shippingWarehouseId(), warehouseCode, batch.id(), batch.seq(), window.start(),
                    window.end(), shortCartons(), shortLines, alerts, holdReason());
        }

        /**
         * Live run 03/12, bug 9: the order's hold, when it is on one. Shortages stay followed through a hold (their delay
         * alerts must not vanish), so the batch shows; but no production order is drawn up for it until the hold is
         * resolved, and the coordinator has to see why rather than be refused.
         */
        String holdReason() {
            return order.status() == OrderStatus.ON_HOLD && order.holdReason() != null
                    ? order.holdReason().name() : null;
        }
    }

    /**
     * The short batches of the followed orders of a contract in scope, the order changed last first (a batch has no
     * stamp of its own; SORT-COL-0303), then by number: counted for at most {@code limit} candidate orders and cut at
     * {@code limit} batches.
     */
    private Cut<Counted> shortBatches(UUID warehouseId, LocalDate from, LocalDate to, Collection<UUID> scope,
                                      boolean alertsOnly, int limit) {
        List<String> statuses = DelayAlertService.SHORTAGE_FOLLOWED.stream().map(OrderStatus::name).toList();
        List<FollowedOrder> candidates = query.ordersIn(statuses, warehouseId, scope, from, to, alertsOnly, limit + 1);
        boolean truncated = candidates.size() > limit;
        List<FollowedOrder> asked = candidates.subList(0, Math.min(limit, candidates.size()));
        Map<UUID, ProductionOrderService.Shortage> shortages = productionOrders.shortages(
                asked.stream().map(FollowedOrder::salesOrderId).toList());
        List<Counted> found = new ArrayList<>();
        for (FollowedOrder followed : asked) {
            ProductionOrderService.Shortage shortage = shortages.get(followed.salesOrderId());
            if (shortage == null) {
                continue;
            }
            for (DeliveryBatch batch : shortage.schedule()) {
                Counted counted = new Counted(followed, shortage.order(), batch, shortage.windows().get(batch.id()),
                        shortage.linesByBatch().getOrDefault(batch.id(), Map.of()));
                if (counted.shortCartons() > 0 && within(counted.window().start(), from, to)) {
                    found.add(counted);
                }
            }
        }
        // The order the candidates came in is the order each last changed (SORT-COL-0303); one order's batches by number.
        Map<UUID, Integer> rank = new HashMap<>();
        for (int i = 0; i < asked.size(); i++) {
            rank.put(asked.get(i).salesOrderId(), i);
        }
        found.sort(Comparator.comparingInt((Counted c) -> rank.get(c.followed().salesOrderId()))
                .thenComparingInt(c -> c.batch().seq()));
        if (found.size() > limit) {
            return new Cut<>(List.copyOf(found.subList(0, limit)), true);
        }
        return new Cut<>(found, truncated);
    }

    private static boolean within(LocalDate day, LocalDate from, LocalDate to) {
        if (day == null) {
            return from == null && to == null;
        }
        return (from == null || !day.isBefore(from)) && (to == null || !day.isAfter(to));
    }

    private String code(Map<UUID, String> codes, UUID warehouseId) {
        if (warehouseId == null) {
            return null;
        }
        return codes.computeIfAbsent(warehouseId, id -> warehouses.codeOf(id).orElse(null));
    }
}
