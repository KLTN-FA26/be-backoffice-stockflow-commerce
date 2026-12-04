package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.security.ScopeViolationException;
import com.stockflow.order.internal.domain.DelayAlert;
import com.stockflow.order.internal.domain.DelayAlertType;
import com.stockflow.order.internal.domain.ProductionOrderKind;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.ProductionScheduleQuery.ScheduledProduction;
import com.stockflow.order.internal.service.ProductionScheduleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The production schedule (4A-7, kltn-docs 17 §4.12 step 47): the open production orders by the day their goods are
 * needed, with their delay flags, and the delivery batches still short that no production order covers. Read by the
 * Production Coordinator, Sales and the Sales Manager; the warehouse manager sees their warehouses only.
 *
 * <p>Which producer makes each production order ({@code producerId}, {@code producerCode}, {@code producerName}) is
 * sent only to a holder of {@code production-dispatch:READ}, and only such a holder may filter by producer (403
 * {@code OUT_OF_DATA_SCOPE}): Sales follow their customers' production without learning who prints it (role screens
 * G-2, QUYET-DINH B6). Sales follow it per customer on {@code GET /api/v1/production-progress}.</p>
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/production-schedule")
@Tag(name = "Production schedule")
@PermissionResource(code = OrderResources.PRODUCTION_SCHEDULE, group = "Production", label = "Production schedule",
        route = "/production/schedule", apiPath = "/api/v1/production-schedule",
        actions = {Action.VIEW_PAGE, Action.READ})
class ProductionScheduleController {

    /** A delay flag. */
    @Schema(name = "DelayFlag")
    record FlagResponse(UUID alertId, DelayAlertType type, Instant openedAt) {

        static List<FlagResponse> of(List<ProductionScheduleService.Flag> flags) {
            return flags.stream().map(f -> new FlagResponse(f.alertId(), f.type(), f.openedAt())).toList();
        }

        static List<FlagResponse> ofAlerts(List<DelayAlert> alerts) {
            return alerts.stream().map(a -> new FlagResponse(a.id(), a.type(), a.openedAt())).toList();
        }
    }

    /** An open production order on the schedule. */
    @Schema(name = "ScheduledProductionOrder")
    record EntryResponse(UUID id, String code, ProductionOrderStatus status, UUID producerId, String producerCode,
                         String producerName, UUID salesOrderId, String orderNumber, UUID customerId,
                         @Schema(description = "The customer's registered name; null when the customer record is gone")
                         String customerName,
                         @Schema(description = "The code the customer is known by; set where customerName is")
                         String customerCode,
                         UUID deliveryBatchId, int deliveryBatchSeq,
                         @Schema(description = "The batch's window in force (17 BR-28): its latest move, else the "
                                 + "window signed")
                         LocalDate windowStart, LocalDate windowEnd,
                         UUID receivingWarehouseId, String receivingWarehouseCode, LocalDate needByDate,
                         LocalDate expectedCompletionDate, int cartons, int receivedCartons,
                         @Schema(description = "BR-24: a print sample is approved before mass printing")
                         boolean sampleApprovalRequired,
                         @Schema(description = "STANDARD, or REPLACEMENT of damaged cartons (17 §4.13)")
                         ProductionOrderKind kind,
                         List<FlagResponse> alerts) {

        /** @param producerShown the caller holds {@code production-dispatch:READ}; the producer is left out otherwise */
        static EntryResponse of(ProductionScheduleService.Entry entry, boolean producerShown) {
            ScheduledProduction p = entry.production();
            return new EntryResponse(p.productionOrderId(), p.code(), p.status(),
                    producerShown ? p.producerId() : null, producerShown ? p.producerCode() : null,
                    producerShown ? p.producerName() : null, p.salesOrderId(), p.orderNumber(), p.customerId(),
                    entry.customerName(), entry.customerCode(), p.deliveryBatchId(), p.batchSeq(), p.windowStart(),
                    p.windowEnd(), p.receivingWarehouseId(), entry.warehouseCode(), p.needByDate(),
                    p.expectedCompletionDate(), p.cartons(), p.receivedCartons(), p.sampleApprovalRequired(), p.kind(),
                    FlagResponse.of(entry.alerts()));
        }
    }

    /** What one line of a short batch lacks, and how that was counted. */
    @Schema(name = "ShortBatchLine", description = "cartons == max(0, neededCartons - heldCartons - arrivingCartons)")
    record ShortLineResponse(UUID orderLineId, String sku,
                             @Schema(description = "The customer's own SKU's name; null for any other SKU")
                             String productName,
                             @Schema(description = "The design printed on it; null when it has none")
                             String designName,
                             @Schema(description = "A short-lived link to the design's preview image; null when none")
                             String previewUrl,
                             Integer unitsPerCarton,
                             @Schema(description = "cartons in units")
                             int units,
                             @Schema(description = "The cartons the batch delivers of this line")
                             int neededCartons,
                             @Schema(description = "Of them, the cartons held for the batch at the shipping warehouse")
                             int heldCartons,
                             @Schema(description = "Of the rest, the cartons open production orders bring for it - "
                                     + "their own batch's, plus what earlier batches did not need")
                             int arrivingCartons,
                             @Schema(description = "What it still lacks: what a production order drawn up now carries")
                             int cartons) {

        static ShortLineResponse of(ProductionScheduleService.ShortLine l) {
            return new ShortLineResponse(l.orderLineId(), l.sku(), l.productName(), l.designName(), l.previewUrl(),
                    l.unitsPerCarton(), l.units(), l.neededCartons(), l.heldCartons(), l.arrivingCartons(),
                    l.cartons());
        }
    }

    /** A delivery batch still short that no open production order covers. */
    @Schema(name = "ShortDeliveryBatch")
    record ShortBatchResponse(UUID salesOrderId, String orderNumber, UUID customerId,
                              @Schema(description = "The customer's registered name; null when the customer record "
                                      + "is gone")
                              String customerName,
                              @Schema(description = "The code the customer is known by; set where customerName is")
                              String customerCode,
                              @Schema(description = "The order's contact person")
                              String contactName,
                              @Schema(description = "The province the order ships to")
                              String shippingProvince,
                              UUID shippingWarehouseId, String shippingWarehouseCode, UUID deliveryBatchId, int seq,
                              @Schema(description = "The batch's window in force (17 BR-28): its latest move, else "
                                      + "the window signed")
                              LocalDate windowStart, LocalDate windowEnd, int shortCartons,
                              List<ShortLineResponse> lines, List<FlagResponse> alerts,
                              @Schema(description = "Flow audit L6: the order has no shipping warehouse yet - no "
                                      + "production order is drawn up for it until Sales choose one (409 "
                                      + "PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE)")
                              boolean awaitingShippingWarehouse,
                              @Schema(description = "The order's hold reason while it is on hold, else null: the batch "
                                      + "stays listed for its delays, but no production order is drawn up for it until "
                                      + "the hold is resolved")
                              String holdReason) {

        static ShortBatchResponse of(ProductionScheduleService.ShortBatch b) {
            return new ShortBatchResponse(b.salesOrderId(), b.orderNumber(), b.customerId(), b.customerName(),
                    b.customerCode(), b.contactName(), b.shippingProvince(), b.shippingWarehouseId(),
                    b.warehouseCode(), b.deliveryBatchId(), b.seq(), b.windowStart(), b.windowEnd(), b.shortCartons(),
                    b.lines().stream().map(ShortLineResponse::of).toList(), FlagResponse.of(b.alerts()),
                    b.shippingWarehouseId() == null, b.holdReason());
        }
    }

    /** Flow audit L5: the Production Coordinator's home row, "Cần lập đơn sản xuất". */
    @Schema(name = "ShortDeliveryBatchSummary")
    record ShortBatchSummaryResponse(
            @Schema(description = "The short batches found, counted over at most 200 (truncated: there were more)")
            int total,
            @Schema(description = "Of total, those whose order has no shipping warehouse yet (waiting for Sales)")
            int awaitingShippingWarehouse,
            @Schema(description = "Of total, those with a shipping warehouse whose order is on hold: not drawn up "
                    + "until the hold is resolved. total - awaitingShippingWarehouse - onHold can be drawn up now")
            int onHold,
            boolean truncated,
            @Schema(description = "The first limit of them, most urgent window first - the rows of GET "
                    + "/production-schedule's shortBatches")
            List<ShortBatchResponse> items) {
    }

    @Schema(name = "ProductionSchedule")
    record ScheduleResponse(List<EntryResponse> productionOrders, List<ShortBatchResponse> shortBatches,
                            @Schema(description = "a list was cut at the limit: narrow the filters to see the rest")
                            boolean truncated) {
    }

    private final ProductionScheduleService schedule;

    ProductionScheduleController(ProductionScheduleService schedule) {
        this.schedule = schedule;
    }

    @GetMapping("/short-batches")
    @Operation(summary = "Flow audit L5, the coordinator's work row: the delivery batches still short with no production "
            + "order covering them - the schedule's shortBatches, most urgent window first - counted (total, of which "
            + "awaitingShippingWarehouse wait for Sales to choose the warehouse) and the first limit of them (default "
            + "20, at most 200). A warehouse-bound caller counts only their warehouses, as on the schedule")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SCHEDULE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ShortBatchSummaryResponse> shortBatches(@RequestParam(required = false) Integer limit,
                                                               @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        ProductionScheduleService.ShortBatchSummary found = schedule.shortBatchSummary(limit == null ? 20 : limit);
        return ApiResponse.ok(new ShortBatchSummaryResponse(found.total(), found.awaitingShippingWarehouse(),
                found.onHold(), found.truncated(), found.items().stream().map(ShortBatchResponse::of).toList()));
    }

    @GetMapping
    @Operation(summary = "Open production orders by need-by day, and delivery batches still short with no production "
            + "order covering them; filters: producer, warehouse, a range of days (need-by day / window start), only "
            + "what carries an open delay alert; each list holds at most limit rows (default 100, at most 200), truncated "
            + "says one was cut. The producer of each production order, and the producer filter, want "
            + "production-dispatch:READ (403 OUT_OF_DATA_SCOPE for the filter; the fields are absent without it)")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SCHEDULE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ScheduleResponse> schedule(
            @RequestParam(required = false) UUID producerId,
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean alertsOnly,
            @RequestParam(required = false) Integer limit,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        boolean producerShown = user.can(OrderResources.PRODUCTION_DISPATCH, Action.READ);
        if (producerId != null && !producerShown) {
            throw new ScopeViolationException("Filtering the schedule by producer needs production-dispatch:READ");
        }
        ProductionScheduleService.Schedule found = schedule.schedule(producerId, warehouseId, from, to, alertsOnly,
                limit == null ? ProductionScheduleService.DEFAULT_LIMIT : limit);
        return ApiResponse.ok(new ScheduleResponse(found.productionOrders().stream()
                .map(entry -> EntryResponse.of(entry, producerShown)).toList(),
                found.shortBatches().stream().map(ShortBatchResponse::of).toList(), found.truncated()));
    }
}
