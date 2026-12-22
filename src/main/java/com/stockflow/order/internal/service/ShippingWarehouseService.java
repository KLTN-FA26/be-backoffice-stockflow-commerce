package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.OrderShippingWarehouseChanged;
import com.stockflow.inventory.api.HoldStockCommand;
import com.stockflow.inventory.api.HoldStockResult;
import com.stockflow.inventory.api.HoldView;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.product.api.CustomerSkus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The shipping warehouse of an order of a contract and its stock held there (4B-7; kltn-docs 17 §4.2 steps 2-3, BR-21,
 * BR-22; 20 §5.6, BR-01, BR-17; team plan QD-4).
 *
 * <ul>
 *   <li><b>Options</b> (step 2): for each active warehouse, the whole cartons of each line's SKU available to promise
 *       there, and its capacity board (BE1, 06 §4.6): projected free room, pending, free if all approved, and the volume
 *       of what would have to be produced there - the cartons it lacks times a carton - with a warning when that does
 *       not fit (BR-25; a warning, never a refusal). The order's own production orders are judged out of the board
 *       they are already counted in. Ranked as open question C3 and 17 §4.2 step 2 put it ({@link #RANKING}):
 *       warehouses holding every line in full first, then those with room for the part still to be produced, the
 *       larger projected free room first, then the rest by available cartons.</li>
 *   <li><b>Choose</b>: when the order becomes CONFIRMED the system chooses the warehouse its quote's freight was priced
 *       from (owner decision 2026-12-06, {@link #chooseFirst}); the Production Coordinator (V20270421003000) chooses by
 *       hand when that could not be done - every order drawn from a pricing request, whose quote names no warehouse -
 *       and may change it while nothing ties the order to it. The order then holds there, by SKU, as many whole cartons
 *       of each line as are available - all, or some (k &lt; N) - with no deadline. What is missing is not refused:
 *       it is shown per delivery batch, the earliest batch served first, and topped up when stock arrives. The
 *       warehouse changes only while nothing is held and no production order of the order has been sent
 *       (BR-22); the production orders not yet sent move with it.</li>
 *   <li><b>Top up</b>: when goods are put away, every order waiting for stock at a warehouse - CONFIRMED, or
 *       AWAITING_STOCK once a production order was sent for it (4A-6) - holds what it can, the earliest signed
 *       first.</li>
 *   <li><b>By delivery batch</b> (4B-8, 17 §4.2 step 3, BR-29): an order with a delivery schedule holds batch by batch,
 *       the earliest first - each hold is taken for one batch's cartons of one line and recorded as that batch's
 *       ({@link DeliveryBatchRecords}), so the batch is released with exactly its own holds. Orders keep topping up
 *       after their first release, for the batches still to come.</li>
 *   <li><b>Release</b> needs every carton of the batch released held at the shipping warehouse; an order without a
 *       schedule, every carton of every line.</li>
 *   <li><b>Next batch</b> (4A-6, BR-04): whether the batch the order delivers next - the earliest not released - is
 *       held in full: what decides, with a production order sent for it, that the order waits for stock.</li>
 *   <li><b>Goods that came back</b> (WF-05 fix plan, section 2): the units of a shipment the carrier brought back are
 *       held for their order again the moment they are stock to promise - released from quarantine and put away -
 *       before any other order is served, whether Sales have decided the delivery failure case or not. They are the
 *       customer's own goods: no other order's top-up takes them meanwhile, and a redelivery is released with exactly
 *       the holds taken for its case. A case cancelled frees them with the rest of the order.</li>
 * </ul>
 *
 * <p>Locks: the order row first, then the SKUs' advisory locks (sorted, {@code prepareReservation}), as checkout and
 * release take them. Held quantities are read from inventory under those locks: a line's holds are its reservation ids
 * still HELD.</p>
 */
@Service
@Transactional
public class ShippingWarehouseService {

    private static final Logger log = LoggerFactory.getLogger(ShippingWarehouseService.class);

    /**
     * One warehouse an order may ship from, what of each line it has available to promise now, and its room (BE1; 17
     * §4.2 step 2, BR-25; 06 §4.6). m³ to three decimals; the free columns may be negative.
     *
     * @param unprintableLines     the order's lines it does not print (owner 22/12): one or more and it cannot be chosen
     * @param plateSkus            the order's SKUs whose plates one of its workshops keeps: printing elsewhere moves or
     *                             remakes them
     * @param workshops            its workshops in use, by code: with several, each production order names one
     * @param projectedFreeM3      the warehouse's projected free room, as its capacity board shows it
     * @param pendingM3            its production orders not sent yet
     * @param freeIfAllApprovedM3  projected free - pending
     * @param neededM3             what would have to be produced for the order there: each line's cartons lacking
     *                             times a carton; null when a SKU's carton has no size
     * @param exceedsProjected     {@code neededM3} does not fit the projected free room (the order's own production
     *                             orders left out of it): warn Sales, do not refuse
     * @param exceedsIfAllApproved it does not fit once the other production orders pending for the warehouse are sent
     */
    public record Option(UUID warehouseId, String warehouseCode, String warehouseName, boolean holdsEveryLine,
                         int availableCartons, List<LineAvailability> lines, List<UnprintableLine> unprintableLines,
                         List<String> plateSkus, List<WorkshopRef> workshops, BigDecimal projectedFreeM3,
                         BigDecimal pendingM3, BigDecimal freeIfAllApprovedM3, BigDecimal neededM3,
                         boolean exceedsProjected, boolean exceedsIfAllApproved) {

        /**
         * The option without the board's figures (role screens W-1, QUYET-DINH B3): what a caller who may not read the
         * warehouse capacity board is sent. The warnings stay - they are the one thing Sales need from the board
         * (BR-25) - and the figures are left out of the answer rather than hidden by the screen.
         */
        public Option withoutRoom() {
            return new Option(warehouseId, warehouseCode, warehouseName, holdsEveryLine, availableCartons, lines,
                    unprintableLines, plateSkus, workshops, null, null, null, null, exceedsProjected,
                    exceedsIfAllApproved);
        }

        /** Whether it prints every line of the order, so it may be chosen. */
        @com.fasterxml.jackson.annotation.JsonProperty
        public boolean printsEveryLine() {
            return unprintableLines.isEmpty();
        }
    }

    /** A workshop named. */
    public record WorkshopRef(UUID workshopId, String workshopCode, String workshopName) {
    }

    /**
     * A line no workshop in use of a warehouse prints: its SKU and the method (code) its design was approved for, null
     * for a design approved with none.
     */
    public record UnprintableLine(String sku, String printMethod) {
    }

    /** A line's SKU at one warehouse: its cartons, and how many are available to promise there. */
    public record LineAvailability(UUID lineId, String sku, int cartons, int availableCartons) {
    }

    /**
     * Why an order's shipping warehouse cannot be changed now (role screens W-1, QUYET-DINH B3), so Sales are told before
     * they choose rather than by a refusal. The first that applies, in this order - the order of the refusals of
     * {@link #choose}:
     * <ul>
     *   <li>{@link #ORDER_STATUS}: not an order of a signed contract that is CONFIRMED or AWAITING_STOCK - no warehouse
     *       is chosen at all ({@code ORDER_SHIPPING_WAREHOUSE_NOT_ALLOWED});</li>
     *   <li>{@link #STOCK_HELD}: stock is held for it at the warehouse chosen ({@code ORDER_SHIPPING_WAREHOUSE_LOCKED},
     *       BR-22);</li>
     *   <li>{@link #PRODUCTION_ORDER_SENT}: a production order of it was sent and is still open - it
     *       delivers to the warehouse it names ({@code ORDER_SHIPPING_WAREHOUSE_LOCKED}, 17 §4.2 step 2);</li>
     *   <li>{@link #NONE}: any warehouse may be chosen.</li>
     * </ul>
     * Choosing the warehouse already chosen is never refused, so a lock speaks of changing it only.
     */
    public enum ChangeLock { NONE, ORDER_STATUS, STOCK_HELD, PRODUCTION_ORDER_SENT }

    /**
     * The warehouses an order may ship from, best first, and the one chosen, if any.
     *
     * @param capacityComputed true since BE1: every option carries its warehouse's room (the figures are left out for a
     *                         caller who may not read the capacity board; the warnings never are)
     * @param changeLock       why the warehouse cannot be changed now; {@link ChangeLock#NONE} when it can
     * @param quotedWarehouse  owner decision 2026-12-06: the warehouse the order's quote priced its freight from, which
     *                         the order ships from unless Sales change it - the fee stays priced from it whatever is
     *                         chosen; null for an order no quote became or a quote without one
     */
    public record Options(UUID orderId, UUID chosenWarehouseId, boolean capacityComputed, List<Option> warehouses,
                          ChangeLock changeLock, WarehouseRef quotedWarehouse) {
    }

    /** A warehouse named: its id, code and name. */
    public record WarehouseRef(UUID warehouseId, String warehouseCode, String warehouseName) {

        public static WarehouseRef of(WarehouseDirectory.Warehouse warehouse) {
            return new WarehouseRef(warehouse.id(), warehouse.code(), warehouse.name());
        }
    }

    /** How much of a line is held: in cartons, what it needs, what is held, what is short. */
    public record LineCoverage(UUID lineId, String sku, int cartons, int heldCartons, int shortCartons) {
    }

    /**
     * A delivery batch's lines and their cover, the earliest batch served first (17 §4.2 step 3); its window is the one in
     * force (17 BR-28), not necessarily the contract's.
     */
    public record BatchCoverage(int seq, LocalDate windowStart, LocalDate windowEnd, boolean fullyHeld,
                                List<LineCoverage> lines) {
    }

    /**
     * Where an order's stock stands at its shipping warehouse: per line, and per delivery batch. {@code warehouseName}
     * names {@code warehouseId} next to its code, so the order card can say "Kho Hà Nội" and not only "HAN" without
     * reading the warehouse list; null where {@code warehouseCode} is.
     *
     * @param cancelledProductionOrders the codes of the drafts the choice just made cancelled, for no one workshop of the
     *                                  new warehouse could take them over: the coordinator draws them up again. Empty
     *                                  whenever nothing was chosen
     */
    public record Coverage(UUID orderId, UUID warehouseId, String warehouseCode, String warehouseName,
                           boolean fullyHeld, List<LineCoverage> lines, List<BatchCoverage> batches,
                           List<String> cancelledProductionOrders) {
    }

    /** The workshop a draft goes to with its order's new warehouse, and the plate set of each of its lines there, by line id. */
    private record DraftMove(UUID workshopId, Map<UUID, UUID> plates) {
    }

    /** The delivery batch an order delivers next, and whether every carton of it is held (4A-6). */
    public record NextBatch(UUID batchId, int seq, boolean fullyHeld) {
    }

    /**
     * The order in which the options are suggested, as kltn-docs open question C3 (settled 2026-11-05) and 17 §4.2
     * step 2 give it: first the warehouses that hold every line of the order in whole cartons; then the warehouses with
     * room for the part still to be produced - projected free room at least the volume to be produced there - the larger
     * projected free room first; then the rest, more available cartons first; the warehouse code last, for a stable
     * order.
     *
     * <p>Room is the second key, before how much a warehouse holds, because the documents put it there: what a warehouse
     * lacks is produced and delivered to it, so a warehouse that holds more but cannot take the rest is the worse
     * suggestion. Room only ranks the warehouses that have something to produce: one holding every line needs none.
     * A volume that cannot be worked out (a carton without a size) or a warehouse whose board cannot be read is not
     * "room" - it is unknown, and the warehouse ranks with those without room. The room compared is the projected free
     * room the option shows Sales.</p>
     */
    static final Comparator<Option> RANKING = Comparator.comparing(Option::printsEveryLine)
            .thenComparing(Option::holdsEveryLine).reversed()
            .thenComparing(Comparator.comparing(ShippingWarehouseService::hasRoomForWhatIsProduced).reversed())
            .thenComparing(o -> hasRoomForWhatIsProduced(o) ? o.projectedFreeM3() : null,
                    Comparator.nullsLast(Comparator.<BigDecimal>reverseOrder()))
            .thenComparing(Comparator.comparingInt(Option::availableCartons).reversed())
            .thenComparing(Option::warehouseCode);

    /** C3: a warehouse that must produce part of the order and has the projected free room for it. */
    private static boolean hasRoomForWhatIsProduced(Option option) {
        return !option.holdsEveryLine() && option.neededM3() != null && option.projectedFreeM3() != null
                && !option.exceedsProjected();
    }

    private final OrderRepository orders;
    private final InventoryService inventory;
    private final WarehouseDirectory warehouses;
    private final SalesContractRepository contracts;
    private final Clock clock;
    private final TransactionTemplate eachOrder;
    private final com.stockflow.order.internal.domain.ProductionOrderRepository productionOrders;
    private final DeliveryBatchRecords batchRecords;
    private final com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures;
    private final WarehouseCapacityService capacity;
    private final ApplicationEventPublisher events;
    private final com.stockflow.inventory.api.CartonReturns cartonReturns;
    private final WarehousePrintCapability printCapability;
    private final CustomerSkus customerSkus;
    private final PlateSetService plateSets;
    private final WorkshopRepository workshops;

    @SuppressWarnings("java:S107") // one collaborator per fact the choice weighs
    ShippingWarehouseService(OrderRepository orders, InventoryService inventory, WarehouseDirectory warehouses,
                             SalesContractRepository contracts, Clock clock, PlatformTransactionManager transactions,
                             com.stockflow.order.internal.domain.ProductionOrderRepository productionOrders,
                             DeliveryBatchRecords batchRecords,
                             com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures,
                             WarehouseCapacityService capacity, ApplicationEventPublisher events,
                             com.stockflow.inventory.api.CartonReturns cartonReturns,
                             WarehousePrintCapability printCapability, CustomerSkus customerSkus,
                             PlateSetService plateSets, WorkshopRepository workshops) {
        this.workshops = workshops;
        this.printCapability = printCapability;
        this.customerSkus = customerSkus;
        this.plateSets = plateSets;
        this.cartonReturns = cartonReturns;
        this.events = events;
        this.capacity = capacity;
        this.deliveryFailures = deliveryFailures;
        this.batchRecords = batchRecords;
        this.productionOrders = productionOrders;
        this.orders = orders;
        this.inventory = inventory;
        this.warehouses = warehouses;
        this.contracts = contracts;
        this.clock = clock;
        this.eachOrder = new TransactionTemplate(transactions);
        this.eachOrder.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * The warehouses the order may ship from (17 §4.2 step 2), in the order C3 and 17 §4.2 step 2 suggest them
     * ({@link #RANKING}).
     *
     * <p>A line is offered the cartons of its own count each warehouse can still promise
     * ({@code cartonsToPromiseByWarehouse}), the figure the hold is taken against (ADR-0011): free cartons of another
     * count never serve it, and their units divided by the line's count would show a warehouse as covering a line it
     * cannot hold.</p>
     *
     * @throws BusinessException {@code NOT_FOUND}; {@code ORDER_SHIPPING_WAREHOUSE_NOT_ALLOWED} for an order not of a
     *         contract
     */
    @Transactional(readOnly = true)
    public Options options(UUID orderId) {
        Order order = read(orderId);
        requireContract(order);
        // What the order holds already is available to it at its shipping warehouse, though no longer to others.
        Map<UUID, Integer> own = heldUnitsByLine(order);
        List<Demand> demand = cartonLines(order).stream().map(line -> new Demand(line.id(), line.sku(), line.cartons(),
                line.unitsPerCarton(), own.getOrDefault(line.id(), 0) / line.unitsPerCarton())).toList();
        List<com.stockflow.order.internal.domain.ProductionOrder> production = productionOrders.ofSalesOrder(orderId);
        List<Option> options = rank(demand, order.shippingWarehouseId(), production);
        boolean holdsStock = own.values().stream().anyMatch(units -> units > 0);
        return new Options(orderId, order.shippingWarehouseId(), true, options,
                changeLock(order, holdsStock, production), null);
    }

    /**
     * A line to place at a warehouse: cartons of one count of a SKU, and how many of them it holds already at the
     * warehouse chosen ({@code ownCartons}; 0 for lines no order holds anything for yet, such as a quote's).
     *
     * @param lineId the order line or quote line; null for a line of a draft not saved yet
     */
    public record Demand(UUID lineId, Sku sku, int cartons, int unitsPerCarton, int ownCartons) {
        public Demand {
            java.util.Objects.requireNonNull(sku, "sku");
            if (unitsPerCarton < 1) {
                throw new IllegalArgumentException("A carton holds at least one piece, not " + unitsPerCarton);
            }
        }
    }

    /**
     * Each active warehouse's option for {@code lines}, ranked ({@link #RANKING}).
     *
     * <p>A line is offered the cartons of its own count each warehouse can still promise
     * ({@code cartonsToPromiseByWarehouse}), the figure the hold is taken against (ADR-0011), plus at the warehouse
     * already chosen the cartons it holds there ({@link Demand#ownCartons}). What the lacking cartons need is judged
     * against each board without {@code production} - the order's own production orders, which the board counts
     * already.</p>
     *
     * @param chosenWarehouseId the warehouse chosen, whose option counts the lines' own cartons; null for none
     */
    private List<Option> rank(List<Demand> lines, UUID chosenWarehouseId,
                              List<com.stockflow.order.internal.domain.ProductionOrder> production) {
        // Cartons to promise by (SKU, count), then by warehouse: two lines of one SKU in one count ask once.
        Map<String, Map<String, Integer>> atp = new HashMap<>();
        for (Demand line : lines) {
            atp.computeIfAbsent(atpKey(line), key -> inventory.cartonsToPromiseByWarehouse(line.sku(),
                    line.unitsPerCarton()));
        }
        List<WarehouseDirectory.Warehouse> active = warehouses.active();
        // BE1: each warehouse's board, and the order's own production orders, which the board counts already.
        Map<UUID, WarehouseCapacityService.Computed> boards = capacity.boardsOf(active.stream()
                .map(WarehouseDirectory.Warehouse::id).toList());
        Set<String> skus = new java.util.HashSet<>();
        lines.forEach(line -> skus.add(line.sku().code()));
        production.forEach(p -> p.lines().forEach(line -> skus.add(line.sku())));
        Map<String, BigDecimal> cartonVolumes = capacity.cartonVolumes(skus);
        List<String> codes = skus.stream().sorted().toList();
        Map<UUID, List<WarehousePrintCapability.Unprintable>> unprintable = printCapability.unprintable(
                active.stream().map(WarehouseDirectory.Warehouse::id).toList(), printed(codes));
        Map<String, Set<UUID>> plateHolders = plateSets.holdersOf(codes);
        Map<UUID, List<Workshop>> workshopsOf = workshops.activeOf(active.stream()
                .map(WarehouseDirectory.Warehouse::id).toList());
        List<Option> options = new ArrayList<>();
        for (WarehouseDirectory.Warehouse warehouse : active) {
            boolean chosen = warehouse.id().equals(chosenWarehouseId);
            List<LineAvailability> availability = lines.stream().map(line -> new LineAvailability(line.lineId(),
                    line.sku().code(), line.cartons(), atp.get(atpKey(line)).getOrDefault(warehouse.code(), 0)
                    + (chosen ? line.ownCartons() : 0)))
                    .toList();
            boolean every = availability.stream().allMatch(a -> a.availableCartons() >= a.cartons());
            int cartons = availability.stream().mapToInt(a -> Math.min(a.availableCartons(), a.cartons())).sum();
            options.add(option(warehouse, every, cartons, availability, unprintable.get(warehouse.id()).stream()
                            .map(u -> new UnprintableLine(u.sku(), u.methodCode())).toList(),
                    codes.stream().filter(sku -> plateHolders.getOrDefault(sku, Set.of()).contains(warehouse.id()))
                            .toList(), workshopsOf.get(warehouse.id()).stream()
                            .map(w -> new WorkshopRef(w.id(), w.code(), w.name())).toList(),
                    boards.get(warehouse.id()), production, cartonVolumes));
        }
        options.sort(RANKING);
        return options;
    }

    /**
     * {@link ChangeLock} of an order: the conditions {@link #choose} and {@code Order.chooseShippingWarehouse} refuse a
     * change of warehouse on, read the same way and in the same order, so the chooser says beforehand what the change
     * would answer.
     *
     * @param holdsStock whether any of its lines holds units (HELD), as {@link #choose} reads it
     */
    static ChangeLock changeLock(Order order, boolean holdsStock,
                                 List<com.stockflow.order.internal.domain.ProductionOrder> production) {
        if (!order.paidByContract()
                || order.status() != OrderStatus.CONFIRMED && order.status() != OrderStatus.AWAITING_STOCK) {
            return ChangeLock.ORDER_STATUS;
        }
        if (order.shippingWarehouseId() == null) {
            return ChangeLock.NONE;
        }
        if (holdsStock) {
            return ChangeLock.STOCK_HELD;
        }
        return production.stream().anyMatch(com.stockflow.order.internal.domain.ProductionOrder::sentAndOpen)
                ? ChangeLock.PRODUCTION_ORDER_SENT : ChangeLock.NONE;
    }

    private static String atpKey(Demand line) {
        return line.sku().code() + "/" + line.unitsPerCarton();
    }

    /**
     * An option with its warehouse's room (BE1; 17 §4.2 step 2, BR-25): what the order lacks there is to be produced
     * there, and it is judged against the board without the order's own production orders - the ones sent are
     * incoming, the drafts pending, both already on the board. A warehouse the board cannot read (gone meanwhile) shows
     * no room and no warning.
     */
    private static Option option(WarehouseDirectory.Warehouse warehouse, boolean every, int cartons,
                                 List<LineAvailability> availability, List<UnprintableLine> unprintable,
                                 List<String> plateSkus, List<WorkshopRef> workshops,
                                 WarehouseCapacityService.Computed board,
                                 List<com.stockflow.order.internal.domain.ProductionOrder> production,
                                 Map<String, BigDecimal> cartonVolumes) {
        if (board == null) {
            return new Option(warehouse.id(), warehouse.code(), warehouse.name(), every, cartons, availability,
                    unprintable, plateSkus, workshops, null, null, null, null, false, false);
        }
        BigDecimal needed = BigDecimal.ZERO;
        for (LineAvailability line : availability) {
            int lacking = Math.max(0, line.cartons() - line.availableCartons());
            if (lacking == 0) {
                continue;
            }
            BigDecimal carton = cartonVolumes.get(line.sku());
            if (carton == null) {
                needed = null;
                break;
            }
            needed = needed.add(carton.multiply(BigDecimal.valueOf(lacking)));
        }
        BigDecimal ownIncoming = BigDecimal.ZERO;
        BigDecimal ownPending = BigDecimal.ZERO;
        for (com.stockflow.order.internal.domain.ProductionOrder p : production) {
            if (!warehouse.id().equals(p.receivingWarehouseId())) {
                continue;
            }
            BigDecimal volume = WarehouseCapacityService.outstandingVolume(p, cartonVolumes);
            if (volume == null) {
                continue;
            }
            if (p.sentAndOpen()) {
                ownIncoming = ownIncoming.add(volume);
            } else if (p.status().open()) {
                ownPending = ownPending.add(volume);
            }
        }
        var check = board.board().check(needed, ownIncoming, ownPending);
        return new Option(warehouse.id(), warehouse.code(), warehouse.name(), every, cartons, availability,
                unprintable, plateSkus, workshops, board.view().projectedFreeM3(), board.view().pendingM3(),
                board.view().freeIfAllApprovedM3(), check.neededM3(), check.exceedsProjected(), check.exceedsIfAllApproved());
    }

    /**
     * The Production Coordinator chooses the warehouse the order ships from (17 §4.2 steps 2-3): the order holds there as many whole
     * cartons of each line as are available, now. Another warehouse is refused while stock is held, or once a
     * production order of the order was sent (it delivers to the warehouse it names); production orders not yet sent are
     * received at the new one.
     *
     * <p>A change from one warehouse to another publishes {@link OrderShippingWarehouseChanged} in this transaction, so
     * the event registry delivers it after the order's commit and never for a change rolled back (role screens W-2):
     * fulfillment supersedes the load estimate made for the trucks of the warehouse left. The first choice and
     * choosing the warehouse already chosen publish nothing - no estimate is made before a warehouse is chosen, and
     * nothing changed.</p>
     *
     * @throws BusinessException {@code NOT_FOUND}; {@code WAREHOUSE_NOT_FOUND} for no active warehouse of that id;
     *         {@code WAREHOUSE_CANNOT_PRINT} for another warehouse that does not print every line of the order;
     *         {@code ORDER_SHIPPING_WAREHOUSE_NOT_ALLOWED}; {@code ORDER_SHIPPING_WAREHOUSE_LOCKED} (BR-22)
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "order-shipping-warehouse", resourceId = "#orderId")
    public Coverage choose(UUID orderId, UUID warehouseId, UUID by) {
        Map<UUID, DraftMove> drafts = new HashMap<>();
        Order order = lockServingReturnedGoodsFirst(orderId, locked -> drafts.putAll(
                draftsAt(locked, activeWarehouse(warehouseId))));
        return choose(order, activeWarehouse(warehouseId), drafts, by);
    }

    /**
     * Owner decision 2026-12-06: the order just CONFIRMED ships from the warehouse its quote's freight was priced from,
     * chosen by the system in Sales' name ({@code by}, the quote's salesperson) - exactly as {@link #choose} would, the
     * stock held there per delivery batch and the shortages announced ({@link OrderStockHeld}), even where another
     * warehouse has more: the fee was priced on that route. Only a first choice: an order that has a warehouse already
     * (Sales chose meanwhile, or a redelivered event) or is no longer CONFIRMED is left as it is. Sales may still change
     * it afterwards with {@link #choose} while {@link ChangeLock} allows.
     *
     * <p>Under the order's lock, taken as {@link #choose} takes it, so the check of "no warehouse yet" and the choice
     * are one step: a choice Sales made by hand in between is never overwritten.</p>
     *
     * @return the coverage after the choice; empty when nothing was chosen
     * @throws BusinessException as {@link #choose} - {@code WAREHOUSE_NOT_FOUND} for a warehouse no longer active
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "order-shipping-warehouse", resourceId = "#orderId")
    public java.util.Optional<Coverage> chooseFirst(UUID orderId, UUID warehouseId, UUID by) {
        Map<UUID, DraftMove> drafts = new HashMap<>();
        Order order = lockServingReturnedGoodsFirst(orderId, locked -> {
            if (locked.shippingWarehouseId() == null && locked.status() == OrderStatus.CONFIRMED) {
                drafts.putAll(draftsAt(locked, activeWarehouse(warehouseId)));
            }
        });
        if (order.shippingWarehouseId() != null || order.status() != OrderStatus.CONFIRMED) {
            log.info("Order {} is {}{}: its quote's warehouse is not chosen for it", order.orderNumber(),
                    order.status(), order.shippingWarehouseId() == null ? "" : " with a shipping warehouse");
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(choose(order, activeWarehouse(warehouseId), drafts, by));
    }

    /**
     * What another warehouse than the order's means for printing it (owner 22/12), settled under the order's lock and
     * before any stock is held: it must print every line of the order - one in stock today too, which may be printed
     * again there later. The production orders not yet sent go to its workshop, their plates chosen again for it, when it
     * has one in use and that one prints all of theirs; which of several would print them is the coordinator's to say, so
     * any other draft is cancelled ({@link #choose}) - a draft is a calculation, drawn up again at no loss.
     * The plate locks taken here come after the order and before the SKU locks, as everywhere. A SKU with no live set
     * keeps the one its line names: making it again is settled before the order is sent, not here.
     *
     * @return per draft that goes with it, its workshop and plates; a draft it does not name is cancelled
     * @throws BusinessException {@code WAREHOUSE_CANNOT_PRINT}
     */
    private Map<UUID, DraftMove> draftsAt(Order order, WarehouseDirectory.Warehouse warehouse) {
        Map<UUID, DraftMove> moves = new HashMap<>();
        if (warehouse.id().equals(order.shippingWarehouseId())) {
            return moves;
        }
        printCapability.requirePrints(warehouse.id(), printed(order.lines().stream().map(line -> line.sku().code())
                .distinct().toList()));
        List<com.stockflow.order.internal.domain.ProductionOrder> drafts = productionOrders
                .ofSalesOrder(order.id().value()).stream()
                .filter(p -> p.status() == com.stockflow.order.internal.domain.ProductionOrderStatus.DRAFT).toList();
        List<Workshop> active = workshops.activeOf(warehouse.id());
        if (drafts.isEmpty() || active.size() != 1) {
            return moves;
        }
        UUID workshop = active.getFirst().id();
        Set<String> notPrinted = printCapability.unprintableBy(active, printed(skusOf(drafts))).get(workshop).stream()
                .map(WarehousePrintCapability.Unprintable::sku).collect(Collectors.toSet());
        List<com.stockflow.order.internal.domain.ProductionOrder> moving = drafts.stream()
                .filter(p -> p.lines().stream().noneMatch(line -> notPrinted.contains(line.sku()))).toList();
        Map<String, UUID> chosen = plateSets.chooseLive(workshop, skusOf(moving));
        for (com.stockflow.order.internal.domain.ProductionOrder draft : moving) {
            Map<UUID, UUID> ofLines = new HashMap<>();
            draft.lines().stream().filter(line -> chosen.containsKey(line.sku()))
                    .forEach(line -> ofLines.put(line.id(), chosen.get(line.sku())));
            moves.put(draft.id(), new DraftMove(workshop, ofLines));
        }
        return moves;
    }

    private static Set<String> skusOf(List<com.stockflow.order.internal.domain.ProductionOrder> production) {
        return production.stream().flatMap(p -> p.lines().stream())
                .map(com.stockflow.order.internal.domain.ProductionOrder.Line::sku).collect(Collectors.toSet());
    }

    /** The customers' own SKUs among {@code skus}, each with the design it is printed to; another SKU is not printed. */
    private List<WarehousePrintCapability.PrintedLine> printed(java.util.Collection<String> skus) {
        return customerSkus.findAll(skus).values().stream()
                .map(own -> new WarehousePrintCapability.PrintedLine(own.sku(), own.designSnapshotId())).toList();
    }

    private WarehouseDirectory.Warehouse activeWarehouse(UUID warehouseId) {
        return warehouses.active().stream()
                .filter(w -> w.id().equals(warehouseId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND,
                        "No active warehouse " + warehouseId));
    }

    /** {@link #choose} on the order its caller locked, serving returned goods first. */
    private Coverage choose(Order order, WarehouseDirectory.Warehouse warehouse, Map<UUID, DraftMove> drafts,
                            UUID by) {
        UUID orderId = order.id().value();
        boolean holdsStock = heldUnitsByLine(order).values().stream().anyMatch(units -> units > 0);
        List<com.stockflow.order.internal.domain.ProductionOrder> production = productionOrders.ofSalesOrder(orderId);
        if (order.shippingWarehouseId() != null && !warehouse.id().equals(order.shippingWarehouseId())
                && production.stream().anyMatch(com.stockflow.order.internal.domain.ProductionOrder::sentAndOpen)) {
            // 17 §4.2 step 2, BR-22: a production order sent delivers to the warehouse it names.
            throw new BusinessException(ErrorCode.ORDER_SHIPPING_WAREHOUSE_LOCKED, ("Order %s has a production order "
                    + "sent to be delivered to its shipping warehouse").formatted(order.orderNumber()));
        }
        UUID previous = order.shippingWarehouseId();
        java.time.Instant at = clock.instant();
        boolean changed = order.chooseShippingWarehouse(warehouse.id(), holdsStock, by, at);
        if (changed) {
            log.info("Order {} ships from {}", order.orderNumber(), warehouse.code());
        }
        holdWhatIsAvailable(order, warehouse.code());
        orders.save(order);
        // Flow audit L5 / L7: after the commit, a batch still short goes to the Production Coordinators and one held in
        // full to the warehouse managers (BatchStockNotices) - every choice, since what the batches lack is known now.
        events.publishEvent(new OrderStockHeld(orderId));
        if (changed && previous != null && !previous.equals(warehouse.id())) {
            events.publishEvent(new OrderShippingWarehouseChanged(orderId, order.orderNumber().value(), previous,
                    warehouse.id(), by, at));
        }
        List<String> cancelled = new ArrayList<>();
        if (changed) {
            // Those not sent yet are printed at and received into the new warehouse (17 §4.2 step 2) - after the order's row says it,
            // which the production order's own check reads (check_production_order).
            for (com.stockflow.order.internal.domain.ProductionOrder draft : production) {
                if (draft.status() != com.stockflow.order.internal.domain.ProductionOrderStatus.DRAFT) {
                    continue;
                }
                DraftMove move = drafts.get(draft.id());
                if (move == null) {
                    draft.cancel("The order is printed at warehouse %s now, where no one workshop takes this draft over: "
                            .formatted(warehouse.code()) + "draw it up again for a workshop there", by, at);
                    cancelled.add(draft.code());
                    log.info("Production order {} cancelled: its order moved to {}", draft.code(), warehouse.code());
                } else {
                    draft.moveTo(warehouse.id(), move.workshopId());
                    draft.assignPlates(move.plates());
                }
                productionOrders.save(draft);
            }
        }
        Coverage coverage = coverageOf(order, warehouse);
        return cancelled.isEmpty() ? coverage : new Coverage(coverage.orderId(), coverage.warehouseId(),
                coverage.warehouseCode(), coverage.warehouseName(), coverage.fullyHeld(), coverage.lines(),
                coverage.batches(), List.copyOf(cancelled));
    }

    /**
     * Locks the order to hold stock for, after the goods that came back from a failed delivery of the same SKUs are held
     * for their own cases (WF-05 review F4): those cases are served before any other hold of the SKU, here as in
     * {@link #topUpWaiting(String)}. Without it, Sales choosing a warehouse for another order of the same customer, in
     * the window between the cartons leaving quarantine and the arrival listener running, would hold them for that
     * order, and the case could never be released.
     *
     * <p>Every order involved is locked in id order, then every SKU any of them holds is locked at once, sorted - the
     * order rows before the SKU locks, as everywhere, and no SKU lock taken after a later one. The order's own cases
     * are served too, when it has any. {@code beforeSkuLocks} is given the order once its row is locked, for what takes
     * locks that come before the SKUs'.</p>
     *
     * <p>Known limit: the holds are by SKU at the warehouse, not by LPN. Goods of the SKU put away while a case waits
     * for its cartons in quarantine are held for that case, and the cartons themselves stay stock to promise until a
     * hold takes them; pinning the case to its own cartons is an open question (WF05-dfail report).</p>
     */
    private Order lockServingReturnedGoodsFirst(UUID orderId, java.util.function.Consumer<Order> beforeSkuLocks) {
        Order unlocked = orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        Set<String> codes = new java.util.TreeSet<>();
        unlocked.lines().forEach(line -> codes.add(line.sku().code()));
        Set<UUID> involved = new java.util.TreeSet<>(deliveryFailures.ordersWantingGoodsHeld(codes));
        involved.add(orderId);
        Map<UUID, Order> locked = new java.util.LinkedHashMap<>();
        for (UUID id : involved) {
            orders.findByIdForUpdate(new OrderId(id)).ifPresent(each -> locked.put(id, each));
        }
        Order order = locked.get(orderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId);
        }
        beforeSkuLocks.accept(order);
        Set<Sku> skus = new java.util.TreeSet<>(Comparator.comparing(Sku::code));
        order.lines().forEach(line -> skus.add(line.sku()));
        locked.values().forEach(each -> skus.addAll(returnedSkus(each, wantingGoodsHeld(each))));
        inventory.prepareReservation(skus);
        boolean ownSaved = false;
        for (Order each : locked.values()) {
            if (holdReturnedGoods(each)) {
                orders.save(each);
                ownSaved |= each == order;
            }
        }
        // Saved once already: the order goes on from the row as written, read again under the lock it holds.
        return ownSaved ? orders.findByIdForUpdate(new OrderId(orderId)).orElseThrow() : order;
    }

    /**
     * Stock arrived (goods put away): every order of a contract waiting at a warehouse - CONFIRMED or AWAITING_STOCK -
     * holds what it can now, the earliest signed first (17 §4.2 step 3: "hàng nhập về sau bù đợt sớm nhất còn thiếu";
     * §4.3 step 11). One transaction per order, so one order's failure does not hold back the others. Holding more
     * changes no status: an order waiting for stock is released once every carton is held, as a confirmed one is
     * ({@code OrderStatus} javadoc).
     *
     * @return how many orders held more
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public int topUpWaiting() {
        return topUpWaiting(null);
    }

    /**
     * The same for one SKU: stock of it came free (a hold released, a cancellation). Only orders short of it, and only
     * orders whose returned goods are of it, are locked; {@code sku} null: any SKU (goods put away - the event does not
     * say which).
     *
     * <p>The goods that came back from a failed delivery are held for their cases first, every case tried. If holding
     * any case's goods failed, the call stops there and fails (WF-05 review F4, N2): no ordinary order is topped up in
     * this run, since each top-up commits on its own and would take the free cartons the case is waiting for. A failed
     * top-up of an ordinary order is only logged: the next arrival serves it, and nothing else can take its place.</p>
     *
     * <p>What happens to the event then. The listener's publication stays incomplete in {@code event_publication}. It
     * is <em>not</em> retried while the application runs: nothing resubmits this listener's publications, and it is replayed at the next start when {@code republish-outstanding-events-on-restart} is on (it is in
     * {@code application.yml}, not in tests). The replay is safe - each hold has its request id. Meanwhile every later arrival tries the case again first; while
     * it keeps failing, each of those events stays incomplete too and the ordinary orders short of stock wait. That is
     * the price of never giving a case's goods to another order: a case that fails for good is a defect to fix, seen
     * in the log and in the registry.</p>
     *
     * @throws RuntimeException the first failure to hold a case's goods, after every case was tried and before any
     *         ordinary order was topped up
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public int topUpWaiting(String sku) {
        int toppedUp = 0;
        RuntimeException caseFailed = null;
        // First the goods that came back from a failed delivery: they are held for their own order again before any
        // other order of that SKU is served (WF-05 fix plan, section 2) - the oldest case first.
        for (UUID orderId : deliveryFailures.ordersWantingGoodsHeld(sku == null ? null : List.of(sku))) {
            try {
                Boolean more = eachOrder.execute(status -> holdReturnedGoods(orderId));
                if (Boolean.TRUE.equals(more)) {
                    toppedUp++;
                }
            } catch (RuntimeException e) {
                log.warn("Order {}: holding the goods that came back failed; no other order is topped up in this run, "
                        + "and the event stays incomplete in the publication registry", orderId, e);
                if (caseFailed == null) {
                    caseFailed = e;
                }
            }
        }
        if (caseFailed != null) {
            // WF-05 review N2: topping up ordinary orders now would hand them the cartons the case is waiting for.
            throw caseFailed;
        }
        // P7c (17 §4.13 step 54a, §4.16 step 74): a make-up delivery short of stock is the seller's debt to a customer
        // already served - it is topped up as soon as goods arrive, before the orders still to be delivered, the oldest
        // carried out first. A failure is logged: the next arrival tries again.
        for (UUID orderId : shortfallCards == null ? List.<UUID>of()
                : shortfallCards.ordersWantingMakeUpHeld(sku == null ? null : List.of(sku))) {
            try {
                Boolean more = eachOrder.execute(status -> holdMakeUps(orderId));
                if (Boolean.TRUE.equals(more)) {
                    toppedUp++;
                }
            } catch (RuntimeException e) {
                log.warn("Order {}: holding the stock of its make-up delivery failed; the next arrival tries again",
                        orderId, e);
            }
        }
        for (UUID orderId : orders.waitingForStockAtShippingWarehouse()) {
            if (!shortOf(orderId, sku)) {
                continue;
            }
            try {
                Boolean more = eachOrder.execute(status -> topUp(orderId));
                if (Boolean.TRUE.equals(more)) {
                    toppedUp++;
                }
            } catch (RuntimeException e) {
                log.warn("Order {}: topping up its held stock failed; the next arrival tries again", orderId, e);
            }
        }
        return toppedUp;
    }

    /**
     * WF-05 fix plan, section 2: the order's delivery failure cases that still want their goods held - not decided yet,
     * or to be delivered again and not released - hold, at the warehouse the goods came back to, as many whole cartons
     * of each line of the returned shipment as are available and not held for the case already. Under the order's row
     * lock, taken here; the SKUs' advisory locks next, sorted, as every hold takes them. Whatever the order's status:
     * it is ON_HOLD until Sales decide, and the goods wait for it all the same.
     *
     * <p>A redelivery is exactly what came back, never more (WF-05 review F14), and that is whole cartons of each line
     * (review N3): a shipment leaves and comes back as whole cartons, and the release allocates whole cartons only.
     * While a case is OPEN it wants only what came back into stock ({@code DeliveryFailureCase.unitsWanted}, redelivery
     * review stock M2); a case whose units are not whole cartons - a defect upstream, logged - is held whole cartons only
     * and never throws (stock M3): one bad case must not stop every top-up.</p>
     *
     * @return whether anything more was held
     */
    @Transactional
    public boolean holdReturnedGoods(UUID orderId) {
        Order order = orders.findByIdForUpdate(new OrderId(orderId)).orElse(null);
        if (order == null) {
            return false;
        }
        boolean more = holdReturnedGoods(order);
        if (more) {
            orders.save(order);
        }
        return more;
    }

    /** The same on an order the caller locked and will save. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean holdReturnedGoods(Order order) {
        List<com.stockflow.order.internal.domain.DeliveryFailureCase> wanting = wantingGoodsHeld(order);
        if (wanting.isEmpty()) {
            return false;
        }
        Map<UUID, OrderLine> lines = linesById(order);
        Set<Sku> skus = returnedSkus(order, wanting);
        if (skus.isEmpty()) {
            return false;
        }
        inventory.prepareReservation(skus);
        // Review stock S3 (17 §4.15 step 63): an undecided case is held only its own cartons out of quarantine and put
        // away - one read for every OPEN case of the order.
        Set<String> putAway = putAwayCartons(wanting);
        // WF-05 redelivery (2026-12-02): a case decided to be delivered again takes its own cartons still waiting in
        // the dispatch area at its release (holdOwnReturnsForRelease) - no other stock is held in their place.
        Set<String> atDispatch = atDispatchCartons(order, wanting);
        boolean more = false;
        for (com.stockflow.order.internal.domain.DeliveryFailureCase failure : wanting) {
            String warehouseCode = warehouses.codeOf(failure.warehouseId()).orElse(null);
            if (warehouseCode == null) {
                continue;
            }
            List<com.stockflow.order.internal.domain.DeliveryFailureCases.Hold> taken =
                    deliveryFailures.holdsOf(failure.id());
            Map<UUID, Integer> held = heldUnits(taken);
            for (Map.Entry<UUID, Integer> ofLine : failure.units().entrySet()) {
                OrderLine line = lines.get(ofLine.getKey());
                if (line == null) {
                    continue;
                }
                int perCarton = unitsPerCarton(line);
                // Review stock M2 / M3: an OPEN case wants only its goods that came back into stock, and a case whose
                // units are not whole cartons is held what whole cartons it can be - never an exception, which would
                // stop every other order's top-up and the choice of a shipping warehouse.
                int wanted = failure.unitsWanted(line.id(), line.sku().code(), putAway);
                if (failure.status() != com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN) {
                    wanted = Math.max(0, wanted - unitsAt(failure, line.sku().code(), atDispatch));
                }
                int already = held.getOrDefault(line.id(), 0);
                if (wanted > already && (wanted - already) % perCarton != 0) {
                    log.warn("Order {}: delivery failure case {} wants {} unit(s) of {}, not whole cartons of {}; "
                            + "only whole cartons are held for it", order.orderNumber(), failure.id(), wanted,
                            line.sku(), perCarton);
                }
                int cartons = com.stockflow.order.internal.domain.DeliveryFailureCase.wholeCartonsToHold(wanted,
                        perCarton, already);
                if (cartons == 0) {
                    continue;
                }
                // One request per attempt: the case, the line, how many holds the case had for it (released ones stay
                // on record) and the warehouse - a retried attempt holds once, a later arrival holds again.
                long attempts = taken.stream().filter(hold -> hold.orderLineId().equals(line.id())).count();
                String attempt = "redelivery:%s:%s:%d:%s".formatted(failure.id(), line.id(), attempts, warehouseCode);
                HoldStockCommand command = new HoldStockCommand(UUID.nameUUIDFromBytes(
                        attempt.getBytes(StandardCharsets.UTF_8)), order.id().value(), line.sku(), warehouseCode,
                        cartons, perCarton);
                HoldStockResult result = inventory.holdAtWarehouse(command);
                if (!result.reservationIds().isEmpty()) {
                    order.holdMore(line.id(), result.reservationIds());
                    deliveryFailures.recordHolds(failure.id(), line.id(), result.reservationIds());
                    more = true;
                    log.info("Order {}: {} of {} carton(s) of {} that came back held again at {}", order.orderNumber(),
                            result.cartonsHeld(), command.cartons(), line.sku(), warehouseCode);
                }
            }
        }
        return more;
    }

    /**
     * P7c (17 §4.16 step 74, §4.13 step 54a): every make-up delivery of the order carried out and not handed over holds,
     * at the warehouse it ships from, the whole cartons of each missing line it does not hold yet - from the SKU's
     * stock there, as any hold; what is not there is held when goods arrive ({@link #topUpWaiting}). The holds are the
     * order line's (as a batch's or a failure case's) and recorded for the card, so the release allocates exactly them.
     * After its release that is a carton to replace one found damaged or missing since: it waits here, kept from other
     * orders, until the warehouse manager reallocates the pick line ({@code OrderReservations.giveBackReserve}).
     * Under the order's row lock, taken here.
     *
     * @return whether anything more was held
     */
    @Transactional
    public boolean holdMakeUps(UUID orderId) {
        Order order = orders.findByIdForUpdate(new OrderId(orderId)).orElse(null);
        if (order == null) {
            return false;
        }
        boolean more = holdMakeUps(order);
        if (more) {
            orders.save(order);
        }
        return more;
    }

    /** The same on an order the caller locked and will save. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean holdMakeUps(Order order) {
        if (shortfallCards == null) {
            return false;
        }
        List<com.stockflow.order.internal.domain.ShortfallCard> wanting = shortfallCards.makeUpsOf(order.id().value())
                .stream().filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpToCome).toList();
        if (wanting.isEmpty()) {
            return false;
        }
        Map<UUID, OrderLine> lines = linesById(order);
        Set<Sku> skus = new java.util.TreeSet<>(java.util.Comparator.comparing(Sku::code));
        wanting.forEach(card -> card.lines().forEach(l -> {
            OrderLine line = lines.get(l.orderLineId());
            if (line != null) {
                skus.add(line.sku());
            }
        }));
        if (skus.isEmpty()) {
            return false;
        }
        inventory.prepareReservation(skus);
        boolean more = false;
        for (com.stockflow.order.internal.domain.ShortfallCard card : wanting) {
            String warehouseCode = warehouses.codeOf(card.makeUpWarehouseId()).orElse(null);
            if (warehouseCode == null) {
                continue;
            }
            List<com.stockflow.order.internal.domain.ShortfallCards.Hold> taken = shortfallCards.holdsOf(card.id());
            Map<UUID, Integer> held = heldMakeUpUnits(taken);
            for (com.stockflow.order.internal.domain.ShortfallCard.Line missing : card.lines()) {
                OrderLine line = lines.get(missing.orderLineId());
                if (line == null) {
                    continue;
                }
                int perCarton = unitsPerCarton(line);
                int cartons = missing.missingCartons() - held.getOrDefault(line.id(), 0) / perCarton;
                if (cartons <= 0) {
                    continue;
                }
                // One request per attempt: the card, the line, how many holds it took for it, the warehouse - a retry
                // holds once, a later arrival holds again.
                long attempts = taken.stream().filter(hold -> hold.orderLineId().equals(line.id())).count();
                String attempt = "make-up:%s:%s:%d:%s".formatted(card.id(), line.id(), attempts, warehouseCode);
                HoldStockCommand command = new HoldStockCommand(UUID.nameUUIDFromBytes(
                        attempt.getBytes(StandardCharsets.UTF_8)), order.id().value(), line.sku(), warehouseCode,
                        cartons, perCarton);
                HoldStockResult result = inventory.holdAtWarehouse(command);
                if (!result.reservationIds().isEmpty()) {
                    order.holdMore(line.id(), result.reservationIds());
                    shortfallCards.recordHolds(card.id(), line.id(), result.reservationIds());
                    more = true;
                    log.info("Order {}: {} of {} carton(s) of {} held for the make-up of card {} at {}",
                            order.orderNumber(), result.cartonsHeld(), cartons, line.sku(), card.code(), warehouseCode);
                }
            }
        }
        return more;
    }

    /**
     * P7c: the holds of a make-up still HELD, when it holds every missing carton of every line - what its release
     * allocates; refused otherwise, naming the lines short (the warehouse manager releases it as soon as stock
     * suffices, 17 §4.16 step 74).
     *
     * @throws BusinessException {@code ORDER_STOCK_NOT_HELD}
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Set<UUID> heldForMakeUp(Order order, com.stockflow.order.internal.domain.ShortfallCard card) {
        List<String> short_ = makeUpShortOf(order, card);
        if (!short_.isEmpty()) {
            throw new BusinessException(ErrorCode.ORDER_STOCK_NOT_HELD, ("The make-up of shortfall card %s is not held in "
                    + "full at its warehouse: %s. It is released once the stock is there").formatted(card.code(),
                    String.join(", ", short_)));
        }
        Set<UUID> ids = new LinkedHashSet<>();
        shortfallCards.holdsOf(card.id()).forEach(hold -> ids.add(hold.reservationId()));
        Set<UUID> live = new LinkedHashSet<>();
        inventory.holds(ids).stream().filter(hold -> hold.status() == HoldView.Status.HELD)
                .forEach(hold -> live.add(hold.reservationId()));
        return live;
    }

    /**
     * Owner decision 12/12/2026: a make-up cancelled by a closure of the rest gives its holds back - those still HELD
     * (allocations of a release included); a carton picked already is fulfillment's to put back (RedeliveryWithdrawn).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void releaseMakeUpHolds(com.stockflow.order.internal.domain.ShortfallCard card) {
        Set<UUID> ids = new LinkedHashSet<>();
        shortfallCards.holdsOf(card.id()).forEach(hold -> ids.add(hold.reservationId()));
        if (ids.isEmpty()) {
            return;
        }
        inventory.holds(ids).stream().filter(hold -> hold.status() == HoldView.Status.HELD)
                .forEach(hold -> inventory.release(hold.reservationId(), "ORDER_CANCELLED"));
    }

    /** P7c: the cartons a make-up still lacks per order line - missing less held; empty when it holds them all. */
    public Map<UUID, Integer> makeUpShortCartons(Order order, com.stockflow.order.internal.domain.ShortfallCard card) {
        Map<UUID, Integer> held = heldMakeUpUnits(shortfallCards.holdsOf(card.id()));
        Map<UUID, OrderLine> lines = linesById(order);
        Map<UUID, Integer> short_ = new java.util.LinkedHashMap<>();
        for (com.stockflow.order.internal.domain.ShortfallCard.Line missing : card.lines()) {
            OrderLine line = lines.get(missing.orderLineId());
            int perCarton = line == null ? 1 : unitsPerCarton(line);
            int lacking = missing.missingCartons() - held.getOrDefault(missing.orderLineId(), 0) / perCarton;
            if (lacking > 0) {
                short_.put(missing.orderLineId(), lacking);
            }
        }
        return short_;
    }

    /** P7c: the lines a make-up does not hold in full yet ("SKU (held of wanted cartons)"); empty when it does. */
    public List<String> makeUpShortOf(Order order, com.stockflow.order.internal.domain.ShortfallCard card) {
        Map<UUID, Integer> held = heldMakeUpUnits(shortfallCards.holdsOf(card.id()));
        Map<UUID, OrderLine> lines = linesById(order);
        List<String> short_ = new ArrayList<>();
        for (com.stockflow.order.internal.domain.ShortfallCard.Line missing : card.lines()) {
            OrderLine line = lines.get(missing.orderLineId());
            int perCarton = line == null ? 1 : unitsPerCarton(line);
            int heldCartons = held.getOrDefault(missing.orderLineId(), 0) / perCarton;
            if (heldCartons < missing.missingCartons()) {
                short_.add("%s (%d of %d cartons)".formatted(missing.sku(), heldCartons, missing.missingCartons()));
            }
        }
        return short_;
    }

    private Map<UUID, Integer> heldMakeUpUnits(List<com.stockflow.order.internal.domain.ShortfallCards.Hold> taken) {
        Map<UUID, Integer> held = new HashMap<>();
        if (taken.isEmpty()) {
            return held;
        }
        Map<UUID, UUID> lineOf = new HashMap<>();
        taken.stream().filter(hold -> !hold.cartonRemoved())
                .forEach(hold -> lineOf.put(hold.reservationId(), hold.orderLineId()));
        for (HoldView hold : inventory.holds(lineOf.keySet())) {
            // CONSUMED is picked: still the make-up's until its carton is removed, which leaves it out above.
            if (hold.status() == HoldView.Status.HELD || hold.status() == HoldView.Status.CONSUMED) {
                held.merge(lineOf.get(hold.reservationId()), hold.quantity(), Integer::sum);
            }
        }
        return held;
    }

    /**
     * What a make-up still holds of the SKU's stock and allocated to no pick line goes back to the other orders: its
     * shipment left, so it replaces nothing any more.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void releaseMakeUpReserve(com.stockflow.order.internal.domain.ShortfallCard card) {
        Set<UUID> ids = new LinkedHashSet<>();
        shortfallCards.holdsOf(card.id()).forEach(hold -> ids.add(hold.reservationId()));
        inventory.holds(ids).stream().filter(hold -> hold.status() == HoldView.Status.HELD && hold.locationCode() == null)
                .forEach(hold -> inventory.release(hold.reservationId(), "MANUAL_OVERRIDE"));
    }

    private com.stockflow.order.internal.domain.ShortfallCards shortfallCards;

    /** Injected by setter: the constructor is the one the module's tests build (P7c). */
    @org.springframework.beans.factory.annotation.Autowired
    void shortfallCards(com.stockflow.order.internal.domain.ShortfallCards shortfallCards) {
        this.shortfallCards = shortfallCards;
    }

    /**
     * WF-05 redelivery review round 2 N6: a decision to deliver again was withdrawn - the case is OPEN again and wants
     * only its own cartons out of quarantine and put away ({@code DeliveryFailureCase.unitsWanted}). Its holds above that
     * go back to stock for the other orders: holds on other cartons (substitutes held for the decision) first, never
     * one that would take the case below what it still wants. Released holds stay on record, as every released hold.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void releaseBeyondWanted(Order order, com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        List<com.stockflow.order.internal.domain.DeliveryFailureCases.Hold> taken =
                deliveryFailures.holdsOf(failure.id());
        if (taken.isEmpty()) {
            return;
        }
        Set<String> putAway = putAwayCartons(List.of(failure));
        Set<String> own = new java.util.HashSet<>();
        failure.cartons().forEach(carton -> own.add(carton.lpn()));
        Map<UUID, UUID> lineOf = new HashMap<>();
        taken.forEach(hold -> lineOf.put(hold.reservationId(), hold.orderLineId()));
        Map<UUID, List<HoldView>> live = new HashMap<>();
        inventory.holds(lineOf.keySet()).stream().filter(hold -> hold.status() == HoldView.Status.HELD)
                .forEach(hold -> live.computeIfAbsent(lineOf.get(hold.reservationId()), k -> new ArrayList<>())
                        .add(hold));
        Map<UUID, OrderLine> lines = linesById(order);
        live.forEach((lineId, holds) -> {
            OrderLine line = lines.get(lineId);
            if (line == null) {
                return;
            }
            int wanted = failure.unitsWanted(lineId, line.sku().code(), putAway);
            int held = holds.stream().mapToInt(HoldView::quantity).sum();
            List<HoldView> byPreference = new ArrayList<>(holds);
            byPreference.sort(Comparator.comparing((HoldView hold) -> hold.lpn() != null && own.contains(hold.lpn())));
            for (HoldView hold : byPreference) {
                if (held - hold.quantity() < wanted) {
                    continue;
                }
                inventory.release(hold.reservationId(), "MANUAL_OVERRIDE"); // Sales withdrew their decision
                held -= hold.quantity();
                log.info("Order {}: hold {} of {} released - the decision to deliver again was withdrawn",
                        order.orderNumber(), hold.reservationId(), line.sku());
            }
        });
    }

    /**
     * WF-05 redelivery (team decision 2026-12-02), at a redelivery's release: its own cartons waiting in the dispatch
     * area they came back to are held for it and - in the same transaction, by the allocation that follows - allocated
     * to it, so it leaves with the very goods that came back without putting them away first. Only what the case still
     * lacks, never more than came back; nothing promised to another order counts them (they are on no pickable
     * location), and the hold never outlives the transaction unallocated. Called on the order its caller locked.
     *
     * @return whether anything was held
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean holdOwnReturnsForRelease(Order order,
                                            com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        Set<String> atDispatch = atDispatchCartons(order, List.of(failure));
        String warehouseCode = warehouses.codeOf(failure.warehouseId()).orElse(null);
        if (atDispatch.isEmpty() || warehouseCode == null) {
            return false;
        }
        Map<UUID, OrderLine> lines = linesById(order);
        inventory.prepareReservation(returnedSkus(order, List.of(failure)));
        List<com.stockflow.order.internal.domain.DeliveryFailureCases.Hold> taken =
                deliveryFailures.holdsOf(failure.id());
        Map<UUID, Integer> held = heldUnits(taken);
        boolean more = false;
        for (Map.Entry<UUID, Integer> ofLine : failure.units().entrySet()) {
            OrderLine line = lines.get(ofLine.getKey());
            if (line == null) {
                continue;
            }
            int perCarton = unitsPerCarton(line);
            int missing = com.stockflow.order.internal.domain.DeliveryFailureCase.wholeCartonsToHold(ofLine.getValue(),
                    perCarton, held.getOrDefault(line.id(), 0));
            long own = failure.cartons().stream().filter(c -> c.sku().equals(line.sku().code())
                    && c.quantity() == perCarton && atDispatch.contains(c.lpn())).count();
            int cartons = (int) Math.min(missing, own);
            if (cartons == 0) {
                continue;
            }
            long attempts = taken.stream().filter(hold -> hold.orderLineId().equals(line.id())).count();
            String attempt = "redelivery-own:%s:%s:%d:%s".formatted(failure.id(), line.id(), attempts, warehouseCode);
            HoldStockResult result = inventory.holdAtWarehouse(new HoldStockCommand(UUID.nameUUIDFromBytes(
                    attempt.getBytes(StandardCharsets.UTF_8)), order.id().value(), line.sku(), warehouseCode, cartons,
                    perCarton, true));
            if (!result.reservationIds().isEmpty()) {
                order.holdMore(line.id(), result.reservationIds());
                deliveryFailures.recordHolds(failure.id(), line.id(), result.reservationIds());
                more = true;
                log.info("Order {}: {} returned carton(s) of {} waiting at the dispatch area held to leave again",
                        order.orderNumber(), result.cartonsHeld(), line.sku());
            }
        }
        return more;
    }

    /**
     * WF-05 redelivery (team decision 2026-12-03): whether a redelivery skips picking - every unit it delivers again is
     * in a carton of the case that still waits, free, in the dispatch area it came back to. Read before the release
     * holds them (a held carton no longer counts as waiting); when it is true the release holds and allocates exactly
     * those cartons ({@link #holdOwnReturnsForRelease}) and nothing from the bins.
     */
    public boolean allReturnedAtDispatch(Order order, com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        if (failure.units().isEmpty()) {
            return false;
        }
        Set<String> atDispatch = atDispatchCartons(order, List.of(failure));
        if (atDispatch.isEmpty()) {
            return false;
        }
        Map<UUID, OrderLine> lines = linesById(order);
        return failure.units().entrySet().stream().allMatch(wanted -> {
            OrderLine line = lines.get(wanted.getKey());
            return line != null && unitsAt(failure, line.sku().code(), atDispatch) >= wanted.getValue();
        });
    }

    /**
     * WF-05 redelivery (team decision 2026-12-03): nobody delivers the goods of {@code cases} again - Sales terminated,
     * or they came back after the rest was closed - so their cartons still waiting, free, in a dispatch area go into
     * quarantine ({@code CartonReturns.quarantineAtDispatch}), for the warehouse manager to release to a bin or write off.
     * Nothing is put away from a dispatch area. Called on the order its caller locked.
     */
    public java.util.Set<String> quarantineReturnedAtDispatch(UUID orderId,
            java.util.Collection<com.stockflow.order.internal.domain.DeliveryFailureCase> cases, UUID by) {
        List<String> lpns = cases.stream().flatMap(failure -> failure.cartons().stream())
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::restocked)
                .map(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::lpn).distinct().toList();
        return lpns.isEmpty() ? Set.of() : cartonReturns.quarantineAtDispatch(orderId, lpns, by);
    }

    /** The LPNs of the cases' restocked cartons that wait for the order in a dispatch area (none to ask: empty). */
    private Set<String> atDispatchCartons(Order order,
                                          List<com.stockflow.order.internal.domain.DeliveryFailureCase> cases) {
        List<String> lpns = cases.stream().flatMap(failure -> failure.cartons().stream())
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::restocked)
                .map(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::lpn).distinct().toList();
        return lpns.isEmpty() ? Set.of() : cartonReturns.atDispatchFor(order.id().value(), lpns);
    }

    /** The units of the case's cartons of {@code sku} among {@code lpns}. */
    private static int unitsAt(com.stockflow.order.internal.domain.DeliveryFailureCase failure, String sku,
                               Set<String> lpns) {
        return failure.cartons().stream().filter(c -> c.sku().equals(sku) && lpns.contains(c.lpn()))
                .mapToInt(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::quantity).sum();
    }

    /** The LPNs of the OPEN cases' cartons that left quarantine and were put away (none to ask: an empty set). */
    private Set<String> putAwayCartons(List<com.stockflow.order.internal.domain.DeliveryFailureCase> wanting) {
        List<String> lpns = wanting.stream()
                .filter(failure -> failure.status() == com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN)
                .flatMap(failure -> failure.cartons().stream())
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::restocked)
                .map(com.stockflow.order.internal.domain.DeliveryFailureCase.Carton::lpn).distinct().toList();
        return lpns.isEmpty() ? Set.of() : cartonReturns.putAwayOf(lpns);
    }

    private List<com.stockflow.order.internal.domain.DeliveryFailureCase> wantingGoodsHeld(Order order) {
        return deliveryFailures.ofOrder(order.id().value()).stream()
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase::wantsGoodsHeld).toList();
    }

    /** The SKUs of the lines {@code wanting} cases hold goods for, sorted: the advisory locks to take. */
    private Set<Sku> returnedSkus(Order order,
                                  List<com.stockflow.order.internal.domain.DeliveryFailureCase> wanting) {
        Map<UUID, OrderLine> lines = linesById(order);
        Set<Sku> skus = new java.util.TreeSet<>(Comparator.comparing(Sku::code));
        wanting.forEach(failure -> failure.units().keySet().stream().map(lines::get)
                .filter(java.util.Objects::nonNull).forEach(line -> skus.add(line.sku())));
        return skus;
    }

    /**
     * WF-05 fix plan, section 2: a redelivery is released with every unit of its returned shipment held for its case -
     * the holds still HELD, which the release allocates.
     *
     * @return those holds
     * @throws BusinessException {@code ORDER_STOCK_NOT_HELD} naming the lines short: goods still in quarantine, or
     *         written off - Sales then cancel what was not delivered instead
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Set<UUID> heldForRedelivery(Order order, com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        List<com.stockflow.order.internal.domain.DeliveryFailureCases.Hold> taken =
                deliveryFailures.holdsOf(failure.id());
        Map<UUID, Integer> held = heldUnits(taken);
        Map<UUID, OrderLine> lines = linesById(order);
        List<String> short_ = failure.units().entrySet().stream()
                .filter(wanted -> held.getOrDefault(wanted.getKey(), 0) < wanted.getValue())
                .map(wanted -> "%s (%d of %d units)".formatted(lines.containsKey(wanted.getKey())
                        ? lines.get(wanted.getKey()).sku().code() : wanted.getKey(),
                        held.getOrDefault(wanted.getKey(), 0), wanted.getValue()))
                .toList();
        if (!short_.isEmpty()) {
            throw new BusinessException(ErrorCode.ORDER_STOCK_NOT_HELD, ("The goods of return receipt %s are not all "
                    + "held for order %s again: %s. They are held once back in stock - waiting at the dispatch area, or put away")
                    .formatted(failure.receiptNumber(), order.orderNumber(), String.join(", ", short_)));
        }
        Set<UUID> ids = new LinkedHashSet<>();
        taken.forEach(hold -> ids.add(hold.reservationId()));
        Set<UUID> live = new LinkedHashSet<>();
        inventory.holds(ids).stream().filter(hold -> hold.status() == HoldView.Status.HELD)
                .forEach(hold -> live.add(hold.reservationId()));
        return live;
    }

    /**
     * Whether a pick took any of a delivery failure case's goods: one of its holds - allocations, once released - is
     * CONSUMED. Read without the stock rows' locks: a pick confirmed after this answer is put back
     * ({@code RedeliveryWithdrawn}), never lost.
     */
    public boolean pickedFor(com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        Set<UUID> ids = new LinkedHashSet<>();
        deliveryFailures.holdsOf(failure.id()).forEach(hold -> ids.add(hold.reservationId()));
        return !ids.isEmpty() && inventory.holds(ids).stream()
                .anyMatch(hold -> hold.status() == HoldView.Status.CONSUMED);
    }

    /** How many units of each line a delivery failure case has held: its holds still HELD (17 §4.2 step 3). */
    public Map<UUID, Integer> heldUnitsOf(com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        return heldUnits(deliveryFailures.holdsOf(failure.id()));
    }

    private Map<UUID, Integer> heldUnits(List<com.stockflow.order.internal.domain.DeliveryFailureCases.Hold> taken) {
        Map<UUID, Integer> held = new HashMap<>();
        if (taken.isEmpty()) {
            return held;
        }
        Map<UUID, UUID> lineOf = new HashMap<>();
        taken.forEach(hold -> lineOf.put(hold.reservationId(), hold.orderLineId()));
        for (HoldView hold : inventory.holds(lineOf.keySet())) {
            if (hold.status() == HoldView.Status.HELD) {
                held.merge(lineOf.get(hold.reservationId()), hold.quantity(), Integer::sum);
            }
        }
        return held;
    }

    /** A line's pieces per carton; a line not ordered in cartons counts one piece a carton, as a batch's units do. */
    private static int unitsPerCarton(OrderLine line) {
        return line.unitsPerCarton() == null || line.unitsPerCarton() <= 0 ? 1 : line.unitsPerCarton();
    }

    /**
     * 4B-8: the statuses in which an order still holds for batches to come - before its first release (CONFIRMED,
     * AWAITING_STOCK), and while its released batches go out (17 §4.5: later batches are held while the order is
     * worked). {@code OrderRepository#waitingForStockAtShippingWarehouse} lists the same.
     */
    static final Set<OrderStatus> TOPPED_UP = java.util.EnumSet.of(OrderStatus.CONFIRMED, OrderStatus.AWAITING_STOCK,
            OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING, OrderStatus.PACKED, OrderStatus.PARTIALLY_FULFILLED);

    /** Whether the order is short of {@code sku} (or of anything, for null) - read without a lock, to skip the rest. */
    private boolean shortOf(UUID orderId, String sku) {
        Order order = orders.findById(new OrderId(orderId)).orElse(null);
        if (order == null) {
            return false;
        }
        List<DeliveryBatch> pending = unreleasedBatches(order);
        if (pending != null) {
            Map<UUID, Map<UUID, Integer>> held = heldByBatch(order);
            Map<UUID, OrderLine> lines = linesById(order);
            return pending.stream().anyMatch(batch -> batch.lines().stream()
                    .filter(l -> sku == null || lines.get(l.orderLineId()).sku().code().equals(sku))
                    .anyMatch(l -> heldCartons(held, batch.id(), lines.get(l.orderLineId())) < l.cartons()));
        }
        Map<UUID, Integer> held = heldUnitsByLine(order);
        return cartonLines(order).stream().filter(line -> sku == null || line.sku().code().equals(sku))
                .anyMatch(line -> line.cartons() > held.getOrDefault(line.id(), 0) / line.unitsPerCarton());
    }

    private boolean topUp(UUID orderId) {
        Order order = orders.findByIdForUpdate(new OrderId(orderId)).orElse(null);
        if (order == null || !TOPPED_UP.contains(order.status()) || order.shippingWarehouseId() == null) {
            return false;
        }
        String code = warehouses.codeOf(order.shippingWarehouseId()).orElse(null);
        if (code == null) {
            return false;
        }
        boolean more = holdWhatIsAvailable(order, code);
        if (more) {
            orders.save(order);
            // Flow audit L7: the goods put away may have filled a batch - its warehouse managers are told after commit.
            events.publishEvent(new OrderStockHeld(orderId));
        }
        return more;
    }

    /**
     * Holds, at {@code warehouseCode}, the cartons each line still lacks - as many as are available. Each attempt has a
     * request id of its own (the line, how much it held before, the warehouse), so a retried request holds once and a
     * later arrival holds again.
     *
     * @return whether anything more was held
     */
    private boolean holdWhatIsAvailable(Order order, String warehouseCode) {
        List<DeliveryBatch> pending = unreleasedBatches(order);
        if (pending != null) {
            return holdByBatch(order, warehouseCode, pending);
        }
        if (order.status() != OrderStatus.CONFIRMED && order.status() != OrderStatus.AWAITING_STOCK) {
            // Without a schedule the order holds line by line, and only before its release: once released its holds are
            // allocated and picked (no longer HELD), and holding again would take stock it already has.
            return false;
        }
        Map<UUID, Integer> held = heldUnitsByLine(order);
        List<OrderLine> lines = cartonLines(order).stream()
                .filter(line -> line.cartons() > held.getOrDefault(line.id(), 0) / line.unitsPerCarton())
                .toList();
        if (lines.isEmpty()) {
            return false;
        }
        // Only the SKUs still short are locked (sorted), so an order already held in full holds nothing up.
        Set<Sku> skus = new LinkedHashSet<>();
        lines.forEach(line -> skus.add(line.sku()));
        inventory.prepareReservation(skus);
        boolean more = false;
        for (OrderLine line : lines) {
            int heldCartons = held.getOrDefault(line.id(), 0) / line.unitsPerCarton();
            int missing = line.cartons() - heldCartons;
            // One request per attempt: the line's holds so far (released ones stay on the line) and the warehouse - a
            // retried attempt holds once; the next attempt, after a hold or a release by hand, is a new request.
            UUID requestId = UUID.nameUUIDFromBytes(("hold:%s:%d:%s".formatted(line.id(),
                    line.reservationIds().size(), warehouseCode)).getBytes(StandardCharsets.UTF_8));
            HoldStockResult result = inventory.holdAtWarehouse(new HoldStockCommand(requestId, order.id().value(),
                    line.sku(), warehouseCode, missing, line.unitsPerCarton()));
            if (!result.reservationIds().isEmpty()) {
                order.holdMore(line.id(), result.reservationIds());
                more = true;
            }
        }
        return more;
    }

    /**
     * 4B-8 (17 §4.2 step 3, BR-29): the batches not released yet hold what they lack, the earliest first - one hold
     * request per batch and line, recorded as that batch's. The request id names the batch, the line, how many holds the
     * line had (released ones stay on it) and the warehouse: a retry holds once, a later arrival holds again.
     */
    private boolean holdByBatch(Order order, String warehouseCode, List<DeliveryBatch> pending) {
        Map<UUID, Map<UUID, Integer>> held = heldByBatch(order);
        Map<UUID, OrderLine> lines = linesById(order);
        Set<Sku> skus = new java.util.TreeSet<>(Comparator.comparing(Sku::code));
        pending.forEach(batch -> batch.lines().stream()
                .filter(l -> heldCartons(held, batch.id(), lines.get(l.orderLineId())) < l.cartons())
                .forEach(l -> skus.add(lines.get(l.orderLineId()).sku())));
        if (skus.isEmpty()) {
            return false;
        }
        inventory.prepareReservation(skus);
        boolean more = false;
        for (DeliveryBatch batch : pending) {
            for (DeliveryBatch.Line batchLine : batch.lines()) {
                OrderLine line = lines.get(batchLine.orderLineId());
                int missing = batchLine.cartons() - heldCartons(held, batch.id(), line);
                if (missing <= 0) {
                    continue;
                }
                UUID requestId = UUID.nameUUIDFromBytes(("hold:%s:%s:%d:%s".formatted(batch.id(), line.id(),
                        line.reservationIds().size(), warehouseCode)).getBytes(StandardCharsets.UTF_8));
                HoldStockResult result = inventory.holdAtWarehouse(new HoldStockCommand(requestId, order.id().value(),
                        line.sku(), warehouseCode, missing, line.unitsPerCarton()));
                if (!result.reservationIds().isEmpty()) {
                    order.holdMore(line.id(), result.reservationIds());
                    batchRecords.recordHolds(order.id().value(), batch.id(), line.id(), result.reservationIds());
                    more = true;
                }
            }
        }
        return more;
    }

    /**
     * WF4-COUNT-EDGE (a), kltn-docs 20 §4.2 step 8 ("khoản giữ được xử lý như thiếu hàng"): an approved count wrote a
     * carton of {@code sku} off at {@code warehouseCode}, and what orders hold there by SKU - before their release - may
     * no longer be covered by the cartons left. The holds are recomputed: the units no carton covers are given up
     * ({@link InventoryService#shrinkHold}), so the order is short again exactly as the stock check at its confirmation
     * leaves an order short (17 §4.2 steps 3 and 5): the line holds fewer cartons, the batch shows what it lacks, it is
     * listed among the short delivery batches the production coordinator draws a production order up from (§4.12 step
     * 47) and its delay alerts are recomputed. Its status does not change here: as at confirmation, an order goes
     * AWAITING_STOCK once a production order for its shortage is sent (BR-04, {@link Order#awaitStock}).
     *
     * <p>Within an order, the latest delivery batch gives its holds up first, the newest hold first: held cartons count
     * for the earliest batch first (17 §4.2 step 3, BR-29).</p>
     *
     * <p><b>Several orders.</b> When the uncovered holds belong to more than one order, holds are cut until the units
     * no carton covers are made up, the orders taken in this order (owner's decision, WF4-COUNT-WHO): the order whose
     * next delivery - the window in force of its earliest batch not handed over in full - starts LATEST gives up first;
     * on a tie, the order confirmed LATEST (the first time its status became CONFIRMED); on a tie still, the order with
     * the greater id, so the choice never depends on a read order. An order with no batch left to hand over has no next
     * delivery and counts as the latest. Each order then goes as the single holder does: the line holds fewer cartons
     * and the batch lacks them; the status is not touched here (BR-04: AWAITING_STOCK once a production order for the
     * shortage is sent).</p>
     *
     * <p>Locks: the rows of every order holding the SKU in id order, then the SKU's advisory lock - as choosing a
     * warehouse and topping up take them (the order's row, then the SKU) - and the figures are read again under both.
     * Idempotent: a repeated event finds every hold covered and changes nothing.</p>
     *
     * @return the units of holds given up
     */
    public int giveUpUncovered(String sku, String warehouseCode) {
        Sku code = new Sku(sku);
        com.stockflow.inventory.api.SkuHoldCover cover = inventory.skuHoldCover(code, warehouseCode);
        if (cover.uncoveredUnits() == 0) {
            return 0;
        }
        Map<UUID, Order> locked = new java.util.TreeMap<>();
        for (UUID orderId : holdersOf(cover).stream().sorted().toList()) {
            orders.findByIdForUpdate(new OrderId(orderId)).ifPresent(order -> locked.put(orderId, order));
        }
        if (locked.isEmpty()) {
            return 0;
        }
        inventory.prepareReservation(Set.of(code));
        cover = inventory.skuHoldCover(code, warehouseCode);
        if (cover.uncoveredUnits() == 0) {
            return 0;
        }
        if (!locked.keySet().containsAll(holdersOf(cover))) {
            log.warn("{} at {}: the holds changed hands meanwhile ({}); kept as they are", sku, warehouseCode,
                    holdersOf(cover));
            return 0;
        }
        // ADR-0011: a hold is covered by cartons of its own count only, so each short count is made up from holds of
        // that count. Cutting a hold of another count would free cartons the short holds cannot take: they would stay
        // over-promised, and the next announcement would cut another covered hold.
        List<Order> ranked = orderedToGiveUp(locked.values());
        Map<UUID, Integer> givenUpBy = new HashMap<>();
        int givenUp = 0;
        for (Map.Entry<Integer, Integer> shortOf : cover.uncoveredCartonsByCount().entrySet()) {
            int count = shortOf.getKey();
            int left = shortOf.getValue() * count;
            Map<UUID, List<com.stockflow.inventory.api.SkuHoldCover.Hold>> holdsOfOrder = new HashMap<>();
            cover.holds().stream().filter(h -> h.unitsPerCarton() == count)
                    .forEach(h -> holdsOfOrder.computeIfAbsent(h.orderId(), id -> new ArrayList<>()).add(h));
            for (Order order : ranked) {
                if (left <= 0) {
                    break;
                }
                int cut = giveUpOf(order, holdsOfOrder.getOrDefault(order.id().value(), List.of()), left, sku);
                left -= cut;
                givenUp += cut;
                if (cut > 0) {
                    givenUpBy.merge(order.id().value(), cut, Integer::sum);
                }
            }
        }
        for (Order order : ranked) {
            Integer cut = givenUpBy.get(order.id().value());
            if (cut != null) {
                orders.save(order);
                log.info("Order {}: {} unit(s) of {} held at {} given up after a count's shortage; the order is short "
                        + "of them again", order.orderNumber(), cut, sku, warehouseCode);
            }
        }
        return givenUp;
    }

    /**
     * WF4-COUNT-WHO: the orders in the order they give their holds up - the one whose next delivery starts latest
     * first, then the one confirmed latest.
     */
    private List<Order> orderedToGiveUp(java.util.Collection<Order> holders) {
        record Rank(java.time.LocalDate nextDelivery, java.time.Instant confirmedAt) { }
        Map<UUID, Rank> rank = new HashMap<>();
        for (Order order : holders) {
            UUID id = order.id().value();
            java.time.LocalDate next = contracts.findLiveByOrderId(id)
                    .flatMap(contract -> DeliveryBatchService.nextToHandOver(order, contract))
                    .map(batch -> batchRecords.windowInForce(id, batch).start()).orElse(LocalDate.MAX);
            java.time.Instant confirmed = orders.confirmedAt(id).orElse(order.contractSignedAt() != null
                    ? order.contractSignedAt() : java.time.Instant.MIN);
            rank.put(id, new Rank(next, confirmed));
        }
        return holders.stream().sorted(Comparator
                .comparing((Order o) -> rank.get(o.id().value()).nextDelivery())
                .thenComparing(o -> rank.get(o.id().value()).confirmedAt())
                .thenComparing(o -> o.id().value()).reversed()).toList();
    }

    /**
     * One order's cut: its holds of the SKU given up - the latest batch first (a hold of no batch counts as the
     * latest), then the newest hold - until {@code left} units are made up or its holds run out; whole cartons (17
     * BR-21), so the cut is rounded up to the hold's own carton count ({@code shrinkHold} refuses anything else; the
     * line's count can differ on a hold migrated from units). The caller passes holds of one count and saves the order.
     *
     * @return the units given up
     */
    private int giveUpOf(Order order, List<com.stockflow.inventory.api.SkuHoldCover.Hold> holds, int left, String sku) {
        UUID orderId = order.id().value();
        Map<UUID, OrderLine> lineOfHold = new HashMap<>();
        order.lines().forEach(line -> line.reservationIds().forEach(id -> lineOfHold.put(id, line)));
        Map<UUID, DeliveryBatchRecords.Hold> recorded = new HashMap<>();
        batchRecords.holdsOf(orderId).forEach(h -> recorded.put(h.reservationId(), h));
        Map<UUID, Integer> seqOf = new HashMap<>();
        contracts.findLiveByOrderId(orderId).ifPresent(contract -> contract.schedule()
                .forEach(batch -> seqOf.put(batch.id(), batch.seq())));
        Comparator<com.stockflow.inventory.api.SkuHoldCover.Hold> latestFirst = Comparator
                .comparing((com.stockflow.inventory.api.SkuHoldCover.Hold h) -> {
                    DeliveryBatchRecords.Hold of = recorded.get(h.reservationId());
                    return of == null ? Integer.MAX_VALUE : seqOf.getOrDefault(of.batchId(), Integer.MAX_VALUE);
                })
                .thenComparing(com.stockflow.inventory.api.SkuHoldCover.Hold::reservedAt)
                .thenComparing(com.stockflow.inventory.api.SkuHoldCover.Hold::reservationId)
                .reversed();
        int givenUp = 0;
        for (com.stockflow.inventory.api.SkuHoldCover.Hold hold : holds.stream().sorted(latestFirst).toList()) {
            if (left <= 0) {
                break;
            }
            OrderLine line = lineOfHold.get(hold.reservationId());
            if (line == null) {
                log.warn("Order {}: hold {} of {} is on no line of the order; left as it is", order.orderNumber(),
                        hold.reservationId(), sku);
                continue;
            }
            int count = hold.unitsPerCarton();
            int cartons = (left + count - 1) / count;
            int cut = Math.min(hold.quantity(), cartons * count);
            java.util.Optional<UUID> kept = inventory.shrinkHold(hold.reservationId(), hold.quantity() - cut);
            if (kept.isPresent()) {
                order.holdMore(line.id(), List.of(kept.get()));
                DeliveryBatchRecords.Hold batch = recorded.get(hold.reservationId());
                if (batch != null) {
                    batchRecords.recordHolds(orderId, batch.batchId(), line.id(), List.of(kept.get()));
                }
                if (shortfallCards != null) {
                    // P7c: what is kept of a make-up's hold still stands for its card.
                    shortfallCards.carry(hold.reservationId(), List.of(kept.get()));
                }
            }
            left -= cut;
            givenUp += cut;
        }
        return givenUp;
    }

    private static Set<UUID> holdersOf(com.stockflow.inventory.api.SkuHoldCover cover) {
        Set<UUID> holders = new LinkedHashSet<>();
        cover.holds().forEach(h -> holders.add(h.orderId()));
        return holders;
    }

    /**
     * 4B-8 (17 BR-03): the batch released is held in full at the shipping warehouse - every carton of every line it
     * carries, counting only the holds taken for it.
     *
     * @throws BusinessException {@code ORDER_STOCK_NOT_HELD} naming the lines short
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void requireBatchHeld(Order order, DeliveryBatch batch) {
        Map<UUID, Map<UUID, Integer>> held = heldByBatch(order);
        Map<UUID, OrderLine> lines = linesById(order);
        List<String> short_ = batch.lines().stream()
                .filter(l -> heldCartons(held, batch.id(), lines.get(l.orderLineId())) < l.cartons())
                .map(l -> "%s (%d of %d cartons)".formatted(lines.get(l.orderLineId()).sku().code(),
                        heldCartons(held, batch.id(), lines.get(l.orderLineId())), l.cartons()))
                .toList();
        if (!short_.isEmpty()) {
            throw new BusinessException(ErrorCode.ORDER_STOCK_NOT_HELD, ("Delivery batch %d of order %s is not all held "
                    + "at its shipping warehouse: %s").formatted(batch.seq(), order.orderNumber(),
                    String.join(", ", short_)));
        }
    }

    /**
     * 4B-8: the holds that stand for {@code batch} still HELD - a SKU reservation before release, its allocations after
     * - what the release allocates.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Set<UUID> heldFor(Order order, DeliveryBatch batch) {
        Set<UUID> ids = new LinkedHashSet<>();
        batchRecords.holdsOf(order.id().value()).stream().filter(h -> h.batchId().equals(batch.id()))
                .forEach(h -> ids.add(h.reservationId()));
        if (ids.isEmpty()) {
            return ids;
        }
        Set<UUID> live = new LinkedHashSet<>();
        inventory.holds(ids).stream().filter(h -> h.status() == HoldView.Status.HELD)
                .forEach(h -> live.add(h.reservationId()));
        return live;
    }

    /**
     * 17 §4.2 step 5: released once every carton of every line is held at its shipping warehouse.
     *
     * @throws BusinessException {@code ORDER_STOCK_NOT_HELD} naming the lines short
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void requireFullyHeld(Order order) {
        Map<UUID, Integer> held = heldUnitsByLine(order);
        List<String> short_ = cartonLines(order).stream()
                .filter(line -> held.getOrDefault(line.id(), 0) / line.unitsPerCarton() < line.cartons())
                .map(line -> "%s (%d of %d cartons)".formatted(line.sku().code(),
                        held.getOrDefault(line.id(), 0) / line.unitsPerCarton(), line.cartons()))
                .toList();
        if (!short_.isEmpty()) {
            throw new BusinessException(ErrorCode.ORDER_STOCK_NOT_HELD, ("Order %s is not all held at its shipping "
                    + "warehouse: %s").formatted(order.orderNumber(), String.join(", ", short_)));
        }
    }

    /**
     * 4A-6 (17 §4.2 step 5 "đủ hàng / thiếu hàng ở trên xét cho đợt giao kế tiếp", BR-04): the delivery batch the order
     * delivers next, and whether every carton of it is held at the shipping warehouse - held cartons counting for the
     * earliest batch first, as {@link #coverage} counts them. The next batch is the earliest not released yet (4B-8).
     * Read under the caller's lock on the order, in its transaction.
     *
     * @return empty for an order with no live contract, or none with a delivery schedule
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public java.util.Optional<NextBatch> nextBatch(Order order) {
        List<DeliveryBatch> pending = unreleasedBatches(order);
        DeliveryBatch first = pending == null || pending.isEmpty() ? null : pending.getFirst();
        if (first == null) {
            return java.util.Optional.empty();
        }
        boolean held = coverageOf(order, null).batches().stream().filter(batch -> batch.seq() == first.seq())
                .findFirst().map(BatchCoverage::fullyHeld).orElse(false);
        return java.util.Optional.of(new NextBatch(first.id(), first.seq(), held));
    }

    /**
     * Flow audit L1: the warehouse chosen for the order - by Sales, or by the system from its quote - named; empty until
     * chosen (or for an unknown order). Not the warehouse it was released from, which the order names itself.
     */
    @Transactional(readOnly = true)
    public java.util.Optional<WarehouseDirectory.Warehouse> chosenWarehouse(UUID orderId) {
        return orders.findById(new OrderId(orderId)).map(Order::shippingWarehouseId).flatMap(warehouses::find);
    }

    /**
     * Where the order's stock stands at its shipping warehouse: per line and per delivery batch, the earliest batch
     * served first (17 §4.2 step 3, BR-29).
     */
    @Transactional(readOnly = true)
    public Coverage coverage(UUID orderId) {
        Order order = read(orderId);
        requireContract(order);
        WarehouseDirectory.Warehouse warehouse = order.shippingWarehouseId() == null ? null
                : warehouses.find(order.shippingWarehouseId()).orElse(null);
        return coverageOf(order, warehouse);
    }

    /**
     * What a coverage is worked out from besides the order: its live contract, the holds of its lines and of its
     * batches as inventory has them now, whether a batch was released, and its window moves - read for one order
     * ({@link #coverageOf(Order, WarehouseDirectory.Warehouse)}) or for many at once ({@link #coverages}), and then
     * worked out by the one {@link #coverageOf(Order, WarehouseDirectory.Warehouse, CoverageFacts)}.
     *
     * @param holds every hold the order's lines or batches name, by reservation id
     */
    record CoverageFacts(SalesContract contract, Map<UUID, HoldView> holds, List<DeliveryBatchRecords.Hold> batchHolds,
                         boolean released, List<DeliveryBatchRecords.WindowChange> windowChanges) {
    }

    private Coverage coverageOf(Order order, WarehouseDirectory.Warehouse warehouse) {
        UUID orderId = order.id().value();
        SalesContract contract = contracts.findLiveByOrderId(orderId).orElse(null);
        List<DeliveryBatchRecords.Hold> batchHolds = contract == null ? List.of() : batchRecords.holdsOf(orderId);
        boolean released = contract != null && !batchRecords.releasesOf(orderId).isEmpty();
        List<DeliveryBatchRecords.WindowChange> changes = contract == null ? List.of()
                : batchRecords.windowChangesOf(orderId);
        Set<UUID> named = reservationIdsOf(order);
        batchHolds.forEach(h -> named.add(h.reservationId()));
        return coverageOf(order, warehouse, new CoverageFacts(contract, holdsById(named), batchHolds, released,
                changes));
    }

    /**
     * {@link #coverage} of several orders, without their warehouse's name, in a fixed number of statements whatever
     * their number (role screens G-1, review T-2): the holds, releases and window moves of all of them in one statement
     * each, the holds' state in one call to inventory. Each is then worked out as one order's is.
     *
     * @param orders    the orders, read
     * @param contracts their live contracts, by order; an order without one is worked out as one without a contract
     */
    @Transactional(readOnly = true)
    public Map<UUID, Coverage> coverages(List<Order> orders, Map<UUID, SalesContract> contracts) {
        List<UUID> contracted = orders.stream().map(o -> o.id().value()).filter(contracts::containsKey).toList();
        Map<UUID, List<DeliveryBatchRecords.Hold>> batchHolds = batchRecords.holdsOfOrders(contracted);
        Map<UUID, List<DeliveryBatchRecords.Release>> releases = batchRecords.releasesOfOrders(contracted);
        Map<UUID, List<DeliveryBatchRecords.WindowChange>> changes = batchRecords.windowChangesOfOrders(contracted);
        Set<UUID> named = new LinkedHashSet<>();
        orders.forEach(order -> named.addAll(reservationIdsOf(order)));
        batchHolds.values().forEach(list -> list.forEach(h -> named.add(h.reservationId())));
        Map<UUID, HoldView> holds = holdsById(named);
        Map<UUID, Coverage> coverages = new HashMap<>();
        for (Order order : orders) {
            UUID orderId = order.id().value();
            requireContract(order);
            coverages.put(orderId, coverageOf(order, null, new CoverageFacts(contracts.get(orderId), holds,
                    batchHolds.getOrDefault(orderId, List.of()), !releases.getOrDefault(orderId, List.of()).isEmpty(),
                    changes.getOrDefault(orderId, List.of()))));
        }
        return coverages;
    }

    private static Set<UUID> reservationIdsOf(Order order) {
        Set<UUID> ids = new LinkedHashSet<>();
        order.lines().forEach(line -> ids.addAll(line.reservationIds()));
        return ids;
    }

    private Map<UUID, HoldView> holdsById(Set<UUID> reservationIds) {
        Map<UUID, HoldView> byId = new HashMap<>();
        if (!reservationIds.isEmpty()) {
            inventory.holds(reservationIds).forEach(hold -> byId.put(hold.reservationId(), hold));
        }
        return byId;
    }

    /** The coverage worked out from {@code facts}: no read of its own. */
    private static Coverage coverageOf(Order order, WarehouseDirectory.Warehouse warehouse, CoverageFacts facts) {
        Map<UUID, Integer> held = securedUnitsByLine(order, facts.holds());
        List<OrderLine> lines = cartonLines(order);
        Map<UUID, Integer> heldCartons = new HashMap<>();
        List<LineCoverage> perLine = new ArrayList<>();
        for (OrderLine line : lines) {
            int cartons = Math.min(line.cartons(), held.getOrDefault(line.id(), 0) / line.unitsPerCarton());
            heldCartons.put(line.id(), cartons);
            perLine.add(new LineCoverage(line.id(), line.sku().code(), line.cartons(), cartons,
                    line.cartons() - cartons));
        }
        Map<UUID, String> skuOf = new HashMap<>();
        lines.forEach(line -> skuOf.put(line.id(), line.sku().code()));
        List<BatchCoverage> batches = new ArrayList<>();
        SalesContract contract = facts.contract();
        Map<UUID, Map<UUID, Integer>> byBatch = contract == null ? Map.of() : heldByBatch(facts);
        // A released order's batches count what each holds, none included: the holds of cartons removed after the pick
        // (at the check station, or with a cancelled shipment - RTM-RTDCANCEL) left their batch and are short there,
        // though the line still lists them, picked (CONSUMED).
        boolean perBatch = contract != null && (!byBatch.isEmpty() || facts.released());
        if (perBatch) {
            // 4B-8: each batch counts the holds taken for it - picked ones too, so a batch on its way stays covered.
            Map<UUID, OrderLine> byId = linesById(order);
            for (DeliveryBatch batch : contract.schedule().stream()
                    .sorted(Comparator.comparingInt(DeliveryBatch::seq)).toList()) {
                List<LineCoverage> batchLines = new ArrayList<>();
                for (DeliveryBatch.Line line : batch.lines()) {
                    int takes = Math.min(line.cartons(), heldCartons(byBatch, batch.id(), byId.get(line.orderLineId())));
                    batchLines.add(new LineCoverage(line.orderLineId(), skuOf.get(line.orderLineId()), line.cartons(),
                            takes, line.cartons() - takes));
                }
                DeliveryBatchRecords.Window window = DeliveryBatchRecords.windowInForce(facts.windowChanges(), batch);
                batches.add(new BatchCoverage(batch.seq(), window.start(), window.end(),
                        batchLines.stream().allMatch(l -> l.shortCartons() == 0), batchLines));
            }
        } else if (contract != null) {
            Map<UUID, Integer> left = new HashMap<>(heldCartons);
            for (DeliveryBatch batch : contract.schedule().stream()
                    .sorted(Comparator.comparingInt(DeliveryBatch::seq)).toList()) {
                List<LineCoverage> batchLines = new ArrayList<>();
                for (DeliveryBatch.Line line : batch.lines()) {
                    int available = left.getOrDefault(line.orderLineId(), 0);
                    int takes = Math.min(available, line.cartons());
                    left.put(line.orderLineId(), available - takes);
                    batchLines.add(new LineCoverage(line.orderLineId(), skuOf.get(line.orderLineId()), line.cartons(),
                            takes, line.cartons() - takes));
                }
                DeliveryBatchRecords.Window window = DeliveryBatchRecords.windowInForce(facts.windowChanges(), batch);
                batches.add(new BatchCoverage(batch.seq(), window.start(), window.end(),
                        batchLines.stream().allMatch(l -> l.shortCartons() == 0), batchLines));
            }
        }
        if (perBatch) {
            perLine = perLineFromBatches(perLine, batches);
        }
        List<LineCoverage> lineCover = perLine;
        return new Coverage(order.id().value(), order.shippingWarehouseId(),
                warehouse == null ? null : warehouse.code(), warehouse == null ? null : warehouse.name(),
                lineCover.stream().allMatch(l -> l.shortCartons() == 0), lineCover, batches, List.of());
    }

    /**
     * WF4-BE3-LINE: a line's cover, once the order works its delivery batches, is what its batches hold - so the line
     * shows the same shortage its batches do. Counting the line's holds instead would still count the hold of a carton
     * removed at the check station (08 §4.2 step 4): its hold stays on the line, picked, but no longer stands for its
     * batch, which lacks the carton again. A line no batch carries keeps its own count.
     */
    private static List<LineCoverage> perLineFromBatches(List<LineCoverage> perLine, List<BatchCoverage> batches) {
        Map<UUID, Integer> held = new HashMap<>();
        batches.forEach(batch -> batch.lines().forEach(l -> held.merge(l.lineId(), l.heldCartons(), Integer::sum)));
        return perLine.stream().map(line -> {
            if (!held.containsKey(line.lineId())) {
                return line;
            }
            int cartons = Math.min(line.cartons(), held.get(line.lineId()));
            return new LineCoverage(line.lineId(), line.sku(), line.cartons(), cartons, line.cartons() - cartons);
        }).toList();
    }

    /** Units held for each line: its reservation ids still HELD (holds at the warehouse, or allocations after release). */
    private Map<UUID, Integer> heldUnitsByLine(Order order) {
        return unitsByLine(order, EnumSet.of(HoldView.Status.HELD));
    }

    /**
     * Units each line no longer lacks: held, or already picked for it (CONSUMED). The coverage counts both - goods picked
     * for batch 1 of an order released batch by batch are no longer held, but batch 1 does not lack them, and counting
     * them as short would ask for production of what is already on its way to the customer (4A-7 review).
     */
    private static Map<UUID, Integer> securedUnitsByLine(Order order, Map<UUID, HoldView> holds) {
        return unitsByLine(order, EnumSet.of(HoldView.Status.HELD, HoldView.Status.CONSUMED), holds);
    }

    private Map<UUID, Integer> unitsByLine(Order order, Set<HoldView.Status> counted) {
        Set<UUID> ids = reservationIdsOf(order);
        return ids.isEmpty() ? new HashMap<>() : unitsByLine(order, counted, holdsById(ids));
    }

    /** {@link #unitsByLine(Order, Set)} from the holds already read, by reservation id. */
    private static Map<UUID, Integer> unitsByLine(Order order, Set<HoldView.Status> counted,
                                                  Map<UUID, HoldView> holds) {
        Map<UUID, UUID> lineOf = new HashMap<>();
        order.lines().forEach(line -> line.reservationIds().forEach(id -> lineOf.put(id, line.id())));
        Map<UUID, Integer> units = new HashMap<>();
        lineOf.forEach((reservationId, lineId) -> {
            HoldView hold = holds.get(reservationId);
            if (hold != null && counted.contains(hold.status())) {
                units.merge(lineId, hold.quantity(), Integer::sum);
            }
        });
        return units;
    }

    /**
     * 4B-8: the units each batch's holds account for, by line - HELD (held, or allocated and not picked yet) or CONSUMED
     * (picked): a batch is covered by what was taken for it, whatever became of it since.
     */
    private Map<UUID, Map<UUID, Integer>> heldByBatch(Order order) {
        List<DeliveryBatchRecords.Hold> recorded = batchRecords.holdsOf(order.id().value());
        if (recorded.isEmpty()) {
            return new HashMap<>();
        }
        Set<UUID> ids = new LinkedHashSet<>();
        recorded.forEach(h -> ids.add(h.reservationId()));
        return heldByBatch(recorded, holdsById(ids));
    }

    /** {@link #heldByBatch(Order)} from the facts already read. */
    private static Map<UUID, Map<UUID, Integer>> heldByBatch(CoverageFacts facts) {
        return heldByBatch(facts.batchHolds(), facts.holds());
    }

    private static Map<UUID, Map<UUID, Integer>> heldByBatch(List<DeliveryBatchRecords.Hold> recorded,
                                                            Map<UUID, HoldView> holds) {
        Map<UUID, Map<UUID, Integer>> held = new HashMap<>();
        for (DeliveryBatchRecords.Hold h : recorded) {
            HoldView hold = holds.get(h.reservationId());
            if (hold != null && (hold.status() == HoldView.Status.HELD || hold.status() == HoldView.Status.CONSUMED)) {
                held.computeIfAbsent(h.batchId(), k -> new HashMap<>())
                        .merge(h.orderLineId(), hold.quantity(), Integer::sum);
            }
        }
        return held;
    }

    private static int heldCartons(Map<UUID, Map<UUID, Integer>> held, UUID batchId, OrderLine line) {
        if (line == null || line.unitsPerCarton() == null || line.unitsPerCarton() <= 0) {
            return 0;
        }
        return held.getOrDefault(batchId, Map.of()).getOrDefault(line.id(), 0) / line.unitsPerCarton();
    }

    private static Map<UUID, OrderLine> linesById(Order order) {
        Map<UUID, OrderLine> lines = new HashMap<>();
        order.lines().forEach(line -> lines.put(line.id(), line));
        return lines;
    }

    /**
     * 4B-8: the batches of the order's signed schedule not released yet, in order; null for an order without a live
     * contract or one with no schedule - it is held line by line, as before.
     */
    private List<DeliveryBatch> unreleasedBatches(Order order) {
        SalesContract contract = contracts.findLiveByOrderId(order.id().value()).orElse(null);
        if (contract == null || contract.schedule().isEmpty()) {
            return null;
        }
        Set<UUID> released = new java.util.HashSet<>();
        batchRecords.releasesOf(order.id().value()).forEach(r -> released.add(r.batchId()));
        return contract.schedule().stream().filter(batch -> !released.contains(batch.id()))
                .sorted(Comparator.comparingInt(DeliveryBatch::seq)).toList();
    }

    /** The order's lines counted in cartons - every line of an order made from a quote (4B-2). */
    private static List<OrderLine> cartonLines(Order order) {
        return order.lines().stream()
                .filter(line -> line.cartons() != null && line.unitsPerCarton() != null && line.unitsPerCarton() > 0)
                .toList();
    }

    private Order read(UUID orderId) {
        return orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
    }

    private static void requireContract(Order order) {
        if (!order.paidByContract()) {
            throw new BusinessException(ErrorCode.ORDER_SHIPPING_WAREHOUSE_NOT_ALLOWED, ("Order %s is not of a signed "
                    + "contract: it has no shipping warehouse to choose").formatted(order.orderNumber()));
        }
    }
}
