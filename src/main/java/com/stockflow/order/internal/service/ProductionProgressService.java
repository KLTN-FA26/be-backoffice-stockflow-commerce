package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.ResponsibleKind;
import com.stockflow.customer.api.ResponsibleSales;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.DelayAlertType;
import com.stockflow.order.internal.domain.ReprintReason;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.repository.ProductionProgressQueries;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * "Tiến độ đơn của khách" (role screens G-1; QUYET-DINH B6): for each delivery batch an order of a contract still has to
 * deliver, where it stands - its window in force and whether it is late, the cartons each line needs and holds, the
 * production order made for it and how far it came, the print sample waiting for the customer, the open delay alerts.
 * What Sales tell their customers, read for Sales: never who the producer is, nor the slip, the dispatch, the capacity
 * board or the acceptance note - the coordinator's schedule ({@link ProductionScheduleService}) carries those and stays
 * the coordinator's.
 *
 * <p><b>Which rows.</b> One per delivery batch of an order CONFIRMED, AWAITING_STOCK, IN_PRODUCTION, READY_TO_FULFILL,
 * PICKING, PACKED, PARTIALLY_FULFILLED or ON_HOLD whose batch is waiting for stock, ready or on its way. The batch's
 * state is the one the order page shows, worked out by {@link DeliveryBatchService} from the order's holds and
 * shipments (17 §5.5) - asked, not computed again here, so the two screens never disagree. SQL narrows first by
 * everything it can decide (status, customer, order, warehouse, a sample waiting, an open alert); the schedules of the
 * orders left are then read together ({@link DeliveryBatchService#schedules}: a fixed number of statements whatever
 * their number, review T-2), and the rows are sorted and paged here, so {@code totalElements} and {@code orderCount}
 * count every match while the statements stay the same for one matching order or a hundred.</p>
 *
 * <p><b>Who sees what.</b> {@code production-schedule:READ}, back office; a warehouse-bound caller sees the orders
 * shipping from their warehouses, as on the schedule. {@code responsibleToMe}: the customers the caller owns or covers
 * today ({@link SalesReach}, read per request and never cached) - none for a manager who owns or covers none; an empty
 * set answers an empty page without a query. DELIVERY_LATE is an alert of the batch only for a caller who follows delivery
 * ({@code delivery-delay-alerts:READ}), as on {@code GET /api/v1/delay-alerts}.</p>
 */
@Service
@Transactional(readOnly = true)
public class ProductionProgressService {

    /** The most rows a page holds. */
    public static final int MAX_SIZE = 100;

    /** The order statuses whose batches show. */
    static final Set<OrderStatus> FOLLOWED = EnumSet.of(OrderStatus.CONFIRMED, OrderStatus.AWAITING_STOCK,
            OrderStatus.IN_PRODUCTION, OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING, OrderStatus.PACKED,
            OrderStatus.PARTIALLY_FULFILLED, OrderStatus.ON_HOLD);

    /** The batch states that show: still to be delivered. */
    static final Set<DeliveryBatchService.BatchState> SHOWN = EnumSet.of(
            DeliveryBatchService.BatchState.AWAITING_STOCK, DeliveryBatchService.BatchState.READY,
            DeliveryBatchService.BatchState.IN_DELIVERY);

    /** Which rows. */
    public enum View {
        /** Every batch still to be delivered. */
        ALL,
        /** The batches waiting for stock. */
        WAITING_STOCK,
        /** The batches whose production order waits for the customer to answer a print sample. */
        AWAITING_SAMPLE,
        /** The batches with an open delay alert. */
        AT_RISK;

        /** @throws BusinessException {@code VALIDATION_FAILED} for a name that is not a view */
        public static View of(String name) {
            if (name == null || name.isBlank()) {
                return ALL;
            }
            return Arrays.stream(values()).filter(view -> view.name().equals(name.strip())).findFirst()
                    .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED,
                            "view is one of " + Arrays.toString(values()) + ", not " + name));
        }
    }

    /**
     * What is asked.
     *
     * @param responsibleToMe only the customers the caller owns or covers today
     * @param callerId        who asks, for {@code responsibleToMe}
     * @param followsDelivery the caller holds {@code delivery-delay-alerts:READ}: DELIVERY_LATE counts and shows
     */
    public record Query(View view, boolean responsibleToMe, UUID customerId, UUID salesOrderId, int page, int size,
                        UUID callerId, boolean followsDelivery) {
    }

    /** A line of a batch: its cartons and how many are held for it (picked ones counted). */
    public record Line(UUID orderLineId, String sku, int cartons, int heldCartons) {
    }

    /** The production order made for a batch, without its producer. */
    public record ProductionOrderProgress(UUID id, String code, String status, LocalDate needByDate,
                                          LocalDate expectedCompletionDate, int cartons, int receivedCartons) {
    }

    /**
     * The print sample round that waits for the customer's answer, and the contract's free rounds against those
     * counted (14 BR-18): past them is a warning to pass on, never a refusal.
     */
    public record SampleRoundWaiting(int roundNo, Instant openedAt, int freeRounds, int countedRounds,
                                     boolean freeRoundsExceeded) {
    }

    /**
     * A photo or video of a print sample round, as the sample rounds read lists it
     * ({@code GET /api/v1/production-orders/{productionOrderId}/sample-rounds}): its bytes through that read's
     * {@code .../sample-rounds/{roundId}/media/{id}/view-url}, signed on demand - never a link in this list.
     */
    public record SampleMedia(UUID id, String fileName, String contentType, long sizeBytes, boolean video,
                              Instant uploadedAt) {
    }

    /**
     * The latest print sample round of the batch's production order, waiting or answered (KE-HOACH §2.4: Sales keep
     * the sample's photos and the customer's answer in view), as the sample rounds read shows it to Sales.
     *
     * @param state                WAITING for the customer, APPROVED, or REPRINT_REQUESTED
     * @param physicalSampleSentOn the day a physical sample went to the customer; null when none did
     * @param answeredAt           when the customer answered; null while it waits
     * @param customerNote         the customer's note with the answer; null while it waits or when they wrote none
     * @param media                its photos and videos, oldest first
     */
    public record LatestSampleRound(UUID id, int roundNo, String state, Instant openedAt,
                                    LocalDate physicalSampleSentOn, Instant answeredAt, String customerNote,
                                    List<SampleMedia> media) {
    }

    /** An open delay alert of the batch, since when. */
    public record Alert(String type, Instant since) {
    }

    /**
     * A delivery batch of an order and where it stands.
     *
     * @param salesOwnerId the customer's working owner (OWNER or COVER in {@link ResponsibleSales}); null when it has
     *                     none - not assigned, or its owner no longer works
     * @param windowStart  the window in force (17 BR-28), with {@code windowEnd}
     * @param late         DELIVERY_LATE: its window ended and not all of it was handed over
     * @param productionOrder null when none was made for it
     * @param sampleRound  null unless a print sample waits for the customer
     * @param latestSampleRound the latest print sample round of its production order, waiting or answered, with its
     *                     photos and the customer's note; null when no round was opened
     */
    public record ProgressRow(UUID orderId, String orderNumber, String orderStatus, UUID customerId,
                              String customerCode, String customerName, UUID salesOwnerId, String salesOwnerName,
                              UUID batchId, int batchSeq, LocalDate windowStart, LocalDate windowEnd,
                              String batchState, boolean late, UUID shippingWarehouseId, String shippingWarehouseName,
                              List<Line> lines, ProductionOrderProgress productionOrder,
                              SampleRoundWaiting sampleRound, List<Alert> alerts,
                              LatestSampleRound latestSampleRound) {
    }

    /**
     * A page of rows, and how many distinct orders all the matching rows belong to - what a "orders at risk" count
     * shows, two batches of one order counted once.
     */
    public record Progress(PageResponse<ProgressRow> rows, long orderCount) {
    }

    /** A batch that matched, before the page's labels are read. */
    private record Match(ProductionProgressQueries.Candidate order, DeliveryBatchService.BatchView batch) {
    }

    private final ProductionProgressQueries queries;
    private final DeliveryBatchService batches;
    private final SalesReach reach;
    private final CustomerService customers;
    private final ResponsibleSales responsible;
    private final IdentityService identities;
    private final WarehouseDirectory warehouses;
    private final Clock clock;

    ProductionProgressService(ProductionProgressQueries queries, DeliveryBatchService batches, SalesReach reach,
                              CustomerService customers, ResponsibleSales responsible, IdentityService identities,
                              WarehouseDirectory warehouses, Clock clock) {
        this.queries = queries;
        this.batches = batches;
        this.reach = reach;
        this.customers = customers;
        this.responsible = responsible;
        this.identities = identities;
        this.warehouses = warehouses;
        this.clock = clock;
    }

    /**
     * @throws BusinessException {@code VALIDATION_FAILED} for a page below 0 or a size outside 1..{@value #MAX_SIZE}
     */
    public Progress progress(Query query) {
        if (query.page() < 0 || query.size() < 1 || query.size() > MAX_SIZE) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "page is at least 0 and size between 1 and " + MAX_SIZE);
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        Set<UUID> customersIn = null;
        if (query.responsibleToMe()) {
            customersIn = reach.reachOf(query.callerId(), today).responsible();
        }
        Set<UUID> warehousesIn = WarehouseScope.restriction().map(AssignedWarehouses::ids).map(Set::copyOf)
                .orElse(null);
        if (customersIn != null && customersIn.isEmpty() || warehousesIn != null && warehousesIn.isEmpty()) {
            // Nobody's orders to show: never read as "no restriction".
            return new Progress(PageResponse.empty(query.page(), query.size()), 0);
        }
        List<String> alertTypes = alertTypes(query.followsDelivery());
        List<ProductionProgressQueries.Candidate> candidates = queries.candidates(new ProductionProgressQueries.Narrowing(
                FOLLOWED.stream().map(Enum::name).toList(), customersIn, query.customerId(), query.salesOrderId(),
                warehousesIn, query.view() == View.AWAITING_SAMPLE,
                query.view() == View.AT_RISK ? alertTypes : null));

        List<Match> matches = matches(candidates, query.view());
        // The row changed last first (SORT-COL-0303), whatever the view; one order's batches by number.
        matches.sort(Comparator.comparing((Match m) -> m.order().touchedAt()).reversed()
                .thenComparing(m -> m.order().orderId(), Comparator.reverseOrder())
                .thenComparingInt(m -> m.batch().seq()));
        long orderCount = matches.stream().map(m -> m.order().orderId()).distinct().count();
        int from = (int) Math.min((long) query.page() * query.size(), matches.size());
        List<Match> page = matches.subList(from, Math.min(from + query.size(), matches.size()));
        return new Progress(PageResponse.of(rows(page, alertTypes, today), query.page(), query.size(),
                matches.size()), orderCount);
    }

    /** The types of alert a row carries and AT_RISK counts. */
    private static List<String> alertTypes(boolean followsDelivery) {
        return Arrays.stream(DelayAlertType.values())
                .filter(type -> followsDelivery || type != DelayAlertType.DELIVERY_LATE).map(Enum::name).toList();
    }

    /** The candidates whose batch is in a state that shows, the schedules of all their orders read together. */
    private List<Match> matches(List<ProductionProgressQueries.Candidate> candidates, View view) {
        Map<UUID, List<ProductionProgressQueries.Candidate>> byOrder = new LinkedHashMap<>();
        candidates.forEach(c -> byOrder.computeIfAbsent(c.orderId(), id -> new ArrayList<>()).add(c));
        Map<UUID, DeliveryBatchService.Schedule> schedules = batches.schedules(byOrder.keySet());
        List<Match> matches = new ArrayList<>();
        byOrder.forEach((orderId, ofOrder) -> {
            Map<UUID, ProductionProgressQueries.Candidate> byBatch = new HashMap<>();
            ofOrder.forEach(c -> byBatch.put(c.batchId(), c));
            DeliveryBatchService.Schedule schedule = schedules.get(orderId);
            for (DeliveryBatchService.BatchView batch : schedule == null ? List.<DeliveryBatchService.BatchView>of()
                    : schedule.batches()) {
                ProductionProgressQueries.Candidate candidate = byBatch.get(batch.batchId());
                if (candidate == null || !SHOWN.contains(batch.state())) {
                    continue;
                }
                if (view == View.WAITING_STOCK && batch.state() != DeliveryBatchService.BatchState.AWAITING_STOCK) {
                    continue;
                }
                matches.add(new Match(candidate, batch));
            }
        });
        return matches;
    }

    /** The page's rows, with their labels and production read once for the page. */
    private List<ProgressRow> rows(List<Match> page, List<String> alertTypes, LocalDate today) {
        if (page.isEmpty()) {
            return List.of();
        }
        Set<UUID> batchIds = new HashSet<>();
        Set<UUID> customerIds = new HashSet<>();
        Set<UUID> warehouseIds = new HashSet<>();
        page.forEach(m -> {
            batchIds.add(m.batch().batchId());
            if (m.order().customerId() != null) {
                customerIds.add(m.order().customerId());
            }
            if (m.order().shippingWarehouseId() != null) {
                warehouseIds.add(m.order().shippingWarehouseId());
            }
        });
        Map<UUID, ProductionProgressQueries.BatchProduction> production = new HashMap<>();
        queries.productionOf(batchIds).forEach(p -> production.put(p.batchId(), p));
        Map<UUID, List<ProductionProgressQueries.Round>> rounds = new HashMap<>();
        queries.roundsOf(production.values().stream().map(ProductionProgressQueries.BatchProduction::productionOrderId)
                .toList()).forEach(r -> rounds.computeIfAbsent(r.productionOrderId(), id -> new ArrayList<>()).add(r));
        Map<UUID, ProductionProgressQueries.Round> latest = new HashMap<>();
        rounds.forEach((productionOrderId, ofOrder) -> latest.put(productionOrderId, ofOrder.stream()
                .max(Comparator.comparingInt(ProductionProgressQueries.Round::roundNo)).orElseThrow()));
        Map<UUID, List<SampleMedia>> media = new HashMap<>();
        queries.mediaOf(latest.values().stream().map(ProductionProgressQueries.Round::id).toList())
                .forEach(m -> media.computeIfAbsent(m.roundId(), id -> new ArrayList<>()).add(new SampleMedia(m.id(),
                        m.fileName(), m.contentType(), m.sizeBytes(), m.contentType().startsWith("video/"),
                        m.uploadedAt())));
        Map<UUID, List<Alert>> alerts = new HashMap<>();
        queries.openAlertsOf(batchIds, alertTypes).forEach(a -> alerts.computeIfAbsent(a.batchId(),
                id -> new ArrayList<>()).add(new Alert(a.type(), a.since())));
        Map<UUID, CustomerLabel> labels = customerIds.isEmpty() ? Map.of() : customers.labels(customerIds);
        Map<UUID, UUID> owners = owners(customerIds, today);
        Map<UUID, String> names = owners.isEmpty() ? Map.of() : identities.displayNames(Set.copyOf(owners.values()));
        Map<UUID, String> warehouseNames = warehouseNames(warehouseIds);

        List<ProgressRow> rows = new ArrayList<>();
        for (Match match : page) {
            ProductionProgressQueries.Candidate order = match.order();
            DeliveryBatchService.BatchView batch = match.batch();
            CustomerLabel customer = order.customerId() == null ? null : labels.get(order.customerId());
            UUID owner = order.customerId() == null ? null : owners.get(order.customerId());
            ProductionProgressQueries.BatchProduction made = production.get(batch.batchId());
            rows.add(new ProgressRow(order.orderId(), order.orderNumber(), order.orderStatus(), order.customerId(),
                    customer == null ? null : customer.code(), customer == null ? null : customer.name(), owner,
                    owner == null ? null : names.get(owner), batch.batchId(), batch.seq(), batch.windowStart(),
                    batch.windowEnd(), batch.state().name(), batch.late(), order.shippingWarehouseId(),
                    order.shippingWarehouseId() == null ? null : warehouseNames.get(order.shippingWarehouseId()),
                    batch.lines().stream().map(l -> new Line(l.orderLineId(), l.sku(), l.cartons(), l.heldCartons()))
                            .toList(),
                    made == null ? null : new ProductionOrderProgress(made.productionOrderId(), made.code(),
                            made.status(), made.needByDate(), made.expectedCompletionDate(), made.cartons(),
                            made.receivedCartons()),
                    made == null ? null : waiting(made, rounds.getOrDefault(made.productionOrderId(), List.of())),
                    List.copyOf(alerts.getOrDefault(batch.batchId(), List.of())),
                    made == null ? null : latestRound(latest.get(made.productionOrderId()), media)));
        }
        return rows;
    }

    /**
     * The round waiting for the customer: the latest, unanswered, of a production order SAMPLE_PENDING
     * ({@code SampleRounds.waiting}); with the rounds counted as {@code SampleRound.counted} counts them - round 1 and
     * every reprint the customer asked for, never a print defect (14 BR-18).
     */
    static SampleRoundWaiting waiting(ProductionProgressQueries.BatchProduction made,
                                      List<ProductionProgressQueries.Round> rounds) {
        if (!"SAMPLE_PENDING".equals(made.status()) || rounds.isEmpty()) {
            return null;
        }
        ProductionProgressQueries.Round latest = rounds.stream()
                .max(Comparator.comparingInt(ProductionProgressQueries.Round::roundNo)).orElseThrow();
        if (latest.result() != null) {
            return null;
        }
        int counted = (int) rounds.stream().filter(r -> r.roundNo() == 1
                || r.reprintReason() != null && ReprintReason.valueOf(r.reprintReason()).counted()).count();
        int free = made.freeSampleRounds() == null ? 0 : made.freeSampleRounds();
        return new SampleRoundWaiting(latest.roundNo(), latest.openedAt(), free, counted,
                made.freeSampleRounds() != null && counted > free);
    }

    /** The round as the row shows it; null for none. */
    private static LatestSampleRound latestRound(ProductionProgressQueries.Round round,
                                                 Map<UUID, List<SampleMedia>> media) {
        if (round == null) {
            return null;
        }
        return new LatestSampleRound(round.id(), round.roundNo(), round.result() == null ? "WAITING" : round.result(),
                round.openedAt(), round.physicalSampleSentOn(), round.answeredAt(), round.customerNote(),
                List.copyOf(media.getOrDefault(round.id(), List.of())));
    }

    /** The working owner of each customer that has one: the owner, whether or not a cover acts today. */
    private Map<UUID, UUID> owners(Collection<UUID> customerIds, LocalDate today) {
        if (customerIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> owners = new HashMap<>();
        responsible.responsibleFor(customerIds, today).forEach((customerId, who) -> {
            if (who.kind() != ResponsibleKind.MANAGERS && who.ownerId() != null) {
                owners.put(customerId, who.ownerId());
            }
        });
        return owners;
    }

    /** The names of the page's shipping warehouses: the active ones in one read, any other by itself. */
    private Map<UUID, String> warehouseNames(Set<UUID> warehouseIds) {
        if (warehouseIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> names = new HashMap<>();
        warehouses.active().stream().filter(w -> warehouseIds.contains(w.id()))
                .forEach(w -> names.put(w.id(), w.name()));
        warehouseIds.stream().filter(id -> !names.containsKey(id))
                .forEach(id -> warehouses.find(id).map(WarehouseDirectory.Warehouse::name)
                        .ifPresent(name -> names.put(id, name)));
        return names;
    }
}
