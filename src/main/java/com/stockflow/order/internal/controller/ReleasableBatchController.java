package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Flow audit L7: the warehouse manager's work row "Đợt giao đủ hàng, chờ xuất kho" - the orders the warehouse may
 * release now, by the release's own checks ({@link OrderReleases#readiness}), so the row and the order page's "Xuất kho"
 * never disagree. Behind the release permission itself; a caller limited to warehouses sees only theirs.
 */
@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "Orders")
class ReleasableBatchController {

    /** How many candidate orders are looked at, earliest signed first; {@code truncated} says there were more. */
    static final int CANDIDATES = 200;
    static final int MAX_LIMIT = 100;
    /** What the row lists: every kind of release (audit D1 added the two redelivery kinds). */
    static final java.util.Set<String> LISTED = java.util.Set.of(OrderReleases.ReleasePlan.BATCH,
            OrderReleases.ReleasePlan.ORDER, OrderReleases.ReleasePlan.REDELIVERY,
            OrderReleases.ReleasePlan.REDELIVERY_WITH_NEXT_BATCH);

    /** One order the warehouse may release now: the batch (or the whole order, kind ORDER) and where from. */
    @Schema(name = "ReleasableBatch")
    record ReleasableBatchResponse(UUID orderId, String orderNumber, UUID customerId,
                                   @Schema(description = "The customer's registered name; null when it is gone")
                                   String customerName,
                                   String customerCode, UUID warehouseId, String warehouseCode, String warehouseName,
                                   @Schema(description = "ORDER (the whole order), BATCH (the next delivery batch), "
                                           + "REDELIVERY (audit D1: Sales decided to deliver the goods of a failed "
                                           + "delivery again on a trip of their own - deliveryBatchId is the batch that "
                                           + "failed) or REDELIVERY_WITH_NEXT_BATCH (the returned goods ride with the "
                                           + "next batch, released in one step - deliveryBatchId is that next batch)")
                                   String kind,
                                   UUID deliveryBatchId, Integer batchSeq,
                                   @Schema(description = "The batch's window in force; null for kind ORDER")
                                   LocalDate windowStart, LocalDate windowEnd,
                                   @Schema(description = "The cartons of the batch it releases, all held; null for "
                                           + "REDELIVERY (the returned goods are held as it is released)")
                                   Integer cartons) {
    }

    @Schema(name = "ReleasableBatches")
    record ReleasableBatchesResponse(
            @Schema(description = "How many orders may be released now, among the candidates looked at")
            int total,
            @Schema(description = "More candidate orders existed than were looked at (200)")
            boolean truncated,
            @Schema(description = "The first limit of them, earliest window first")
            List<ReleasableBatchResponse> items) {
    }

    private final OrderReleases releases;
    private final OrderService orders;
    private final DeliveryBatchService batches;
    private final CustomerService customers;
    private final WarehouseService warehouses;

    ReleasableBatchController(OrderReleases releases, OrderService orders, DeliveryBatchService batches,
                              CustomerService customers, WarehouseService warehouses) {
        this.releases = releases;
        this.orders = orders;
        this.batches = batches;
        this.customers = customers;
        this.warehouses = warehouses;
    }

    @GetMapping("/releasable-batches")
    @Operation(summary = "Flow audit L7, the warehouse manager's work row: the orders whose next delivery batch (or the "
            + "whole order, without a schedule) is held in full and may be released now - exactly those whose "
            + "releaseReadiness.releasable is true - earliest window first; limit 1..100, default 20. A caller limited "
            + "to warehouses sees only orders shipping from theirs")
    @RequiresPermission(resource = OrderResources.RELEASES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ReleasableBatchesResponse> releasable(@RequestParam(required = false) Integer limit,
                                                             @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        int rows = limit == null ? 20 : limit;
        if (rows < 1 || rows > MAX_LIMIT) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and " + MAX_LIMIT);
        }
        List<UUID> scope = WarehouseScope.restriction().map(AssignedWarehouses::ids).map(List::copyOf).orElse(null);
        Map<UUID, OrderReleases.ReleaseReadiness> found = releases.readinessOfCandidates(scope, CANDIDATES + 1);
        boolean truncated = found.size() > CANDIDATES;
        List<Map.Entry<UUID, OrderReleases.ReleaseReadiness>> ready = found.entrySet().stream().limit(CANDIDATES)
                .filter(e -> e.getValue().releasable())
                // Audit D1: Sales' decision to deliver again is the warehouse's to release too, on its own trip or with
                // the next batch (which then stays listed, as that kind).
                .filter(e -> e.getValue().kind() != null && LISTED.contains(e.getValue().kind()))
                .toList();
        List<UUID> ids = ready.stream().map(Map.Entry::getKey).toList();
        Map<UUID, DeliveryBatchService.Schedule> schedules = ids.isEmpty() ? Map.of() : batches.schedules(ids);
        List<ReleasableBatchResponse> items = new ArrayList<>();
        for (Map.Entry<UUID, OrderReleases.ReleaseReadiness> entry : ready) {
            OrderReleases.ReleaseReadiness readiness = entry.getValue();
            DeliveryBatchService.BatchView batch = schedules.containsKey(entry.getKey())
                    ? schedules.get(entry.getKey()).batches().stream()
                    .filter(b -> b.batchId().equals(readiness.deliveryBatchId())).findFirst().orElse(null)
                    : null;
            items.add(new ReleasableBatchResponse(entry.getKey(), null, null, null, null, readiness.warehouseId(),
                    null, null, readiness.kind(), readiness.deliveryBatchId(), readiness.batchSeq(),
                    batch == null ? null : batch.windowStart(), batch == null ? null : batch.windowEnd(),
                    readiness.neededCartons()));
        }
        items.sort(Comparator.comparing(ReleasableBatchResponse::windowStart,
                Comparator.nullsLast(Comparator.naturalOrder())));
        List<ReleasableBatchResponse> page = items.subList(0, Math.min(rows, items.size()));
        return ApiResponse.ok(new ReleasableBatchesResponse(items.size(), truncated, named(page)));
    }

    /** The rows shown, with their order's number and customer and their warehouse named: one read of each kind. */
    private List<ReleasableBatchResponse> named(List<ReleasableBatchResponse> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, WarehouseView> sites = warehouses.findWarehouses(rows.stream().map(ReleasableBatchResponse::warehouseId)
                .filter(java.util.Objects::nonNull).distinct().toList());
        List<ReleasableBatchResponse> named = new ArrayList<>();
        Map<UUID, OrderSummary> summaries = new java.util.HashMap<>();
        for (ReleasableBatchResponse row : rows) {
            orders.findById(row.orderId()).ifPresent(summary -> summaries.put(row.orderId(), summary));
        }
        Map<UUID, CustomerLabel> labels = customers.labels(summaries.values().stream().map(OrderSummary::customerId)
                .filter(java.util.Objects::nonNull).distinct().toList());
        for (ReleasableBatchResponse row : rows) {
            OrderSummary summary = summaries.get(row.orderId());
            CustomerLabel label = summary == null || summary.customerId() == null ? null
                    : labels.get(summary.customerId());
            WarehouseView site = row.warehouseId() == null ? null : sites.get(row.warehouseId());
            named.add(new ReleasableBatchResponse(row.orderId(), summary == null ? null : summary.orderNumber(),
                    summary == null ? null : summary.customerId(), label == null ? null : label.name(),
                    label == null ? null : label.code(), row.warehouseId(), site == null ? null : site.prefix(),
                    site == null ? null : site.name(), row.kind(), row.deliveryBatchId(), row.batchSeq(),
                    row.windowStart(), row.windowEnd(), row.cartons()));
        }
        return named;
    }
}
