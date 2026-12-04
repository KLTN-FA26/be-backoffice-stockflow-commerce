package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.security.ScopeViolationException;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.SampleRound;
import com.stockflow.order.internal.service.ProductionOrderLabels;
import com.stockflow.order.internal.service.ProductionSampleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Production Coordinator's queue of print sample work (owner decision 2026-12-03, D134): the production orders
 * with a round to open, a round waiting for the customer, or SKUs the customer sent back, by their delivery batch's
 * need date. Read under {@code production-orders:READ}, with the production-order list's scope: a warehouse-bound
 * caller sees those received at their warehouses, and the producer - its id, the filter, its name - only for a caller
 * the list shows it to ({@code production-dispatch:READ}; the name also with {@code procurement-goods-receipts:CREATE}).
 * Handler methods are public, so the permission aspect advises them.
 */
@RestController
@RequestMapping("/api/v1/production-orders/sample-queue")
@Tag(name = "Production orders")
class ProductionSampleQueueController {

    /** A SKU of the latest round and its answer. */
    @Schema(name = "SampleQueueSku")
    record SkuResponse(UUID productionOrderLineId, String sku, String name,
                       @Schema(description = "Null while it waits for the customer") SampleRound.Result answer,
                       @Schema(description = "Audit P1: a photo or video of the round shows it - the customer can "
                               + "answer it only then; false makes the item NEEDS_MEDIA") boolean hasMedia) {
    }

    /** One production order of the queue. */
    @Schema(name = "SampleQueueItem")
    record ItemResponse(UUID productionOrderId, String code, ProductionOrderStatus status,
                        @Schema(description = "NEEDS_ROUND (upload round 1), NEEDS_MEDIA (the round waits but a SKU "
                                + "still waiting has no photo or video: add them - the customer cannot answer it and "
                                + "is not reminded of it), AWAITING_CUSTOMER (a round waits for the customer) or "
                                + "REPRINT_REQUESTED (open the next round with the SKUs sent back)")
                        ProductionSampleService.QueueState state,
                        UUID salesOrderId, String orderNumber, UUID customerId, String customerName,
                        @Schema(description = "Null for a caller without production-dispatch:READ") UUID producerId,
                        @Schema(description = "Null for a caller the list does not show the producer to")
                        String producerName,
                        UUID receivingWarehouseId,
                        @Schema(description = "The delivery batch's need date - the queue's order") LocalDate needByDate,
                        @Schema(description = "The latest round; null for NEEDS_ROUND") UUID roundId,
                        Integer roundNo,
                        @Schema(description = "Since when it is in this state: the producer's acceptance, the round "
                                + "opened, or the round answered") Instant waitingSince,
                        @Schema(description = "Whole days since waitingSince, in Vietnam's time") long daysWaiting,
                        @Schema(description = "How many lines (SKUs) the production order prints") int skuCount,
                        @Schema(description = "SKUs of the latest round with their answers; empty for NEEDS_ROUND")
                        List<SkuResponse> skus) {
    }

    private final ProductionSampleService samples;
    private final ProductionOrderLabels labels;

    ProductionSampleQueueController(ProductionSampleService samples, ProductionOrderLabels labels) {
        this.samples = samples;
        this.labels = labels;
    }

    @GetMapping
    @Operation(summary = "The coordinator's print sample work: production orders needing round 1 (NEEDS_ROUND), "
            + "waiting for the customer (AWAITING_CUSTOMER, with days waiting), waiting with a SKU still to be "
            + "photographed (NEEDS_MEDIA) or with SKUs sent back "
            + "(REPRINT_REQUESTED), by the batch's need date. Filters: state, producerId (needs production-dispatch:READ, "
            + "else 403 OUT_OF_DATA_SCOPE), customerId. A warehouse-bound caller sees those received at their warehouses")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<ItemResponse>> queue(
            @RequestParam(required = false) ProductionSampleService.QueueState state,
            @RequestParam(required = false) UUID producerId,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        ProductionOrderController.Shown shown = ProductionOrderController.Shown.to(user);
        if (producerId != null && !shown.producer()) {
            throw new ScopeViolationException("Filtering production orders by producer needs production-dispatch:READ");
        }
        PageResponse<ProductionSampleService.QueueItem> found = samples.queue(state, producerId, customerId, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        List<ProductionOrder> orders = found.items().stream().map(ProductionSampleService.QueueItem::order).toList();
        ProductionOrderLabels.Labels names = labels.of(orders, null);
        return ApiResponse.ok(found.map(item -> item(item, names, shown)));
    }

    private static ItemResponse item(ProductionSampleService.QueueItem item, ProductionOrderLabels.Labels names,
                                     ProductionOrderController.Shown shown) {
        ProductionOrder p = item.order();
        CustomerLabel customer = names.customer(p.customerId());
        SampleRound latest = item.latest();
        List<SkuResponse> skus = latest == null ? List.of() : latest.lines().stream()
                .map(line -> new SkuResponse(line.productionOrderLineId(), line.sku(), names.productName(line.sku()),
                        line.result(), latest.shows(line.productionOrderLineId()))).toList();
        return new ItemResponse(p.id(), p.code(), p.status(), item.state(), p.salesOrderId(),
                names.orderNumber(p.salesOrderId()), p.customerId(), customer == null ? null : customer.name(),
                shown.producer() ? p.producerId() : null, shown.producerName() ? names.producer(p.producerId()) : null,
                p.receivingWarehouseId(), p.needByDate(), latest == null ? null : latest.id(),
                latest == null ? null : latest.roundNo(), item.waitingSince(), item.daysWaiting(), p.lines().size(),
                skus);
    }
}
