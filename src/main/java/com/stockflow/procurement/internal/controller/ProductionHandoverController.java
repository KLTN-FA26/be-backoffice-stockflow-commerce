package com.stockflow.procurement.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.procurement.internal.controller.dto.GoodsReceiptResponse;
import com.stockflow.procurement.internal.controller.dto.ProductionHandoverRequest;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The production coordinator's side of a goods receipt: handing finished cartons over, and taking a handover back
 * before it is counted. Counting and confirming are the warehouse's ({@link GoodsReceiptController}), which the
 * coordinator holds no permission for, so nobody but an administrator counts what they handed over.
 */
@RestController
@RequestMapping("/api/v1/goods-receipts")
@Tag(name = "Goods receipts")
@PermissionResource(
        code = GoodsReceiptResources.PRODUCTION_HANDOVERS,
        group = "Production",
        label = "Production handovers",
        route = "/production/orders",
        apiPath = "/api/v1/goods-receipts/production/handovers",
        actions = {Action.CREATE})
class ProductionHandoverController {

    private final GoodsReceipts receipts;
    private final GoodsReceiptWebMapper mapper;

    ProductionHandoverController(GoodsReceipts receipts, GoodsReceiptWebMapper mapper) {
        this.receipts = receipts;
        this.mapper = mapper;
    }

    @PostMapping("/production/handovers")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Hand finished cartons of a production order over to its warehouse",
            description = """
                    Opens a DRAFT receipt for the warehouse to count, naming the cartons of each line handed over; the \
                    warehouse is told. While it is a draft the production order shows them as \
                    `awaitingReceiptCartons`. The warehouse counts that many at most; what it counts short is to be \
                    made again. 409 `HANDOVER_EXCEEDS_PRODUCTION_ORDER` names every line above its `remainingCartons`; \
                    409 `PRODUCTION_ORDER_NOT_RECEIVABLE`, `RECEIPT_LINE_NOT_ON_PRODUCTION_ORDER`, \
                    `DUPLICATE_RECEIPT_LINE`.""")
    @RequiresPermission(resource = GoodsReceiptResources.PRODUCTION_HANDOVERS, action = Action.CREATE)
    public ApiResponse<GoodsReceiptResponse> handOver(@Valid @RequestBody ProductionHandoverRequest request,
                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(receipts.handOver(new GoodsReceipts.HandOver(
                request.productionOrderId(), request.lines().stream().map(line -> new GoodsReceipts.HandedOver(
                        line.productionOrderLineId(), line.cartons())).toList(), request.note()), user.userId())));
    }

    @PostMapping("/{receiptId}/handover-withdrawal")
    @Operation(summary = "Take a handover back before the warehouse counts it",
            description = """
                    The receipt is CANCELLED and its cartons are still to be made. 409 `HANDOVER_COUNTING_STARTED` once \
                    a line is counted - the warehouse then cancels the receipt - and `INVALID_RECEIPT_TRANSITION` once \
                    it is settled; 404 `GOODS_RECEIPT_NOT_FOUND` for a receipt started without a handover.""")
    @RequiresPermission(resource = GoodsReceiptResources.PRODUCTION_HANDOVERS, action = Action.CREATE)
    public ApiResponse<GoodsReceiptResponse> withdraw(@PathVariable UUID receiptId) {
        return ApiResponse.ok(mapper.toResponse(receipts.withdrawHandover(receiptId)));
    }
}
