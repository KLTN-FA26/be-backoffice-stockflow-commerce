package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.security.ScopeViolationException;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderKind;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.ProductionOrderLabels;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.order.internal.service.WarehouseCapacityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Production orders (4A-2, kltn-docs 17 §4.3, §5.3): the Production Coordinator draws them up, edits, sends, cancels
 * and closes them (00 §2.1, 2026-11-07); since 2026-11-20 nobody approves them (BR-23 rewritten) - the Sales Manager,
 * Sales and the warehouse manager read them, the warehouse manager those coming to their warehouses. A response still
 * carries {@code submittedAt}, {@code approvedBy}, {@code approvedAt} and {@code returnedReason} for the orders of
 * before, and {@code sentBy} for who sent it. The coordinator also
 * records the producer's acceptance with its expected completion day, and the start of mass printing when no print
 * sample is to be approved (4A-4, 17 §4.3 steps 8 and 10); the print sample rounds are
 * {@link ProductionSampleRoundController}'s.
 *
 * <p><b>What a reader is sent</b> (role screens G-2; QUYET-DINH B3, B6, F4). Who the producer is and what was agreed
 * with it ({@code producerId}, {@code producerName}, {@code acceptanceNote}) go only to a holder of
 * {@code production-dispatch:READ}; the receiving warehouse's capacity board ({@code capacity}) only to a holder of
 * {@code warehouse-capacity:READ}, and {@code capacityComputed} is false without it. Sales follow their customers'
 * production without either, and asking for the production orders of one producer is refused them (403
 * {@code OUT_OF_DATA_SCOPE}): the filter would name the producer the answer leaves out. The fields are left out here,
 * by the server, for every answer - writes included - not hidden by the screen. One exception (#545): whoever may
 * draw up a goods receipt ({@code procurement-goods-receipts:CREATE}, the warehouse) is sent {@code producerName}
 * alone, to match the producer's delivery note before choosing the order to receive (kltn-docs 03 §4.1 step 1) - Sales
 * hold no such grant, so B6 still keeps the producer from them.</p>
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/production-orders")
@Tag(name = "Production orders")
@PermissionResource(code = OrderResources.PRODUCTION_ORDERS, group = "Production", label = "Production orders",
        route = "/production/orders", apiPath = "/api/v1/production-orders",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
class ProductionOrderController {

    /** What the coordinator draws up a production order from. */
    @Schema(name = "DrawUpProductionOrderRequest")
    record DrawUpRequest(@NotNull(message = "salesOrderId is required") UUID salesOrderId,
                         @Schema(description = "The delivery batch of the order's schedule, by its number")
                         @NotNull(message = "deliveryBatchSeq is required") @Min(value = 1, message = "deliveryBatchSeq is at least 1")
                         Integer deliveryBatchSeq,
                         @Schema(description = "Quote rework 18/12: optional on an order whose lines are routed - the "
                                 + "route's producer when it gives the lacking lines only one (400 "
                                 + "PRODUCTION_ORDER_PRODUCER_REQUIRED with details.producerIds otherwise; 409 "
                                 + "PRODUCTION_ORDER_PRODUCER_NOT_ROUTED for a producer the route gives none of them). "
                                 + "Required on an order without a pricing request")
                         UUID producerId) {
    }

    /** What the coordinator draws up a replacement production order from (17 §4.13 step 52, BR-31). */
    @Schema(name = "DrawUpReplacementProductionOrderRequest")
    record DrawUpReplacementRequest(
            @Schema(description = "Posted DAMAGED write-offs of cartons of the production order replaced, one carton "
                    + "each, none already made up by a live replacement")
            @NotEmpty(message = "adjustmentIds is required") @Size(max = 500, message = "at most 500 write-offs")
            Set<@NotNull UUID> adjustmentIds,
            @Schema(description = "Null: the producer of the production order replaced - or of the route, for routed "
                    + "lines (409 PRODUCTION_ORDER_PRODUCER_FROM_ROUTE for another)") UUID producerId) {
    }

    /** A posted damaged write-off of a carton of a production order's goods, and what makes it up. */
    @Schema(name = "ProductionOrderWriteOff")
    record WriteOffResponse(UUID adjustmentId, String adjustmentNumber, String sku, UUID stockPackageId, String lpn,
                            Instant postedAt,
                            @Schema(description = "The live replacement production order making it up; null while "
                                    + "none does")
                            String madeUpBy) {
    }

    /** A line's new cartons and packing requirements, and what to do with plates kept by another producer. */
    @Schema(name = "ProductionOrderLineEdit")
    record LineEditRequest(@NotNull(message = "orderLineId is required") UUID orderLineId,
                           @NotNull(message = "cartons is required") @Min(value = 1, message = "cartons is at least 1")
                           Integer cartons,
                           @Size(max = 500, message = "packingRequirements is at most 500 characters")
                           String packingRequirements,
                           @Schema(description = "When the line's plates are kept by another producer: TRANSFER them "
                                   + "when it goes into production (default), or NEW_AT_PRODUCER: new plates there, "
                                   + "borne by the company, for plateCost")
                           ProductionOrder.PlateAction plateAction,
                           @Schema(description = "With NEW_AT_PRODUCER only: what the new plates cost, VND, whole")
                           java.math.BigDecimal plateCost) {
    }

    /** The coordinator's changes to a draft, read at {@code version} (B33). */
    @Schema(name = "EditProductionOrderRequest")
    record EditRequest(@NotNull(message = "version is required") Long version,
                       @Schema(description = "Null keeps its producer; another one is refused on routed lines (409 "
                               + "PRODUCTION_ORDER_PRODUCER_FROM_ROUTE)") UUID producerId,
                       @NotNull(message = "needByDate is required") LocalDate needByDate,
                       @Size(max = 500, message = "note is at most 500 characters") String note,
                       @Schema(description = "BR-24: turned off while on by default, it needs sampleWaiverReason")
                       boolean sampleApprovalRequired,
                       @Size(max = 500, message = "sampleWaiverReason is at most 500 characters")
                       String sampleWaiverReason,
                       @Size(max = 200, message = "at most 200 lines") List<@Valid @NotNull LineEditRequest> lines) {
    }

    /** A move of status, at the version read. */
    @Schema(name = "ProductionOrderVersionRequest")
    record VersionRequest(@NotNull(message = "version is required") Long version) {
    }

    /** A move of status that says why (cancel, close). */
    @Schema(name = "ProductionOrderReasonRequest")
    record ReasonRequest(@NotNull(message = "version is required") Long version,
                         @NotBlank(message = "reason is required")
                         @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    /** The producer accepted, and when it expects the goods done (17 §4.3 step 8). */
    @Schema(name = "AcceptProductionOrderRequest")
    record AcceptRequest(@NotNull(message = "version is required") Long version,
                         @NotNull(message = "expectedCompletionDate is required") LocalDate expectedCompletionDate,
                         @Schema(description = "Optional: who at the producer accepted, and how to reach them")
                         @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** The producer started mass printing; its new expected completion day, if it gave one (17 §4.3 step 10). */
    @Schema(name = "StartProductionRequest")
    record StartProductionRequest(@NotNull(message = "version is required") Long version,
                                  @Schema(description = "Null keeps the day given on acceptance")
                                  LocalDate expectedCompletionDate) {
    }

    /** The producer's new expected completion day. */
    @Schema(name = "ExpectedCompletionRequest")
    record ExpectedCompletionRequest(@NotNull(message = "version is required") Long version,
                                     @NotNull(message = "expectedCompletionDate is required")
                                     LocalDate expectedCompletionDate) {
    }

    /** One line of a production order. */
    @Schema(name = "ProductionOrderLine")
    record LineResponse(UUID id, UUID orderLineId, String sku, int cartons, int unitsPerCarton, int totalUnits,
                        UUID designSnapshotId, String printFileChecksum, String packingRequirements,
                        int receivedCartons,
                        @Schema(description = "The customer's own SKU's name; null for any other SKU")
                        String productName,
                        @Schema(description = "The design printed on it; null when it has none")
                        String designName,
                        @Schema(description = "A short-lived link to the design's preview image; null when none")
                        String previewUrl,
                        @Schema(description = "Task 3.1: what the design is printed with; null when it has none. "
                                + "Descriptive, never priced. Its minOrderQuantity and leadTimeDays are the "
                                + "producer's own for the method (to readers who see the producer), else the method's; "
                                + "belowMinimum compares totalUnits")
                        com.stockflow.order.internal.controller.dto.LinePrintResponse print,
                        @Schema(description = "The plate set it prints with (THIET-KE k.8); holderName and keepUntil "
                                + "null when nobody keeps it yet or it is made for every run")
                        PlateResponse plate,
                        @Schema(description = "The plates are kept by another producer: transferred when it goes "
                                + "into production, unless new plates are made there (plateAction)")
                        boolean plateHolderDiffers) {

        /**
         * The line with what its producer states for the design's method, else the method's figures, against its
         * pieces: shown to the coordinator, never a refusal or a date.
         *
         * @param producerId the production order's producer; null for a reader the producer is hidden from (G-2), who
         *                   is shown the method's figures, never the producer's own terms
         */
        static LineResponse of(ProductionOrder.Line l, ProductionOrderLabels.Labels labels, UUID producerId) {
            com.stockflow.design.api.SkuDesign design = labels.design(l.sku());
            return new LineResponse(l.id(), l.orderLineId(), l.sku(), l.cartons(), l.unitsPerCarton(), l.totalUnits(),
                    l.designSnapshotId(), l.printFileChecksum(), l.packingRequirements(), l.receivedCartons(),
                    labels.productName(l.sku()), design == null ? null : design.name(),
                    design == null ? null : design.previewUrl(),
                    print(design == null ? null : design.print(), l.totalUnits(), labels, producerId),
                    PlateResponse.of(labels.plate(l.plateSetId()), producerId != null),
                    holderDiffers(labels.plate(l.plateSetId()), producerId));
        }

        private static boolean holderDiffers(PlateSetService.LinePlate plate, UUID producerId) {
            return plate != null && producerId != null && plate.holderDiffers(producerId);
        }

        private static com.stockflow.order.internal.controller.dto.LinePrintResponse print(
                com.stockflow.design.api.DesignPrint print, int units, ProductionOrderLabels.Labels labels,
                UUID producerId) {
            if (print == null) {
                return null;
            }
            com.stockflow.order.internal.domain.ProducerPrintTerms terms = labels.printTerms(producerId,
                    print.methodCode()).effective(print.minOrderQuantity(), print.leadTimeDays());
            return com.stockflow.order.internal.controller.dto.LinePrintResponse.of(print, units,
                    terms.minOrderQuantity(), terms.leadTimeDays());
        }
    }

    /** The plate set of a line; the holder only to a reader who sees the producer (G-2). */
    @Schema(name = "ProductionOrderLinePlate")
    record PlateResponse(UUID setId, PlateSetStatus status, boolean expired, String holderName, LocalDate keepUntil) {

        static PlateResponse of(PlateSetService.LinePlate plate, boolean producerShown) {
            return plate == null ? null : new PlateResponse(plate.setId(), plate.status(), plate.expired(),
                    producerShown ? plate.holderName() : null, plate.keepUntil());
        }
    }

    /** One change of status. */
    @Schema(name = "ProductionOrderHistoryEntry")
    record HistoryResponse(ProductionOrderStatus from, ProductionOrderStatus to, String reason, UUID by, Instant at,
                           @Schema(description = "Who made the change: full name, else username; null when by is null "
                                   + "(the system) or unknown")
                           String byName) {
    }

    /**
     * A production order; {@code history} on the detail only. Every id of another row carries its label beside it
     * ({@code salesOrderNumber}, {@code customerName}, {@code producerName}, {@code receivingWarehouseName},
     * {@code xxxByName}), read once for the whole answer by {@link ProductionOrderLabels}.
     */
    /**
     * What of a production order the caller may be sent beyond its progress (G-2).
     *
     * @param producer     who the producer is and its acceptance note: {@code production-dispatch:READ}
     * @param producerName the producer's name alone: {@code producer}, or whoever receives the goods
     *                     ({@code procurement-goods-receipts:CREATE}, #545) and must match the delivery note
     * @param capacity     the receiving warehouse's board: {@code warehouse-capacity:READ}
     */
    record Shown(boolean producer, boolean producerName, boolean capacity) {

        /** {@code GoodsReceiptResources.GOODS_RECEIPTS}, procurement's; named here, as the notification audience is. */
        private static final String GOODS_RECEIPTS = "procurement-goods-receipts";

        static Shown to(CurrentUser user) {
            boolean producer = user.can(OrderResources.PRODUCTION_DISPATCH, Action.READ);
            return new Shown(producer, producer || user.can(GOODS_RECEIPTS, Action.CREATE),
                    user.can(OrderResources.WAREHOUSE_CAPACITY, Action.READ));
        }
    }

    @Schema(name = "ProductionOrder")
    record ProductionOrderResponse(UUID id, String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                                   UUID producerId, UUID receivingWarehouseId, LocalDate needByDate,
                                   ProductionOrderStatus status, boolean sampleApprovalRequired,
                                   boolean sampleRequiredByDefault, String sampleWaiverReason, String note,
                                   UUID drawnUpBy, Instant submittedAt, UUID approvedBy,
                                   Instant approvedAt, String returnedReason, Instant sentAt,
                                   @Schema(description = "Who sent it to its producer; the approver on orders sent "
                                           + "before 2026-11-20")
                                   UUID sentBy,
                                   Instant productionStartedAt,
                                   @Schema(description = "4A-4: the producer's expected completion day, from ACCEPTED on")
                                   LocalDate expectedCompletionDate,
                                   @Schema(description = "What the coordinator kept with the producer's acceptance "
                                           + "(who accepted, how to reach them); null when none, and for a caller "
                                           + "without production-dispatch:READ")
                                   String acceptanceNote, Instant cancelledAt, String cancellationReason,
                                   Instant closedAt, String closingReason,
                                   @Schema(description = "STANDARD, or REPLACEMENT of damaged cartons (17 §4.13)")
                                   ProductionOrderKind kind,
                                   @Schema(description = "REPLACEMENT: the production order whose damaged cartons it "
                                           + "makes up; null otherwise")
                                   UUID replacesProductionOrderId,
                                   @Schema(description = "REPLACEMENT: the write-offs it makes up, one carton each; "
                                           + "empty otherwise")
                                   List<UUID> writeOffAdjustmentIds,
                                   @Schema(description = "BR-25: true since BE1 - capacity carries the receiving "
                                           + "warehouse's board; false for a caller without warehouse-capacity:READ, "
                                           + "who is not sent it")
                                   boolean capacityComputed,
                                   @Schema(description = "BR-25 (17 §4.3 steps 6-7; 06 §4.6): the receiving "
                                           + "warehouse's capacity board as it is now, and whether what this production "
                                           + "order still brings fits it - judged without its own cartons. A warning, "
                                           + "never a refusal; null when its warehouse is gone, and for a caller "
                                           + "without warehouse-capacity:READ")
                                   WarehouseCapacityService.ProductionOrderCapacity capacity,
                                   List<LineResponse> lines, List<HistoryResponse> history, long version,
                                   @Schema(example = "SO-20261108-000007", description = "The sales order's number")
                                   String salesOrderNumber,
                                   @Schema(description = "The customer's registered name; null when the customer "
                                           + "record is gone")
                                   String customerName,
                                   @Schema(description = "The code the customer is known by; set where customerName is")
                                   String customerCode,
                                   @Schema(description = "The producer's name; null for a caller with neither "
                                           + "production-dispatch:READ nor procurement-goods-receipts:CREATE (#545: "
                                           + "the warehouse gets the name alone, without producerId or contacts)")
                                   String producerName,
                                   @Schema(example = "HCM", description = "The code (prefix) of the receiving "
                                           + "warehouse")
                                   String receivingWarehouseCode,
                                   @Schema(description = "The receiving warehouse's name")
                                   String receivingWarehouseName,
                                   @Schema(description = "Who drew it up; null when unknown")
                                   String drawnUpByName,
                                   @Schema(description = "Who approved it (orders of before 2026-11-20 only); null "
                                           + "when approvedBy is null or unknown")
                                   String approvedByName,
                                   @Schema(description = "Who sent it; null when sentBy is null or unknown")
                                   String sentByName,
                                   @Schema(description = "Its delivery batch's number in the order's schedule")
                                   Integer deliveryBatchSeq,
                                   @Schema(description = "Its delivery batch's window in force (17 BR-28): its latest "
                                           + "move, else the window signed")
                                   LocalDate windowStart, LocalDate windowEnd,
                                   @Schema(description = "Its open delay flags, as the production schedule shows them: "
                                           + "its own (AT_RISK, PRODUCTION_LATE) and its batch's DELIVERY_LATE")
                                   List<ProductionScheduleController.FlagResponse> alerts,
                                   @Schema(description = "#526: the producer's code; null, with producerId, for a "
                                           + "caller without production-dispatch:READ")
                                   String producerCode,
                                   @Schema(description = "#526: how the producer is sent its orders (EMAIL, PDF); "
                                           + "null where producerCode is")
                                   String producerChannel,
                                   @Schema(description = "#526: the producer's e-mail; null where producerCode is")
                                   String producerEmail,
                                   @Schema(description = "#526: who to call at the producer; null where producerCode "
                                           + "is")
                                   String producerContactName,
                                   @Schema(description = "#526: their phone; null where producerCode is")
                                   String producerContactPhone,
                                   @Schema(description = "#526, REPLACEMENT: the code of the production order whose "
                                           + "damaged cartons it makes up; null otherwise")
                                   String replacesProductionOrderCode,
                                   @Schema(description = "#526 (17 §4.13): the live replacement production orders "
                                           + "making up its damaged cartons, oldest first; empty when none")
                                   List<ReplacementResponse> replacements,
                                   @Schema(description = "#526: when the producer's acceptance was recorded; null "
                                           + "before ACCEPTED")
                                   Instant acceptedAt,
                                   @Schema(description = "Quote rework 18/12: its lines are routed by their pricing "
                                           + "request - the producer is the route's, not editable here")
                                   boolean fromRoute) {

        /**
         * @param shown what of the producer and of the board goes to this caller; left out entirely otherwise (G-2)
         */
        static ProductionOrderResponse of(ProductionOrder p, List<ProductionOrderRepository.HistoryEntry> history,
                                          WarehouseCapacityService.ProductionOrderCapacity capacity,
                                          ProductionOrderLabels.Labels labels, Shown shown) {
            com.stockflow.customer.api.CustomerLabel customer = labels.customer(p.customerId());
            com.stockflow.warehouse.api.WarehouseView warehouse = labels.warehouse(p.receivingWarehouseId());
            DeliveryBatchRecords.BatchWindow batch = labels.batch(p.deliveryBatchId());
            // G-2: how to reach the producer goes where its name goes.
            com.stockflow.order.internal.domain.Producer.Contact producer = shown.producer() ? labels.producerLabel(p.producerId())
                    : null;
            return new ProductionOrderResponse(p.id(), p.code(), p.salesOrderId(), p.deliveryBatchId(),
                    p.customerId(), shown.producer() ? p.producerId() : null, p.receivingWarehouseId(), p.needByDate(),
                    p.status(),
                    p.sampleApprovalRequired(), p.sampleRequiredByDefault(), p.sampleWaiverReason(),
                    p.note(), p.drawnUpBy(), p.submittedAt(), p.approvedBy(), p.approvedAt(),
                    p.returnedReason(), p.sentAt(), p.sentBy(), p.productionStartedAt(), p.expectedCompletionDate(),
                    shown.producer() ? p.acceptanceNote() : null, p.cancelledAt(), p.cancellationReason(),
                    p.closedAt(), p.closingReason(),
                    p.kind(), p.replacement().map(ProductionOrder.Replacement::replacesId).orElse(null),
                    p.replacement().map(r -> r.writeOffs().stream().map(ProductionOrder.WriteOff::adjustmentId)
                            .toList()).orElse(List.of()), shown.capacity(), shown.capacity() ? capacity : null,
                    p.lines().stream().map(l -> LineResponse.of(l, labels,
                            shown.producer() ? p.producerId() : null)).toList(),
                    history == null ? null : history.stream().map(h -> new HistoryResponse(h.from(), h.to(),
                            h.reason(), h.by(), h.at(), labels.person(h.by()))).toList(),
                    p.version(), labels.orderNumber(p.salesOrderId()), customer == null ? null : customer.name(),
                    customer == null ? null : customer.code(), shown.producerName() ? labels.producer(p.producerId()) : null,
                    warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                    labels.person(p.drawnUpBy()), labels.person(p.approvedBy()), labels.person(p.sentBy()),
                    batch == null ? null : batch.seq(), batch == null ? null : batch.windowStart(),
                    batch == null ? null : batch.windowEnd(), ProductionScheduleController.FlagResponse.ofAlerts(
                            labels.flags(p.id())),
                    producer == null ? null : producer.code(), producer == null ? null : producer.channel(),
                    producer == null ? null : producer.email(), producer == null ? null : producer.contactName(),
                    producer == null ? null : producer.contactPhone(),
                    p.replacement().map(r -> labels.productionOrderCode(r.replacesId())).orElse(null),
                    labels.replacements(p.id()).stream().map(r -> new ReplacementResponse(r.id(), r.code(),
                            r.status())).toList(), labels.acceptedAt(p.id()), labels.fromRoute(p.id()));
        }
    }

    /** A live replacement of a production order (17 §4.13, #526). */
    @Schema(name = "ProductionOrderReplacement")
    record ReplacementResponse(UUID id, String code, String status) {
    }

    private final ProductionOrderService productionOrders;
    private final WarehouseCapacityService capacity;
    private final ProductionOrderLabels labels;

    ProductionOrderController(ProductionOrderService productionOrders, WarehouseCapacityService capacity,
                              ProductionOrderLabels labels) {
        this.productionOrders = productionOrders;
        this.capacity = capacity;
        this.labels = labels;
    }

    /**
     * A production order as answered to {@code user}, with its warehouse's capacity read after the change committed
     * (BR-25) when the caller may see it, and the labels of what it refers to.
     */
    private ProductionOrderResponse respond(ProductionOrder p, List<ProductionOrderRepository.HistoryEntry> history,
                                            CurrentUser user) {
        Shown shown = Shown.to(user);
        return ProductionOrderResponse.of(p, history, shown.capacity() ? capacity.ofProductionOrder(p) : null,
                labels.of(List.of(p), history), shown);
    }

    @GetMapping
    @Operation(summary = "Production orders, latest first; filter by receiving warehouse, status, producer, sales "
            + "order and only those with an open delay flag. A warehouse-bound caller sees those received at their "
            + "warehouses. producerId wants production-dispatch:READ (403 OUT_OF_DATA_SCOPE); without it producerId, "
            + "acceptanceNote and the producer's contacts are absent from the answer, producerName too unless the "
            + "caller holds procurement-goods-receipts:CREATE (#545), and without warehouse-capacity:READ capacity is")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<ProductionOrderResponse>> list(
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) ProductionOrderStatus status,
            @RequestParam(required = false) UUID producerId,
            @RequestParam(required = false) UUID salesOrderId,
            @Parameter(description = "Only those carrying an open delay flag of their own or a DELIVERY_LATE on their "
                    + "batch - the production schedule's rule")
            @RequestParam(defaultValue = "false") boolean alertsOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        Shown shown = Shown.to(user);
        if (producerId != null && !shown.producer()) {
            // G-2: the rows would say which producer prints them, which the answer otherwise leaves out.
            throw new ScopeViolationException("Filtering production orders by producer needs production-dispatch:READ");
        }
        PageResponse<ProductionOrder> found = productionOrders.list(warehouseId, status, producerId, salesOrderId,
                alertsOnly, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort);
        // One board per warehouse on the page, not one per production order - and none for a caller not sent it.
        Map<UUID, WarehouseCapacityService.ProductionOrderCapacity> capacities = shown.capacity()
                ? capacity.ofProductionOrders(found.items()) : Map.of();
        // And one read per kind of label for the page.
        ProductionOrderLabels.Labels names = labels.of(found.items(), null);
        return ApiResponse.ok(found.map(p -> ProductionOrderResponse.of(p, null, capacities.get(p.id()), names,
                shown)));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One production order, with its lines and history")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> one(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var detail = productionOrders.detail(id);
        return ApiResponse.ok(respond(detail.order(), detail.history(), user));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Draw up a production order for what a delivery batch of a confirmed order of a contract "
            + "lacks at its shipping warehouse (Production Coordinator). 409 PRODUCTION_ORDER_NOTHING_SHORT; 409 "
            + "PRINT_FILE_MISSING / PRINT_FILE_MISMATCH when a SKU's approved design files are gone or changed (12 BR-10). "
            + "Only the lines whose print method the producer declares are taken, the rest stay lacking for another "
            + "producer; 409 PRODUCER_PRINT_METHOD_NOT_DECLARED when it makes none of them")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> drawUp(@Valid @RequestBody DrawUpRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.drawUp(request.salesOrderId(),
                request.deliveryBatchSeq(), request.producerId(), user.userId()), null, user));
    }

    @PostMapping("/{id}/replacements")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Draw up a replacement production order for cartons of this one written off as damaged after "
            + "they were received (Production Coordinator; 17 §4.13, BR-31): for the earliest delivery batch of its "
            + "sales order still short of them, never more cartons than were written off. 409 "
            + "PRODUCTION_ORDER_WRITE_OFF_INVALID, PRODUCTION_ORDER_WRITE_OFF_MADE_UP, PRODUCTION_ORDER_NOTHING_SHORT "
            + "(the cartons were surplus), PRODUCTION_ORDER_NOT_ALLOWED (the order cancelled, closed or on hold), "
            + "PRINT_FILE_MISSING / PRINT_FILE_MISMATCH, PRODUCER_PRINT_METHOD_NOT_DECLARED")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> drawUpReplacement(@PathVariable UUID id,
                                                                  @Valid @RequestBody DrawUpReplacementRequest request,
                                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.drawUpReplacement(id, request.adjustmentIds(),
                request.producerId(), user.userId()), null, user));
    }

    @GetMapping("/{id}/write-offs")
    @Operation(summary = "The posted damaged write-offs of this production order's cartons, oldest first, each with "
            + "the live replacement production order making it up (17 §4.13)")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<WriteOffResponse>> writeOffs(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(productionOrders.writeOffs(id).stream().map(made -> new WriteOffResponse(
                made.writeOff().adjustmentId(), made.writeOff().adjustmentNumber(), made.writeOff().sku(),
                made.writeOff().stockPackageId(), made.writeOff().lpn(), made.writeOff().postedAt(), made.madeUpBy()))
                .toList());
    }

    @PutMapping("/{id}")
    @Operation(summary = "Edit a draft production order (producer, need-by date, note, sample flag, lines). 409 "
            + "PRODUCER_PRINT_METHOD_NOT_DECLARED when the new producer cannot print one of its lines")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> edit(@PathVariable UUID id, @Valid @RequestBody EditRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        Map<UUID, ProductionOrder.LineEdit> lines = new LinkedHashMap<>();
        if (request.lines() != null) {
            request.lines().forEach(line -> lines.put(line.orderLineId(),
                    new ProductionOrder.LineEdit(line.cartons(), line.packingRequirements(), line.plateAction(),
                            line.plateCost())));
        }
        return ApiResponse.ok(respond(productionOrders.edit(id, request.version(),
                new ProductionOrder.Draft(request.producerId(), request.needByDate(),
                        request.note(), request.sampleApprovalRequired(), request.sampleWaiverReason(), lines,
                        user.userId())), null, user));
    }

    @PostMapping("/{id}/sending")
    @Operation(summary = "Send a draft production order to its producer (Production Coordinator; no approval step - "
            + "the one who drew it up may send it). The print files are checked first: 409 PRINT_FILE_MISSING when "
            + "one is no longer in file storage, 409 PRINT_FILE_MISMATCH when one changed; 409 "
            + "PRODUCER_PRINT_METHOD_NOT_DECLARED when its producer cannot print one of its lines")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> send(@PathVariable UUID id, @Valid @RequestBody VersionRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.send(id, request.version(), user.userId()), null, user));
    }

    @PostMapping("/{id}/acceptance")
    @Operation(summary = "Record that the producer accepted a SENT production order, and its expected completion day "
            + "(Production Coordinator)")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> accept(@PathVariable UUID id, @Valid @RequestBody AcceptRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.accept(id, request.version(),
                request.expectedCompletionDate(), request.note(), user.userId()), null, user));
    }

    @PutMapping("/{id}/expected-completion-date")
    @Operation(summary = "Record the producer's new expected completion day, from acceptance until the goods are in")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> expectCompletion(@PathVariable UUID id,
                                                                 @Valid @RequestBody ExpectedCompletionRequest request,
                                                                 @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.expectCompletion(id, request.version(),
                request.expectedCompletionDate()), null, user));
    }

    @PostMapping("/{id}/production-start")
    @Operation(summary = "Record that the producer started mass printing an ACCEPTED production order with no print "
            + "sample to approve. 409 PRODUCTION_ORDER_SAMPLE_REQUIRED: the customer's approval starts it")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> startProduction(@PathVariable UUID id,
                                                                @Valid @RequestBody StartProductionRequest request,
                                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.startProduction(id, request.version(),
                request.expectedCompletionDate(), user.userId()), null, user));
    }

    @PostMapping("/{id}/cancellation")
    @Operation(summary = "Cancel a production order before mass printing, with a reason")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> cancel(@PathVariable UUID id, @Valid @RequestBody ReasonRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.cancel(id, request.version(),
                request.reason(), user.userId()), null, user));
    }

    @PostMapping("/{id}/closing")
    @Operation(summary = "Close a production order after mass printing started - short, or before anything came - "
            + "with a reason")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> close(@PathVariable UUID id, @Valid @RequestBody ReasonRequest request,
                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.close(id, request.version(),
                request.reason(), user.userId()), null, user));
    }
}
