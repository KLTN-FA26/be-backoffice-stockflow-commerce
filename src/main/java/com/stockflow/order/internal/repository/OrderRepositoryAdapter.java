package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.OrderJpaEntity;

import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.IdLists;
import com.stockflow.common.persistence.Specs;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderStatusChange;
import com.stockflow.order.internal.entity.OrderShipmentJpaEntity;
import com.stockflow.order.internal.entity.OrderStatusHistoryJpaEntity;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.domain.OrderTransition;
import com.stockflow.order.internal.domain.ContractOrderSaved;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Implements the order domain port, plus the list-only search interface, on top of Spring Data.
 *  Same shape as {@code procurement.PurchaseOrderRepositoryAdapter} — look up, apply, save. */
@Repository
class OrderRepositoryAdapter implements OrderRepository, OrderSearchRepository {

    private final OrderJpaRepository jpa;
    private final OrderNumberSequence sequence;
    private final OrderStatusHistoryJpaRepository history;
    private final OrderShipmentJpaRepository shipments;
    private final java.time.Clock clock;
    private final jakarta.persistence.EntityManager entityManager;

    private final ApplicationEventPublisher events;

    OrderRepositoryAdapter(OrderJpaRepository jpa, OrderNumberSequence sequence,
                           OrderStatusHistoryJpaRepository history, OrderShipmentJpaRepository shipments,
                           java.time.Clock clock, jakarta.persistence.EntityManager entityManager,
                           ApplicationEventPublisher events) {
        this.events = events;
        this.entityManager = entityManager;
        this.shipments = shipments;
        this.jpa = jpa;
        this.sequence = sequence;
        this.history = history;
        this.clock = clock;
    }

    @Override
    public java.util.List<UUID> waitingForStockAtShippingWarehouse() {
        @SuppressWarnings("unchecked")
        java.util.List<UUID> ids = entityManager.createNativeQuery("""
                        SELECT id FROM ordering.customer_order
                         WHERE status IN ('CONFIRMED', 'AWAITING_STOCK', 'READY_TO_FULFILL', 'PICKING', 'PACKED',
                                          'PARTIALLY_FULFILLED')
                           AND shipping_warehouse_id IS NOT NULL
                         ORDER BY contract_signed_at, id""")
                .getResultList();
        return ids;
    }

    @Override
    public java.util.List<UUID> releaseCandidates(java.util.Collection<UUID> warehouseIds, int limit) {
        if (warehouseIds != null && warehouseIds.isEmpty()) {
            return java.util.List.of();
        }
        var query = entityManager.createNativeQuery("""
                        SELECT id FROM ordering.customer_order
                         WHERE status IN ('CONFIRMED', 'AWAITING_STOCK', 'PARTIALLY_FULFILLED')
                           AND shipping_warehouse_id IS NOT NULL
                           AND (CAST(:anyWarehouse AS boolean) OR shipping_warehouse_id IN (:warehouses))
                         ORDER BY contract_signed_at NULLS LAST, id
                         LIMIT :limit""")
                .setParameter("anyWarehouse", warehouseIds == null)
                .setParameter("warehouses", warehouseIds == null ? java.util.List.of(new UUID(0, 0))
                        : java.util.List.copyOf(warehouseIds))
                .setParameter("limit", limit);
        @SuppressWarnings("unchecked")
        java.util.List<UUID> ids = query.getResultList();
        return ids;
    }

    @Override
    public Optional<Order> findById(OrderId id) {
        return jpa.findByIdWithLines(id.value()).map(this::toDomain);
    }

    /**
     * Four statements per {@value IdLists#CHUNK} orders, not per order (review T-2): the lines with their holds first,
     * so the line's EAGER set of reservation ids is filled by that statement and not by one more per line when the
     * orders' lines are read; then the orders with those lines, their fee lines (a second bag, so a second fetch), and
     * their shipments with their quantities. Each order is then mapped exactly as {@link #findById} maps it. Chunked,
     * as JPQL binds one parameter per id and the driver takes 65,535 at most (review N-4).
     */
    @Override
    public List<Order> findAllForReading(Collection<UUID> ids) {
        List<Order> found = new java.util.ArrayList<>();
        for (List<UUID> chunk : IdLists.chunks(new java.util.LinkedHashSet<>(ids))) {
            found.addAll(readAll(chunk));
        }
        return found;
    }

    @Override
    public java.util.Map<UUID, UUID> warehouseIdsOf(Collection<UUID> ids) {
        java.util.Map<UUID, UUID> found = new HashMap<>();
        for (List<UUID> chunk : IdLists.chunks(new java.util.LinkedHashSet<>(ids))) {
            for (Object[] row : jpa.warehouseIdsOf(chunk)) {
                found.put((UUID) row[0], (UUID) row[1]);
            }
        }
        return found;
    }

    private List<Order> readAll(List<UUID> asked) {
        entityManager.createQuery("""
                        select distinct l from OrderLineJpaEntity l left join fetch l.reservationIds
                         where l.order.id in :ids""", com.stockflow.order.internal.entity.OrderLineJpaEntity.class)
                .setParameter("ids", asked).getResultList();
        List<OrderJpaEntity> entities = jpa.findAllByIdWithLines(asked);
        jpa.fetchFees(asked);
        Map<UUID, List<OrderShipmentJpaEntity>> shipmentsOf = new HashMap<>();
        shipments.findWithQuantitiesByOrderIdIn(asked).forEach(s ->
                shipmentsOf.computeIfAbsent(s.getOrderId(), k -> new java.util.ArrayList<>()).add(s));
        java.util.Comparator<OrderShipmentJpaEntity> asFindById = java.util.Comparator
                .comparing(OrderShipmentJpaEntity::getHandedOverAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparing(OrderShipmentJpaEntity::getId);
        List<Order> read = entities.stream().map(entity -> OrderPersistenceMapper.toDomain(entity,
                shipmentsOf.getOrDefault(entity.getId(), List.of()).stream().sorted(asFindById).toList())).toList();
        // P7c: a delivery with exceptions reads as settled or not from its cartons received, reduced and made up -
        // what the batches and "delivered in full" are worked out from, on a page of orders as on one.
        restoreShortfallFacts(read);
        return read;
    }

    /** The order with its shipments (G3-2): a second, small query; most orders have none or one. */
    private Order toDomain(OrderJpaEntity entity) {
        Order order = OrderPersistenceMapper.toDomain(entity,
                shipments.findByOrderIdOrderByHandedOverAtAscIdAsc(entity.getId()));
        restoreShortfallFacts(List.of(order));
        return order;
    }

    /**
     * P6: the cartons received per line of the order's shipments delivered with exceptions, read back - a correction of
     * their result (and the invoice drawn by them) starts from them. One query, only for an order that has such a
     * shipment. The orders read in bulk ({@code findAllById}) do not carry them: nothing corrects or invoices from there.
     */
    private void restoreShortfallFacts(List<Order> orders) {
        List<UUID> withExceptions = orders.stream().filter(order -> order.shipments().stream()
                        .anyMatch(s -> s.status() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS))
                .map(order -> order.id().value()).toList();
        if (withExceptions.isEmpty()) {
            return;
        }
        Map<UUID, Map<UUID, Integer>> received = new HashMap<>();
        Map<UUID, Map<UUID, Integer>> reduced = new HashMap<>();
        Map<UUID, Map<UUID, Integer>> madeUp = new HashMap<>();
        for (List<UUID> chunk : IdLists.chunks(new java.util.LinkedHashSet<>(withExceptions))) {
            shipments.findShortfallFactsOfOrders(chunk).forEach(r -> {
                if (r.getCartons() != null) {
                    received.computeIfAbsent(r.getShipmentId(), k -> new java.util.LinkedHashMap<>())
                            .put(r.getOrderLineId(), r.getCartons());
                }
                reduced.computeIfAbsent(r.getShipmentId(), k -> new java.util.LinkedHashMap<>())
                        .put(r.getOrderLineId(), r.getReduced() == null ? 0 : r.getReduced());
                madeUp.computeIfAbsent(r.getShipmentId(), k -> new java.util.LinkedHashMap<>())
                        .put(r.getOrderLineId(), r.getMadeUp() == null ? 0 : r.getMadeUp());
            });
        }
        for (Order order : orders) {
            order.shipments().stream().filter(s -> s.status() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS)
                    .forEach(s -> s.restoreReceived(s.deliveredOn(), s.receivedPackageCount(), received.get(s.id()))
                            .restoreShortfallSettled(reduced.get(s.id()), madeUp.get(s.id())));
        }
    }

    /**
     * The row lock, then the row as it is now. A copy already in the persistence context - {@link #findByIdInScope}
     * reads one before it locks - is not re-read by the locking query, so without the refresh the caller would decide
     * on the state from before the wait: a cancellation would not see the package completed while it waited (audit
     * of #109). Pending changes were flushed by the query itself, so the refresh loses nothing.
     */
    @Override
    public Optional<Order> findByIdForUpdate(OrderId id) {
        return jpa.findByIdForUpdate(id.value())
                .map(locked -> {
                    entityManager.refresh(locked);
                    return locked;
                })
                .flatMap(locked -> jpa.findByIdWithLines(locked.getId()))
                .map(this::toDomain);
    }

    /**
     * Ownership check via the inherited, ambient-scoped {@code findByIdInScope} (no lock, no fetch
     * join — it exists purely to answer "may the caller see this row?"), then the real fetch
     * through the already-proven {@link #findByIdForUpdate} path once that answer is yes. Two
     * queries rather than teaching one query both jobs, so each half stays exactly as tested as it
     * already was.
     */
    @Override
    public Optional<Order> findByIdInScopeForReading(OrderId id) {
        return jpa.findByIdInScope(id.value()).flatMap(scoped -> jpa.findByIdWithLines(scoped.getId()))
                .map(this::toDomain);
    }

    @Override
    public Optional<Order> findByIdInScope(OrderId id) {
        // The probe is let go before the lock: kept managed, the locking query would upgrade it with a version check
        // and answer a concurrent change (a package completed while this waited) with an optimistic-lock failure
        // instead of the current row the caller must decide on (audit of #109).
        return jpa.findByIdInScope(id.value())
                .flatMap(scoped -> {
                    entityManager.detach(scoped);
                    return findByIdForUpdate(new OrderId(scoped.getId()));
                });
    }

    @Override
    public Optional<Order> findByRequestId(UUID requestId) {
        return jpa.findByRequestIdWithLines(requestId).map(this::toDomain);
    }

    @Override
    public boolean hasReturnAgainst(UUID orderId, UUID shipmentId) {
        // Listed by what does not count rather than what does: a status added later counts until somebody decides
        // otherwise, which is the safe way round for a check that keeps a delivery from being undone.
        Object found = entityManager.createNativeQuery("""
                        SELECT EXISTS (SELECT 1 FROM ordering.return_request
                                        WHERE order_id = :order AND shipment_id = :shipment
                                          AND status NOT IN ('REJECTED', 'CANCELLED', 'EXPIRED'))""")
                .setParameter("order", orderId)
                .setParameter("shipment", shipmentId)
                .getSingleResult();
        return Boolean.TRUE.equals(found);
    }

    @Override
    public List<com.stockflow.order.api.OrderHoldState> holdStates(java.util.Collection<UUID> ids) {
        return ids.isEmpty() ? List.of() : jpa.holdStates(ids);
    }

    @Override
    public List<Order> findByCustomerId(UUID customerId) {
        return jpa.findByCustomerIdWithLines(customerId).stream()
                .map(this::toDomain)
                .toList();
    }

    @Override
    public OrderNumber nextOrderNumber(LocalDate date) {
        return OrderNumber.of(date, sequence.nextFor(date));
    }

    /** The reason a shipment of the order failed or came back for; OTHER when none was recorded. */
    private static com.stockflow.order.api.DeliveryFailureReason failureReasonOf(Order order) {
        return order.shipments().stream().map(com.stockflow.order.internal.domain.OrderShipment::failureReason)
                .filter(java.util.Objects::nonNull).findFirst()
                .orElse(com.stockflow.order.api.DeliveryFailureReason.OTHER);
    }

    @Override
    public Order save(Order order) {
        Optional<OrderJpaEntity> existing = jpa.findByIdWithLines(order.id().value());
        List<OrderTransition> steps = order.pullTransitions();
        if (existing.isPresent()) {
            OrderJpaEntity managed = existing.get();
            OrderStatus previous = managed.getStatus();
            OrderPersistenceMapper.applyToEntity(order, managed);
            // Saved means changed, even when only a shipment or a line below the row did: the back-office list shows
            // the orders touched last first, and auditing stamps the row only when one of its own columns moved.
            managed.touchedAt(clock.instant());
            boolean stepwise = !steps.isEmpty() && steps.getFirst().from() == previous
                    && steps.getLast().to() == order.status();
            if (stepwise) {
                // The row passes through every edge, so tg_order_status_transition checks each one: resolving a hold
                // may move the order on at once (ON_HOLD → PARTIALLY_FULFILLED → DELIVERED), and ON_HOLD → DELIVERED
                // is no edge. Every other column already holds its final value, which every step's CHECKs accept -
                // except the hold columns when the order ends ON_HOLD after a step that is not (a payment confirms it,
                // then its lapsed stock holds it: PENDING_PAYMENT → CONFIRMED → ON_HOLD). A step off hold carries
                // none of them, as ck_order_hold_* require; the final values come back for the last step.
                var finalHoldReason = managed.getHoldReason();
                var finalStatusBeforeHold = managed.getStatusBeforeHold();
                var finalHoldNote = managed.getHoldNote();
                // The same for the failed delivery's reason: a step through DELIVERY_FAILED carries one, every other
                // step none (ck_order_delivery_failure) - an order held at its failure passes DELIVERY_FAILED on its way
                // to ON_HOLD, which carries none (WF-05 redelivery, 2026-12-02). Since P9 (GT-34) no step goes through
                // DELIVERY_FAILED; kept for the rule's sake.
                var finalFailureReason = managed.getDeliveryFailureReason();
                for (int i = 0; i < steps.size() - 1; i++) {
                    OrderStatus step = steps.get(i).to();
                    managed.moveTo(step);
                    if (step != OrderStatus.ON_HOLD) {
                        managed.holdColumns(null, null, null);
                    }
                    managed.deliveryFailureColumn(step != OrderStatus.DELIVERY_FAILED ? null
                            : finalFailureReason != null ? finalFailureReason : failureReasonOf(order));
                    jpa.saveAndFlush(managed);
                }
                managed.deliveryFailureColumn(finalFailureReason);
                managed.holdColumns(finalHoldReason, finalStatusBeforeHold, finalHoldNote);
                managed.moveTo(order.status());
                steps.forEach(step -> recordTransition(order, step));
            } else if (previous != order.status()) {
                recordTransition(order, new OrderTransition(previous, order.status(), null, null, null));
            }
            // saveAndFlush, not save: @PreUpdate (which sets lastModifiedAt/lastModifiedBy) only
            // runs at flush time, so reading the entity back from a plain save() here would return
            // its stale pre-update audit fields even though the eventual UPDATE is correct. Flushed before the
            // shipments are read, so the replaced lines are written first.
            OrderJpaEntity saved = jpa.saveAndFlush(managed);
            saveShipments(order);
            announce(order);
            return toDomain(saved);
        }
        OrderJpaEntity inserted = jpa.save(OrderPersistenceMapper.toNewEntity(order));
        // A new order is inserted in the status it was placed in: one history row, from nothing.
        recordTransition(order, new OrderTransition(null, order.status(), null, null, null));
        saveShipments(order);
        announce(order);
        return toDomain(inserted);
    }

    /**
     * 4A-7: an order of a contract saved is announced here, where every path writing one passes, so its delay alerts
     * are recomputed after the commit whichever operation changed it. Other orders have no delivery batches to be late.
     */
    private void announce(Order order) {
        if (order.paidByContract()) {
            events.publishEvent(new ContractOrderSaved(order.id().value()));
        }
    }

    /** The order's shipments: a new one is inserted with its units, a known one takes its status and outcome. */
    private void saveShipments(Order order) {
        if (order.shipments().isEmpty()) {
            return;
        }
        Map<UUID, OrderShipmentJpaEntity> rows = new HashMap<>();
        shipments.findByOrderIdOrderByHandedOverAtAscIdAsc(order.id().value())
                .forEach(row -> rows.put(row.getId(), row));
        java.util.Set<UUID> leftExceptions = new java.util.HashSet<>();
        for (OrderShipment shipment : order.shipments()) {
            OrderShipmentJpaEntity known = rows.get(shipment.id());
            if (known != null && known.getStatus() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS
                    && shipment.status() != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
                leftExceptions.add(shipment.id());
            }
            OrderShipmentJpaEntity row = rows.computeIfAbsent(shipment.id(), id -> new OrderShipmentJpaEntity(id,
                    order.id().value(), shipment.quantities(), shipment.amount(), shipment.handedOverAt(),
                    shipment.handedOverBy()).withCarriage(shipment.carriage())
                    .withDeliveryBatch(shipment.deliveryBatchId()));
            row.apply(shipment.status(), shipment.outcomeAt(), shipment.outcomeBy(), shipment.failureReason(),
                    shipment.failureNote());
            row.applyUnitsClosed(shipment.unitsClosedAt(), shipment.closedGoodsValue(), shipment.shippingFeeWaived());
            row.applyDecisionFacts(shipment.pathFixedAt(), shipment.owedAgainEndedAt());
            row.applyRedelivered(shipment.redeliveredAt());
            row.applyShortfallSettled(shipment.shortfallSettledAt());
            row.applyReceived(shipment.deliveredOn(), shipment.receivedPackageCount());
            shipments.save(row);
        }
        shipments.flush();
        // P5: the cartons received per line of a shipment delivered with exceptions, once its status is written
        // (tg_order_shipment_line_received reads it). Only what the shipment holds now is written.
        for (OrderShipment shipment : order.shipments()) {
            if (leftExceptions.contains(shipment.id())) {
                // P6: a result corrected away from it takes its cartons received off the lines.
                shipments.clearReceivedCartons(shipment.id());
                continue;
            }
            shipment.receivedCartons().forEach((lineId, cartons) ->
                    shipments.recordReceivedCartons(shipment.id(), lineId, cartons));
            // P7c: how its missing cartons were settled - every line, so a line with none writes its zero.
            if (shipment.status() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
                for (UUID lineId : shipment.quantities().keySet()) {
                    shipments.recordSettledCartons(shipment.id(), lineId,
                            shipment.reducedCartons().getOrDefault(lineId, 0),
                            shipment.madeUpCartons().getOrDefault(lineId, 0));
                }
            }
        }
    }

    /**
     * Status history is written here, where every save passes, rather than at each transition in
     * the service: a transition added later is recorded without anyone remembering to. Each change carries who made
     * it and why (SCRUM-247): a cancellation's reason, a hold's reason and note, a failed delivery's reason.
     */
    private void recordTransition(Order order, OrderTransition step) {
        String reason = step.reason();
        if (reason == null && step.to() == OrderStatus.CANCELLED) {
            reason = order.cancellationReason();
        }
        if (reason != null && reason.length() > 500) {
            reason = reason.substring(0, 500);
        }
        history.save(new OrderStatusHistoryJpaEntity(Identifiers.newId(), order.id().value(),
                step.from() == null ? null : step.from().name(), step.to().name(), reason, step.actorId(),
                step.at() == null ? clock.instant() : step.at()));
    }

    @Override
    public Page<OrderSummary> search(Criteria criteria, Pageable pageable) {
        Specification<OrderJpaEntity> spec = Specification.<OrderJpaEntity>where(
                        Specs.eq("customerId", criteria.customerId()))
                .and(criteria.reopenedDrafts() ? statusInOrReopenedDraft(criteria.statuses())
                        : statusIn(criteria.statuses()))
                .and(placedBetween(criteria.placedFrom(), criteria.placedBefore()))
                .and(matches(criteria.search()))
                .and(inWarehouses(criteria.warehouseIds()))
                .and(feeBorneBy(criteria.feeBearer()))
                .and(ofCustomers(criteria.customerIds()))
                .and(criteria.awaitingShippingWarehouse() ? awaitingShippingWarehouse() : null);
        return jpa.findAll(spec, pageable).map(OrderPersistenceMapper::toListSummary);
    }

    /** Flow audit L4, "responsibleToMe": only these customers' orders; null no limit, empty none. */
    private static Specification<OrderJpaEntity> ofCustomers(java.util.Set<UUID> ids) {
        if (ids == null) {
            return null;
        }
        return (root, query, cb) -> ids.isEmpty() ? cb.disjunction() : root.get("customerId").in(ids);
    }

    /**
     * Flow audit L4: confirmed by its contract with no shipping warehouse chosen - the orders the hourly follow-up
     * reminds Sales of ({@code SalesFollowUpsAdapter.confirmedWithoutWarehouse}), so the row and the notice agree.
     */
    private static Specification<OrderJpaEntity> awaitingShippingWarehouse() {
        return (root, query, cb) -> cb.and(cb.equal(root.get("status"), com.stockflow.order.api.OrderStatus.CONFIRMED),
                cb.isNotNull(root.get("contractSignedAt")), cb.isNull(root.get("shippingWarehouseId")));
    }

    /**
     * D50: orders with a fee borne by {@code bearer} - kept with their cancellation (the order's own column) or with a
     * closure of the rest (a row of its history); null: no limit. Both are backed by partial indexes for COMPANY.
     */
    private static Specification<OrderJpaEntity> feeBorneBy(com.stockflow.order.api.CancellationFeeBearer bearer) {
        if (bearer == null) {
            return null;
        }
        return (root, query, cb) -> {
            var closures = query.subquery(Integer.class);
            var closure = closures.from(com.stockflow.order.internal.entity.OrderRemainderClosureJpaEntity.class);
            closures.select(cb.literal(1)).where(cb.equal(closure.get("orderId"), root.get("id")),
                    cb.equal(closure.get("feeBearer"), bearer));
            return cb.or(cb.equal(root.get("cancellationFeeBearer"), bearer), cb.exists(closures));
        };
    }

    /**
     * Orders shipping from (4B-7) or released to one of {@code ids}; null: no limit. Not {@code Specs.eq}/{@code in},
     * which answer "all" for a missing value: an empty set here is a caller assigned to no warehouse, who sees nothing.
     */
    private static Specification<OrderJpaEntity> inWarehouses(java.util.Set<UUID> ids) {
        if (ids == null) {
            return null;
        }
        return (root, query, cb) -> ids.isEmpty() ? cb.disjunction()
                : cb.or(root.get("shippingWarehouseId").in(ids), root.get("warehouseId").in(ids));
    }

    @Override
    public boolean inWarehouses(UUID orderId, java.util.Set<UUID> warehouseIds) {
        if (orderId == null || warehouseIds == null || warehouseIds.isEmpty()) {
            return false;
        }
        return jpa.count(Specification.<OrderJpaEntity>where((root, query, cb) -> cb.equal(root.get("id"), orderId))
                .and(inWarehouses(warehouseIds))) > 0;
    }

    @Override
    public java.util.Optional<java.time.Instant> confirmedAt(UUID orderId) {
        return history.findFirstByOrderIdAndToStatusOrderByOccurredAtAscCreatedAtAsc(orderId,
                com.stockflow.order.api.OrderStatus.CONFIRMED.name()).map(OrderStatusHistoryJpaEntity::getOccurredAt);
    }

    @Override
    public List<OrderStatusChange> history(UUID orderId) {
        return history.findByOrderIdOrderByOccurredAtAscCreatedAtAsc(orderId).stream()
                .map(row -> new OrderStatusChange(
                        row.getFromStatus() == null ? null : statusOrNull(row.getFromStatus()),
                        statusOrNull(row.getToStatus()), row.getReason(), row.getOccurredAt(), row.getActorId()))
                .toList();
    }

    /**
     * The warehouse scope is applied here, by the order's warehouse ({@code WarehouseScope.warehousesIn}): the order
     * row has no warehouse attribute for the generic data-scope filter, since an order has no warehouse until it is
     * released, and every released candidate is. The orders awaiting stock among them ({@code prePickable}) were chosen
     * by their shipping warehouse, in scope, by {@link #awaitingStockWithoutTask}.
     */
    @Override
    public Page<com.stockflow.order.api.FulfillmentCandidate> awaitingTask(UUID warehouseId,
                                                                           Collection<UUID> awaitingBatchOrders,
                                                                           Collection<UUID> prePickable,
                                                                           Pageable pageable) {
        // createTask's rule (review of #150): READY_TO_FULFILL, and no task yet; or, 07 BR-07, a PARTIALLY_FULFILLED
        // order whose latest released delivery batch has no task (the caller, fulfillment, names those orders).
        Specification<OrderJpaEntity> openable = (root, query, cb) -> {
            var firstTask = cb.and(cb.isNull(root.get("fulfilmentStartedAt")),
                    cb.equal(root.get("status"), OrderStatus.READY_TO_FULFILL));
            return awaitingBatchOrders.isEmpty() ? firstTask
                    : cb.or(firstTask, cb.and(root.get("id").in(awaitingBatchOrders),
                            cb.equal(root.get("status"), OrderStatus.PARTIALLY_FULFILLED)));
        };
        Specification<OrderJpaEntity> released = Specification.<OrderJpaEntity>where(openable)
                .and(Specs.eq("warehouseId", warehouseId))
                .and(com.stockflow.common.security.WarehouseScope.warehousesIn("warehouseId"));
        // 07 §4.1 step 1: an order awaiting stock with cartons held for its next batch, no task yet.
        Specification<OrderJpaEntity> spec = prePickable.isEmpty() ? released
                : released.or((root, query, cb) -> root.get("id").in(prePickable));
        Page<OrderJpaEntity> orders = jpa.findAll(spec, pageable);
        Map<UUID, List<com.stockflow.order.api.FulfillmentCandidate.Line>> lines = new HashMap<>();
        List<UUID> ids = orders.getContent().stream().map(OrderJpaEntity::getId).toList();
        if (!ids.isEmpty()) {
            for (Object[] row : jpa.findLineRowsByOrder(ids)) {
                lines.computeIfAbsent((UUID) row[0], id -> new java.util.ArrayList<>())
                        .add(new com.stockflow.order.api.FulfillmentCandidate.Line((UUID) row[1], (String) row[2],
                                ((Number) row[3]).intValue(), row[4] != null));
            }
        }
        return orders.map(order -> new com.stockflow.order.api.FulfillmentCandidate(order.getId(),
                order.getOrderNumber(), order.getCustomerId(), null,
                order.getWarehouseId() != null ? order.getWarehouseId() : order.getShippingWarehouseId(),
                order.getPlacedAt(), order.getReleasedAt(), lines.getOrDefault(order.getId(), List.of()),
                order.getStatus(), order.isAllowPartialShipment()));
    }

    @Override
    public List<UUID> awaitingStockWithoutTask(UUID warehouseId) {
        Specification<OrderJpaEntity> spec = Specification.<OrderJpaEntity>where((root, query, cb) -> cb.and(
                        cb.equal(root.get("status"), OrderStatus.AWAITING_STOCK),
                        cb.isNull(root.get("fulfilmentStartedAt")), cb.isNull(root.get("releasedAt"))))
                .and(Specs.eq("shippingWarehouseId", warehouseId))
                .and(com.stockflow.common.security.WarehouseScope.warehousesIn("shippingWarehouseId"));
        return jpa.findAll(spec).stream().map(OrderJpaEntity::getId).toList();
    }

    @Override
    public Map<UUID, Integer> lineCounts(Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Integer> counts = new HashMap<>();
        for (Object[] row : jpa.countLinesByOrder(orderIds)) {
            counts.put((UUID) row[0], ((Number) row[1]).intValue());
        }
        return counts;
    }

    @Override
    public Map<UUID, String> firstLineSkus(Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT DISTINCT ON (order_id) order_id, sku FROM ordering.order_line
                         WHERE order_id IN (:orders)
                         ORDER BY order_id, id""")
                .setParameter("orders", List.copyOf(new java.util.HashSet<>(orderIds)))
                .getResultList();
        Map<UUID, String> skus = new HashMap<>();
        rows.forEach(r -> skus.put((UUID) r[0], (String) r[1]));
        return skus;
    }

    @Override
    public java.util.Set<UUID> withFeeBorneByCompany(Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return java.util.Set.of();
        }
        Specification<OrderJpaEntity> spec = Specification.<OrderJpaEntity>where(
                (root, query, cb) -> root.get("id").in(orderIds)).and(feeBorneBy(
                com.stockflow.order.api.CancellationFeeBearer.COMPANY));
        return jpa.findAll(spec).stream().map(OrderJpaEntity::getId).collect(java.util.stream.Collectors.toSet());
    }

    @Override
    public java.util.Set<UUID> withShipments(Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(shipments.findOrderIdsWithShipments(orderIds));
    }

    /**
     * A status name this build no longer knows reads as null rather than failing the whole history.
     * PAID, recorded before SCRUM-460, meant what CONFIRMED means now; the append-only history keeps
     * the word, the timeline shows the state.
     */
    private static OrderStatus statusOrNull(String name) {
        if ("PAID".equals(name)) {
            return OrderStatus.CONFIRMED;
        }
        // IN_FULFILMENT, recorded before G3-2, was the warehouse working on the order: picking, as far as history
        // can tell (V20261021000100 moved live rows to PICKING or PACKED).
        if ("IN_FULFILMENT".equals(name)) {
            return OrderStatus.PICKING;
        }
        try {
            return OrderStatus.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    /**
     * Audit C1: one of {@code statuses} (none: no other status), or a DRAFT whose live contract is a draft at revision 2
     * or later - sent to the customer once, and reopened by their change request or by a supplement applied (§6.4) -
     * which the customer keeps seeing while Sales redraw it, as the portal's contract does.
     */
    private static Specification<OrderJpaEntity> statusInOrReopenedDraft(List<OrderStatus> statuses) {
        return (root, query, cb) -> {
            var contracts = query.subquery(Integer.class);
            var contract = contracts.from(com.stockflow.order.internal.entity.SalesContractJpaEntity.class);
            contracts.select(cb.literal(1)).where(cb.equal(contract.get("orderId"), root.get("id")),
                    cb.equal(contract.get("status"), com.stockflow.order.internal.domain.SalesContractStatus.DRAFT),
                    cb.greaterThan(contract.<Integer>get("revision"), 1));
            var reopened = cb.and(cb.equal(root.get("status"), OrderStatus.DRAFT), cb.exists(contracts));
            return statuses == null || statuses.isEmpty() ? reopened : cb.or(root.get("status").in(statuses), reopened);
        };
    }

    private static Specification<OrderJpaEntity> statusIn(List<OrderStatus> statuses) {
        // Empty means "not filtered" here, which Specs.in would read as "match nothing".
        return statuses == null || statuses.isEmpty() ? null : Specs.in("status", statuses);
    }

    private static Specification<OrderJpaEntity> placedBetween(java.time.Instant from, java.time.Instant before) {
        if (from == null && before == null) {
            return null;
        }
        return (root, query, cb) -> {
            var path = root.<java.time.Instant>get("placedAt");
            if (from == null) {
                return cb.lessThan(path, before);
            }
            return before == null ? cb.greaterThanOrEqualTo(path, from)
                    : cb.and(cb.greaterThanOrEqualTo(path, from), cb.lessThan(path, before));
        };
    }

    /** Contains, case-insensitive, over the fields a coordinator types from a phone call. */
    private static Specification<OrderJpaEntity> matches(String search) {
        if (search == null || search.isBlank()) {
            return null;
        }
        return Specification.<OrderJpaEntity>where(Specs.contains("orderNumber", search))
                .or(Specs.contains("contactName", search))
                .or(Specs.contains("contactPhone", search))
                .or(Specs.contains("shippingAddress.recipientName", search))
                .or(Specs.contains("shippingAddress.phone", search));
    }

    @Override
    public Page<OrderSummary> findByCustomerId(UUID customerId, Pageable pageable) {
        Specification<OrderJpaEntity> spec = Specs.eq("customerId", customerId);
        return jpa.findAll(spec, pageable).map(OrderPersistenceMapper::toSummaryWithoutLines);
    }
}
