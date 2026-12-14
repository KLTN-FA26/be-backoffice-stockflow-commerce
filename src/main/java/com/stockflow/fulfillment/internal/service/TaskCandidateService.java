package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.order.api.FulfillmentCandidate;
import com.stockflow.order.api.FulfillmentCandidates;
import com.stockflow.order.api.ReleasedBatchOfOrder;
import com.stockflow.order.api.ReleasedRedeliveryOfOrder;
import com.stockflow.fulfillment.internal.entity.PickJpaEntity;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The create-task dialog's order list. It used the sales order list, whose permission ({@code sales-orders:READ}) no
 * warehouse role holds, so a warehouse manager could open tasks but not choose an order for one. This list answers
 * to the task-opening permission instead and shows only what opening a task needs.
 */
@Service
@Transactional(readOnly = true)
class TaskCandidateService implements TaskCandidates {

    private final FulfillmentCandidates orders;
    private final WarehouseService warehouses;
    private final PickJpaRepository picks;

    TaskCandidateService(FulfillmentCandidates orders, WarehouseService warehouses, PickJpaRepository picks) {
        this.orders = orders;
        this.warehouses = warehouses;
        this.picks = picks;
    }

    @Override
    public PageResponse<FulfillmentCandidate> candidates(UUID warehouseId, int page, int size) {
        if (warehouseId != null) {
            // Scope first: whether another warehouse exists is not an out-of-scope caller's to learn.
            WarehouseScope.requireWarehouse(warehouseId);
            if (warehouses.findWarehouse(warehouseId).isEmpty()) {
                throw new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND);
            }
        }
        return orders.awaitingTask(warehouseId, ordersWithBatchToPick(warehouseId), page, size);
    }

    /**
     * 07 BR-07: an order released by delivery batch has a task per batch, so a PARTIALLY_FULFILLED order whose latest
     * released batch has no task yet is waiting for one (what {@code createTask} opens for it: {@code batchToPick}).
     * The orders do not know their tasks; the picks do, read once for the few orders that have a batch released.
     */
    private Set<UUID> ordersWithBatchToPick(UUID warehouseId) {
        List<ReleasedBatchOfOrder> released = orders.lastReleasedBatches(warehouseId);
        List<ReleasedRedeliveryOfOrder> redeliveries = orders.releasedRedeliveries(warehouseId);
        if (released.isEmpty() && redeliveries.isEmpty()) {
            return Set.of();
        }
        List<PickJpaEntity> existing = picks.findByOrderIdIn(java.util.stream.Stream.concat(
                released.stream().map(ReleasedBatchOfOrder::orderId),
                redeliveries.stream().map(ReleasedRedeliveryOfOrder::orderId)).distinct().toList());
        Set<UUID> pickedBatches = existing.stream().map(PickJpaEntity::getDeliveryBatchId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        java.util.Map<UUID, List<java.time.Instant>> picksOfCase = existing.stream()
                .filter(pick -> pick.getRedeliveryKey() != null)
                .collect(Collectors.groupingBy(PickJpaEntity::getRedeliveryKey,
                        Collectors.mapping(PickJpaEntity::getCreatedAt, Collectors.toList())));
        Set<UUID> awaiting = new java.util.HashSet<>();
        released.stream().filter(batch -> !pickedBatches.contains(batch.batchId()))
                .map(ReleasedBatchOfOrder::orderId).forEach(awaiting::add);
        // WF-05 D58 (17 §4.15 step 65): goods that came back, released to be delivered again on a trip of their own,
        // write no batch release row - their batch was picked on the first delivery - yet createTask opens a pick for
        // them (redeliveryToPick: a case released and named by no pick). Offered by that same rule.
        // GT-30: a pick opened before the case's latest release picked an earlier trip of it.
        redeliveries.stream().filter(redelivery -> picksOfCase.getOrDefault(redelivery.caseId(), List.of()).stream()
                        .noneMatch(openedAt -> com.stockflow.order.api.RedeliveryToPick.pickedForRelease(openedAt,
                                redelivery.releasedAt())))
                .map(ReleasedRedeliveryOfOrder::orderId).forEach(awaiting::add);
        return awaiting;
    }
}
