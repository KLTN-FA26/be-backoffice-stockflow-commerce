package com.stockflow.order.internal.service;

import com.stockflow.inventory.api.InventoryService;
import com.stockflow.customer.api.CheckoutCustomer;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationOutcome;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.ListOrdersQuery;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatusChange;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.PlaceOrderCommand;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.CancellationRequest;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.SalesFollowUps;
import java.math.BigDecimal;
import com.stockflow.order.internal.repository.OrderSearchRepository;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import java.util.UUID;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.design.api.DesignService;
import com.stockflow.order.internal.entity.OrderHoldJpaEntity;
import com.stockflow.order.internal.entity.OrderRemainderClosureJpaEntity;
import com.stockflow.order.internal.repository.OrderHoldJpaRepository;
import com.stockflow.order.internal.repository.OrderRemainderClosureJpaRepository;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Order orchestration — and <b>the single clearest illustration of what this architecture buys</b>.
 *
 * <h2>Read {@link #cancel} against its distributed equivalent</h2>
 *
 * <p>Checkout, the operation this class was first written around, is gone (team plan 5-2, 4B-10): an order is drawn
 * up from an accepted quote and holds stock once its shipping warehouse is chosen. What it illustrated still holds for
 * every operation here that touches an order and its stock together. In the microservices build placing an order
 * spanned two services and needed all of the following, none of which is business logic:</p>
 * <ol>
 *   <li>write the order row plus an {@code outbox_event} row in one local transaction;</li>
 *   <li>a relay thread polling the outbox and publishing {@code OrderPlaced} to Kafka;</li>
 *   <li>an inventory consumer, made idempotent because Kafka redelivers on any consumer restart;</li>
 *   <li>inventory publishing {@code StockReserved} or {@code StockReservationFailed} back;</li>
 *   <li>an order consumer for both, moving the order forward or cancelling it;</li>
 *   <li>a saga state row, because between (1) and (5) the order sits in a status that exists only
 *       to represent "I have asked and not yet heard back";</li>
 *   <li>a timeout, because (5) may never arrive;</li>
 *   <li>a compensating release, for a reservation that succeeded after the order had already been
 *       cancelled by that timeout.</li>
 * </ol>
 *
 * <p>Roughly 600 lines across two services, four Kafka topics, and a class of bug — the customer
 * paid, the stock was never held — that only shows up under load. Here the same kind of operation is one
 * method, and the failure mode is gone: if anything throws, the transaction rolls back and the order and its
 * stock holds change together or not at all.</p>
 *
 * <h2>What was given up</h2>
 *
 * <p>Order and inventory now deploy together and share a database, so inventory cannot be scaled
 * or released independently, and a runaway query in one module can starve the other's connections.
 * For a five-person team shipping a capstone in one semester that is a trade worth making — and
 * the module boundaries are kept enforceable so the trade can be reversed later, module by module,
 * rather than requiring a rewrite. {@code docs/adr/0005-modular-monolith.md} records the decision
 * in full.</p>
 */
@Service
@Transactional
class OrderServiceImpl implements OrderService, QuotedOrders {

    private static final java.util.ResourceBundle VIETNAMESE = java.util.ResourceBundle.getBundle("i18n.messages",
            java.util.Locale.forLanguageTag("vi"));

    private static final Logger log = LoggerFactory.getLogger(OrderServiceImpl.class);

    /** The days a coordinator filters by are Saigon days: "placed on the 8th" ends at 17:00 UTC. */
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /** {@code ordering.order_hold.reason} of an order over its customer's credit limit (SCRUM-427). */
    static final String CREDIT_HOLD = "CREDIT";

    /** {@code ordering.order_hold.reason} of an order a shipment of which came back (WF-05 fix plan, section 2). */
    static final String DELIVERY_FAILED_HOLD = com.stockflow.order.api.HoldReason.DELIVERY_FAILED.name();

    private static final SortWhitelist LIST_SORT = SortWhitelist.of("orderNumber", "placedAt", "totalAmount", "status")
            .withDefaultUpdated();

    private final OrderRepository repository;
    private final OrderSearchRepository search;
    private final InventoryService inventory;
    private final OrderEventPublisher events;
    private final Clock clock;
    private final DesignService designs;
    private final OrderHoldJpaRepository holds;
    private final CustomerService customers;
    private final CancellationRequestRepository cancellationRequests;
    private final com.stockflow.payment.api.PaymentService paymentService;
    private final com.stockflow.product.api.CustomerSkus customerSkus;
    private final com.stockflow.order.internal.domain.SalesContractRepository contracts;
    private final DeliveryBatchService batches;
    private final com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords;
    private final com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures;
    /** Fulfillment's answer to which units are labelled and not handed over (order :: spi); absent in a module test. */
    private final org.springframework.beans.factory.ObjectProvider<com.stockflow.order.spi.LabelledNotHandedOver> labelled;
    /** Every closure of the rest of an order, one row each (WF4-CLOSE-HIST-SCHEMA). */
    private final OrderRemainderClosureJpaRepository remainderClosures;
    private com.stockflow.order.internal.domain.ReleaseDestinations releaseDestinations;
    /**
     * WF-05 BE-37: the returns, followed when closing the rest delivers the order. Looked up, not injected: the return
     * service reaches this one through the delivery failures, and a constructor cycle would not start.
     */
    private org.springframework.beans.factory.ObjectProvider<ReturnRequestService> returnRequests;
    private com.stockflow.payment.api.RedeliveryFees redeliveryFees;
    private org.springframework.beans.factory.ObjectProvider<PlateSetService> plateSets;

    OrderServiceImpl(OrderRepository repository, OrderSearchRepository search,
                     InventoryService inventory, OrderEventPublisher events, Clock clock,
            DesignService designs,
            OrderHoldJpaRepository holds,
                     CustomerService customers,
                     CancellationRequestRepository cancellationRequests,
                     com.stockflow.payment.api.PaymentService paymentService,
                     com.stockflow.product.api.CustomerSkus customerSkus,
                     com.stockflow.order.internal.domain.SalesContractRepository contracts,
                     DeliveryBatchService batches,
                     com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords,
                     com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures,
                     org.springframework.beans.factory.ObjectProvider<com.stockflow.order.spi.LabelledNotHandedOver>
                             labelled,
                     OrderRemainderClosureJpaRepository remainderClosures) {
        this.remainderClosures = remainderClosures;
        this.deliveryFailures = deliveryFailures;
        this.labelled = labelled;
        this.batches = batches;
        this.batchRecords = batchRecords;
        this.contracts = contracts;
        this.customerSkus = customerSkus;
        this.repository = repository;
        this.search = search;
        this.inventory = inventory;
        this.events = events;
        this.clock = clock;
        this.designs = designs;
        this.holds = holds;
        this.customers = customers;
        this.cancellationRequests = cancellationRequests;
        this.paymentService = paymentService;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every line is placed at the price on the command, which the quote service computed from the accepted quote,
     * and the order is a DRAFT for its contract: no stock is held and no terms are applied here. The order rows and
     * their history commit with the quote's conversion, in the caller's transaction. The only way an order is created
     * since checkout went (team plan 5-2, kltn-docs 14 BR-01, BR-02) and {@code placeOrder} with it (4B-10).</p>
     *
     * <p>It is also where a customer's SKU gets its inventory item (owner decision Q5 of 2026-11-26): the design
     * approval issues the SKU with none, and only goods an order names are ever received, held, counted and shipped.
     * The items are opened in this same transaction ({@code InventoryService.openItems}), packed as the catalogue
     * variant each SKU was drawn on, so an order never exists whose SKU inventory does not know, and a conversion that
     * rolls back leaves no item behind. A SKU ordered before keeps its item. A retried conversion returns the order it
     * made before; its items were opened with it.</p>
     *
     * <p>An order from a pricing request (quote rework 18/12, D6) names the request and each line its request line. Its
     * lines in cartons carry a shipping surcharge of 0 when the quote gave none (D8): the request's cost already holds
     * the freight, so there is no surcharge to add - but the code downstream of the order (invoicing, settlements, the
     * supplementary quote's rebuild) still reads the surcharge of a line with a delivery plan and must find a figure, not
     * "unknown". L6 removes the surcharge from the order and this rule with it.</p>
     */
    @Override
    public OrderSummary placeQuotedOrder(PlaceOrderCommand command) {
        // Idempotency first: a retried conversion of the same quote must not create a second order.
        Optional<Order> alreadyPlaced = repository.findByRequestId(command.requestId());
        if (alreadyPlaced.isPresent()) {
            if (!command.customerId().equals(alreadyPlaced.get().customerId())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
            }
            log.info("Request {} already produced order {}",
                    command.requestId(), alreadyPlaced.get().orderNumber());
            return toSummary(alreadyPlaced.get());
        }

        // Another customer's own SKU is not there for this customer (kltn-docs 13 BR-02), whoever places the order.
        customerSkus.requireVisibleTo(command.lines().stream().map(line -> line.sku().code()).toList(),
                command.customerId());
        // The day in the business's calendar, as a quote's number is dated: an order converted at 06:00 in Ho Chi Minh
        // City is numbered for that day, not for the UTC day before.
        LocalDate today = com.stockflow.common.domain.BusinessCalendar.date(clock.instant());
        OrderNumber orderNumber = repository.nextOrderNumber(today);

        // Line ids derived from the request id and the line's position, not random: a retried conversion writes the
        // same rows.
        List<OrderLine> lines = new ArrayList<>();
        for (int index = 0; index < command.lines().size(); index++) {
            PlaceOrderCommand.Line line = command.lines().get(index);
            var orderLine = Order.line(deterministicLineId(command.requestId(), index),
                    line.sku(), line.quantity(), line.unitPrice(), line.designSnapshotId());
            if (line.carton() != null) {
                orderLine.withCartons(line.carton().uomConversionId(), line.carton().cartons(),
                        line.carton().unitsPerCarton());
                // Flow audit 2026-12-03 §6.2: the delivery plan and the surcharge accepted, kept with the line.
                java.math.BigDecimal surcharge = line.carton().shippingSurchargePerCarton();
                if (surcharge == null && command.pricingRequestId() != null) {
                    surcharge = java.math.BigDecimal.ZERO; // D8: the freight is in the request's cost
                }
                orderLine.withShippingPlan(line.carton().batchCartons(), surcharge);
                // Pricing plan 2026-12-03 section 4: the surcharge per carton accepted, with its reason.
                orderLine.withCartonSurcharge(line.carton().cartonSurchargePerCarton() == null ? null
                        : new com.stockflow.order.internal.domain.CartonSurcharge(
                                line.carton().cartonSurchargePerCarton(), line.carton().cartonSurchargeReason()));
            }
            if (line.taxRate() != null) {
                // 4B-3 (14 BR-21): the rate fixed on the accepted quote line; the tax is the line's total at it.
                orderLine.withTax(line.taxRate());
            }
            orderLine.withRequestedDeliveryDate(line.requestedDeliveryDate());
            orderLine.withPricingRequestLine(line.pricingRequestLineId());
            if (line.designSnapshotId() != null) {
                orderLine.recordDesignChecksum(designs.verifySnapshotForSku(line.designSnapshotId(), command.customerId(), line.sku().code()).checksum());
            }
            lines.add(orderLine);
        }

        Order order;
        if (command.snapshotCustomer()) {
            // VC-8: the address the customer accepted on the quote, as the quote kept it; only a quote sent before it had
            // one names a book entry instead. No default shipping address is ever taken for a quoted order.
            CheckoutCustomer checkout = command.agreedShippingAddress() != null
                    ? customers.resolveCheckoutWithShipping(command.customerId(),
                            agreedAddress(command.agreedShippingAddress()), command.billingAddressId())
                    : customers.resolveCheckout(command.customerId(), command.shippingAddressId(),
                            command.billingAddressId());
            order = Order.customerDraft(orderNumber, command.customerId(), command.requestId(),
                    lines, clock.instant(), checkout.fullName(), checkout.email(), checkout.phone(),
                    toSnapshot(checkout.shippingAddress()), toSnapshot(checkout.billingAddress()));
        } else {
            order = Order.draft(orderNumber, command.customerId(), command.requestId(),
                    lines, clock.instant());
        }
        if (command.pricingRequestId() != null) {
            order.comeFromPricingRequest(command.pricingRequestId());
        }
        // 4B-3: the quote's fee lines (14 BR-09).
        order.attachFees(command.fees().stream().map(fee -> OrderFee.of(deterministicFeeId(command.requestId(),
                fee.kind(), fee.sku()), fee.kind(), fee.sku(), fee.amount(), fee.taxRate())).toList());
        // 4B-5 (kltn-docs 14 §4.2 step 7): an accepted quote becomes a DRAFT order - no stock held, no terms, no credit
        // checked. Its sales contract takes it on: sent, signed, then held for credit, waiting for the installment on
        // signing, or confirmed (SalesContracts). How it is paid is the contract's plan's: an order has no payment terms
        // of its own since 4B-10. Its stock is held once a shipping warehouse is chosen for it (4B-7).
        Order saved = repository.save(order);
        openInventoryItems(command);
        log.info("Order {} drafted for customer {} from an accepted quote, {} line(s), total {}",
                saved.orderNumber(), saved.customerId(), saved.lines().size(), saved.total());
        return toSummary(saved);
    }

    /**
     * Opens the inventory item of every SKU the order's lines name (owner decision Q5), after the order row: an order
     * line's SKU is a customer's own SKU ({@code fk_order_line_customer_sku}), drawn on the catalogue variant whose
     * carton the item is packed in. One read for the SKUs, one insert per SKU in code order; an item that exists is
     * kept. No SKU advisory lock is taken: nothing is held or moved, and two conversions naming one SKU meet only on
     * the item's unique code, where the second waits for the first and keeps its row.
     *
     * @throws BusinessException {@code VARIANT_NOT_FOUND} for a line SKU that is not a customer's SKU - which the
     *         foreign key would refuse anyway, but an item packed as nothing must not be guessed first
     */
    private void openInventoryItems(PlaceOrderCommand command) {
        List<String> skus = command.lines().stream().map(line -> line.sku().code()).distinct().toList();
        if (skus.isEmpty()) {
            return;
        }
        java.util.Map<String, com.stockflow.product.api.CustomerSku> known = customerSkus.findAll(skus);
        List<com.stockflow.inventory.api.OpenInventoryItemsCommand.Item> items = new ArrayList<>();
        for (String sku : skus) {
            com.stockflow.product.api.CustomerSku customerSku = known.get(sku);
            if (customerSku == null || customerSku.sourceVariantId() == null) {
                throw new BusinessException(ErrorCode.VARIANT_NOT_FOUND,
                        "%s is not a customer's SKU: only a customer's own SKU is ordered".formatted(sku));
            }
            items.add(new com.stockflow.inventory.api.OpenInventoryItemsCommand.Item(new com.stockflow.common.domain.Sku(sku),
                    customerSku.sourceVariantId()));
        }
        inventory.openItems(new com.stockflow.inventory.api.OpenInventoryItemsCommand(items));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<OrderSummary> findById(UUID orderId) {
        return repository.findById(new OrderId(orderId)).map(this::toSummary);
    }

    /** {@inheritDoc} Through {@code findAllForReading}: four statements per chunk of orders (review T-2). */
    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, OrderSummary> findAllById(java.util.Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, OrderSummary> found = new java.util.LinkedHashMap<>();
        repository.findAllForReading(orderIds).forEach(order -> found.put(order.id().value(), toSummary(order)));
        return found;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The status change and every stock release are one transaction. The distributed version needed a compensating command per line plus a
     * reconciliation job for the ones that got lost.</p>
     *
     * <p>SCRUM-242/WBS 3.17.4: looks the order up via {@link OrderRepository#findByIdInScope},
     * not {@code findByIdForUpdate} directly — this is what makes {@code scope = OWN} on the
     * customer-facing cancellation endpoint an actual restriction rather than a decorative one. The
     * admin/sales endpoint calls this same method under {@code scope = ALL}, where the lookup
     * imposes no ownership restriction at all.</p>
     */
    @Override
    public OrderSummary cancel(UUID orderId, CancelOrderCommand command) {
        Order order = repository.findByIdInScope(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.NOT_FOUND, "No order with id " + orderId));
        return toSummary(cancelLoaded(order, command));
    }

    @Override
    public void cancel(UUID orderId, String reason) {
        cancel(orderId, CancelOrderCommand.fromText(reason, null));
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recordFirstLabel(UUID orderId) {
        Order order = lockOrder(orderId);
        if (order.recordFirstLabel(clock.instant())) {
            repository.save(order);
            // 17 §4.6 step 28: a cancellation request still waiting can no longer be granted.
            closeUndecidableCancellationRequest(order);
            log.info("Order {}: first carton labelled, the order is locked", order.orderNumber());
        }
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recordLoadingStarted(UUID orderId) {
        Order order = lockOrder(orderId);
        if (order.recordLoadingStarted(clock.instant())) {
            repository.save(order);
            // 17 §4.6 step 28: a cancellation request still waiting can no longer be granted.
            closeUndecidableCancellationRequest(order);
            log.info("Order {}: first carton on a truck, the order is locked", order.orderNumber());
        }
    }

    @Override
    public void recordPacked(UUID orderId) {
        Order order = lockOrder(orderId);
        if (order.recordPacked(clock.instant())) {
            repository.save(order);
            closeUndecidableCancellationRequest(order);
            log.info("Order {}: packed", order.orderNumber());
        }
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Optional<OrderStatus> lockedStatus(UUID orderId) {
        return repository.findByIdForUpdate(new OrderId(orderId)).map(Order::status);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UUID> shippingWarehouseId(UUID orderId) {
        return repository.findById(new OrderId(orderId))
                .map(o -> o.warehouseId() != null ? o.warehouseId() : o.shippingWarehouseId());
    }

    private Order lockOrder(UUID orderId) {
        return repository.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
    }

    /**
     * {@inheritDoc}
     *
     * <p>A second request while one is pending is refused rather than stacked: the customer has
     * already asked, and Sales should see one question per order.</p>
     */
    @Override
    public CancellationOutcome cancelOwn(UUID orderId, UUID customerId, CancellationReasonCode reasonCode,
                                         String note, UUID requestedBy) {
        if (reasonCode != null && !reasonCode.customerMayGive()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A customer cancels for their own reasons",
                    List.of(new com.stockflow.common.api.FieldError("reasonCode",
                            "must be one of CUSTOMER_REQUEST, DUPLICATE_ORDER, OTHER", "NotACustomerReason")));
        }
        Order order = repository.findByIdForUpdate(new OrderId(orderId))
                .filter(found -> customerId != null && customerId.equals(found.customerId()))
                // 17 §5.2: a DRAFT order is not the customer's - nothing to ask about.
                .filter(found -> found.status() != OrderStatus.DRAFT)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.NOT_FOUND, "No order with id " + orderId));
        CancellationReasonCode code = reasonCode == null ? CancellationReasonCode.CUSTOMER_REQUEST : reasonCode;
        if (order.status().customerMayCancelDirectly()) {
            Order cancelled = cancelLoaded(order, new CancelOrderCommand(code, note, null, requestedBy));
            return new CancellationOutcome(CancellationOutcome.Result.CANCELLED, null, toSummary(cancelled));
        }
        if (!order.status().canTransitionTo(OrderStatus.CANCELLED)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_CANCELLABLE,
                    "Order %s is %s and can no longer be cancelled; raise a return instead"
                            .formatted(order.orderNumber(), order.status()));
        }
        order.requireNotPacked();
        if (cancellationRequests.hasPending(order.id().value())) {
            throw new BusinessException(ErrorCode.ORDER_CANCELLATION_REQUEST_PENDING,
                    "Order %s already has a cancellation request waiting".formatted(order.orderNumber()));
        }
        CancellationRequest request = cancellationRequests.save(
                CancellationRequest.open(order.id().value(), requestedBy, code, note, clock.instant()));
        log.info("Cancellation of order {} requested ({})", order.orderNumber(), code);
        // 17 §4.8 step 28: Sales are told, not left to find it on the requests page.
        events.publish(new com.stockflow.contracts.OrderCancellationRequested(request.id(), order.id().value(),
                order.orderNumber().value(), String.valueOf(code), request.requestedAt(), order.customerId()));
        return new CancellationOutcome(CancellationOutcome.Result.REQUESTED, request.id(), toSummary(order));
    }

    /**
     * Cancels a loaded, locked order: releases its holds, records the reason and publishes
     * {@code OrderCancelled} - and {@code SalesContractStatusChanged} when it takes an unsigned contract with it - all in
     * this transaction. Shared by every cancellation path, including
     * an approved request ({@code CancellationRequestService}).
     */
    Order cancelLoaded(Order order, CancelOrderCommand command) {
        boolean wasHoldingStock = order.status().holdsStock();
        // QUYET-DINH-16-12 C6 (SOAT-CODE-13 U1): the plate locks of the makings the order pays for, after its row and
        // before CANCELLED is written - the plate lock decides the race with a production start making those plates:
        // made first, they are this order's for good (the set stays CARRIED by it); cancelled first, the start gives the
        // making back before it makes them.
        PlateSetService plateSets = this.plateSets == null ? null : this.plateSets.getIfAvailable();
        if (plateSets != null) {
            plateSets.lockCarriedBy(order.id().value());
        }
        java.time.Instant now = clock.instant();
        order.cancel(command.reasonCode(), command.note(), command.retainedPercent(), command.agreedFee(),
                command.feeBearer(), command.cancelledBy(), now);
        resolveOpenHolds(order, command, now);
        // 17 §4.8 step 27: an order cancelled before its contract is signed takes the contract with it. A signed
        // contract stays SIGNED until the cancellation's money is settled; the nightly run then LIQUIDATES it (WF-05
        // Q-6, OrderSettlementService.liquidateCancelled).
        contracts.findLiveByOrderId(order.id().value())
                .filter(contract -> contract.status().canTransitionTo(
                        com.stockflow.order.internal.domain.SalesContractStatus.CANCELLED))
                .ifPresent(contract -> {
                    // Someone cancels an order that has a contract: Sales, accounting or the customer's approved
                    // request - never the system on its own, which would have no one to name on the contract.
                    contract.cancel(cancelledWith(command.reasonCode()), now,
                            java.util.Objects.requireNonNull(command.cancelledBy(),
                                    "an order with a contract is cancelled by someone"));
                    contracts.save(contract);
                    // LC-1: told like a cancellation of the contract alone, so the chat's contract card the customer
                    // holds reads "cancelled" and offers no download. Only a DRAFT or SENT contract gets here.
                    events.publish(new com.stockflow.contracts.SalesContractStatusChanged(contract.id(),
                            contract.contractNumber(), order.id().value(), order.orderNumber().value(),
                            order.customerId(), contract.status().name(), command.cancelledBy(), now));
                });

        if (wasHoldingStock) {
            releaseHolds(order.lines());
            order.clearReservations();
        }

        Order saved = repository.save(order);
        java.util.Optional<com.stockflow.payment.api.OrderSettlementResult> settled =
                settleContractMoney(order, command, now);
        if (plateSets != null) {
            // SOAT-CODE-14 M3, SOAT-CODE-15 P1: plates made for the order stay paid by it as far as the cancellation fee
            // the customer is charged covers them; the company bears the rest, reported (no settlement: the fee is 0).
            plateSets.settleMadeForCancelled(order.id().value(),
                    settled.map(r -> r.fee() == null ? java.math.BigDecimal.ZERO : r.fee())
                            .orElse(java.math.BigDecimal.ZERO), command.cancelledBy());
        }
        closeUndecidableCancellationRequest(order);
        events.publishEventsOf(order);
        // The code, not the reason text: the text carries the customer's note, and a line break in it
        // would forge log lines (CodeQL java/log-injection).
        log.info("Cancelled order {} ({})", order.orderNumber(), order.cancellationReasonCode());
        return saved;
    }

    /**
     * Why a contract or a hold closed with its order, as Sales and the customer read it on a Vietnamese screen: "Huỷ cùng
     * đơn hàng: Khách yêu cầu", not "Order cancelled: CUSTOMER_REQUEST". From the Vietnamese bundle whatever the
     * caller's language, as the contract itself is a Vietnamese document.
     */
    static String cancelledWith(com.stockflow.order.api.CancellationReasonCode code) {
        String name = String.valueOf(code);
        String key = "label.CancellationReasonCode." + name;
        String reason = VIETNAMESE.containsKey(key) ? VIETNAMESE.getString(key) : name;
        return java.text.MessageFormat.format(VIETNAMESE.getString("order.cancelledWith"), reason);
    }

    /**
     * A held order cancelled leaves no hold open behind it: a credit hold Sales cancel instead of accounting deciding it
     * (17 §5.1 lets Sales cancel an order on hold) is closed on record by whoever cancelled, with the reason - the trail
     * then says the hold ended with the order, not that it is still waiting for a decision (15 §4.3: every decision is
     * kept). Accounting's own refusal and Sales' delivery-failure decision resolve their row before they cancel, so
     * nothing is left here for them. A cancellation nobody is named for (the system's) cannot be signed on the row
     * (ck_order_hold_resolution) and leaves it as it is.
     */
    private void resolveOpenHolds(Order order, CancelOrderCommand command, java.time.Instant at) {
        if (command.cancelledBy() == null) {
            return;
        }
        String note = cancelledWith(command.reasonCode())
                + (command.note() == null || command.note().isBlank() ? "" : " - " + command.note().trim());
        for (int i = 0; i < 20; i++) {
            var open = holds.findFirstByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(order.id().value());
            if (open.isEmpty()) {
                return;
            }
            OrderHoldJpaEntity hold = open.get();
            hold.resolve(command.cancelledBy(), note.length() > 1000 ? note.substring(0, 1000) : note, at);
            holds.save(hold);
        }
    }

    /**
     * 4B-9 (15 §4.6 step 18, 17 §4.8 step 30): a contract order's money is on its installments, so payment settles it
     * here, in the cancelling transaction and under the order's lock - the installments not paid in full cancelled, the
     * money collected paying the fee first, the rest to refund, a shortfall owed on a fee item. {@link Order#cancel} has
     * already refused a fee before mass printing (BR-11) or above the order's worth.
     */
    private java.util.Optional<com.stockflow.payment.api.OrderSettlementResult> settleContractMoney(
            Order order, CancelOrderCommand command, java.time.Instant at) {
        if (!order.paidByContract()) {
            return java.util.Optional.empty();
        }
        com.stockflow.order.api.CancellationFee fee = command.agreedFee();
        BigDecimal percent = command.retainedPercent() == null || command.retainedPercent().signum() == 0 ? null
                : command.retainedPercent();
        // D50: whoever bears the fee, payment is told - the company bearing it settles as no fee for the customer.
        return paymentService.settleCancellation(new com.stockflow.payment.api.SettleCancellationCommand(order.id().value(),
                percent, fee == null ? null : fee.amount(), fee == null ? null : fee.reason(),
                fee == null ? null : fee.detail(), command.cancelledBy(), at,
                percent == null && fee == null ? null : paymentBearer(command.feeBearer())));
    }

    /** The fee bearer as payment names it (it cannot read the order module's type): the same constants. */
    private static com.stockflow.payment.api.FeeBearer paymentBearer(com.stockflow.order.api.CancellationFeeBearer bearer) {
        return bearer == null ? null : com.stockflow.payment.api.FeeBearer.valueOf(bearer.name());
    }

    /**
     * Frees the stock holds of {@code lines}. The goods of a print line not shipped stay in stock as the customer's
     * surplus (kltn-docs 17 BR-07): nothing is scrapped. Releasing a hold already consumed by a pick or closed does
     * nothing - its goods are fulfillment's to put back (G4-4). An expired hold is closed too: since team plan 5-2
     * nothing cancels a checkout order when its hold runs out, so Sales cancels such an order by hand
     * ({@code POST /orders/{id}/admin-cancellation}) and its expired holds are skipped here, not refused.
     */
    private void releaseHolds(java.util.Collection<OrderLine> lines) {
        lines.stream().flatMap(line -> line.reservationIds().stream())
                .forEach(reservationId -> inventory.release(reservationId, "ORDER_CANCELLED"));
    }

    /** For an approved cancellation request: the order, locked. */
    Order loadForUpdate(UUID orderId) {
        return repository.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Whether the caller may see every order is decided by the controller (staff only); this
     * method applies no scope of its own, like {@link #myOrders}.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public PageResponse<OrderSummary> list(ListOrdersQuery query) {
        if (query.placedFrom() != null && query.placedTo() != null && query.placedTo().isBefore(query.placedFrom())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "placedTo is before placedFrom");
        }
        var criteria = new OrderSearchRepository.Criteria(query.search(), query.statuses(), query.customerId(),
                query.placedFrom() == null ? null : query.placedFrom().atStartOfDay(BUSINESS_ZONE).toInstant(),
                query.placedTo() == null ? null : query.placedTo().plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant(),
                query.warehouseIds(), query.feeBearer(), query.customerIds(), query.awaitingShippingWarehouse());
        return Pages.toResponse(search.search(criteria, Pages.of(query.page(), query.size(), LIST_SORT.parse(query.sort()))));
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Set<UUID> ordersWithFeeBorneByCompany(java.util.Collection<UUID> orderIds) {
        return search.withFeeBorneByCompany(orderIds);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderStatusChange> history(UUID orderId) {
        return search.history(orderId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<com.stockflow.order.api.RemainderClosure> remainderClosures(UUID orderId) {
        return remainderClosures.findByOrderIdOrderByClosedAtAscIdAsc(orderId).stream()
                .map(row -> new com.stockflow.order.api.RemainderClosure(CancellationReasonCode.valueOf(row.getReasonCode()),
                        row.getNote(), row.getClosedBy(), row.getClosedAt(), row.getFeeAmount(), row.getFeeBearer()))
                .toList();
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@code customerId} must come from the controller resolving {@code @AuthenticatedUser},
     * never from a client-supplied parameter — this method applies no scope check of its own.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public PageResponse<OrderSummary> myOrders(UUID customerId, int page, int size) {
        var pageable = Pages.of(page, size, SortWhitelist.updatedFirst());
        return Pages.toResponse(search.findByCustomerId(customerId, pageable));
    }

    /**
     * 4B-6 (15 BR-07, §4.2 step 7): a receipt paid installments of the order. Once every installment its contract wants
     * on signing is paid - read now, not from the event: a receipt voided since is counted - an order waiting for that
     * money is confirmed. Called by {@code PaymentEventListener}; a redelivered event finds it confirmed already.
     */
    public void installmentsPaid(UUID orderId, java.time.Instant at) {
        Order order = repository.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new IllegalArgumentException("No order with id " + orderId));
        if (!order.paidByContract() || order.status() != OrderStatus.PENDING_PAYMENT
                || !paymentService.installmentStanding(orderId).onSigningPaid()) {
            return;
        }
        order.confirmByInstallments(at == null ? clock.instant() : at);
        repository.save(order);
        events.publishEventsOf(order);
        log.info("Order {} confirmed: its installments on signing are paid", order.orderNumber());
    }

    /**
     * 4B-6 (15 §4.4 step 14, BR-13): a receipt voided with the accountant's agreement to hold what it leaves short. A
     * confirmed order of a contract whose installment on signing is no longer paid - read now - goes ON_HOLD for
     * payment, never silently back to unpaid; Sales resolves it once the money is in again. Called by
     * {@code PaymentEventListener}; a redelivered event finds it on hold already.
     */
    public void installmentsShort(UUID orderId, String reference, UUID by, java.time.Instant at) {
        Order order = repository.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new IllegalArgumentException("No order with id " + orderId));
        if (!order.paidByContract() || paymentService.installmentStanding(orderId).onSigningPaid()) {
            return;
        }
        if (order.heldForDeliveryFailure()) {
            // Review lifecycle M2 / money m7: suspended under the failed delivery's hold (heldMeanwhile) - recorded, so a
            // redelivery holds the order for it again; a termination settles the money from what was really paid.
            String note = SalesFollowUps.VOIDED_RECEIPT_HOLD_NOTE.formatted(reference);
            recordSuspended(orderId, com.stockflow.order.api.HoldReason.PAYMENT, note, by,
                    at == null ? clock.instant() : at);
            log.warn("Order {} is held for a failed delivery and short of its installment on signing after payment "
                    + "receipt {} was voided; a PAYMENT hold is recorded under it", order.orderNumber(), reference);
            return;
        }
        if (!order.status().mayBePutOnHold()) {
            // Already on hold, or past the handover - which waited for this money (installmentsDue), so goods left only
            // before the void. Accounting and Sales settle it with the customer.
            log.warn("Order {} is {} and short of its installment on signing after payment receipt {} was voided; not "
                    + "put on hold", order.orderNumber(), order.status(), reference);
            return;
        }
        java.time.Instant when = at == null ? clock.instant() : at;
        String note = SalesFollowUps.VOIDED_RECEIPT_HOLD_NOTE.formatted(reference);
        order.putOnHold(com.stockflow.order.api.HoldReason.PAYMENT, note, by, when);
        holds.save(new OrderHoldJpaEntity(Identifiers.newId(), orderId,
                com.stockflow.order.api.HoldReason.PAYMENT.name(), when, note, by));
        repository.save(order);
        events.publishEventsOf(order);
        log.warn("Order {} put on hold: payment receipt {} was voided and its installment on signing is short",
                order.orderNumber(), reference);
    }

    @Override
    public OrderSummary recordDelivery(UUID orderId) {
        return recordDelivery(orderId, null);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary recordDelivery(UUID orderId, UUID by) {
        return deliver(orderId, clock.instant(), by);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary recordDelivery(UUID orderId, Instant at, UUID by) {
        return deliver(orderId, at, by);
    }

    private OrderSummary deliver(UUID orderId, Instant at, UUID by) {
        Order order = lockOrder(orderId);
        if (order.status() == OrderStatus.DELIVERED && order.shipments().isEmpty()) {
            return toSummary(order);
        }
        order.markDelivered(at, by);
        log.info("Order {} delivered", order.orderNumber());
        return saved(order);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary recordDeliveryFailure(UUID orderId, com.stockflow.order.api.DeliveryFailureReason reason,
                                              String note, UUID by) {
        return failDelivery(orderId, reason, note, clock.instant(), by);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary recordDeliveryFailure(UUID orderId, com.stockflow.order.api.DeliveryFailureReason reason,
                                              String note, Instant at, UUID by) {
        return failDelivery(orderId, reason, note, at, by);
    }

    private OrderSummary failDelivery(UUID orderId, com.stockflow.order.api.DeliveryFailureReason reason, String note,
                                      Instant at, UUID by) {
        Order order = lockOrder(orderId);
        if (!order.markDeliveryFailed(reason, note, at, by)) {
            return toSummary(order);
        }
        log.info("Order {}: delivery failed ({})", order.orderNumber(), reason);
        return saved(order);
    }

    @Override
    public OrderSummary recordReturnedToOrigin(UUID orderId, UUID by) {
        return recordReturnedToOrigin(orderId, clock.instant(), by);
    }

    @Override
    public OrderSummary recordReturnedToOrigin(UUID orderId, Instant at, UUID by) {
        Order order = lockOrder(orderId);
        return order.markReturnedToOrigin(at, by) ? saved(order) : toSummary(order);
    }

    @Override
    public OrderSummary startPicking(UUID orderId, UUID by) {
        Order order = lockOrder(orderId);
        return order.startPicking(by, clock.instant()) ? saved(order) : toSummary(order);
    }

    @Override
    public OrderSummary markPacked(UUID orderId, UUID by) {
        Order order = lockOrder(orderId);
        if (!order.markPacked(clock.instant(), by)) {
            return toSummary(order);
        }
        log.info("Order {}: packed", order.orderNumber());
        return saved(order);
    }

    @Override
    public OrderSummary markPartlyPacked(UUID orderId, UUID by) {
        Order order = lockOrder(orderId);
        if (!order.markPartlyPacked(clock.instant(), by)) {
            return toSummary(order);
        }
        log.info("Order {}: packed in part, {}", order.orderNumber(), order.status());
        return saved(order);
    }

    @Override
    public OrderSummary markShipped(UUID orderId, java.time.Instant handedOverAt, UUID by) {
        Order order = lockOrder(orderId);
        if (!order.markShipped(handedOverAt == null ? clock.instant() : handedOverAt, by, installmentsDue(order))) {
            return toSummary(order);
        }
        log.info("Order {}: shipped", order.orderNumber());
        return saved(order);
    }

    @Override
    public OrderSummary recordHandover(UUID orderId, com.stockflow.order.api.ShipmentHandover handover) {
        Order order = lockOrder(orderId);
        // WF-05 fix plan, section 2: a shipment made from a redelivery's pick carries the batch it delivers again, and
        // closes its delivery failure case once it has left.
        Optional<com.stockflow.order.internal.domain.DeliveryFailureCase> redelivery =
                handover.redeliveryCaseId() == null ? Optional.empty()
                        : deliveryFailures.find(handover.redeliveryCaseId())
                                .filter(failure -> failure.orderId().equals(orderId));
        // P7c: or the make-up delivery of a shortfall card, which leaves as a trip of its own of its old batch.
        Optional<com.stockflow.order.internal.domain.ShortfallCard> makeUp =
                handover.redeliveryCaseId() == null || redelivery.isPresent() || makeUpCards == null
                        ? Optional.empty()
                        : makeUpCards.find(handover.redeliveryCaseId())
                                .filter(card -> card.orderId().equals(orderId))
                                .filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpReleased);
        var batch = makeUp.isPresent() ? makeUpFlight(order, makeUp.get()) : flight(order, redelivery.orElse(null));
        if (!order.recordHandover(handover, installmentsDue(order, batch), batch.orElse(null),
                businessDay(handover.handedOverAt()))) {
            return toSummary(order);
        }
        log.info("Order {}: shipment {} handed over, order {}", order.orderNumber(), handover.shipmentId(),
                order.status());
        // Redelivery spec PR 2: the units the returned shipment left owed again are carried by this one - their wait
        // for Sales ends here; its batch counts them through this shipment once delivered (review M3, DeliveryBatchService).
        redelivery.filter(com.stockflow.order.internal.domain.DeliveryFailureCase::released)
                .ifPresent(failure -> order.redeliveredUnitsOf(failure.failedShipmentId(), handover.handedOverAt()));
        OrderSummary summary = saved(order);
        // P7c: after the order's rows are written - the card names the make-up shipment (fk to order_shipment).
        makeUp.ifPresent(card -> {
            card.makeUpHandedOver(handover.shipmentId());
            makeUpCards.save(card);
            log.info("Order {}: the make-up of shortfall card {} left on shipment {}", order.orderNumber(),
                    card.code(), handover.shipmentId());
        });
        // After the order's rows are written: the case names the new shipment (check_delivery_failure_case).
        redelivery.filter(com.stockflow.order.internal.domain.DeliveryFailureCase::released)
                .filter(failure -> !failure.carriedOnAnotherVehicle(handover.shipmentId())).ifPresent(failure -> {
            // P7c (fixing P7a): a further part of the same redelivery, split over the plan's vehicles (BR-56), leaves
            // the case as the first part left it (DeliveryFailureCase.carriedOnAnotherVehicle).
            // Review lifecycle m1 / money M4 (owner decision 6c): nothing is charged at the handover - the fee falls due
            // when this trip's outcome is known (recordShipmentDelivered; DeliveryFailureService at its return receipt).
            // P7a: a GT case stays REDELIVERY until this shipment's result (GT-30); its fee was due at the decision.
            if (failure.legacy()) {
                failure.redelivered(handover.shipmentId(), handover.handedOverBy(), handover.handedOverAt());
            } else {
                failure.handedOverAgain(handover.shipmentId());
            }
            deliveryFailures.save(failure);
            deliveryFailureChanged(failure, order);
            log.info("Order {}: the goods of receipt {} were handed over again on shipment {}", order.orderNumber(),
                    failure.receiptNumber(), handover.shipmentId());
            // Round 3: this case's goods were an earlier trip's - its decision is carried out now, final for that fee.
            reevaluateTripFees(order, handover.handedOverBy(), handover.handedOverAt());
        });
        return summary;
    }

    @Override
    public void recordGoodsLeft(UUID orderId, java.time.Instant at,
                                java.util.List<com.stockflow.order.api.ShipmentHandover.Line> inPlan) {
        Order order = lockOrder(orderId);
        var batch = inFlight(order);
        if (order.recordGoodsLeft(at, inPlan == null || inPlan.isEmpty() ? null : quantities(inPlan),
                installmentsDue(order, batch), batch.orElse(null), businessDay(at))) {
            log.info("Order {}: goods left on a load plan's vehicle; no longer cancelled", order.orderNumber());
            saved(order);
        }
    }

    @Override
    public void requirePlanCarriesTheRest(UUID orderId,
                                          java.util.List<com.stockflow.order.api.ShipmentHandover.Line> inPlan) {
        Order order = repository.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        order.requirePlanCarriesTheRest(inPlan == null || inPlan.isEmpty() ? null : quantities(inPlan),
                inFlight(order).orElse(null));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Read without locks: a decision on the whole vehicle before any order on it is changed; each order is checked
     * again under its own lock when it is handed over.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public java.util.List<com.stockflow.order.api.HandoverBlock> handoverBlocks(java.util.Collection<UUID> orderIds,
                                                                              Instant at) {
        java.util.List<com.stockflow.order.api.HandoverBlock> blocks = new java.util.ArrayList<>();
        for (UUID orderId : new java.util.TreeSet<>(orderIds)) {
            Order order = repository.findById(new OrderId(orderId)).orElse(null);
            if (order == null) {
                continue;
            }
            var batch = inFlight(order);
            java.math.BigDecimal due = installmentsDue(order, batch);
            java.util.List<String> reasons = order.handoverBlockReasons(due, batch.orElse(null), businessDay(at));
            if (!reasons.isEmpty()) {
                blocks.add(new com.stockflow.order.api.HandoverBlock(orderId, order.orderNumber().value(),
                        reasons.get(0), reasons, due == null ? java.math.BigDecimal.ZERO : due,
                        order.total().currency().getCurrencyCode(),
                        batch.map(com.stockflow.order.internal.domain.BatchInFlight::seq).orElse(null), null,
                        order.status() == com.stockflow.order.api.OrderStatus.ON_HOLD && order.holdReason() != null
                                ? order.holdReason().name() : null));
            }
        }
        return blocks;
    }

    /**
     * {@inheritDoc}
     *
     * <p>One batch is on its way at a time (a batch is released once the one before it was handed over), so the batch
     * to pick is the latest released, if it has no task yet.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public java.util.Optional<com.stockflow.order.api.ReleasedBatch> batchToPick(UUID orderId,
                                                                           java.util.Collection<UUID> pickedBatches) {
        Order order = repository.findById(new OrderId(orderId)).orElse(null);
        if (order == null) {
            return java.util.Optional.empty();
        }
        // The latest batch released, not a redelivery: goods handed over again have a pick of their own
        // (redeliveryToPick), of a batch that was picked once already.
        return flightOf(order, null).filter(batch -> pickedBatches == null || !pickedBatches.contains(batch.batchId()))
                .map(batch -> new com.stockflow.order.api.ReleasedBatch(batch.batchId(), batch.seq(),
                        batch.windowStart(), holdsOfBatch(orderId, batch.batchId())));
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Set<UUID> holdsOfBatch(UUID orderId, UUID deliveryBatchId) {
        java.util.Set<UUID> ids = new java.util.LinkedHashSet<>();
        batchRecords.holdsOf(orderId).stream().filter(h -> h.batchId().equals(deliveryBatchId))
                .forEach(h -> ids.add(h.reservationId()));
        return ids;
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, Integer> batchUnits(UUID orderId, UUID deliveryBatchId) {
        Order order = repository.findById(new OrderId(orderId)).orElse(null);
        java.util.Map<UUID, Integer> units = new java.util.LinkedHashMap<>();
        if (order == null) {
            return units;
        }
        contracts.findLiveByOrderId(orderId).stream().flatMap(c -> c.schedule().stream())
                .filter(b -> b.id().equals(deliveryBatchId)).flatMap(b -> b.lines().stream())
                .forEach(l -> order.lines().stream().filter(line -> line.id().equals(l.orderLineId())).findFirst()
                        .ifPresent(line -> units.merge(line.id(), l.cartons()
                                * (line.unitsPerCarton() == null ? 1 : line.unitsPerCarton()), Integer::sum)));
        // WF4-CLOSE-REST (2026-11-13): once the rest of a line was closed, the batch wants no more of it than the line
        // still has open beyond what the other batches shipped - the units labelled for this batch, which the closure
        // kept (Order#closeRemainder) - so the check of its labelled cartons completes in full.
        order.lines().stream().filter(line -> line.cancelledQuantity() > 0 && units.containsKey(line.id()))
                .forEach(line -> {
                    int elsewhere = order.shipments().stream()
                            .filter(s -> s.holdsUnits() && !deliveryBatchId.equals(s.deliveryBatchId()))
                            .mapToInt(s -> s.quantities().getOrDefault(line.id(), 0)).sum();
                    int open = Math.max(0, line.quantity() - line.cancelledQuantity() - elsewhere);
                    units.computeIfPresent(line.id(), (id, planned) -> Math.min(planned, open));
                });
        return units;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Read without locks: the load plan's confirmation decides on it, and each order is checked again under its own
     * lock when its goods leave.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, Integer> unitsDueTogether(java.util.Collection<UUID> orderIds) {
        java.util.Map<UUID, Integer> units = new java.util.LinkedHashMap<>();
        for (UUID orderId : new java.util.TreeSet<>(orderIds == null ? java.util.List.of() : orderIds)) {
            repository.findById(new OrderId(orderId))
                    .ifPresent(order -> units.put(orderId, order.unitsDueTogether(inFlight(order).orElse(null))));
        }
        return units;
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Set<UUID> leavingOnOneVehicle(java.util.Collection<UUID> orderIds) {
        java.util.Set<UUID> together = new java.util.LinkedHashSet<>();
        for (UUID orderId : new java.util.TreeSet<>(orderIds == null ? java.util.List.of() : orderIds)) {
            repository.findById(new OrderId(orderId)).flatMap(this::inFlight)
                    .filter(com.stockflow.order.internal.domain.BatchInFlight::together)
                    .ifPresent(batch -> together.add(orderId));
        }
        return together;
    }

    /**
     * 4B-8: the delivery batch on its way out, if the order releases by batch. A redelivery with the warehouse (WF-05
     * fix plan, section 2) is the batch on its way: its shipment carries the batch it delivers again.
     *
     * <p>An own trip released is the flight every caller sees, alone ({@link #flight}); goods riding with the next
     * batch are seen with it, and leave on its vehicle.</p>
     */
    private java.util.Optional<com.stockflow.order.internal.domain.BatchInFlight> inFlight(Order order) {
        return flight(order, null);
    }

    /**
     * The flight a shipment of the order leaves on (WF-05 redelivery review M1, M4, m3; owner decisions 2-4), which the
     * handover, a vehicle leaving and the load plan all count with ({@link Order#unitsDueTogether}):
     * <ul>
     *   <li>goods delivered again on a trip of their own ({@code moving}, or the one released): that trip alone - only
     *       its units are due; it is never released while a batch is on its way out (OrderReleaseService), so it never
     *       shares a vehicle with one;</li>
     *   <li>otherwise the latest batch released, with every redelivery released to ride with it ({@code together}: the
     *       riders leave on a vehicle carrying the batch - dispatch's RidingTogether - and a ride missed is withdrawn,
     *       {@link #withdrawMissedRides}); a WITH_NEXT_BATCH shipment carries its own batch.</li>
     * </ul>
     * Units owed again by returns not riding on the flight - undecided, decided and not released, or on a trip of their
     * own - are not due on it. A case decided before PR 2 (no mode) keeps the reading it had.
     *
     * @param moving the case whose goods are handed over again, or null for any other shipment of the order
     */
    private java.util.Optional<com.stockflow.order.internal.domain.BatchInFlight> flight(Order order,
            com.stockflow.order.internal.domain.DeliveryFailureCase moving) {
        if (!order.paidByContract()) {
            return java.util.Optional.empty();
        }
        java.util.List<com.stockflow.order.internal.domain.DeliveryFailureCase> cases =
                deliveryFailures.ofOrder(order.id().value());
        var trip = moving != null ? moving : cases.stream()
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase::released)
                .filter(c -> c.redelivery() == null || c.ownTrip()).findFirst().orElse(null);
        // P7c: a make-up released on its own and not handed over is the flight, alone, as an own trip is.
        List<com.stockflow.order.internal.domain.ShortfallCard> makeUps = makeUpCards == null
                ? List.of() : makeUpCards.makeUpsOf(order.id().value());
        if (trip == null && moving == null) {
            java.util.Set<UUID> releasedWithBatch = releasedWithTheirBatch(order, makeUps);
            Optional<com.stockflow.order.internal.domain.ShortfallCard> alone = makeUps.stream()
                    .filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpReleased)
                    .filter(card -> !releasedWithBatch.contains(card.id())).findFirst();
            if (alone.isPresent()) {
                return makeUpFlight(order, alone.get());
            }
        }
        if (trip != null && trip.redelivery() == null) {
            return batches.inFlight(order, trip.deliveryBatchId());
        }
        if (trip != null && trip.ownTrip()) {
            int alone = order.unitsOwedAgainBy(trip.failedShipmentId());
            return batches.inFlight(order, trip.deliveryBatchId()).map(b -> new com.stockflow.order.internal.domain
                    .BatchInFlight(b.batchId(), b.seq(), null, Math.max(0, order.outstandingUnits() - alone)));
        }
        var base = batches.inFlight(order, null);
        if (base.isEmpty()) {
            return base;
        }
        var latest = base.get();
        java.util.Set<UUID> riding = cases.stream()
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase::released)
                .filter(c -> c.ridesWith(latest.batchId()))
                .map(com.stockflow.order.internal.domain.DeliveryFailureCase::shipmentId)
                .collect(java.util.stream.Collectors.toSet());
        // P7c: the cartons a make-up carries again leave on its own shipment - released with the batch or not, they are
        // never what makes the batch's shipments a partial shipment.
        int notDue = latest.laterUnits() + order.unitsOwedAgainExcept(riding) + makeUpUnitsToCome(order, makeUps);
        if (trip != null) {
            var own = batches.batch(order, trip.deliveryBatchId());
            return java.util.Optional.of(new com.stockflow.order.internal.domain.BatchInFlight(trip.deliveryBatchId(),
                    own.map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(latest.seq()), null, notDue,
                    !riding.isEmpty()));
        }
        return java.util.Optional.of(new com.stockflow.order.internal.domain.BatchInFlight(latest.batchId(),
                latest.seq(), latest.windowStart(), notDue, !riding.isEmpty()));
    }

    /**
     * P7c: the flight of a make-up delivery's shipment - a trip of the card's old batch with only its own units due
     * (17 §4.16 step 74: the make-up is a shipment of the old batch, its window long passed).
     */
    private java.util.Optional<com.stockflow.order.internal.domain.BatchInFlight> makeUpFlight(Order order,
            com.stockflow.order.internal.domain.ShortfallCard card) {
        int own = makeUpUnits(order, card);
        var seq = batches.batch(order, card.deliveryBatchId()).map(com.stockflow.order.internal.domain.DeliveryBatch::seq);
        if (card.deliveryBatchId() == null || seq.isEmpty()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new com.stockflow.order.internal.domain.BatchInFlight(card.deliveryBatchId(),
                seq.get(), null, Math.max(0, order.outstandingUnits() - own)));
    }

    /** The units a make-up carries: each missing carton of its lines, in pieces. */
    private static int makeUpUnits(Order order, com.stockflow.order.internal.domain.ShortfallCard card) {
        return card.lines().stream().mapToInt(line -> line.missingCartons() * order.findLine(line.orderLineId())
                .map(l -> l.unitsPerCarton() == null || l.unitsPerCarton() <= 0 ? 1 : l.unitsPerCarton())
                .orElse(1)).sum();
    }

    /** The units of the make-ups carried out and not handed over yet: owed, on a shipment of their own to come. */
    private static int makeUpUnitsToCome(Order order, List<com.stockflow.order.internal.domain.ShortfallCard> makeUps) {
        return makeUps.stream().filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpToCome)
                .mapToInt(card -> makeUpUnits(order, card)).sum();
    }

    /** The make-ups released in the very step their batch was (17 §4.16 step 74: "cùng lần release của đợt sau"). */
    private java.util.Set<UUID> releasedWithTheirBatch(Order order,
                                                       List<com.stockflow.order.internal.domain.ShortfallCard> makeUps) {
        java.util.Set<UUID> together = new java.util.HashSet<>();
        if (makeUps.stream().noneMatch(c -> c.makeUpTravelsWithBatchId() != null && c.makeUpReleasedAt() != null)) {
            return together;
        }
        java.util.Map<UUID, Instant> releasedAt = new java.util.HashMap<>();
        batchRecords.releasesOf(order.id().value()).forEach(r -> releasedAt.put(r.batchId(), r.releasedAt()));
        makeUps.stream().filter(c -> c.makeUpTravelsWithBatchId() != null && c.makeUpReleasedAt() != null)
                .filter(c -> c.makeUpReleasedAt().equals(releasedAt.get(c.makeUpTravelsWithBatchId())))
                .forEach(c -> together.add(c.id()));
        return together;
    }

    /** The batch on its way: {@code redeliveredBatchId} when goods of it are handed over again, else the latest released. */
    private java.util.Optional<com.stockflow.order.internal.domain.BatchInFlight> flightOf(Order order,
                                                                                           UUID redeliveredBatchId) {
        return order.paidByContract() ? batches.inFlight(order, redeliveredBatchId) : java.util.Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The earliest redelivery released and not picked yet: its allocations and the units it delivers again.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<com.stockflow.order.api.RedeliveryToPick> redeliveryToPick(UUID orderId,
                                                                              java.util.Collection<UUID> pickedCases) {
        Optional<com.stockflow.order.api.RedeliveryToPick> redelivery = deliveryFailures.ofOrder(orderId).stream()
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase::released)
                .filter(failure -> pickedCases == null || !pickedCases.contains(failure.id()))
                .findFirst().map(this::toPick);
        if (redelivery.isPresent() || makeUpCards == null) {
            return redelivery;
        }
        // P7c: then a make-up delivery released and not picked yet - a second pick of its old batch, as a redelivery.
        return makeUpCards.makeUpsOf(orderId).stream()
                .filter(com.stockflow.order.internal.domain.ShortfallCard::makeUpReleased)
                .filter(card -> pickedCases == null || !pickedCases.contains(card.id()))
                .findFirst().map(this::makeUpToPick);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<com.stockflow.order.api.RedeliveryToPick> redelivery(UUID caseId) {
        Optional<com.stockflow.order.api.RedeliveryToPick> redelivery = deliveryFailures.find(caseId).map(this::toPick);
        if (redelivery.isPresent() || makeUpCards == null) {
            return redelivery;
        }
        return makeUpCards.find(caseId).filter(com.stockflow.order.internal.domain.ShortfallCard::makeUp)
                .filter(card -> card.makeUpWarehouseId() != null).map(this::makeUpToPick);
    }

    /** P7c: a make-up delivery as fulfillment picks it - its holds (allocations, once released) and its units. */
    private com.stockflow.order.api.RedeliveryToPick makeUpToPick(com.stockflow.order.internal.domain.ShortfallCard card) {
        java.util.Set<UUID> holdIds = new java.util.LinkedHashSet<>();
        makeUpCards.holdsOf(card.id()).forEach(hold -> holdIds.add(hold.reservationId()));
        Order order = repository.findById(new OrderId(card.orderId())).orElse(null);
        java.util.Map<UUID, Integer> units = new java.util.LinkedHashMap<>();
        card.lines().forEach(line -> units.put(line.orderLineId(), line.missingCartons() * (order == null ? 1
                : order.findLine(line.orderLineId()).map(l -> l.unitsPerCarton() == null || l.unitsPerCarton() <= 0
                ? 1 : l.unitsPerCarton()).orElse(1))));
        Integer seq = card.makeUpTravelsWithBatchId() == null || order == null ? null
                : batches.batch(order, card.makeUpTravelsWithBatchId())
                .map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null);
        return new com.stockflow.order.api.RedeliveryToPick(card.id(), card.deliveryBatchId(), holdIds, units,
                card.makeUpTravelsWithBatchId(), seq, true);
    }

    private com.stockflow.order.api.RedeliveryToPick toPick(
            com.stockflow.order.internal.domain.DeliveryFailureCase failure) {
        java.util.Set<UUID> holdIds = new java.util.LinkedHashSet<>();
        deliveryFailures.holdsOf(failure.id()).forEach(hold -> holdIds.add(hold.reservationId()));
        UUID travelsWith = failure.redelivery() == null ? null : failure.redelivery().travelsWithBatchId();
        Integer seq = null;
        if (travelsWith != null) {
            seq = repository.findById(new OrderId(failure.orderId()))
                    .flatMap(order -> batches.batch(order, travelsWith))
                    .map(com.stockflow.order.internal.domain.DeliveryBatch::seq).orElse(null);
        }
        return new com.stockflow.order.api.RedeliveryToPick(failure.id(), failure.deliveryBatchId(), holdIds,
                failure.units(), travelsWith, seq, false, failure.releasedAt());
    }

    private static java.time.LocalDate businessDay(Instant at) {
        return at == null ? null : com.stockflow.common.domain.BusinessCalendar.date(at);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.List<com.stockflow.order.api.OrderHoldState> holdStates(java.util.Collection<UUID> orderIds) {
        return repository.holdStates(orderIds == null ? java.util.List.of() : java.util.Set.copyOf(orderIds));
    }

    private static java.util.Map<UUID, Integer> quantities(
            java.util.List<com.stockflow.order.api.ShipmentHandover.Line> lines) {
        java.util.Map<UUID, Integer> quantities = new java.util.LinkedHashMap<>();
        if (lines != null) {
            lines.forEach(line -> quantities.merge(line.orderLineId(), line.quantity(), Integer::sum));
        }
        return quantities;
    }

    /**
     * 4B-6 (15 BR-07, BR-08): what an order of a contract still owes on its installments before delivery and on signing,
     * read under the order's lock (taken by the caller) - a receipt's void locks the order first, so one voided a moment
     * ago is seen here, before the hold it calls for has arrived. Null for an order without a contract: nothing of it is
     * paid through the system since the money ledger went (4B-10). The whole order, with no batch named, so no handover
     * grant applies here: a grant lifts one batch's own installments and is honoured only where the batch is known.
     */
    private java.math.BigDecimal installmentsDue(Order order) {
        return order.paidByContract() ? paymentService.installmentStanding(order.id().value()).dueBeforeHandover()
                : null;
    }

    /**
     * 4B-8 (15 BR-08, 09 BR-18): for the delivery batch on its way out, only what it waits for - the installments on
     * signing, and those before delivery tied to it or to no batch; a live handover grant of that batch lifts its own
     * before-delivery installments and nothing else ({@code PaymentService.dueBeforeHandover}).
     */
    private java.math.BigDecimal installmentsDue(Order order,
                                                 java.util.Optional<com.stockflow.order.internal.domain.BatchInFlight> batch) {
        if (batch.isEmpty()) {
            return installmentsDue(order);
        }
        return paymentService.dueBeforeHandover(order.id().value(), batch.get().batchId());
    }

    @Override
    public OrderSummary recordShipmentDelivered(UUID orderId, UUID shipmentId, UUID by) {
        return recordShipmentDelivered(orderId, shipmentId, clock.instant(), by);
    }

    @Override
    public OrderSummary recordShipmentDelivered(UUID orderId, UUID shipmentId, Instant at, UUID by) {
        Order order = lockOrder(orderId);
        boolean failedBefore = order.shipments().stream().anyMatch(s -> s.id().equals(shipmentId)
                && s.status() == OrderShipmentStatus.DELIVERY_FAILED);
        if (failedBefore && failureCases != null) {
            // P7a: a failure taken back to a delivery (ShipmentService.correctOutcome) is a correction like P6's - a
            // redelivery decided on it stands, and is withdrawn first.
            failureCases.requireCorrectable(shipmentId);
        }
        if (!order.recordShipmentDelivered(shipmentId, at, by)) {
            return toSummary(order);
        }
        log.info("Order {}: shipment {} delivered, order {}", order.orderNumber(), shipmentId, order.status());
        if (failedBefore && failureCases != null) {
            // P7a: the case the failure opened closes OUTCOME_CORRECTED before the hold is weighed, as in corrected():
            // left OPEN, it held later batches back (caseAwaitsSales) for a shipment the customer received.
            failureCases.correctedAway(order, shipmentId, by, at);
        }
        followDeliveryFailureHold(order, by, at);
        OrderSummary summary = saved(order);
        caseDelivered(order, shipmentId, by, at);
        reevaluateTripFees(order, by, at);
        return summary;
    }

    /**
     * Round 4 m4-2: what drops a fee left pending - the order's rest closed, or the order itself ended. A customer's
     * claim owning the order for a while is not that: the fee waits for the facts it already waited for.
     */
    private static boolean orderClosed(Order order) {
        return order.remainderClosedAt() != null || order.status() == OrderStatus.CANCELLED
                || order.status() == OrderStatus.COMPLETED || order.status() == OrderStatus.CLOSED;
    }

    /**
     * WF-05 redelivery review round 3 (owner): every redelivery fee of the order is set where the facts of its trip put
     * it now ({@link com.stockflow.order.internal.domain.TripFee#decide}) - called after anything that changes them: a
     * trip's outcome reported or corrected, its return received or closed as lost, its follow-up case closed, the order
     * closed. CHARGED opens a FAILED_TRIP_FEE item for the fee with the VAT fixed at the decision, due at once - a new
     * item each time, never one cancelled before (round 5 R5-2/R5-3, owner); leaving CHARGED cancels that item and the
     * case owes back what was paid on it until Accounting record the refund. Under the order's row lock, after the
     * order's rows are written (the case names shipments), in the caller's transaction: the order, then payment's
     * installments.
     */
    void reevaluateTripFees(Order order, UUID by, Instant at) {
        UUID orderId = order.id().value();
        java.util.List<com.stockflow.order.internal.domain.DeliveryFailureCase> cases = deliveryFailures.ofOrder(orderId);
        for (com.stockflow.order.internal.domain.DeliveryFailureCase failure : cases) {
            if (failure.feeState() == null || failure.redeliveryShipmentId() == null) {
                continue;
            }
            var trip = order.shipments().stream().filter(s -> s.id().equals(failure.redeliveryShipmentId()))
                    .findFirst().orElse(null);
            if (trip == null) {
                continue;
            }
            var followUp = cases.stream().filter(c -> c.shipmentId().equals(trip.id())).findFirst()
                    .map(c -> new com.stockflow.order.internal.domain.TripFee.FollowUp(c.status(), c.decidedCause()))
                    .orElse(null);
            var target = com.stockflow.order.internal.domain.TripFee.decide(
                    new com.stockflow.order.internal.domain.TripFee.Facts(trip.status(), trip.failureReason(),
                            followUp, orderClosed(order)));
            if (target == failure.feeState()) {
                continue;
            }
            var terms = failure.redelivery();
            if (target == com.stockflow.order.internal.domain.DeliveryFailureCase.FeeState.CHARGED) {
                // Round 5 R5-2/R5-3 (owner, simplest): a fee charged again is a new item, due from this outcome; an
                // item cancelled before stays cancelled, and what was paid on it stays owed back until Accounting
                // record the refund - never credited here.
                UUID feeItem = redeliveryFees.charge(new com.stockflow.payment.api.RedeliveryFees.ChargeRedelivery(
                        orderId, failure.id(), terms.feeNet(), terms.feeTax(), by, at));
                failure.chargeRedeliveryFee(terms.feeGross(), feeItem);
            } else {
                BigDecimal paid = failure.redeliveryFeeCharged()
                        ? redeliveryFees.cancel(orderId, failure.feeInstallmentId(), at) : BigDecimal.ZERO;
                failure.unchargeRedeliveryFee(target, paid, at);
            }
            deliveryFailures.save(failure);
            log.info("Order {}: redelivery fee of the goods of receipt {} now {} (trip {} {})", order.orderNumber(),
                    failure.receiptNumber(), target, trip.status(), trip.failureReason() == null ? ""
                            : trip.failureReason());
        }
    }

    /** P7a: the GT delivery failure cases follow each delivery result; set by Spring, absent in plain unit tests. */
    private FailureCaseLifecycle failureCases;

    /** P7c: the shortfall cards whose make-up deliveries leave as shipments of the order - set by setter. */
    private com.stockflow.order.internal.domain.ShortfallCards makeUpCards;

    @org.springframework.beans.factory.annotation.Autowired
    void makeUpCards(com.stockflow.order.internal.domain.ShortfallCards cards) {
        this.makeUpCards = cards;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void failureCaseLifecycle(FailureCaseLifecycle lifecycle) {
        this.failureCases = lifecycle;
    }

    /** P7b: the shortfall cards, for the check of a correction (GT-43); set by Spring, absent in plain unit tests. */
    private ShortfallCardService shortfallCards;

    @org.springframework.beans.factory.annotation.Autowired
    void shortfallCards(@org.springframework.context.annotation.Lazy ShortfallCardService cards) {
        this.shortfallCards = cards;
    }

    private void caseFailed(Order order, UUID shipmentId, Instant at) {
        if (failureCases != null) {
            failureCases.failed(order, shipmentId, at);
        }
    }

    private void caseDelivered(Order order, UUID shipmentId, UUID by, Instant at) {
        if (failureCases != null) {
            failureCases.delivered(order, shipmentId, by, at);
        }
    }

    @Override
    public OrderSummary recordShipmentDeliveryFailed(UUID orderId, UUID shipmentId,
                                                     com.stockflow.order.api.DeliveryFailureReason reason, String note,
                                                     UUID by) {
        return recordShipmentDeliveryFailed(orderId, shipmentId, reason, note, clock.instant(), by);
    }

    @Override
    public OrderSummary recordShipmentDeliveryFailed(UUID orderId, UUID shipmentId,
                                                     com.stockflow.order.api.DeliveryFailureReason reason, String note,
                                                     Instant at, UUID by) {
        Order order = lockOrder(orderId);
        if (!order.recordShipmentDeliveryFailed(shipmentId, reason, note, at, by)) {
            return toSummary(order);
        }
        log.info("Order {}: shipment {} not delivered ({}), order {}", order.orderNumber(), shipmentId, reason,
                order.status());
        followDeliveryFailureHold(order, by, at);
        OrderSummary summary = saved(order);
        // P7a (17 §4.15 step 62, GT-2): the case opens now, not when the goods come back.
        caseFailed(order, shipmentId, at);
        reevaluateTripFees(order, by, at);
        return summary;
    }

    /**
     * P5 (09 §4.3 step 4, BR-46): the order keeps the cartons received; its status does not move (stays SHIPPED,
     * never delivered in full while the shortfall waits (17 §5.1); then {@code ShipmentDeliveredWithExceptions}, after
     * commit, for the draft invoice (P6), the shortfall card (P7) and the installment split (P8). No
     * {@code OrderDelivered}: nothing comes due here. Under the order's row lock, after the shipment's (fulfillment
     * locked it first), as a delivery.
     */
    @Override
    public OrderSummary recordShipmentDeliveredWithExceptions(com.stockflow.order.api.ShipmentExceptions delivery) {
        Order order = lockOrder(delivery.orderId());
        java.util.Map<UUID, Integer> received = new java.util.LinkedHashMap<>();
        delivery.lines().forEach(l -> received.merge(l.orderLineId(), l.receivedCartons(), Integer::sum));
        if (!order.recordShipmentDeliveredWithExceptions(delivery.shipmentId(), delivery.receivedPackageCount(),
                received, delivery.deliveredOn(), delivery.at(), delivery.by())) {
            return toSummary(order);
        }
        log.info("Order {}: shipment {} delivered with exceptions ({} received, {} refused, {} missing), order {}",
                order.orderNumber(), delivery.shipmentId(), delivery.receivedPackageCount(),
                delivery.refusedPackageCount(), delivery.missingPackageCount(), order.status());
        followDeliveryFailureHold(order, delivery.by(), delivery.at());
        OrderSummary summary = saved(order);
        // P7a: a redelivery delivered with exceptions closes its case; the shortfall is a card (P7b).
        caseDelivered(order, delivery.shipmentId(), delivery.by(), delivery.at());
        com.stockflow.order.internal.domain.OrderShipment shipment = order.shipments().stream()
                .filter(s -> s.id().equals(delivery.shipmentId())).findFirst().orElseThrow();
        events.publish(new com.stockflow.contracts.ShipmentDeliveredWithExceptions(
                com.stockflow.common.id.Identifiers.newId(), order.id().value(), order.orderNumber().value(),
                order.customerId(), delivery.shipmentId(),
                shipment.carriage() == null ? null : shipment.carriage().shipmentCode(), shipment.deliveryBatchId(),
                delivery.deliveredOn(), delivery.receivedPackageCount(), delivery.refusedPackageCount(),
                delivery.missingPackageCount(), delivery.lines().stream()
                        .map(l -> new com.stockflow.contracts.ShipmentDeliveredWithExceptions.Line(l.orderLineId(),
                                l.sku(), l.receivedCartons(), l.refusedCartons(), l.missingCartons(),
                                l.refusedByCriterion()))
                        .toList(), delivery.by(), delivery.at()));
        reevaluateTripFees(order, delivery.by(), delivery.at());
        return summary;
    }

    @Override
    public OrderSummary correctShipmentFailureReason(UUID orderId, UUID shipmentId,
                                                     com.stockflow.order.api.DeliveryFailureReason reason,
                                                     String note, UUID by) {
        Order order = lockOrder(orderId);
        // The case of the returned goods keeps the shipment's reason (tg_delivery_failure_case): Sales decide on it, so
        // it does not move under them once the goods are received back. A case opened at the carrier's report (17 §4.15
        // step 62) follows a correction while the goods are on their way - within the same side of LOST / DAMAGED,
        // which the shipment checks - and is fixed from its receipt on.
        var opened = deliveryFailures.findByShipment(shipmentId);
        if (opened.isPresent() && !(opened.get().awaitingReceipt()
                && opened.get().status() == com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN)) {
            throw new BusinessException(ErrorCode.SHIPMENT_FAILURE_REASON_LOCKED, ("The goods of shipment %s of order %s "
                    + "were received back and their case opened: its failure reason stays").formatted(shipmentId,
                    order.orderNumber()));
        }
        if (!order.correctShipmentFailureReason(shipmentId, reason, note)) {
            return toSummary(order);
        }
        log.info("Order {}: failure reason of shipment {} corrected to {}", order.orderNumber(), shipmentId, reason);
        // A correction to the carrier's reason (LOST / DAMAGED) undoes the failure Sales were to decide: the hold it put
        // on is lifted in the manager's name (ck_order_hold_resolution: a resolved hold says by whom).
        Instant at = clock.instant();
        followDeliveryFailureHold(order, by, at);
        OrderSummary summary = saved(order);
        opened.ifPresent(failure -> {
            com.stockflow.order.internal.domain.OrderShipment shipment = order.shipments().stream()
                    .filter(s -> s.id().equals(shipmentId)).findFirst().orElseThrow();
            failure.followShipmentReason(reason, shipment.failureNote());
            deliveryFailures.save(failure);
        });
        // Round 4 m4-1: a redelivery trip's reason is one of its fee's facts.
        reevaluateTripFees(order, by, at);
        return summary;
    }

    @Override
    public OrderSummary correctShipmentToFailed(UUID orderId, UUID shipmentId,
                                                com.stockflow.order.api.DeliveryFailureReason reason, String note,
                                                Instant at, UUID by) {
        Order order = lockOrder(orderId);
        OrderShipmentStatus before = shipmentOf(order, shipmentId).status();
        java.util.Map<UUID, Integer> receivedBefore = order.receivedCartonsOf(shipmentId);
        if (!toFailed(order, shipmentId, reason, note, at, by)) {
            return toSummary(order);
        }
        return corrected(order, shipmentId, before, receivedBefore, null, by, at);
    }

    /**
     * The order's side of a delivery corrected to a failure (09 §4.3 step 5, E17; P6 from a delivery with exceptions
     * too). WF-05, the gap left after TH-1: a return against this delivery says the customer received its goods - they
     * claim for them, and the claim's refund, its cartons in quarantine and its invoice adjustment all stand on the
     * delivery. Undoing the delivery under them would leave a refund for goods "never delivered", an installment taken
     * back while its refund is credited to it, and an invoice reduced twice. Read under the order's lock, which opening a
     * return takes too: one of the two sees the other. A carrier that really failed is settled by closing the return
     * first (rejected or cancelled); a resolved one stays, and so does the delivery.
     */
    private boolean toFailed(Order order, UUID shipmentId, com.stockflow.order.api.DeliveryFailureReason reason,
                             String note, Instant at, UUID by) {
        if (repository.hasReturnAgainst(order.id().value(), shipmentId)) {
            throw new BusinessException(ErrorCode.ORDER_DELIVERY_HAS_RETURN, ("Shipment %s of order %s has a return "
                    + "request against it: its delivery is not corrected to a failure").formatted(shipmentId,
                    order.orderNumber()));
        }
        if (!order.correctShipmentToFailed(shipmentId, reason, note, at, by)) {
            return false;
        }
        log.info("Order {}: shipment {} corrected to not delivered ({}), order {}", order.orderNumber(), shipmentId,
                reason, order.status());
        return true;
    }

    /**
     * P6 (09 §4.3 step 10, §5.1; 17 §5.1; E17): the warehouse manager's correction of a delivery result, in
     * fulfillment's transaction, under the order's row lock taken after the shipment's (the handover's order). A
     * failure takes today's failure path ({@link #toFailed}); a delivery of every carton is delivered as any
     * ({@code OrderDelivered}); a delivery with exceptions moves nothing but the shipment - an order delivered in full
     * goes back to SHIPPED. {@code DeliveryOutcomeCorrected} names the cartons received per line before and after.
     */
    @Override
    public OrderSummary correctShipmentOutcome(com.stockflow.order.api.ShipmentOutcomeCorrection correction) {
        Order order = lockOrder(correction.orderId());
        order.requireDeliveriesCorrectable();
        UUID shipmentId = correction.shipmentId();
        OrderShipmentStatus before = shipmentOf(order, shipmentId).status();
        if (before == OrderShipmentStatus.DELIVERY_FAILED && correction.outcome() != OrderShipmentStatus.DELIVERY_FAILED
                && failureCases != null) {
            // P7a: a redelivery decided on the failure stands; it is withdrawn first.
            failureCases.requireCorrectable(shipmentId);
        }
        if (!before.correctableTo(correction.outcome()) && before != correction.outcome()) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s of order %s is %s: "
                    + "it has no delivery result to correct to %s").formatted(shipmentId, order.orderNumber(), before,
                    correction.outcome()));
        }
        java.util.Map<UUID, Integer> receivedBefore = order.receivedCartonsOf(shipmentId);
        Instant at = correction.at();
        UUID by = correction.by();
        boolean changed = switch (correction.outcome()) {
            case DELIVERY_FAILED -> toFailed(order, shipmentId, java.util.Objects.requireNonNull(
                    correction.failureReason(), "failureReason"), correction.failureNote(), at, by);
            case DELIVERED -> order.correctShipmentToDelivered(shipmentId,
                    correction.deliveredAt() == null ? at : correction.deliveredAt(), by);
            case DELIVERED_WITH_EXCEPTIONS -> order.correctShipmentToExceptions(shipmentId,
                    correction.receivedPackageCount(), correction.receivedCartons(), correction.deliveredOn(),
                    correction.deliveredAt() == null ? at : correction.deliveredAt(), by);
            default -> throw new IllegalStateException(correction.outcome().name());
        };
        if (!changed) {
            return toSummary(order);
        }
        log.info("Order {}: shipment {} corrected from {} to {}, order {}", order.orderNumber(), shipmentId, before,
                correction.outcome(), order.status());
        return corrected(order, shipmentId, before, receivedBefore, correction.correctionId(), by, at);
    }

    /**
     * What follows every correction of a delivery result: the DELIVERY_FAILED hold, the order written (its own events -
     * {@code OrderDelivered} for a delivery of every carton), {@code DeliveryOutcomeCorrected}, and the redelivery fees
     * re-evaluated - a redelivery whose delivery made its fee due may not have arrived after all (round 3, R3-2, R3-3).
     */
    private OrderSummary corrected(Order order, UUID shipmentId, OrderShipmentStatus before,
                                   java.util.Map<UUID, Integer> receivedBefore, UUID correctionId, UUID by, Instant at) {
        com.stockflow.order.internal.domain.OrderShipment shipment = shipmentOf(order, shipmentId);
        if (shortfallCards != null) {
            // P7b, GT-43: cartons reduced off the order are not given back by a correction - a reduction is final.
            shortfallCards.requireNoReductionUndone(shipmentId, order.receivedCartonsOf(shipmentId));
        }
        if (failureCases != null && before == OrderShipmentStatus.DELIVERY_FAILED
                && shipment.status() != OrderShipmentStatus.DELIVERY_FAILED) {
            // P7a: closed before the hold is weighed, so a failure corrected away lifts it.
            failureCases.correctedAway(order, shipmentId, by, at);
        }
        followDeliveryFailureHold(order, by, at);
        OrderSummary summary = saved(order);
        if (shipment.status() == OrderShipmentStatus.DELIVERY_FAILED) {
            caseFailed(order, shipmentId, at);
        } else if (shipment.status() == OrderShipmentStatus.DELIVERED
                || shipment.status() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            caseDelivered(order, shipmentId, by, at);
        }
        java.util.Map<UUID, Integer> receivedAfter = order.receivedCartonsOf(shipmentId);
        events.publish(new com.stockflow.contracts.DeliveryOutcomeCorrected(Identifiers.newId(), correctionId,
                order.id().value(), order.orderNumber().value(), order.customerId(), shipmentId,
                shipment.carriage() == null ? null : shipment.carriage().shipmentCode(), shipment.deliveryBatchId(),
                shipment.deliveredOn(), before.name(), shipment.status().name(), total(receivedBefore),
                total(receivedAfter), lines(receivedBefore), lines(receivedAfter), by, at));
        reevaluateTripFees(order, by, at);
        return summary;
    }

    private static int total(java.util.Map<UUID, Integer> cartons) {
        return cartons.values().stream().mapToInt(Integer::intValue).sum();
    }

    private static java.util.List<com.stockflow.contracts.DeliveryOutcomeCorrected.Line> lines(
            java.util.Map<UUID, Integer> cartons) {
        return cartons.entrySet().stream()
                .map(e -> new com.stockflow.contracts.DeliveryOutcomeCorrected.Line(e.getKey(), e.getValue()))
                .toList();
    }

    private static com.stockflow.order.internal.domain.OrderShipment shipmentOf(Order order, UUID shipmentId) {
        return order.shipments().stream().filter(s -> s.id().equals(shipmentId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_SHIPMENT_NOT_FOUND, "Order %s has no shipment %s"
                        .formatted(order.orderNumber(), shipmentId)));
    }

    @Override
    public OrderSummary recordShipmentReturned(UUID orderId, UUID shipmentId, UUID by) {
        return recordShipmentReturned(orderId, shipmentId, clock.instant(), by);
    }

    @Override
    public OrderSummary recordShipmentReturned(UUID orderId, UUID shipmentId, Instant at, UUID by) {
        Order order = lockOrder(orderId);
        if (!order.recordShipmentReturned(shipmentId, at, by)) {
            return toSummary(order);
        }
        // WF-05 Q-7 (BE-14, L-I8): nothing is closed or settled on the carrier's word; at the return receipt
        // (DeliveryFailureService.goodsReceived) a LOST / DAMAGED shipment's units are closed and settled
        // (settleShipmentClosure), and any other reason's are owed again and the order held for Sales' decision
        // (redelivery spec R1, recordDeliveryFailureHold). 17 §4.15 step 62 (D58 (2)): for a reason Sales decide, the
        // order does not go RETURNED, its case opens now - Sales see it and may decide while the goods are on their way -
        // and no later batch is released until the receipt (G1, OrderReleaseService).
        boolean opensCase = order.awaitsDecisionFromReport(shipmentId)
                && deliveryFailures.findByShipment(shipmentId).isEmpty();
        // Team decision 2026-12-02: the order is ON_HOLD from the failure, not from the receipt (normally since the
        // shipment's DELIVERY_FAILED already; here for a shipment reported back with no failure recorded first).
        followDeliveryFailureHold(order, by, at);
        OrderSummary summary = saved(order);
        if (opensCase) {
            openCaseAtReport(order, shipmentId, at);
        }
        log.info("Order {}: shipment {} reported back by the carrier; order {}, its units wait for the return receipt",
                order.orderNumber(), shipmentId, order.status());
        reevaluateTripFees(order, by, at);
        return summary;
    }

    /**
     * The case of a shipment reported back for a reason Sales decide, OPEN from the report (17 §4.15 step 62, §5.7), at
     * the order's shipping warehouse - where the goods come back to (17 BR-18). An order that never chose one (an order
     * from before shipping warehouses) has its case opened at the receipt instead, as before.
     */
    private void openCaseAtReport(Order order, UUID shipmentId, Instant at) {
        UUID warehouse = order.shippingWarehouseId() != null ? order.shippingWarehouseId() : order.warehouseId();
        if (warehouse == null) {
            log.warn("Order {}: shipment {} came back with no shipping warehouse known; its case opens at the receipt",
                    order.orderNumber(), shipmentId);
            return;
        }
        com.stockflow.order.internal.domain.OrderShipment shipment = order.shipments().stream()
                .filter(s -> s.id().equals(shipmentId)).findFirst().orElseThrow();
        deliveryFailureChanged(deliveryFailures.save(com.stockflow.order.internal.domain.DeliveryFailureCase
                .openAtReport(Identifiers.newId(), order.id().value(), shipmentId, shipment.deliveryBatchId(),
                        warehouse, shipment.failureReason() == null
                                ? com.stockflow.order.api.DeliveryFailureReason.OTHER : shipment.failureReason(),
                        shipment.failureNote(), shipment.quantities(),
                        at.truncatedTo(java.time.temporal.ChronoUnit.MICROS))), order);
    }

    /**
     * A delivery-failure case was opened or moved here (CHAT-HOP-DONG D11.3, F14): said inside this transaction, after
     * the order's lock, as {@code DeliveryFailureService} says its own moves.
     */
    private void deliveryFailureChanged(com.stockflow.order.internal.domain.DeliveryFailureCase failure, Order order) {
        events.publish(new com.stockflow.contracts.DeliveryFailureCaseChanged(Identifiers.newId(), failure.id(),
                order.id().value(), order.orderNumber().value(), order.customerId(), failure.status().name(),
                clock.instant()));
    }

    /**
     * WF-05 X-1 / X-2 (Q-2, Q-7, Q-12): the money of a shipment whose units the order just closed without delivering
     * them - at its return receipt, or as lost - settled by payment in this transaction, under the order's lock: the
     * shipment's own batch first, then older debt, what was paid above that refundable (Q-2) - and the share of the
     * shipping fee waived with it (Q-19), which payment works out from the order's fee and goods ({@link
     * #shippingFeeOf}). Dated by this transaction's clock, never the carrier's (BE-32). The closure is an entry of the
     * order's history like a closure of the rest ({@code order_remainder_closure}, keyed by the closure id: written
     * once). {@code ShipmentReturnSettled}, registered by the aggregate, is published when the caller saves the order.
     *
     * <p>The order is written before payment is asked: payment's triggers read the order's shipments
     * ({@code tg_order_settlement_shipping_waiver}), and they must see the closure. Payment's waiver is then kept on
     * the shipment, which the caller's save writes ({@code order_shipment.shipping_fee_waived}, 0 to its amount
     * once).</p>
     */
    void settleShipmentClosure(Order order, Order.ShipmentClosure closure,
                               com.stockflow.payment.api.SettleShipmentReturnCommand.Cause cause, String note, UUID by,
                               Instant settledAt) {
        UUID orderId = order.id().value();
        remainderClosures.save(new OrderRemainderClosureJpaEntity(Identifiers.newId(), orderId, closure.closureId(),
                CancellationReasonCode.DELIVERY_FAILED.name(), note, by, settledAt));
        if (order.paidByContract()) {
            repository.save(order);
            paymentService.settleShipmentReturn(new com.stockflow.payment.api.SettleShipmentReturnCommand(orderId,
                    closure.shipmentId(), closure.deliveryBatchId(), closure.closureId(), closure.goodsValue(), cause,
                    settledAt, by, HandedOverBatches.of(order), shippingFeeOf(order)))
                    // Q-19: payment's answer is kept on the shipment, for invoicing to bill the fee less it.
                    .ifPresent(settled -> order.recordShippingFeeWaived(closure.shipmentId(),
                            settled.shippingFeeWaived()));
        }
        log.info("Order {}: shipment {} closed ({}), goods worth {} {} settled; order {}", order.orderNumber(),
                closure.shipmentId(), cause, closure.goodsValue(), order.total().currency(), order.status());
    }

    /**
     * WF-05 Q-19 (owner, 23/11): what payment waives the shipping fee by - the order's shipping fee line with its VAT,
     * and every goods line with its VAT as signed (never less the units closed since: the shares of the shipments
     * brought back add up against one fixed whole, so all of them waive the whole fee). The plate fee lines are in
     * neither. {@code NONE} for an order without a shipping fee line.
     *
     * <p>{@code endsWithNothingDelivered} (Q-19 edge, owner 23/11): read from the order as this return or closure left
     * it - nothing of it delivered ({@link Order#deliveredSomething}, the definition the contract's liquidation (Q-6)
     * and the customer's PARTIALLY_RETURNED read too) and nothing more coming ({@link Order#deliveriesOver}). Then the
     * order is a whole return, and payment waives what is left of the fee, whichever came last - the shipment brought
     * back, or the rest closed before it shipped.</p>
     */
    static com.stockflow.payment.api.SettleShipmentReturnCommand.ShippingFee shippingFeeOf(Order order) {
        BigDecimal fee = order.fees().stream()
                .filter(line -> line.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE)
                .map(line -> line.gross().amount()).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (fee.signum() == 0) {
            return com.stockflow.payment.api.SettleShipmentReturnCommand.ShippingFee.NONE;
        }
        BigDecimal goods = order.lines().stream().map(line -> line.grossTotal().amount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new com.stockflow.payment.api.SettleShipmentReturnCommand.ShippingFee(fee, goods,
                endsWithNothingDelivered(order));
    }

    /** {@link #shippingFeeOf}, never as a whole return: a return closed by a termination stays the customer's (A1). */
    private static com.stockflow.payment.api.SettleShipmentReturnCommand.ShippingFee notAWholeReturn(Order order) {
        var fee = shippingFeeOf(order);
        return fee.fee().signum() == 0 ? fee
                : new com.stockflow.payment.api.SettleShipmentReturnCommand.ShippingFee(fee.fee(),
                        fee.orderGoodsValue(), false);
    }

    /** Q-19 edge: the order, as it stands now, ended with nothing of it delivered and nothing more coming. */
    static boolean endsWithNothingDelivered(Order order) {
        return !order.deliveredSomething() && order.deliveriesOver();
    }

    /** The note a closure at the return receipt is recorded with in the order's history. */
    static String returnedShipmentNote() {
        return VIETNAMESE.getString("order.closure.returnedShipment");
    }

    /** The order as it stands now, read under its lock. */
    OrderSummary summaryOf(UUID orderId) {
        return toSummary(lockOrder(orderId));
    }

    /** Saves a locked order a closure changed, and publishes what it registered. */
    OrderSummary saveClosed(Order order) {
        return saved(order);
    }

    /**
     * P7a fix (17 §4.15, BR-42): a failed delivery whose case the system closed at the receipt - LOST / DAMAGED, the
     * carrier's, settled there - leaves nothing for Sales to decide, so the DELIVERY_FAILED hold the failure raised is
     * lifted (and what it suspended restored) once no other case of the order is OPEN; read again under the lock the
     * caller holds, so the receipt's own writes are seen.
     */
    void followFailureHoldAfterReceipt(UUID orderId, UUID by, Instant at) {
        Order order = lockOrder(orderId);
        if (order.deliveryFailureHoldUndone()) {
            followDeliveryFailureHold(order, by, at);
            saved(order);
        }
    }

    private org.springframework.context.ApplicationEventPublisher publisher;
    private org.springframework.beans.factory.ObjectProvider<ShippingWarehouseService> shippingWarehouses;

    /** Round 3 R3-4: what a missed ride needs - set by setter, as {@link #redeliveryFees}. */
    @org.springframework.beans.factory.annotation.Autowired
    void missedRides(org.springframework.context.ApplicationEventPublisher publisher,
                     org.springframework.beans.factory.ObjectProvider<ShippingWarehouseService> shippingWarehouses) {
        this.publisher = publisher;
        this.shippingWarehouses = shippingWarehouses;
    }

    /**
     * {@inheritDoc}
     *
     * <p>WF-05 redelivery review round 3 R3-4, round 4 R4-1 / R4-3 (owner): "with the next batch" means no trip of their
     * own. Called once a load plan finished leaving; decided only when the batch the goods ride with was handed over in
     * full - every vehicle carrying it gone ({@code DeliveryBatchService.onItsWayOut} empty). Each case of the order
     * released to ride with a batch, not handed over and not in {@code stillRiding}, then missed its ride: its decision
     * is withdrawn ({@code DeliveryFailureCase.missedTheRide}: OPEN, reason MISSED_RIDE, nothing charged), its holds on
     * stock not picked are released and the goods held for the case again as an OPEN case wants them,
     * {@code RedeliveryWithdrawn} has fulfillment cancel its task (goods never handed over: still in the warehouse) and
     * Sales told in their inbox after the commit ({@code MissedRideNotices}, round 5 m5-5); the case is in their work
     * queue as any OPEN case, its answer period restarted (round 5 R5-4). Audited per case withdrawn
     * ({@code MissedRideWithdrawal}, round 5 m5-1), never for a call that finds nothing missed. The order is not put on
     * hold - nothing of the batch waits at the dock any more, and the next release refuses while a case waits for
     * Sales (OrderReleaseService). Sales decide again: a trip of its own with its fee, or termination.</p>
     */
    @Override
    public void withdrawMissedRides(UUID orderId, java.util.Set<UUID> stillRiding, UUID by, Instant at) {
        Order order = lockOrder(orderId);
        if (!order.paidByContract() || batches.onItsWayOut(order).isPresent()) {
            return;
        }
        java.util.List<com.stockflow.order.internal.domain.DeliveryFailureCase> missed = deliveryFailures.ofOrder(orderId).stream()
                .filter(com.stockflow.order.internal.domain.DeliveryFailureCase::released)
                .filter(c -> c.redeliveryMode() == com.stockflow.order.internal.domain.RedeliveryMode.WITH_NEXT_BATCH)
                // A GT case stays REDELIVERY (released) after its goods left, until their result (GT-30): one whose
                // redelivery was handed over - on any vehicle of the plan, BR-56 - rode with its batch.
                .filter(c -> c.redeliveryShipmentId() == null)
                .filter(c -> stillRiding == null || !stillRiding.contains(c.id())).toList();
        if (missed.isEmpty()) {
            return;
        }
        for (com.stockflow.order.internal.domain.DeliveryFailureCase failure : missed) {
            missedRideWithdrawal.withdraw(failure, at);
            deliveryFailureChanged(failure, order);
            log.warn("Order {}: delivery batch left without the goods of return receipt {} riding with it; the decision "
                    + "to deliver them again is withdrawn for Sales to decide again", order.orderNumber(),
                    failure.receiptNumber());
        }
        ShippingWarehouseService warehouses = shippingWarehouses == null ? null : shippingWarehouses.getIfAvailable();
        if (warehouses != null && warehouses.holdReturnedGoods(order)) {
            repository.save(order);
        }
        if (publisher != null) {
            missed.forEach(failure -> publisher.publishEvent(new com.stockflow.contracts.RedeliveryWithdrawn(orderId,
                    order.orderNumber().value(), failure.id(), by, at)));
        }
    }

    private MissedRideWithdrawal missedRideWithdrawal;

    /** Round 5 m5-1: one case's withdrawal, audited per case - set by setter, as {@link #redeliveryFees}. */
    @org.springframework.beans.factory.annotation.Autowired
    void missedRideWithdrawal(MissedRideWithdrawal missedRideWithdrawal) {
        this.missedRideWithdrawal = missedRideWithdrawal;
    }

    /**
     * Redelivery spec PR 2: payment opens a redelivery's fee item when it is handed over ({@link #recordHandover}).
     * Injected by setter, as {@link #returnRequests}: the constructor is the one every module test builds.
     */
    @org.springframework.beans.factory.annotation.Autowired
    void redeliveryFees(com.stockflow.payment.api.RedeliveryFees redeliveryFees) {
        this.redeliveryFees = redeliveryFees;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void returnRequests(org.springframework.beans.factory.ObjectProvider<ReturnRequestService> returnRequests) {
        this.returnRequests = returnRequests;
    }

    /**
     * WF-05 fix plan, section 2: Sales decided the delivery failure the order was held for - the goods are delivered
     * again (redelivery spec PR 2). The DELIVERY_FAILED hold is lifted and its row resolved; the order is
     * PARTIALLY_FULFILLED, owing that delivery - unless a hold it was under, or one raised while it waited, is still open
     * ({@link #heldMeanwhile}): the order is then held again for it, as it was, so a FRAUD, ADDRESS, PAYMENT or
     * INVENTORY concern never slips past the decision. Called by {@link DeliveryFailureService} in its transaction; an
     * order held for something else is refused by the aggregate.
     */
    Order resumeAfterDeliveryFailure(UUID orderId, String note, UUID by, Instant at) {
        Order order = lockOrder(orderId);
        String heldFor = order.holdNote();
        order.resolveDeliveryFailure(note, by, at);
        resolveHoldRow(order, heldFor, note, by, at, false);
        restoreSuspended(order, at);
        Order saved = repository.save(order);
        events.publishEventsOf(order);
        return saved;
    }

    /**
     * The order, no longer on hold, stands again on the newest hold suspended under its failed delivery that Sales may
     * resolve ({@link #restorable}): the row is no longer suspended and the order is held for its reason, note and
     * raiser. Nothing when none is left.
     */
    private void restoreSuspended(Order order, Instant at) {
        if (order.status() == OrderStatus.ON_HOLD) {
            return;
        }
        holds.findByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(order.id().value()).stream()
                .filter(row -> row.getSuspendedAt() != null && restorable(row.getReason())).findFirst()
                .ifPresent(row -> {
                    order.putOnHold(com.stockflow.order.api.HoldReason.valueOf(row.getReason()), row.getNote(),
                            row.getRaisedBy(), at);
                    row.restore();
                    holds.saveAndFlush(row);
                    log.info("Order {}: its {} hold, suspended while the failed delivery was decided, holds it again",
                            order.orderNumber(), row.getReason());
                });
    }

    /**
     * A hold that arises while the order is held for a failed delivery: recorded open and suspended under it, once per
     * reason (a redelivered event records nothing more).
     */
    private void recordSuspended(UUID orderId, com.stockflow.order.api.HoldReason reason, String note, UUID by,
                                 Instant at) {
        boolean recorded = holds.findByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(orderId).stream()
                .anyMatch(row -> row.getReason().equals(reason.name()));
        if (!recorded) {
            holds.save(new OrderHoldJpaEntity(Identifiers.newId(), orderId, reason.name(), at, note, by).suspend(at));
        }
    }

    /** A hold Sales raise or resolve with a note - what holds the order again after a redelivery. */
    private static boolean restorable(String reason) {
        return java.util.Arrays.stream(com.stockflow.order.api.HoldReason.values())
                .anyMatch(known -> known.name().equals(reason) && known.raisedByHand());
    }

    /**
     * Review lifecycle M2, the one design for holds and a failed delivery (17 §4.9, BR-17; D58 (2): another hold on the
     * order is replaced, not decided): while the order is held for {@code DELIVERY_FAILED}, every other hold is
     * <b>suspended</b>, not resolved - its {@code order_hold} row stays open with {@code suspended_at} set (so
     * {@code uk_order_active_hold} still sees one hold the order stands on), and the order's hold reason says
     * DELIVERY_FAILED. A hold that arises meanwhile (a voided receipt, a short pick, one Sales raise) is recorded the same
     * way ({@link #recordSuspended}): {@link #putOnHold}, {@link #installmentsShort}. What the decision does with them:
     * <ul>
     *   <li>a redelivery ({@link #resumeAfterDeliveryFailure}, PR 2) holds the order again for the newest of them, and
     *       resolving that hold holds it for the next ({@link #restoreSuspended}) - nothing it was stopped for is
     *       forgotten;</li>
     *   <li>a termination closes what was not delivered: there is nothing left for them to stop, and they are resolved
     *       with it by the Sales user who decided, never by the warehouse receiver ({@link #resolveHoldRow}).</li>
     * </ul>
     *
     * @return the open holds other than DELIVERY_FAILED, the newest first
     */
    private java.util.List<OrderHoldJpaEntity> heldMeanwhile(UUID orderId) {
        return holds.findByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(orderId).stream()
                .filter(row -> !DELIVERY_FAILED_HOLD.equals(row.getReason())).toList();
    }

    /**
     * WF-05 fix plan, section 2 (17 §4.8 step 33, 15 §4.6 step 19): Sales decided to cancel what a failed delivery
     * left undelivered. The hold is lifted and, in the same transaction, the rest of the order is closed as
     * {@link #closeRemainder} closes it - the units that came back and those never shipped - with the fee agreed for
     * the goods already made, settled on the installments by payment. Never refunded by default: what was paid above
     * the goods delivered and the fee is what becomes refundable.
     */
    OrderSummary closeUndelivered(UUID orderId, String note, com.stockflow.order.api.CancellationFee fee, UUID by,
                                  Instant at) {
        return closeUndelivered(orderId, note, fee, null, by, at);
    }

    /**
     * The same, as a termination of a delivery failure case (17 §4.15 step 64 (c)): the labelled cartons of later
     * batches are closed too - a customer who cancelled receives nothing more (review money M3) - and the shipping fee
     * share of the shipments named is waived as a carrier's return would have (Q-19), or none when the set is empty
     * (A1, {@code DeliveryFailureService.waivesShippingFeeOnTermination}).
     *
     * @param returns the returns it closes, split by A1; null for a closure that decides none (the rules it had
     *                before)
     */
    OrderSummary closeUndelivered(UUID orderId, String note, com.stockflow.order.api.CancellationFee fee,
                                  ReturnsClosed returns, UUID by, Instant at) {
        Order order = lockOrder(orderId);
        String heldFor = order.holdNote();
        order.resolveDeliveryFailure(note, by, at);
        resolveHoldRow(order, heldFor, note, by, at, true);
        return closeRest(order, CancellationReasonCode.DELIVERY_FAILED, note, fee, returns, true, by, at);
    }

    /**
     * The rest of an order no longer held for its failed delivery closed by Sales' termination, as
     * {@link #closeUndelivered(UUID, String, com.stockflow.order.api.CancellationFee, java.util.Set, UUID, Instant)}
     * closes it, at the moment the cases were decided.
     */
    OrderSummary closeRemainderOfReturn(UUID orderId, String note, com.stockflow.order.api.CancellationFee fee,
                                        ReturnsClosed returns, UUID by, Instant at) {
        Order order = lockOrder(orderId);
        heldMeanwhile(orderId).forEach(row -> resolveWithTermination(row, note, by, at));
        return closeRest(order, CancellationReasonCode.DELIVERY_FAILED, note, fee, returns, true, by, at);
    }

    /** The note the system resolves a DELIVERY_FAILED hold with when the failure it stood on was undone. */
    static final String FAILURE_UNDONE_NOTE = "The failed delivery was undone before Sales decided: delivered after "
            + "all, or its reason corrected to the carrier's";

    /**
     * P7c (owner decision 12/12/2026, 17 BR-42, GT-9): a failed delivery no longer holds the order - its case holds
     * later batches back. What is left here is letting go of a DELIVERY_FAILED hold written before (V20270401001100
     * lifts them; one read still held is lifted at its next shipment change). The text below describes the rule of the
     * team decision of 2026-12-02 it replaced.
     *
     * Team decision 2026-12-02 (WF-05 redelivery): the order is ON_HOLD for {@code DELIVERY_FAILED} from the moment a
     * delivery of it fails for a reason Sales decide - not from the return receipt as before (17 §4.15 step 63, now
     * superseded) - and stays so while the goods come back, are received at the dispatch area they left from and are
     * put away or not, until Sales decide. Called after every change of a shipment's outcome, under the order's lock:
     * <ul>
     *   <li>a failure waits and the order is not held for it: held now ({@link Order#holdForFailedDelivery}), the hold
     *       trail written as at the receipt ({@link #recordDeliveryFailureHold}), a hold of another reason suspended;</li>
     *   <li>the order is held for it but the failure was undone before any case opened - the carrier delivered after
     *       all, or the reason was corrected to the carrier's: the system lifts the hold it put on, and restores what it
     *       suspended. A case waiting for Sales (OPEN) is theirs to decide; the system never lifts that.</li>
     * </ul>
     * Nothing closes, settles or cancels anything here.
     */
    private void followDeliveryFailureHold(Order order, UUID by, Instant at) {
        if (order.deliveryFailureHoldUndone()) {
            // P7c (owner 12/12/2026, BR-42): the case, not a hold, waits for Sales - a hold of before is let go.
            {
                String heldFor = order.holdNote();
                order.liftUndoneDeliveryFailure(FAILURE_UNDONE_NOTE, by, at);
                resolveHoldRow(order, heldFor, FAILURE_UNDONE_NOTE, by, at, false);
                // A hold the failure suspended holds the order again where it may be held; an order lifted onto a
                // status that takes no hold (the failure still pending, P7c) keeps it suspended for Sales to see.
                if (order.status().canTransitionTo(OrderStatus.ON_HOLD)) {
                    restoreSuspended(order, at);
                }
                log.info("Order {}: its failed delivery was undone; the DELIVERY_FAILED hold is lifted, order {}",
                        order.orderNumber(), order.status());
            }
            return;
        }
        order.holdForFailedDelivery(at, by).ifPresent(hold -> {
            if (hold.supersededHold()) {
                // Flushed before the DELIVERY_FAILED row is inserted: uk_order_active_hold allows one hold not suspended.
                holds.findFirstByOrderIdAndResolvedAtIsNullAndSuspendedAtIsNullOrderByRaisedAtDesc(order.id().value())
                        .ifPresent(row -> holds.saveAndFlush(row.suspend(at)));
            }
            if (hold.raised()) {
                holds.save(new OrderHoldJpaEntity(Identifiers.newId(), order.id().value(), DELIVERY_FAILED_HOLD, at,
                        hold.heldFor(), by));
                log.info("Order {}: held for its failed delivery ({}) until Sales decide", order.orderNumber(),
                        hold.heldFor() == null ? "no reason" : hold.heldFor());
            }
        });
    }

    /**
     * Redelivery spec R1: goods of a shipment brought back for a reason Sales decide were received back and the order
     * now waits for that decision ({@link Order#awaitDecisionOnReturn}). The hold trail says so, as a hold Sales raise
     * does: a DELIVERY_FAILED row raised at the receipt by whoever confirmed it (an {@code app_user}), its note the
     * shipment's reason. A hold the order was under for another reason is <b>suspended</b>, its row left open
     * ({@link #heldMeanwhile}): the warehouse receiver decided nothing about it. An order held for a failed delivery
     * already writes nothing new - the open row stands for both returns. Saved and published here; the caller holds the
     * order's lock.
     */
    void recordDeliveryFailureHold(Order order, Order.HoldForDecision hold, UUID by, Instant at) {
        if (hold.supersededHold()) {
            // Flushed before the DELIVERY_FAILED row is inserted: uk_order_active_hold allows one hold not suspended.
            holds.findFirstByOrderIdAndResolvedAtIsNullAndSuspendedAtIsNullOrderByRaisedAtDesc(order.id().value())
                    .ifPresent(row -> holds.saveAndFlush(row.suspend(at)));
        }
        if (hold.raised()) {
            holds.save(new OrderHoldJpaEntity(Identifiers.newId(), order.id().value(), DELIVERY_FAILED_HOLD, at,
                    hold.heldFor(), by));
        }
        saved(order);
    }

    /**
     * Resolves the order's open DELIVERY_FAILED row with Sales' decision on the failed delivery, and - for a termination
     * - every hold suspended under it, by the same Sales user ({@link #heldMeanwhile}). An order held before RTM-RETURNED
     * has no DELIVERY_FAILED row (the carrier reported it, nobody could be named on one): its DELIVERY_FAILED hold is put
     * on record now - raised when the shipment came back, with the order's hold note - and resolved by the decision, and
     * the row it was held under before is resolved as superseded (WF-05 review F12).
     *
     * @param heldFor the order's hold note before the decision lifted it
     */
    private void resolveHoldRow(Order order, String heldFor, String note, UUID by, Instant at, boolean termination) {
        UUID orderId = order.id().value();
        java.util.List<OrderHoldJpaEntity> open = holds.findByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(orderId);
        OrderHoldJpaEntity hold = open.stream().filter(row -> DELIVERY_FAILED_HOLD.equals(row.getReason())).findFirst()
                .orElse(null);
        if (hold == null) {
            if (open.isEmpty()) {
                return;
            }
            OrderHoldJpaEntity before = open.getFirst();
            before.resolve(by, "Superseded: a shipment came back; the order was held for the failed delivery", at);
            holds.saveAndFlush(before);
            Instant cameBack = order.shipments().stream()
                    .filter(com.stockflow.order.internal.domain.OrderShipment::isReturned)
                    .map(com.stockflow.order.internal.domain.OrderShipment::outcomeAt).filter(java.util.Objects::nonNull)
                    .max(java.util.Comparator.naturalOrder()).orElse(at);
            hold = new OrderHoldJpaEntity(Identifiers.newId(), orderId, DELIVERY_FAILED_HOLD, cameBack, heldFor, null);
        } else if (termination) {
            open.stream().filter(row -> row != null && !DELIVERY_FAILED_HOLD.equals(row.getReason()))
                    .forEach(row -> resolveWithTermination(row, note, by, at));
        }
        hold.resolve(by, note.trim(), at);
        holds.save(hold);
    }

    /** A hold suspended under a failed delivery, resolved by Sales' termination of what was not delivered. */
    private void resolveWithTermination(OrderHoldJpaEntity row, String note, UUID by, Instant at) {
        String why = "Closed with the termination of what was not delivered: " + note.trim();
        row.resolve(by, why.length() > 1000 ? why.substring(0, 1000) : why, at);
        holds.saveAndFlush(row);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary putOnHold(UUID orderId, com.stockflow.order.api.HoldReason reason, String note, UUID by) {
        Order order = lockOrder(orderId);
        if (order.heldForDeliveryFailure() && reason != com.stockflow.order.api.HoldReason.DELIVERY_FAILED
                && reason != com.stockflow.order.api.HoldReason.CREDIT) {
            // Review lifecycle M2: the failed delivery's hold stands; this one is suspended under it (heldMeanwhile),
            // and holds the order again if Sales deliver again. Review m4 / A6: every hold raised by hand is its own
            // row, with its note and raiser - never dropped because one of the same reason is recorded already.
            holds.save(new OrderHoldJpaEntity(Identifiers.newId(), orderId, reason.name(), clock.instant(), note, by)
                    .suspend(clock.instant()));
            log.info("Order {}: {} hold recorded, suspended while the failed delivery is decided", order.orderNumber(),
                    reason);
            return toSummary(order);
        }
        order.putOnHold(reason, note, by, clock.instant());
        holds.save(new OrderHoldJpaEntity(Identifiers.newId(), orderId, reason.name(), clock.instant(), note, by));
        log.info("Order {} put on hold ({})", order.orderNumber(), reason);
        return saved(order);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary resolveHold(UUID orderId, String note, UUID by) {
        Order order = lockOrder(orderId);
        // A credit hold is accounting's to decide (ORDER_CREDIT_HOLD_USE_APPROVAL from the order itself).
        if (order.paidByContract() && order.status() == OrderStatus.ON_HOLD
                && order.holdReason() != null && order.holdReason().resolvedByNote()
                && !paymentService.installmentStanding(orderId).onSigningPaid()) {
            // 4B-6 (15 §4.4 step 14, BR-13): an order of a contract goes back to work only with its installment on
            // signing paid - whatever it was held for, it was confirmed by that money and a voided receipt took it.
            throw new BusinessException(ErrorCode.ORDER_BALANCE_NOT_PAID, ("Order %s is short of its installment on "
                    + "signing; record the receipt before resolving the hold").formatted(order.orderNumber()));
        }
        order.resolveHold(note, by, clock.instant());
        holds.findFirstByOrderIdAndResolvedAtIsNullAndSuspendedAtIsNullOrderByRaisedAtDesc(orderId).ifPresent(hold -> {
            hold.resolve(by, note.trim(), clock.instant());
            holds.saveAndFlush(hold);
        });
        restoreSuspended(order, clock.instant());
        log.info("Order {}: hold resolved, now {}", order.orderNumber(), order.status());
        return saved(order);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary closeRemainder(UUID orderId, CancellationReasonCode reasonCode, String note, UUID by) {
        // Declared here, not left to the interface's default: the class's @Transactional must cover it.
        return closeRemainder(orderId, reasonCode, note, null, by);
    }

    @Override
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.TRANSITION,
            resourceType = "order", resourceId = "#orderId")
    public OrderSummary closeRemainder(UUID orderId, CancellationReasonCode reasonCode, String note,
                                       com.stockflow.order.api.CancellationFee fee, UUID by) {
        Order order = lockOrder(orderId);
        // Redelivery spec PR 2, review M5 (owner decision 10): goods that came back are closed only by Sales' decision on
        // their case - an OPEN case (on its way back or received) or one decided to be delivered again - which records
        // the cause and the footing, withdraws a redelivery (its release, its task) and settles the money as a
        // termination does. Closed here, the receipt would settle a customer-caused return as the carrier's, and a
        // REDELIVERY case would stay open for units no longer owed.
        if (order.returnAwaitingDecision()) {
            throw new BusinessException(ErrorCode.ORDER_DELIVERY_FAILURE_USE_DECISION, ("Order %s has goods on their way "
                    + "back that wait for Sales' decision; terminate that delivery failure case to close the rest")
                    .formatted(order.orderNumber()));
        }
        deliveryFailures.ofOrder(orderId).stream()
                // P7a (17 §4.15 step 67): any GT case not closed blocks the ordinary closure of the rest.
                .filter(c -> c.status() == com.stockflow.order.internal.domain.DeliveryFailureCase.Status.REDELIVERY
                        || c.undecided()
                        || c.status() == com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN
                        && order.owesUnitsOf(c.failedShipmentId()))
                .findFirst().ifPresent(c -> {
                    throw new BusinessException(ErrorCode.ORDER_DELIVERY_FAILURE_USE_DECISION, ("Order %s has the goods "
                            + "of return receipt %s %s; decide or terminate that delivery failure case to close the "
                            + "rest").formatted(order.orderNumber(), c.receiptNumber(),
                            c.status() == com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN
                                    ? "waiting for Sales" : "to deliver again"));
                });
        return closeRest(order, reasonCode, note, fee, null, false, by, clock.instant());
    }

    /**
     * The shipments a termination closes that came back for a reason Sales decided (redelivery spec R1), split by A1
     * ({@code DeliveryFailureService.waivesShippingFeeOnTermination}): those whose Q-19 share of the shipping fee is
     * waived, and those whose share stays owed.
     */
    record ReturnsClosed(java.util.Set<UUID> waived, java.util.Set<UUID> kept) {

        ReturnsClosed {
            waived = java.util.Set.copyOf(waived);
            kept = java.util.Set.copyOf(kept);
        }

        boolean any() {
            return !waived.isEmpty() || !kept.isEmpty();
        }
    }

    /**
     * The closure of the rest of a locked order: its units closed, their holds freed, the money settled, saved.
     *
     * @param returns     the returns a termination closes, by A1; null for a closure that decides none - the rules it
     *                    had before (Q-19 edge included)
     * @param termination a termination of a failed delivery (17 §4.15 step 64 (c)): the cartons labelled for later
     *                    batches are closed too, and the warehouse cancels them as a cancelled order's (money M3)
     */
    private OrderSummary closeRest(Order order, CancellationReasonCode reasonCode, String note,
                                   com.stockflow.order.api.CancellationFee fee, ReturnsClosed returns,
                                   boolean termination, UUID by, java.time.Instant now) {
        UUID orderId = order.id().value();
        // Owner decision 12/12/2026: a make-up not handed over is cancelled with the rest and its cartons reduced
        // instead; one on its way refuses the closure until its result (SHORTFALL_MAKE_UP_ON_ITS_WAY).
        if (shortfallCards != null) {
            shortfallCards.cancelMakeUpsForClosure(order, by, now);
            if (order.outstandingUnits() == 0) {
                // Nothing but the make-up was left: reduced, the order owes nothing more and there is no rest to close.
                log.info("Order {}: only its make-up was left; reduced instead, nothing else to close, now {}",
                        order.orderNumber(), order.status());
                return saved(order);
            }
        }
        boolean decided = returns != null && returns.any();
        // Measured before the closure, at the order's prices: the goods whose trip failed, for Q-19's share. Review
        // money M2: once A1 decided a termination, payment waives exactly that share - zero when none - and never the
        // Q-19 "whole return" edge when a return closed here stays owed, whatever carrier returns came before.
        BigDecimal broughtBack = decided ? order.goodsValueOf(returns.waived()) : null;
        java.util.Map<UUID, Integer> closedBefore = order.lines().stream()
                .collect(Collectors.toMap(OrderLine::id, OrderLine::cancelledQuantity));
        // WF4-CLOSE-REST (owner decision 2026-11-13, 17 §4.8 step 33): the cartons checked and labelled for it and not
        // handed over yet stay on the order and are delivered; asked under the order's lock, which every label takes
        // too (CartonCheckService.label), so none is labelled between this answer and the closure.
        // A termination (review money M3, 17 §4.15 step 64 (c): "toàn bộ phần chưa giao") keeps none: the customer who
        // cancelled is sent nothing more, and fulfillment cancels the labelled cartons (OrderRemainderClosedListener).
        com.stockflow.order.spi.LabelledNotHandedOver station = labelled.getIfAvailable();
        java.util.Map<UUID, Integer> waiting = termination || station == null ? java.util.Map.of()
                : station.unitsOf(orderId);
        BigDecimal closed = order.closeRemainder(reasonCode, note, fee, waiting, by, now);
        java.util.Map<OrderLine, Integer> closedLines = order.lines().stream()
                .filter(line -> line.cancelledQuantity() > closedBefore.get(line.id()))
                .collect(Collectors.toMap(line -> line, line -> line.cancelledQuantity() - closedBefore.get(line.id()),
                        (a, b) -> a, java.util.LinkedHashMap::new));
        // The holds of the lines with units that will not go are freed; a hold already consumed by a pick is left as
        // it is (its goods are fulfillment's to put back, G4-4).
        releaseHolds(closedLines.keySet());
        // 4B-9 (15 §4.6 step 19, BR-16): a contract order's installments owe less by the goods closed with their VAT -
        // never the mould / print or shipping fee lines (D30, D32), which closeRemainder leaves out of `closed` - but the
        // carton surcharge of the cartons closed is in it (D136, proposed rule: collected = liquidation = invoices); money
        // paid above the order's new worth pays the fee first and the rest is to refund. In this transaction, under the
        // order's lock. WF-05 TT-5: the batches whose goods left are named, so the installments of those closed go first.
        // WF-05 Q-19 edge (owner 23/11): a closure that ends, after a carrier return, an order with nothing delivered
        // waives what the shipments brought back left of the shipping fee (shippingFeeOf, read after the closure).
        // The order is written first: payment's trigger reads its shipments (tg_order_settlement_shipping_waiver).
        // Audit r3 LM-3: the batches still delivering are named too - only the one in flight, and only when labelled
        // cartons of it stay on the order (everything else still wanted was closed just now) - so payment carries what
        // the installments before delivery of the batches closed whole still owe onto the closure's fee item.
        BigDecimal waived = BigDecimal.ZERO;
        if (order.paidByContract() && closed.signum() > 0) {
            repository.save(order);
            java.util.Set<UUID> delivering = order.outstandingUnits() == 0 ? java.util.Set.of()
                    : batches.inFlight(order).map(com.stockflow.order.internal.domain.BatchInFlight::batchId)
                            .map(java.util.Set::of).orElse(java.util.Set.of());
            waived = paymentService.settleRemainderClosure(new com.stockflow.payment.api.SettleRemainderClosureCommand(
                    orderId, order.lastClosureId(), closed, fee == null ? null : fee.amount(),
                    fee == null ? null : fee.reason(), fee == null ? null : fee.detail(), by, now,
                    HandedOverBatches.of(order), decided && !returns.kept().isEmpty() ? notAWholeReturn(order)
                            : shippingFeeOf(order), delivering,
                    fee == null ? null : paymentBearer(fee.bearer()), broughtBack))
                    .map(com.stockflow.payment.api.OrderSettlementResult::shippingFeeWaived)
                    .orElse(BigDecimal.ZERO);
        }
        // WF4-CLOSE-HIST-SCHEMA: the closure is an entry of the order's history of its own, written whether or not it moved
        // the order's status (the checked cartons stay and it remains PARTIALLY_FULFILLED); a refused closure threw above.
        // Append-only, so written once payment answered: it keeps the shipping fee waived with it (Q-19 edge), which
        // invoicing reads (ShippingFeeWaivers).
        remainderClosures.save(new OrderRemainderClosureJpaEntity(Identifiers.newId(), orderId, order.lastClosureId(),
                reasonCode.name(), note, by, now, waived, order.lastClosureFeeAmount(), order.lastClosureFeeBearer()));
        log.info("Order {}: rest closed ({}), {} {} worth; now {}", order.orderNumber(), reasonCode, closed,
                order.total().currency(), order.status());
        OrderSummary summary = saved(order);
        // WF-05 BE-37 (L-I7): DELIVERED reached by closing the rest follows the order's open returns exactly as
        // DELIVERED reached by a delivery does (OrderDeliveredReturnsListener): a return opened while it was partly
        // fulfilled takes it to RETURN_REQUESTED now - before, it showed DELIVERED with a claim open.
        ReturnRequestService claims = returnRequests == null ? null : returnRequests.getIfAvailable();
        if (order.status() == OrderStatus.DELIVERED && claims != null) {
            claims.followDelivery(orderId, by);
            return toSummary(lockOrder(orderId));
        }
        return summary;
    }

    private OrderSummary saved(Order order) {
        Order saved = repository.save(order);
        closeUndecidableCancellationRequest(order);
        events.publishEventsOf(order);
        return toSummary(saved);
    }

    /**
     * E2E QA 2026-10-21: a customer's cancellation request still waiting when the order passes the point where
     * cancelling can be decided - its first carton labelled (4C-6, 08 BR-04), handed over, delivered - or is
     * cancelled another way, could only ever be refused ({@code ORDER_NOT_CANCELLABLE}), and the customer saw it pending
     * for good. It closes here, in the transaction that moved the order, as {@code EXPIRED} with a note the customer
     * reads on the order. Called after every save that may move the order; nothing to do in the common case.
     */
    private void closeUndecidableCancellationRequest(Order order) {
        OrderStatus status = order.status();
        String why;
        if (status == OrderStatus.CANCELLED) {
            why = "Closed: the order was cancelled.";
        } else if (!status.canTransitionTo(OrderStatus.CANCELLED)) {
            why = "Closed: the order is %s and can no longer be cancelled; ask for a return instead.".formatted(status);
        } else if (order.packedForGood()) {
            why = "Closed: a carton of the order is on a truck, so it can no longer be cancelled; ask for a "
                    + "return instead.";
        } else {
            return;
        }
        cancellationRequests.findPending(order.id().value()).ifPresent(request -> {
            request.expire(why, clock.instant());
            cancellationRequests.save(request);
            cancellationDecided(request, order);
            log.info("Order {}: cancellation request {} closed as EXPIRED ({})", order.orderNumber(), request.id(),
                    status);
        });
    }

    /**
     * A cancellation request was decided - approved, rejected or expired - (CHAT-HOP-DONG D11.1, F13): said inside this
     * transaction, so whoever follows the request (the chat's card) learns of it after the commit.
     */
    void cancellationDecided(CancellationRequest request, Order order) {
        events.publish(new com.stockflow.contracts.OrderCancellationRequestDecided(request.id(), order.id().value(),
                order.orderNumber().value(), order.customerId(), request.status().name(), request.decidedBy(),
                request.decidedAt()));
    }

    /** {@link #cancellationDecided(CancellationRequest, Order)} of a request whose order the caller did not load. */
    void cancellationDecided(CancellationRequest request) {
        repository.findById(new OrderId(request.orderId())).ifPresent(order -> cancellationDecided(request, order));
    }

    /** A fee line's id from the request and what it is for: a retried placement writes the same row. */
    static UUID deterministicFeeId(UUID requestId, com.stockflow.order.api.FeeKind kind,
                                   com.stockflow.common.domain.Sku sku) {
        return UUID.nameUUIDFromBytes(("order-fee:" + requestId + ":" + kind + ":" + (sku == null ? "" : sku.code()))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Stable line identity: same request, same position, same id. */
    private static UUID deterministicLineId(UUID requestId, int index) {
        return UUID.nameUUIDFromBytes((requestId + "#line#" + index).getBytes(StandardCharsets.UTF_8));
    }

    private OrderSummary toSummary(Order order) {
        return new OrderSummary(
                order.id().value(),
                order.orderNumber().value(),
                order.customerId(),
                order.status(),
                order.total(),
                order.lines().stream()
                        .map(line -> new OrderSummary.LineSummary(
                                line.id(),
                                line.sku().code(),
                                line.quantity(),
                                line.unitPrice(),
                                line.lineTotal(),
                                line.reservationIds(), line.designSnapshotId(), line.designChecksum(),
                                line.requestedDeliveryDate(), line.cartons(), line.unitsPerCarton(), line.taxRate(),
                                line.taxAmount()))
                        .toList(),
                order.placedAt(), order.createdBy(), order.lastModifiedAt(), order.lastModifiedBy(),
                order.contactName(), order.contactEmail(), order.contactPhone(),
                toSummary(order.shippingAddress()), toSummary(order.billingAddress()),
                order.warehouseId(), order.releasedAt(),
                order.status() == OrderStatus.CANCELLED
                        ? new OrderSummary.Cancellation(order.cancellationReasonCode(), order.cancellationReason(),
                                order.cancellationRetainedAmount(), order.cancellationFeeReason(),
                                order.cancellationFeeDetail(), order.cancellationFeeAmount(),
                                order.cancellationFeeBearer())
                        : null,
                lifecycleOf(order),
                new OrderSummary.Charges(order.netTotal(), order.taxTotal(), order.fees().stream()
                        .map(fee -> feeSummary(order, fee)).toList()),
                order.version());
    }

    /**
     * A fee line as read; a carton surcharge with its make-up (pricing round 2 item 7): the surcharge per carton and
     * the reason of the SKU's surcharged lines (the first line's when they differ - Order.requireCartonSurcharges keeps
     * the amount the sum), and their cartons as placed, which the amount is charged on.
     */
    static OrderSummary.FeeSummary feeSummary(Order order, com.stockflow.order.internal.domain.OrderFee fee) {
        String sku = fee.sku() == null ? null : fee.sku().code();
        if (fee.kind() != com.stockflow.order.api.FeeKind.CARTON_SURCHARGE || sku == null) {
            return new OrderSummary.FeeSummary(fee.kind(), sku, fee.amount(), fee.taxRate(), fee.taxAmount());
        }
        List<OrderLine> surcharged = order.lines().stream().filter(line -> line.cartonSurcharge() != null
                && line.cartons() != null && line.sku().code().equals(sku)).toList();
        Integer cartons = surcharged.isEmpty() ? null : surcharged.stream().mapToInt(OrderLine::cartons).sum();
        return new OrderSummary.FeeSummary(fee.kind(), sku, fee.amount(), fee.taxRate(), fee.taxAmount(),
                surcharged.isEmpty() ? null : surcharged.getFirst().cartonSurcharge().perCarton(),
                surcharged.isEmpty() ? null : surcharged.getFirst().cartonSurcharge().reason(), cartons);
    }

    /** The hold, the milestones, how much of each line went out and the shipments (G3-2). */
    static OrderSummary.Lifecycle lifecycleOf(Order order) {
        List<OrderSummary.LineProgress> progress = order.lines().stream()
                .map(line -> new OrderSummary.LineProgress(line.id(),
                        order.shipments().stream().filter(com.stockflow.order.internal.domain.OrderShipment::holdsUnits)
                                .mapToInt(s -> s.quantities().getOrDefault(line.id(), 0)).sum(),
                        order.shipments().stream()
                                .filter(s -> s.status() == com.stockflow.order.api.OrderShipmentStatus.DELIVERED)
                                .mapToInt(s -> s.quantities().getOrDefault(line.id(), 0)).sum(),
                        line.cancelledQuantity()))
                .toList();
        List<OrderSummary.Shipment> shipments = order.shipments().stream()
                .map(s -> new OrderSummary.Shipment(s.id(), s.status(), s.amount(), s.handedOverAt(),
                        s.outcomeAt(), s.failureReason(),
                        s.quantities().entrySet().stream()
                                .map(e -> new OrderSummary.ShipmentLine(e.getKey(), e.getValue())).toList(),
                        s.carriage(), s.unitsClosedAt(), s.deliveryBatchId()))
                .toList();
        return new OrderSummary.Lifecycle(order.holdReason(), order.statusBeforeHold(), order.holdNote(),
                order.packedAt(), order.shippedAt(), order.deliveredAt(), order.deliveryFailureReason(), order.completedAt(),
                order.closedAt(), order.billable(), order.amountDueBeforeHandover(), progress, shipments, order.allowPartialShipment(), order.goodsLeftAt(),
                order.firstLabeledAt(), order.loadingStartedAt());
    }

    private static CheckoutCustomer.CheckoutAddress agreedAddress(PlaceOrderCommand.AgreedAddress agreed) {
        return new CheckoutCustomer.CheckoutAddress(agreed.recipientName(), agreed.phone(), agreed.line1(),
                agreed.line2(), agreed.wardCode(), agreed.wardName(), agreed.provinceCode(), agreed.provinceName(),
                agreed.countryCode(), agreed.postalCode(), agreed.geo());
    }

    private static OrderAddressSnapshot toSnapshot(CheckoutCustomer.CheckoutAddress address) {
        return new OrderAddressSnapshot(address.recipientName(), address.phone(), address.line1(),
                address.line2(), address.wardCode(), address.wardName(), address.provinceCode(),
                address.provinceName(), address.countryCode(), address.postalCode(), address.geo());
    }

    private static OrderSummary.AddressSummary toSummary(OrderAddressSnapshot address) {
        if (address == null) return null;
        return new OrderSummary.AddressSummary(address.recipientName(), address.phone(),
                address.line1(), address.line2(), address.wardCode(), address.wardName(),
                address.provinceCode(), address.provinceName(), address.countryCode(),
                address.postalCode(), address.geo());
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> releaseStagingArea(UUID orderId) {
        return releaseDestinations == null ? Optional.empty()
                : Optional.ofNullable(releaseDestinations.stagingAreasOf(List.of(orderId)).get(orderId));
    }

    /**
     * The plate sets, whose locks a cancellation takes (SOAT-CODE-13 U1). Looked up, and injected by setter: the
     * constructor is the one the module's tests build.
     */
    @org.springframework.beans.factory.annotation.Autowired
    void plateSets(org.springframework.beans.factory.ObjectProvider<PlateSetService> plateSets) {
        this.plateSets = plateSets;
    }

    /** Injected by setter: the constructor is the one the module's tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void releaseDestinations(com.stockflow.order.internal.domain.ReleaseDestinations releaseDestinations) {
        this.releaseDestinations = releaseDestinations;
    }
}
