package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderStatusChange;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.CreditChecks;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ReturnRequest;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.SalesContractStatus;
import com.stockflow.order.internal.repository.DeliveredAndReturnedUnits;
import com.stockflow.order.internal.repository.OrderSearchRepository;
import com.stockflow.payment.api.InstallmentProgress;
import com.stockflow.payment.api.PaymentService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link CustomerOrders}: the list and the detail a customer sees of their own orders.
 *
 * <p>Read-only and applies no scope of its own: the customer id is the one the controller resolved from
 * the sign-in, and every query and lookup here is narrowed by it. The mapping rules are static so they
 * can be tested without a database.</p>
 */
@Service
@Transactional(readOnly = true)
class CustomerOrdersService implements CustomerOrders {

    /** The days a customer filters by are Saigon days, as in {@code OrderServiceImpl}. */
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private static final SortWhitelist SORT = SortWhitelist.of("placedAt", "orderNumber", "totalAmount")
            .withDefaultUpdated();

    /**
     * Statuses from which the goods are released to the warehouse or beyond. Printing is done outside the system before
     * the goods are received (kltn-docs 07/11), so a released order's print lines are made.
     */
    private static final Set<OrderStatus> PAST_PRODUCTION = EnumSet.of(OrderStatus.READY_TO_FULFILL,
            OrderStatus.PICKING, OrderStatus.PARTIALLY_FULFILLED, OrderStatus.PACKED, OrderStatus.SHIPPED,
            OrderStatus.DELIVERY_FAILED, OrderStatus.DELIVERED, OrderStatus.RETURN_REQUESTED, OrderStatus.RETURNED,
            OrderStatus.REFUNDED, OrderStatus.PARTIALLY_REFUNDED, OrderStatus.COMPLETED, OrderStatus.CLOSED);

    static final String AWAITING_CREDIT_APPROVAL = "AWAITING_CREDIT_APPROVAL";
    static final String UNDER_REVIEW = "UNDER_REVIEW";
    /** Redelivery spec §5.5: goods of a failed delivery are back and wait for the customer's choice. */
    static final String AWAITING_DELIVERY_DECISION = "AWAITING_DELIVERY_DECISION";

    private final OrderSearchRepository search;
    private final OrderService orders;
    private final CreditChecks creditChecks;
    private final CancellationRequestRepository cancellationRequests;
    private final OrderRepository orderRepository;
    private final ReturnAllowances returnAllowances;
    private final DeliveredAndReturnedUnits deliveredAndReturned;
    private final Clock clock;
    private final LineNames lineNames;
    private final SkuDesigns skuDesigns;

    /** AC: when the address last changed after signing, for the customer's note and appendix link. */
    private final ShippingAddressChanges addressChanges;
    private final DeliveryFailureCases deliveryFailures;
    private final FailedDeliveryReplyDays replyDays;
    private DeliveryBatchService batches;
    private final PaymentService payments;
    private final SalesContractRepository salesContracts;

    CustomerOrdersService(OrderSearchRepository search, OrderService orders, CreditChecks creditChecks,
                          CancellationRequestRepository cancellationRequests,
                          OrderRepository orderRepository, ReturnAllowances returnAllowances,
                          DeliveredAndReturnedUnits deliveredAndReturned, Clock clock, LineNames lineNames,
                          SkuDesigns skuDesigns, ShippingAddressChanges addressChanges,
                          DeliveryFailureCases deliveryFailures,
                          FailedDeliveryReplyDays replyDays, PaymentService payments,
                          SalesContractRepository salesContracts) {
        this.payments = payments;
        this.salesContracts = salesContracts;
        this.deliveryFailures = deliveryFailures;
        this.replyDays = replyDays;
        this.addressChanges = addressChanges;
        this.skuDesigns = skuDesigns;
        this.lineNames = lineNames;
        this.cancellationRequests = cancellationRequests;
        this.orderRepository = orderRepository;
        this.returnAllowances = returnAllowances;
        this.deliveredAndReturned = deliveredAndReturned;
        this.clock = clock;
        this.search = search;
        this.orders = orders;
        this.creditChecks = creditChecks;
    }

    @Override
    public PageResponse<Card> myOrders(UUID customerId, Query query) {
        if (query.placedFrom() != null && query.placedTo() != null && query.placedTo().isBefore(query.placedFrom())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "placedTo is before placedFrom");
        }
        List<OrderStatus> shown = visible(query.statuses());
        // Audit C1: a DRAFT the customer reads is one whose contract they were sent and that is being redrawn.
        boolean reopened = query.statuses() == null || query.statuses().isEmpty()
                || query.statuses().contains(OrderStatus.DRAFT);
        var criteria = new OrderSearchRepository.Criteria(query.search(), shown, customerId,
                query.placedFrom() == null ? null : query.placedFrom().atStartOfDay(BUSINESS_ZONE).toInstant(),
                query.placedTo() == null ? null : query.placedTo().plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant(),
                null, null, null, false, reopened);
        var page = search.search(criteria, Pages.of(query.page(), query.size(), SORT.parse(query.sort())));
        List<UUID> ids = page.getContent().stream().map(OrderSummary::orderId).toList();
        Map<UUID, Integer> lineCounts = search.lineCounts(ids);
        Map<UUID, String> firstItems = firstItemNames(search.firstLineSkus(ids));
        // A row carries no shipments: whether a partly fulfilled order has handed anything over is asked for those only.
        Set<UUID> handedOver = search.withShipments(page.getContent().stream()
                .filter(row -> row.status() == OrderStatus.PARTIALLY_FULFILLED).map(OrderSummary::orderId).toList());
        // BE-35 (F-2): whether the order is partly returned is asked, in one statement for the page, only for the rows
        // it can change - ended in a return, or partly fulfilled (a carrier's return beside a delivery).
        Map<UUID, DeliveredAndReturnedUnits.Units> units = deliveredAndReturned.of(page.getContent().stream()
                .filter(row -> mayBePartlyReturned(row.status(), row.lifecycle())).map(OrderSummary::orderId)
                .toList());
        var requests = cancellationRequests.latestStatuses(ids);
        var progress = payments.installmentProgress(ids);
        var contracts = salesContracts.findLiveByOrderIds(ids);
        return Pages.toResponse(page, row -> {
            boolean kept = partlyReturned(row.status(), row.lifecycle(),
                    units.getOrDefault(row.orderId(), DeliveredAndReturnedUnits.Units.NONE));
            var paid = progress.getOrDefault(row.orderId(), InstallmentProgress.EMPTY);
            var contract = contracts.get(row.orderId());
            String contractStatus = contract == null ? null
                    : contract.status() == SalesContractStatus.DRAFT
                    ? (contract.revision() > 1 ? "CHANGES_REQUESTED" : null) : contract.status().name();
            return new Card(row.orderId(), row.orderNumber(), row.status(),
                    statusGroup(row.status(), row.lifecycle(), kept), row.total().amount(),
                    row.total().currency().getCurrencyCode(), row.placedAt(),
                    lineCounts.getOrDefault(row.orderId(), 0),
                    rowDeliveryState(row.status(), row.lifecycle(), handedOver.contains(row.orderId()), kept),
                    requests.containsKey(row.orderId()) ? requests.get(row.orderId()).name() : null,
                    firstItems.get(row.orderId()), contractStatus, paid.installmentsPaid(), paid.installmentsTotal(),
                    paid.nextDueDate(), paid.nextDueAmount());
        });
    }

    /**
     * Each order's first item named as a quote row names it ({@code QuoteService} summaries): the design its SKU was made
     * to, else its product and variant (G3, flow audit 2026-12-03 round 3: a customer does not know their SKU codes),
     * else the SKU. One read of the designs and one of the names for the whole page, whatever its size.
     */
    private Map<UUID, String> firstItemNames(Map<UUID, String> firstSkus) {
        if (firstSkus.isEmpty()) {
            return Map.of();
        }
        Map<String, SkuDesign> designs = skuDesigns.ofSkus(firstSkus.values().stream()
                .distinct().toList());
        Map<String, LineNames.Names> skuNames = lineNames.of(firstSkus.values());
        Map<UUID, String> names = new HashMap<>();
        firstSkus.forEach((orderId, sku) -> {
            SkuDesign design = designs.get(sku);
            names.put(orderId, design != null && design.name() != null ? design.name()
                    : QuoteService.itemName(skuNames, sku));
        });
        return names;
    }

    @Override
    public Detail myOrder(UUID customerId, UUID orderId) {
        OrderSummary summary = orders.findById(orderId)
                .filter(order -> customerId.equals(order.customerId()))
                // 17 §5.2: a DRAFT order - its contract still being drawn up - is not the customer's to see; one whose
                // contract they were sent and that is being redrawn is (audit C1), as CONTRACT_UPDATING.
                .filter(order -> order.status() != OrderStatus.DRAFT || contractReopened(order.orderId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        // What each SKU is called, for the whole order at once: the customer does not know their SKUs by code.
        Map<String, LineNames.Names> names = lineNames.of(summary.lines().stream()
                .map(OrderSummary.LineSummary::sku).toList());
        List<Line> lines = summary.lines().stream()
                .map(line -> {
                    LineNames.Names named = LineNames.of(names, line.sku());
                    return new Line(line.lineId(), line.sku(), line.quantity(), line.unitPrice().amount(),
                            line.lineTotal().amount(), line.designSnapshotId(), production(line, summary.status()),
                            line.cartons(), line.unitsPerCarton(), line.taxRate(),
                            line.taxAmount() == null ? null : line.taxAmount().amount(), named.productName(),
                            named.variantName());
                })
                .toList();
        Optional<CreditChecks.Check> latestCheck = summary.status() == OrderStatus.ON_HOLD
                ? creditChecks.latest(orderId)
                : Optional.empty();
        boolean kept = partlyReturned(summary);
        return new Detail(summary.orderId(), summary.orderNumber(), summary.status(),
                statusGroup(summary.status(), summary.lifecycle(), kept),
                holdReasonPublic(summary.status(), summary.lifecycle() == null ? null
                        : summary.lifecycle().holdReason(), latestCheck), summary.total().amount(),
                summary.total().currency().getCurrencyCode(), summary.placedAt(), summary.shippingAddress(),
                lines, timeline(summary, orders.history(orderId), kept),
                deliveryState(summary.status(), summary.lifecycle(), kept), allowedActions(summary),
                cancellationRequests.latestOf(orderId)
                        .map(r -> new CancellationRequestView(r.status().name(), r.reasonCode(), r.note(),
                                r.requestedAt(), r.decidedAt(), r.decisionNote()))
                        .orElse(null),
                shipments(summary, claimable(summary)), charges(summary),
                addressChanges.signedChanges(orderId).stream().map(ShippingAddressChanges.SignedChange::changedAt)
                        .max(Instant::compareTo).orElse(null),
                deliveryFailures(orderId));
    }

    /**
     * Redelivery spec §5.5: the order's shipments that came back, as the customer reads them - whether the shop waits
     * for their choice, and until when. Read only for an order that has any: most never do.
     */
    private List<DeliveryFailure> deliveryFailures(UUID orderId) {
        List<DeliveryFailureCase> ofOrder = deliveryFailures.ofOrder(orderId);
        if (ofOrder.isEmpty()) {
            return List.of();
        }
        Order order = orderRepository
                .findById(new OrderId(orderId)).orElse(null);
        FailedDeliveryReplyDays.ReplyDays days = replyDays.of(orderId);
        return ofOrder.stream().map(failure -> {
            // As the back office reads it (DeliveryFailureService): the goods on their way back, or owed again.
            // P7a: a GT case waits from the failure on, its goods back or not.
            boolean awaiting = failure.undecided() || failure.legacy()
                    && failure.status() == DeliveryFailureCase.Status.OPEN
                    && order != null && (order.owesUnitsOf(failure.failedShipmentId()) || order.shipments().stream()
                            .anyMatch(s -> s.id().equals(failure.failedShipmentId()) && s.awaitingReturnReceipt()));
            // Review A5: the customer did not cancel a return the system recorded and settled as the carrier's
            // (closure RECORDED_ON_RETURN, or a stray record of goods owed to nobody) - it reads RETURNED.
            boolean recordedOnly = failure.status() == DeliveryFailureCase.Status.OPEN
                    && !awaiting || failure.status()
                    == DeliveryFailureCase.Status.CANCELLED
                    && DeliveryFailureService.systemClosureNote().equals(failure.decisionNote());
            String state = recordedOnly ? "RETURNED" : switch (failure.status()) {
                case OPEN -> "AWAITING_DECISION";
                case AWAITING_CUSTOMER -> "AWAITING_CUSTOMER";
                case REDELIVERY -> "REDELIVERY_SCHEDULED";
                case REDELIVERED -> "REDELIVERED";
                case CANCELLED -> "CANCELLED";
            };
            // Redelivery spec PR 2 (§5.5): how the goods come again and what the trip costs - never the note, the
            // staff or the cause Sales recorded.
            var terms = failure.redelivery();
            // Review round 2 N8, round 3 m-4: a fee is shown only once it is owed (CHARGED) - never one waiting for the
            // trip's outcome or the cause Sales record, nor one dropped.
            // A GT case's fee is the one the Accountant entered on its redelivery decision, owed from that entry (owner
            // decision 18/12/2026, 15 BR-35) - none before it, for 0, or once Sales' withdrawal cancelled it; the
            // case's own terms keep 0.
            boolean owed = failure.legacy() && terms != null && failure.redeliveryFeeCharged();
            var entered = failure.owedRedeliveryFee();
            Integer seq = terms == null || terms.travelsWithBatchId() == null || order == null || batches == null
                    ? null : batches.batch(order, terms.travelsWithBatchId())
                    .map(DeliveryBatch::seq).orElse(null);
            java.time.Instant gtDue = failure.replyDueOn() == null ? null : failure.replyDueOn().plusDays(1)
                    .atStartOfDay(com.stockflow.common.domain.BusinessCalendar.ZONE).toInstant();
            return new DeliveryFailure(failure.shipmentId(), state,
                    !failure.legacy() ? (failure.status() == DeliveryFailureCase.Status.OPEN ? gtDue : null)
                    : awaiting && failure.replyPeriodFrom() != null ? days.dueAt(failure.replyPeriodFrom()) : null,
                    terms == null ? null : terms.mode().name(), seq,
                    owed ? terms.feeNet()
                            : entered.map(com.stockflow.order.internal.domain.DeliveryFailureDecision::feeNet).orElse(null),
                    owed ? terms.feeTax()
                            : entered.map(com.stockflow.order.internal.domain.DeliveryFailureDecision::feeTax).orElse(null),
                    failure.redeliveryShipmentId(),
                    // P7a: never the fault Sales found nor their basis (16 BR-07).
                    order == null ? null : order.shipments().stream()
                            .filter(s -> s.id().equals(failure.failedShipmentId())).findFirst()
                            .map(s -> s.carriage() == null ? null : s.carriage().shipmentCode()).orElse(null),
                    order == null || batches == null ? null : batches.batch(order, failure.deliveryBatchId())
                            .map(DeliveryBatch::seq).orElse(null),
                    failure.decisionInForce().map(d -> d.kind().name()).orElse(null), failure.replyDueOn());
        }).toList();
    }

    /**
     * Redelivery spec PR 2: which batch a redelivery rides with, for the customer's page. By setter, so the constructor
     * every module test builds stays as it was; absent, the seq is simply not shown.
     */
    @Autowired(required = false)
    void batches(DeliveryBatchService batches) {
        this.batches = batches;
    }

    /**
     * Whether the order is partly returned, read - by the same statement a list page uses, so a row and the detail
     * cannot disagree - only for an order it can be true of.
     */
    private boolean partlyReturned(OrderSummary summary) {
        if (!mayBePartlyReturned(summary.status(), summary.lifecycle())) {
            return false;
        }
        return partlyReturned(summary.status(), summary.lifecycle(), deliveredAndReturned.of(List.of(summary.orderId()))
                .getOrDefault(summary.orderId(), DeliveredAndReturnedUnits.Units.NONE));
    }

    /** The orders {@link #partlyReturned(OrderStatus, OrderSummary.Lifecycle, DeliveredAndReturnedUnits.Units)} reads. */
    static boolean mayBePartlyReturned(OrderStatus status, OrderSummary.Lifecycle lifecycle) {
        return status == OrderStatus.PARTIALLY_FULFILLED || endedInReturn(status, lifecycle);
    }

    /**
     * BE-35 (contract F-2): PARTIALLY_RETURNED rather than RETURNED or "preparing" - an order that ended in a return
     * while the customer kept goods ({@link #keptGoods}), or one partly fulfilled whose deliveries are over, some
     * delivered and the others brought back by the carrier or lost ({@link #backFromCarrierInPart}). The storefront
     * says "delivered in part, the rest back at the warehouse".
     */
    static boolean partlyReturned(OrderStatus status, OrderSummary.Lifecycle lifecycle,
                                  DeliveredAndReturnedUnits.Units units) {
        if (status == OrderStatus.PARTIALLY_FULFILLED) {
            return backFromCarrierInPart(units);
        }
        return endedInReturn(status, lifecycle) && keptGoods(units);
    }

    /**
     * A partly fulfilled order whose deliveries are over (RTM-RETURNED-PARTIAL): a shipment delivered, another brought
     * back by the carrier or closed as lost, none still with the carrier or still to be decided, and nothing left to
     * ship. It waits for its refund (then PARTIALLY_REFUNDED), or - nothing made refundable - for its closing (WF-05
     * BE-45); nothing of it is being prepared any more. An order still
     * shipping its rest stays "preparing".
     */
    static boolean backFromCarrierInPart(DeliveredAndReturnedUnits.Units units) {
        return units.deliveredShipments() > 0 && units.undeliveredShipments() > 0 && units.openShipments() == 0
                && units.outstandingUnits() <= 0;
    }

    /**
     * BE-35 (contract F-2): the customer kept goods when a shipment of the order was delivered and the delivered
     * shipments carried more units than came back on the order's returns. A shipment the carrier brought back is never
     * kept - it is not DELIVERED - and its units are not a return's: an order whose every shipment came back from the
     * carrier kept nothing, while one that kept a delivered shipment and saw another brought back kept goods. An order
     * that left as a whole before shipments were recorded has no DELIVERED shipment and reads as before: kept nothing.
     */
    static boolean keptGoods(DeliveredAndReturnedUnits.Units units) {
        return units.deliveredShipments() > 0 && units.deliveredUnits() > units.returnedUnits();
    }

    /**
     * The orders whose customer view depends on what came back: returned or settled by a return (RETURNED, REFUNDED,
     * PARTIALLY_REFUNDED), or closed without ever completing - closed after such a settlement. {@code lifecycle} null
     * reads a CLOSED order as completed, as {@link #statusGroup(OrderStatus, OrderSummary.Lifecycle, boolean)} does.
     */
    static boolean endedInReturn(OrderStatus status, OrderSummary.Lifecycle lifecycle) {
        return switch (status) {
            case RETURNED, REFUNDED, PARTIALLY_REFUNDED -> true;
            case CLOSED -> lifecycle != null && lifecycle.completedAt() == null;
            default -> false;
        };
    }

    /**
     * What each shipment's lines may still be claimed for. Read only for an order that shows a shipment: the aggregate
     * (two statements) and what its returns claim (one, for every shipment and line at once) are not worth reading for
     * an order nothing of which has left.
     */
    private ReturnRequest.Claimable claimable(OrderSummary summary) {
        if (shipments(summary, ReturnRequest.Claimable.NONE).isEmpty()) {
            return ReturnRequest.Claimable.NONE;
        }
        return orderRepository.findById(new OrderId(summary.orderId()))
                .map(order -> returnAllowances.claimable(order, clock.instant()))
                .orElse(ReturnRequest.Claimable.NONE);
    }

    /**
     * G4-2a (09 BR-05): the shipments handed over, oldest first, with nothing internal - no actor, note or money. An
     * order whose goods left as a whole, with no shipment recorded on it (before G4-2a, or a parcel packed before
     * parcels recorded their contents), shows one shipment made from the order's own milestones: no number, carrier or
     * parcel count, because the order never learnt them.
     *
     * <p>Each carries its lines from {@code claimable} (WF-05 TH-1): what it carried and what a return of it may still
     * claim - the made-up shipment the lines of the order as a whole, which is what a return of such an order claims.
     * </p>
     */
    static List<Shipment> shipments(OrderSummary summary, ReturnRequest.Claimable claimable) {
        var lifecycle = summary.lifecycle();
        if (lifecycle == null) {
            return List.of();
        }
        if (lifecycle.shipments().isEmpty()) {
            OrderShipmentStatus whole = wholeOrderShipmentStatus(summary.status());
            return whole == null || lifecycle.shippedAt() == null ? List.of()
                    : List.of(new Shipment(null, null, whole, 0, lifecycle.shippedAt(),
                    whole == OrderShipmentStatus.HANDED_OVER ? null
                            : whole == OrderShipmentStatus.DELIVERED ? lifecycle.deliveredAt()
                            : null,
                    lifecycle.deliveryFailureReason(), lines(claimable.of(null))));
        }
        return lifecycle.shipments().stream()
                .sorted(Comparator.comparing(OrderSummary.Shipment::handedOverAt))
                .map(s -> {
                    var carriage = s.carriage();
                    return new Shipment(s.shipmentId(), carriage == null ? null : carriage.shipmentCode(), s.status(),
                            carriage == null ? 0 : carriage.packageCount(), s.handedOverAt(), s.outcomeAt(),
                            s.failureReason(), lines(claimable.of(s.shipmentId())));
                })
                .toList();
    }

    private static List<ShipmentLine> lines(List<ReturnRequest.ClaimableLine> claimable) {
        return claimable.stream().map(line -> new ShipmentLine(line.orderLineId(), line.sku(), line.quantity(),
                line.returnable())).toList();
    }

    /**
     * G3-2: what the portal may offer, from the same rules the order applies - so the portal stops keeping its own
     * list of cancellable statuses. A customer cancels at once until the order is released; after that, up to the
     * first labelled carton (08 BR-04), asks (one request at a time).
     */
    /**
     * Audit C1: the order went back to DRAFT after the customer was sent its contract - they asked for changes
     * ({@code Order.reopenContract}) or a supplement was applied ({@code reopenContractForAmendment}) - so its live
     * contract is a draft at revision 2 or later: the rule the portal's contract is read by
     * ({@code SalesContractService.portalContract}). A first draft is Sales' work and stays out of sight.
     */
    private boolean contractReopened(UUID orderId) {
        return salesContracts.findLiveByOrderId(orderId)
                .filter(c -> c.status() == SalesContractStatus.DRAFT
                        && c.revision() > 1)
                .isPresent();
    }

    private AllowedActions allowedActions(OrderSummary summary) {
        OrderStatus status = summary.status();
        if (status == OrderStatus.DRAFT) {
            // C1: the contract is being redrawn - the customer answers the next revision, nothing else meanwhile.
            return new AllowedActions(false, false);
        }
        boolean cancel = status.customerMayCancelDirectly();
        var lifecycle = summary.lifecycle();
        boolean packed = lifecycle != null && lifecycle.packedForGood();
        boolean request = !cancel && !packed && status.canTransitionTo(OrderStatus.CANCELLED)
                && !cancellationRequests.hasPending(summary.orderId());
        return new AllowedActions(cancel, request);
    }

    static StatusGroup statusGroup(OrderStatus status) {
        return statusGroup(status, null, false);
    }

    /**
     * The statuses a customer's list may show (17 §5.2): those asked for, or every one, but never DRAFT - an order whose
     * contract is still being drawn up is Sales' work, not yet the customer's.
     */
    private static List<OrderStatus> visible(List<OrderStatus> asked) {
        List<OrderStatus> from = asked == null || asked.isEmpty() ? List.of(OrderStatus.values()) : asked;
        return from.stream().filter(status -> status != OrderStatus.DRAFT).distinct().toList();
    }

    /** As {@link #statusGroup(OrderStatus, OrderSummary.Lifecycle, boolean)} for an order that kept no goods. */
    static StatusGroup statusGroup(OrderStatus status, OrderSummary.Lifecycle lifecycle) {
        return statusGroup(status, lifecycle, false);
    }

    /**
     * {@code lifecycle} tells a CLOSED order that was refunded from one that was completed; null reads as completed.
     * {@code partlyReturned} ({@link #partlyReturned(OrderStatus, OrderSummary.Lifecycle,
     * DeliveredAndReturnedUnits.Units)}) tells an order that ended in a return but left the customer part of its goods
     * from one that came back whole, and a partly fulfilled order whose rest the carrier brought back from one still
     * being prepared (BE-35): PARTIALLY_RETURNED.
     */
    static StatusGroup statusGroup(OrderStatus status, OrderSummary.Lifecycle lifecycle, boolean partlyReturned) {
        StatusGroup returned = partlyReturned ? StatusGroup.PARTIALLY_RETURNED : StatusGroup.RETURNED;
        return switch (status) {
            // A first DRAFT is not the customer's to see (17 §5.2); one they read is a contract being redrawn (C1).
            case DRAFT -> StatusGroup.CONTRACT_UPDATING;
            case PENDING_PAYMENT -> StatusGroup.AWAITING_PAYMENT;
            case PENDING_CONTRACT -> StatusGroup.AWAITING_CONTRACT;
            case ON_HOLD -> StatusGroup.UNDER_REVIEW;
            case CONFIRMED -> StatusGroup.CONFIRMED;
            // 17 §5.2: "Đang chờ hàng".
            case AWAITING_STOCK -> StatusGroup.AWAITING_STOCK;
            case IN_PRODUCTION -> StatusGroup.IN_PRODUCTION;
            case PARTIALLY_FULFILLED -> partlyReturned ? StatusGroup.PARTIALLY_RETURNED : StatusGroup.PREPARING;
            case READY_TO_FULFILL, PICKING, PACKED -> StatusGroup.PREPARING;
            case SHIPPED, DELIVERY_FAILED -> StatusGroup.SHIPPING;
            case DELIVERED, COMPLETED -> StatusGroup.DELIVERED;
            // A return is being decided: the goods are still the customer's, nothing came back yet.
            case RETURN_REQUESTED -> StatusGroup.RETURN_REQUESTED;
            // Closed after a refund (never completed) is a return; closed after completion a delivery.
            case CLOSED -> endedInReturn(status, lifecycle) ? returned : StatusGroup.DELIVERED;
            case CANCELLED -> StatusGroup.CANCELLED;
            case RETURNED, REFUNDED, PARTIALLY_REFUNDED -> returned;
        };
    }

    /** Where an order that left as a whole stands, read as one shipment; null before it left or once cancelled. */
    private static OrderShipmentStatus wholeOrderShipmentStatus(OrderStatus status) {
        return switch (status) {
            case SHIPPED -> OrderShipmentStatus.HANDED_OVER;
            case DELIVERY_FAILED -> OrderShipmentStatus.DELIVERY_FAILED;
            case DELIVERED, RETURN_REQUESTED, COMPLETED, CLOSED -> OrderShipmentStatus.DELIVERED;
            case RETURNED, REFUNDED, PARTIALLY_REFUNDED -> OrderShipmentStatus.RETURNED;
            default -> null;
        };
    }

    static DeliveryState deliveryState(OrderStatus status) {
        return deliveryState(status, null, false);
    }

    /**
     * A list row's delivery state. The row carries no shipments, so a PARTIALLY_FULFILLED order is told by
     * {@code handedOver}: since WF4-PF-STATUS (2026-11-12) the order is partial from its partial completion at the check
     * station, before anything left - not shipped yet; in transit once a part was handed over.
     */
    static DeliveryState rowDeliveryState(OrderStatus status, OrderSummary.Lifecycle lifecycle, boolean handedOver) {
        return rowDeliveryState(status, lifecycle, handedOver, false);
    }

    /** {@link #rowDeliveryState(OrderStatus, OrderSummary.Lifecycle, boolean)}, with {@code partlyReturned}. */
    static DeliveryState rowDeliveryState(OrderStatus status, OrderSummary.Lifecycle lifecycle, boolean handedOver,
                                          boolean partlyReturned) {
        if (status == OrderStatus.PARTIALLY_FULFILLED) {
            return partlyReturned ? DeliveryState.PARTIALLY_RETURNED
                    : handedOver ? DeliveryState.IN_TRANSIT : DeliveryState.NOT_SHIPPED;
        }
        return deliveryState(status, lifecycle, partlyReturned);
    }

    /** As {@link #deliveryState(OrderStatus, OrderSummary.Lifecycle, boolean)} for an order that kept no goods. */
    static DeliveryState deliveryState(OrderStatus status, OrderSummary.Lifecycle lifecycle) {
        return deliveryState(status, lifecycle, false);
    }

    /**
     * Only what staff recorded: a shipped order is in transit until someone records its delivery. With shipments
     * (split, G4-Q3) it sums them up (09 BR-05): partly delivered once one arrived and another has not.
     * {@code lifecycle} may be null: the status alone decides then. With a lifecycle its shipments are all the order
     * has (an order read whole): a PARTIALLY_FULFILLED order with none was completed in part at the check station and
     * nothing of it left yet (WF4-PF-STATUS, 2026-11-12) - not shipped. A list row is read by {@link #rowDeliveryState}.
     * An order that ended in a return is PARTIALLY_RETURNED when the customer kept goods, and so is a partly fulfilled
     * one whose rest the carrier brought back ({@code partlyReturned}, BE-35): RETURNED would tell them the goods they
     * still hold came back, PARTIALLY_DELIVERED that the rest is still coming.
     */
    static DeliveryState deliveryState(OrderStatus status, OrderSummary.Lifecycle lifecycle, boolean partlyReturned) {
        List<OrderSummary.Shipment> shipments = lifecycle == null ? List.of() : lifecycle.shipments();
        boolean anyDelivered = shipments.stream()
                .anyMatch(s -> s.status() == OrderShipmentStatus.DELIVERED);
        boolean anyInTransit = shipments.stream()
                .anyMatch(s -> s.status() == OrderShipmentStatus.HANDED_OVER);
        boolean anyFailed = shipments.stream()
                .anyMatch(s -> s.status() == OrderShipmentStatus.DELIVERY_FAILED);
        // P9 (17 §5.1, §5.2, GT-9, GT-34): a failed delivery leaves the order SHIPPED - nothing of it on its way any more
        // and a shipment failed or brought back, it reads as the failure it is, as a legacy DELIVERY_FAILED order does.
        boolean anyBack = shipments.stream().anyMatch(s -> s.status() == OrderShipmentStatus.DELIVERY_FAILED
                || s.status() == OrderShipmentStatus.RETURNED);
        return switch (status) {
            case SHIPPED -> anyDelivered ? DeliveryState.PARTIALLY_DELIVERED
                    : anyBack && !anyInTransit ? DeliveryState.DELIVERY_FAILED : DeliveryState.IN_TRANSIT;
            case DELIVERY_FAILED -> anyDelivered ? DeliveryState.PARTIALLY_DELIVERED : DeliveryState.DELIVERY_FAILED;
            case PARTIALLY_FULFILLED, PACKED, ON_HOLD -> status == OrderStatus.PARTIALLY_FULFILLED && partlyReturned
                    ? DeliveryState.PARTIALLY_RETURNED
                    : anyDelivered ? DeliveryState.PARTIALLY_DELIVERED
                    : anyInTransit || status == OrderStatus.PARTIALLY_FULFILLED && lifecycle == null
                    ? DeliveryState.IN_TRANSIT
                    : anyFailed ? DeliveryState.DELIVERY_FAILED : DeliveryState.NOT_SHIPPED;
            case DELIVERED, COMPLETED, RETURN_REQUESTED -> DeliveryState.DELIVERED;
            case CLOSED, RETURNED, REFUNDED, PARTIALLY_REFUNDED -> !endedInReturn(status, lifecycle)
                    ? DeliveryState.DELIVERED
                    : partlyReturned ? DeliveryState.PARTIALLY_RETURNED : DeliveryState.RETURNED;
            case DRAFT, PENDING_CONTRACT, PENDING_PAYMENT, CONFIRMED, AWAITING_STOCK, IN_PRODUCTION, READY_TO_FULFILL,
                 PICKING, CANCELLED -> DeliveryState.NOT_SHIPPED;
        };
    }

    /**
     * Where a print line's goods stand, from the order's status alone: printing is done outside the system, so the
     * goods of a released order are made - all of the line's units - and nothing is made before release.
     */
    static Production production(OrderSummary.LineSummary line, OrderStatus orderStatus) {
        if (line.designSnapshotId() == null) {
            return new Production(ProductionState.NOT_REQUIRED, 0);
        }
        if (orderStatus == OrderStatus.CANCELLED) {
            return new Production(ProductionState.CANCELLED, 0);
        }
        if (PAST_PRODUCTION.contains(orderStatus)) {
            return new Production(ProductionState.DONE, line.quantity());
        }
        return new Production(ProductionState.NOT_STARTED, 0);
    }

    /**
     * A customer is told whether the shop is waiting on a credit decision or just looking at the order;
     * the hold's notes and internal reason are never passed on.
     */
    static String holdReasonPublic(OrderStatus status, Optional<CreditChecks.Check> latestCheck) {
        return holdReasonPublic(status, null, latestCheck);
    }

    /**
     * The same, knowing the hold's reason: an order held for goods of a failed delivery waits for the customer's own
     * choice (redelivery spec §5.5), so it says so - the one hold the customer is the next to act on.
     */
    static String holdReasonPublic(OrderStatus status, HoldReason reason,
                                   Optional<CreditChecks.Check> latestCheck) {
        if (status != OrderStatus.ON_HOLD) {
            return null;
        }
        if (reason == HoldReason.DELIVERY_FAILED) {
            return AWAITING_DELIVERY_DECISION;
        }
        boolean awaitingCredit = latestCheck
                .filter(check -> check.outcome() == CreditChecks.Outcome.OVER_LIMIT
                        || check.outcome() == CreditChecks.Outcome.OVERDUE)
                .filter(check -> check.decidedAt() == null)
                .isPresent();
        return awaitingCredit ? AWAITING_CREDIT_APPROVAL : UNDER_REVIEW;
    }

    /** As {@link #timeline(OrderSummary, List, boolean)} for an order that kept no goods. */
    static List<TimelineEntry> timeline(OrderSummary summary, List<OrderStatusChange> history) {
        return timeline(summary, history, false);
    }

    /**
     * Oldest first, from the status history. The history's reason column holds what staff or the
     * customer typed, so only the cancellation's reason <i>code</i> is taken, from the order itself.
     * An order with no history reads as one entry, the status it is in. A step into a return reads with the order's
     * {@code partlyReturned} (BE-35), so the timeline does not call returned what the header calls partly returned; so
     * does the step into PARTIALLY_FULFILLED a carrier's return made (from SHIPPED, or a legacy DELIVERY_FAILED) - not
     * one made while the order was still being prepared.
     */
    static List<TimelineEntry> timeline(OrderSummary summary, List<OrderStatusChange> history,
                                        boolean partlyReturned) {
        List<TimelineEntry> entries = new ArrayList<>();
        for (OrderStatusChange change : history) {
            // A step into DRAFT - the order made from the quote, or its contract withdrawn - is Sales' drafting, not a
            // step the customer reads (17 §5.2).
            if (change.to() == null || change.to() == OrderStatus.DRAFT) {
                continue;
            }
            var reasonCode = change.to() == OrderStatus.CANCELLED && summary.cancellation() != null
                    ? summary.cancellation().reasonCode()
                    : null;
            boolean partly = partlyReturned && (change.to() != OrderStatus.PARTIALLY_FULFILLED
                    || change.from() == OrderStatus.SHIPPED || change.from() == OrderStatus.DELIVERY_FAILED);
            entries.add(new TimelineEntry(change.to(), statusGroup(change.to(), null, partly), change.occurredAt(),
                    reasonCode));
        }
        if (entries.isEmpty()) {
            entries.add(new TimelineEntry(summary.status(), statusGroup(summary.status(), null, partlyReturned),
                    summary.placedAt(), null));
        }
        return List.copyOf(entries);
    }

    /** Before tax, the VAT and the fee lines; an order placed without VAT is all before tax, with no fee lines. */
    private static CustomerOrders.Charges charges(OrderSummary summary) {
        if (summary.charges() == null) {
            return new CustomerOrders.Charges(summary.total().amount(), BigDecimal.ZERO, List.of());
        }
        OrderSummary.Charges charges = summary.charges();
        return new CustomerOrders.Charges(charges.netTotal().amount(), charges.taxTotal().amount(),
                charges.fees() == null ? List.of() : charges.fees().stream()
                        .map(fee -> new CustomerOrders.Fee(fee.kind().name(), fee.sku(), fee.amount().amount(),
                                fee.taxRate(), fee.taxAmount().amount(), fee.cartonSurchargePerCarton(),
                                fee.cartonSurchargeReason(), fee.cartons()))
                        .toList());
    }
}
