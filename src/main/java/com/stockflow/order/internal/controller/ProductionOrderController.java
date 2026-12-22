package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderKind;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.ProductionOrderLabels;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.order.internal.service.WarehouseCapacityService;
import com.stockflow.order.internal.service.WorkshopOptionsService;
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
 * records that the printing was accepted, with its expected completion day, and the start of mass printing when no print
 * sample is to be approved (4A-4, 17 §4.3 steps 8 and 10); the print sample rounds are
 * {@link ProductionSampleRoundController}'s.
 *
 * <p><b>What a reader is sent</b> (role screens G-2). {@code acceptanceNote} goes only to a holder of
 * {@code production-dispatch:READ}; the warehouse's capacity board ({@code capacity}) only to a holder of
 * {@code warehouse-capacity:READ}, and {@code capacityComputed} is false without it. Left out here, by the server, for
 * every answer - writes included - not hidden by the screen. Which warehouse prints the goods, and keeps their plates,
 * is no secret inside the company: every reader is sent it.</p>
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
                         @Schema(description = "The workshop of the order's warehouse that prints it; may be left out "
                                 + "only while the warehouse has one in use")
                         UUID workshopId,
                         @Schema(description = "The lines it prints and the cartons of each, never more than lacking; "
                                 + "left out: all that is lacking, only while the warehouse has one workshop in use")
                         @Size(max = 200, message = "at most 200 lines") List<@Valid @NotNull ChosenLine> lines) {
    }

    /** The cartons of one line a workshop is given. */
    @Schema(name = "ProductionOrderChosenLine")
    record ChosenLine(@NotNull(message = "orderLineId is required") UUID orderLineId,
                      @NotNull(message = "cartons is required") @Min(value = 1, message = "cartons is at least 1")
                      Integer cartons) {

        /** @throws BusinessException {@code VALIDATION_FAILED} for a line named twice */
        static ProductionOrderService.WorkshopChoice choice(UUID workshopId, List<ChosenLine> lines) {
            Map<UUID, Integer> cartons = new LinkedHashMap<>();
            if (lines != null) {
                for (ChosenLine line : lines) {
                    if (cartons.put(line.orderLineId(), line.cartons()) != null) {
                        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Order line " + line.orderLineId()
                                + " is named twice");
                    }
                }
            }
            return new ProductionOrderService.WorkshopChoice(workshopId, cartons);
        }
    }

    /** What the coordinator draws up the production order of a make-up delivery from (17 §4.16). */
    @Schema(name = "DrawUpMakeUpProductionOrderRequest")
    record DrawUpMakeUpRequest(@Schema(description = "The shortfall card whose make-up still lacks cartons")
                               @NotNull(message = "cardId is required") UUID cardId,
                               @Schema(description = "As in DrawUpProductionOrderRequest") UUID workshopId,
                               @Schema(description = "As in DrawUpProductionOrderRequest")
                               @Size(max = 200, message = "at most 200 lines")
                               List<@Valid @NotNull ChosenLine> lines,
                               @Schema(description = "Why the cartons counted missing that it makes again will not be "
                                       + "found. Required when it makes some (lostCartons of the workshop options), "
                                       + "ignored otherwise")
                               @Size(max = 500, message = "at most 500 characters") String lostCartonsNote) {
    }

    /** What the coordinator draws up a replacement production order from (17 §4.13 step 52, BR-31). */
    @Schema(name = "DrawUpReplacementProductionOrderRequest")
    record DrawUpReplacementRequest(
            @Schema(description = "Posted DAMAGED write-offs of cartons of the production order replaced, one carton "
                    + "each, none already made up by a live replacement")
            @NotEmpty(message = "adjustmentIds is required") @Size(max = 500, message = "at most 500 write-offs")
            Set<@NotNull UUID> adjustmentIds,
            @Schema(description = "The workshop that prints them; may be left out only while the order's warehouse has "
                    + "one in use")
            UUID workshopId) {
    }

    /** A posted damaged write-off of a carton of a production order's goods, and what makes it up. */
    @Schema(name = "ProductionOrderWriteOff")
    record WriteOffResponse(UUID adjustmentId, String adjustmentNumber, String sku, UUID stockPackageId, String lpn,
                            Instant postedAt,
                            @Schema(description = "The live replacement production order making it up; null while "
                                    + "none does")
                            String madeUpBy) {
    }

    /** A line's new cartons and packing requirements, and what to do with plates kept by another workshop. */
    @Schema(name = "ProductionOrderLineEdit")
    record LineEditRequest(@NotNull(message = "orderLineId is required") UUID orderLineId,
                           @NotNull(message = "cartons is required") @Min(value = 1, message = "cartons is at least 1")
                           Integer cartons,
                           @Size(max = 500, message = "packingRequirements is at most 500 characters")
                           String packingRequirements,
                           @Schema(description = "When the line's plates are kept by another workshop: TRANSFER them "
                                   + "when it goes into production (default), or NEW_AT_PRODUCER: new plates there, "
                                   + "borne by the company, for plateCost")
                           ProductionOrder.PlateAction plateAction,
                           @Schema(description = "With NEW_AT_PRODUCER only: what the new plates cost, VND, whole")
                           java.math.BigDecimal plateCost) {
    }

    /** The coordinator's changes to a draft, read at {@code version} (B33). */
    @Schema(name = "EditProductionOrderRequest")
    record EditRequest(@NotNull(message = "version is required") Long version,
                       @NotNull(message = "needByDate is required") LocalDate needByDate,
                       @Size(max = 500, message = "note is at most 500 characters") String note,
                       @Schema(description = "BR-24: turned off while on by default, it needs sampleWaiverReason")
                       boolean sampleApprovalRequired,
                       @Size(max = 500, message = "sampleWaiverReason is at most 500 characters")
                       String sampleWaiverReason,
                       @Size(max = 200, message = "at most 200 lines") List<@Valid @NotNull LineEditRequest> lines,
                       @Schema(description = "Another workshop in use of the same warehouse, printing every line: the "
                               + "lines' plates are chosen again for it. Null keeps the workshop")
                       UUID workshopId) {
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

    /** The printing was accepted, and when the goods are expected done (17 §4.3 step 8). */
    @Schema(name = "AcceptProductionOrderRequest")
    record AcceptRequest(@NotNull(message = "version is required") Long version,
                         @NotNull(message = "expectedCompletionDate is required") LocalDate expectedCompletionDate,
                         @Schema(description = "Optional: who accepted it, and how to reach them")
                         @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** Mass printing started; the new expected completion day, if one was given (17 §4.3 step 10). */
    @Schema(name = "StartProductionRequest")
    record StartProductionRequest(@NotNull(message = "version is required") Long version,
                                  @Schema(description = "Null keeps the day given on acceptance")
                                  LocalDate expectedCompletionDate) {
    }

    /** The new expected completion day. */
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
                                + "workshop's own for the method, else the method's; "
                                + "belowMinimum compares totalUnits")
                        com.stockflow.order.internal.controller.dto.LinePrintResponse print,
                        @Schema(description = "The plate set it prints with (THIET-KE k.8); holderName and keepUntil "
                                + "null when nobody keeps it yet or it is made for every run")
                        PlateResponse plate,
                        @Schema(description = "The plates are kept by another workshop: transferred when it goes "
                                + "into production, unless new plates are made there (plateAction)")
                        boolean plateHolderDiffers,
                        @Schema(description = "Another workshop has a production order printing with these plates and "
                                + "not all received: it may still need them. A warning, never a refusal; false once "
                                + "this one is in production or over")
                        boolean plateInUseElsewhere,
                        @Schema(description = "Cartons handed over to the warehouse and not counted in yet")
                        int awaitingReceiptCartons,
                        @Schema(description = "Cartons still to be made: cartons less awaitingReceiptCartons less "
                                + "receivedCartons, never below 0; 0 once the production order is over")
                        int remainingCartons) {

        /**
         * The line with what its workshop states for the design's method, else the method's figures, against its
         * pieces: shown to the coordinator, never a refusal or a date.
         */
        static LineResponse of(ProductionOrder.Line l, ProductionOrderLabels.Labels labels, ProductionOrder order) {
            UUID workshopId = order.workshopId();
            PlateSetService.LinePlate plate = labels.plate(l.plateSetId());
            com.stockflow.design.api.SkuDesign design = labels.design(l.sku());
            int awaiting = labels.handovers(order.id()).stream()
                    .mapToInt(h -> h.cartonsByLine().getOrDefault(l.id(), 0)).sum();
            return new LineResponse(l.id(), l.orderLineId(), l.sku(), l.cartons(), l.unitsPerCarton(), l.totalUnits(),
                    l.designSnapshotId(), l.printFileChecksum(), l.packingRequirements(), l.receivedCartons(),
                    labels.productName(l.sku()), design == null ? null : design.name(),
                    design == null ? null : design.previewUrl(),
                    print(design == null ? null : design.print(), l.totalUnits(), labels, workshopId),
                    PlateResponse.of(plate), plate != null && plate.holderDiffers(workshopId),
                    plate != null && order.productionStartedAt() == null && order.status().open()
                            && plate.inUseElsewhere(workshopId), awaiting,
                    order.status().open() ? Math.max(l.cartons() - awaiting - l.receivedCartons(), 0) : 0);
        }

        private static com.stockflow.order.internal.controller.dto.LinePrintResponse print(
                com.stockflow.design.api.DesignPrint print, int units, ProductionOrderLabels.Labels labels,
                UUID workshopId) {
            if (print == null) {
                return null;
            }
            com.stockflow.order.internal.domain.WorkshopPrintTerms terms = labels.printTerms(workshopId,
                    print.methodCode()).effective(print.minOrderQuantity(), print.leadTimeDays());
            return com.stockflow.order.internal.controller.dto.LinePrintResponse.of(print, units,
                    terms.minOrderQuantity(), terms.leadTimeDays());
        }
    }

    /** The plate set of a line. */
    @Schema(name = "ProductionOrderLinePlate")
    record PlateResponse(UUID setId, PlateSetStatus status, boolean expired, String holderName, LocalDate keepUntil) {

        static PlateResponse of(PlateSetService.LinePlate plate) {
            return plate == null ? null : new PlateResponse(plate.setId(), plate.status(), plate.expired(),
                    plate.holderWorkshopName(), plate.keepUntil());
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
     * ({@code salesOrderNumber}, {@code customerName}, {@code receivingWarehouseName}, {@code xxxByName}), read once for the whole answer by {@link ProductionOrderLabels}.
     */
    /**
     * What of a production order the caller may be sent beyond its progress (G-2).
     *
     * @param acceptanceNote who accepted the printing: {@code production-dispatch:READ}
     * @param capacity       the receiving warehouse's board: {@code warehouse-capacity:READ}
     */
    record Shown(boolean acceptanceNote, boolean capacity) {

        static Shown to(CurrentUser user) {
            return new Shown(user.can(OrderResources.PRODUCTION_DISPATCH, Action.READ),
                    user.can(OrderResources.WAREHOUSE_CAPACITY, Action.READ));
        }
    }

    /** Cartons handed over with a draft goods receipt. */
    @Schema(name = "ProductionOrderOpenHandover")
    record HandoverResponse(UUID receiptId, String receiptNumber, Instant openedAt, List<HandoverLineResponse> lines) {

        static HandoverResponse of(ProductionOrderReceiptRepository.OpenHandover h) {
            return new HandoverResponse(h.receiptId(), h.receiptNumber(), h.openedAt(), h.cartonsByLine().entrySet()
                    .stream().map(e -> new HandoverLineResponse(e.getKey(), e.getValue())).toList());
        }
    }

    /** Cartons of one line handed over. */
    @Schema(name = "ProductionOrderOpenHandoverLine")
    record HandoverLineResponse(UUID productionOrderLineId, int cartons) {
    }

    @Schema(name = "ProductionOrder")
    record ProductionOrderResponse(UUID id, String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                                   UUID receivingWarehouseId, LocalDate needByDate,
                                   ProductionOrderStatus status, boolean sampleApprovalRequired,
                                   boolean sampleRequiredByDefault, String sampleWaiverReason, String note,
                                   UUID drawnUpBy, Instant submittedAt, UUID approvedBy,
                                   Instant approvedAt, String returnedReason, Instant sentAt,
                                   @Schema(description = "Who sent it; the approver on orders sent "
                                           + "before 2026-11-20")
                                   UUID sentBy,
                                   Instant productionStartedAt,
                                   @Schema(description = "4A-4: the expected completion day, from ACCEPTED on")
                                   LocalDate expectedCompletionDate,
                                   @Schema(description = "What the coordinator kept with the acceptance "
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
                                   @Schema(description = "#526, REPLACEMENT: the code of the production order whose "
                                           + "damaged cartons it makes up; null otherwise")
                                   String replacesProductionOrderCode,
                                   @Schema(description = "#526 (17 §4.13): the live replacement production orders "
                                           + "making up its damaged cartons, oldest first; empty when none")
                                   List<ReplacementResponse> replacements,
                                   @Schema(description = "#526: when the acceptance was recorded; null "
                                           + "before ACCEPTED")
                                   Instant acceptedAt,
                                   @Schema(description = "What was handed over to the warehouse and not counted in "
                                           + "yet, one entry per draft receipt; empty when nothing is awaited")
                                   List<HandoverResponse> openHandovers,
                                   @Schema(description = "The workshop of the receiving warehouse that prints it")
                                   UUID workshopId, String workshopCode,
                                   @Schema(description = "Its name: today's on a draft, the one it had when the order was "
                                           + "sent afterwards")
                                   String workshopName,
                                   @Schema(description = "MAKE_UP: why the lost cartons it makes again will not be "
                                           + "found; null when it makes none")
                                   String lostCartonsNote) {

        /**
         * @param shown whether the acceptance note and the board go to this caller; left out entirely otherwise (G-2)
         */
        static ProductionOrderResponse of(ProductionOrder p, List<ProductionOrderRepository.HistoryEntry> history,
                                          WarehouseCapacityService.ProductionOrderCapacity capacity,
                                          ProductionOrderLabels.Labels labels, Shown shown) {
            com.stockflow.customer.api.CustomerLabel customer = labels.customer(p.customerId());
            com.stockflow.warehouse.api.WarehouseView warehouse = labels.warehouse(p.receivingWarehouseId());
            DeliveryBatchRecords.BatchWindow batch = labels.batch(p.deliveryBatchId());
            return new ProductionOrderResponse(p.id(), p.code(), p.salesOrderId(), p.deliveryBatchId(),
                    p.customerId(), p.receivingWarehouseId(), p.needByDate(),
                    p.status(),
                    p.sampleApprovalRequired(), p.sampleRequiredByDefault(), p.sampleWaiverReason(),
                    p.note(), p.drawnUpBy(), p.submittedAt(), p.approvedBy(), p.approvedAt(),
                    p.returnedReason(), p.sentAt(), p.sentBy(), p.productionStartedAt(), p.expectedCompletionDate(),
                    shown.acceptanceNote() ? p.acceptanceNote() : null, p.cancelledAt(), p.cancellationReason(),
                    p.closedAt(), p.closingReason(),
                    p.kind(), p.replacement().map(ProductionOrder.Replacement::replacesId).orElse(null),
                    p.replacement().map(r -> r.writeOffs().stream().map(ProductionOrder.WriteOff::adjustmentId)
                            .toList()).orElse(List.of()), shown.capacity(), shown.capacity() ? capacity : null,
                    p.lines().stream().map(l -> LineResponse.of(l, labels, p)).toList(),
                    history == null ? null : history.stream().map(h -> new HistoryResponse(h.from(), h.to(),
                            h.reason(), h.by(), h.at(), labels.person(h.by()))).toList(),
                    p.version(), labels.orderNumber(p.salesOrderId()), customer == null ? null : customer.name(),
                    customer == null ? null : customer.code(),
                    warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                    labels.person(p.drawnUpBy()), labels.person(p.approvedBy()), labels.person(p.sentBy()),
                    batch == null ? null : batch.seq(), batch == null ? null : batch.windowStart(),
                    batch == null ? null : batch.windowEnd(), ProductionScheduleController.FlagResponse.ofAlerts(
                            labels.flags(p.id())),
                    p.replacement().map(r -> labels.productionOrderCode(r.replacesId())).orElse(null),
                    labels.replacements(p.id()).stream().map(r -> new ReplacementResponse(r.id(), r.code(),
                            r.status())).toList(), labels.acceptedAt(p.id()),
                    labels.handovers(p.id()).stream().map(HandoverResponse::of).toList(),
                    p.workshopId(), labels.workshopCode(p), labels.workshopName(p), p.lostCartonsNote());
        }
    }

    /** A live replacement of a production order (17 §4.13, #526). */
    @Schema(name = "ProductionOrderReplacement")
    record ReplacementResponse(UUID id, String code, String status) {
    }

    private final ProductionOrderService productionOrders;
    private final WarehouseCapacityService capacity;
    private final ProductionOrderLabels labels;
    private final WorkshopOptionsService workshopOptions;

    ProductionOrderController(ProductionOrderService productionOrders, WarehouseCapacityService capacity,
                              ProductionOrderLabels labels, WorkshopOptionsService workshopOptions) {
        this.workshopOptions = workshopOptions;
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
    @Operation(summary = "Production orders, latest first; filter by warehouse, workshop, status, sales order and only those "
            + "with an open delay flag. A warehouse-bound caller sees those of their warehouses. acceptanceNote is "
            + "absent without production-dispatch:READ, capacity without warehouse-capacity:READ")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<ProductionOrderResponse>> list(
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) UUID workshopId,
            @RequestParam(required = false) ProductionOrderStatus status,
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
        PageResponse<ProductionOrder> found = productionOrders.list(warehouseId, workshopId, status, salesOrderId,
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
            + "409 WAREHOUSE_CANNOT_PRINT when that warehouse no longer prints one of the lines; "
            + "409 WORKSHOP_CHOICE_REQUIRED without workshopId and lines while the warehouse has several "
            + "workshops in use; WORKSHOP_CANNOT_PRINT, WORKSHOP_INACTIVE, PRODUCTION_ORDER_EXCEEDS_SHORTAGE; 404 "
            + "WORKSHOP_NOT_FOUND, another warehouse's included")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> drawUp(@Valid @RequestBody DrawUpRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.drawUp(request.salesOrderId(),
                request.deliveryBatchSeq(), ChosenLine.choice(request.workshopId(), request.lines()), user.userId()),
                null, user));
    }

    @GetMapping("/workshop-options")
    @Operation(summary = "The workshops in use of an order's warehouse and what each means for the lines still lacking: "
            + "whether it prints them, keeps their plates, and when it last printed them. Facts, never a suggestion. For a "
            + "delivery batch (salesOrderId and batchSeq) or for a make-up (cardId). 404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<List<WorkshopOptionsService.Option>> workshopOptions(
            @RequestParam(required = false) UUID salesOrderId,
            @RequestParam(required = false) Integer batchSeq,
            @RequestParam(required = false) UUID cardId,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        boolean ofBatch = salesOrderId != null && batchSeq != null;
        if (ofBatch == (cardId != null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name salesOrderId and batchSeq, or cardId");
        }
        return ApiResponse.ok(ofBatch ? workshopOptions.ofBatch(salesOrderId, batchSeq)
                : workshopOptions.ofMakeUp(cardId));
    }

    @PostMapping("/make-ups")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Draw up a production order for what the make-up delivery of a shortfall card still lacks "
            + "(Production Coordinator; 17 §4.16): where the system could not, its own was cancelled or closed short, or a "
            + "carton was damaged or lost since - before the make-up's release or after it, until it is handed over. "
            + "409 PRODUCTION_ORDER_NOT_ALLOWED unless the make-up was carried out and is not handed over; "
            + "PRODUCTION_ORDER_NOTHING_SHORT; MAKE_UP_LOST_CARTONS_NOTE_REQUIRED (cartons counted missing are made "
            + "again only with lostCartonsNote); the workshop's refusals as for a delivery batch")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> drawUpMakeUp(@Valid @RequestBody DrawUpMakeUpRequest request,
                                                             @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.drawUpMakeUp(request.cardId(),
                ChosenLine.choice(request.workshopId(), request.lines()), request.lostCartonsNote(), user.userId()), null,
                user));
    }

    @PostMapping("/{id}/replacements")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Draw up a replacement production order for cartons of this one written off as damaged after "
            + "they were received (Production Coordinator; 17 §4.13, BR-31): for the earliest delivery batch of its "
            + "sales order still short of them, never more cartons than were written off. 409 "
            + "PRODUCTION_ORDER_WRITE_OFF_INVALID, PRODUCTION_ORDER_WRITE_OFF_MADE_UP, PRODUCTION_ORDER_NOTHING_SHORT "
            + "(the cartons were surplus), PRODUCTION_ORDER_NOT_ALLOWED (the order cancelled, closed or on hold), "
            + "PRINT_FILE_MISSING / PRINT_FILE_MISMATCH, WAREHOUSE_CANNOT_PRINT, "
            + "WORKSHOP_CHOICE_REQUIRED (several workshops in use, none named), WORKSHOP_CANNOT_PRINT (draw the SKUs up "
            + "in two)")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> drawUpReplacement(@PathVariable UUID id,
                                                                  @Valid @RequestBody DrawUpReplacementRequest request,
                                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.drawUpReplacement(id, request.adjustmentIds(),
                request.workshopId(), user.userId()), null, user));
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
    @Operation(summary = "Edit a draft production order (need-by date, note, sample flag, lines, workshop). "
            + "409 WORKSHOP_CANNOT_PRINT, WORKSHOP_INACTIVE; 404 WORKSHOP_NOT_FOUND")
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
                new ProductionOrder.Draft(request.needByDate(),
                        request.note(), request.sampleApprovalRequired(), request.sampleWaiverReason(), lines,
                        user.userId(), request.workshopId())), null, user));
    }

    @PostMapping("/{id}/sending")
    @Operation(summary = "Send a draft production order into printing (Production Coordinator; no approval step - "
            + "the one who drew it up may send it). The print files are checked first: 409 PRINT_FILE_MISSING when "
            + "one is no longer in file storage, 409 PRINT_FILE_MISMATCH when one changed; 409 "
            + "WAREHOUSE_CANNOT_PRINT, WORKSHOP_CANNOT_PRINT or WORKSHOP_INACTIVE when it is no longer printed there")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> send(@PathVariable UUID id, @Valid @RequestBody VersionRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.send(id, request.version(), user.userId()), null, user));
    }

    @PostMapping("/{id}/acceptance")
    @Operation(summary = "Record that the printing of a SENT production order was accepted, and its expected completion day "
            + "(Production Coordinator)")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> accept(@PathVariable UUID id, @Valid @RequestBody AcceptRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.accept(id, request.version(),
                request.expectedCompletionDate(), request.note(), user.userId()), null, user));
    }

    @PutMapping("/{id}/expected-completion-date")
    @Operation(summary = "Record the new expected completion day, from acceptance until the goods are in")
    @RequiresPermission(resource = OrderResources.PRODUCTION_ORDERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProductionOrderResponse> expectCompletion(@PathVariable UUID id,
                                                                 @Valid @RequestBody ExpectedCompletionRequest request,
                                                                 @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(respond(productionOrders.expectCompletion(id, request.version(),
                request.expectedCompletionDate()), null, user));
    }

    @PostMapping("/{id}/production-start")
    @Operation(summary = "Record that mass printing started for an ACCEPTED production order with no print "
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
