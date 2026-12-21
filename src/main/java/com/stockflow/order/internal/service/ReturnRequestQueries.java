package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.order.internal.domain.ReturnEvidence;
import com.stockflow.order.internal.domain.ReturnReason;
import com.stockflow.order.internal.domain.ReturnRequest;
import com.stockflow.order.internal.domain.ReturnRequestRepository;
import com.stockflow.order.internal.domain.ReturnResolution;
import com.stockflow.order.internal.domain.ReturnStatus;
import com.stockflow.order.internal.domain.ReturnTransition;
import com.stockflow.order.internal.repository.ReturnRequestSearch;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Reading returns: the back-office queue, a customer's own list, one return with its history, and a photo's link.
 * A list is a projection of the header (one query a page); the detail is the aggregate.
 */
@Service
@Transactional(readOnly = true)
public class ReturnRequestQueries {

    private static final SortWhitelist SORT = SortWhitelist.of("requestedAt", "status", "rmaNumber", "returnDeadline",
            "closedAt", "decidedAt").withDefaultUpdated();

    /** A photo link lives minutes, not days: anyone holding it can fetch the file until it expires. */
    private static final Duration LINK_LIFETIME = Duration.ofMinutes(5);

    /** One return as a list shows it. */
    public record Item(UUID id, String rmaNumber, UUID orderId, String orderNumber, UUID customerId,
                       ReturnStatus status, ReturnReason reason, ReturnResolution requestedResolution, String channel,
                       Instant requestedAt, Instant returnDeadline, BigDecimal settlementAmount,
                       BigDecimal refundedAmount, BigDecimal offsetAmount, String currency,
                       boolean vatAdjustmentRequired, Instant closedAt, long version, UUID shipmentId,
                       com.stockflow.order.internal.domain.ReturnRefusalReason refusalReason,
                       boolean receiptOpenable, boolean receiptDraftOpen, Instant decidedAt) {

        /**
         * How it ended (WF-05 Q-4), as {@link com.stockflow.order.internal.domain.ReturnRequest#outcome} says it: a
         * list does not read the lines, and {@code vatAdjustmentRequired} is exactly "units were refunded" (BE-44).
         */
        public com.stockflow.order.internal.domain.ReturnRequest.Outcome outcome() {
            return com.stockflow.order.internal.domain.ReturnRequest.outcomeOf(status, vatAdjustmentRequired,
                    refusalReason);
        }
    }

    /**
     * One return with its status history, oldest first, and - for the back office - its cartons held for the customer
     * (WF-05 Q-4), which a custody choice is about; empty for the customer's own view.
     */
    public record Detail(ReturnRequest request, List<ReturnTransition> history,
                         List<com.stockflow.inventory.api.HeldCarton> custodyCartons) {
    }

    private final ReturnRequestRepository returns;
    private final ReturnRequestSearch search;
    private final FileTransfers files;
    private final ReturnWarehouseScope warehouseScope;
    private final com.stockflow.inventory.api.CartonReturns cartonReturns;
    private com.stockflow.order.internal.domain.OrderRepository orders;
    private com.stockflow.warehouse.api.WarehouseService warehouses;

    ReturnRequestQueries(ReturnRequestRepository returns, ReturnRequestSearch search, FileTransfers files,
                         ReturnWarehouseScope warehouseScope, com.stockflow.inventory.api.CartonReturns cartonReturns) {
        this.cartonReturns = cartonReturns;
        this.returns = returns;
        this.search = search;
        this.files = files;
        this.warehouseScope = warehouseScope;
    }

    /** Every customer's returns, for the back office; every filter null means any. */
    public PageResponse<Item> list(List<ReturnStatus> statuses, UUID customerId, UUID orderId, String text,
                                   Boolean vatAdjustment, int page, int size, String sort) {
        return list(statuses, customerId, null, orderId, text, vatAdjustment, page, size, sort);
    }

    /**
     * The same, of the customers {@code customerIds} only when it is not null (role screens Q-8: the customers the
     * caller owns or covers today). Empty answers an empty page without a read: a caller who answers for no customer is
     * never shown every return.
     */
    public PageResponse<Item> list(List<ReturnStatus> statuses, UUID customerId, java.util.Set<UUID> customerIds,
                                   UUID orderId, String text, Boolean vatAdjustment, int page, int size, String sort) {
        var pageable = Pages.of(page, size, SORT.parse(sort));
        if (customerIds != null && customerIds.isEmpty()) {
            return PageResponse.empty(page, size);
        }
        return Pages.toResponse(search.search(new ReturnRequestSearch.Criteria(statuses, customerId, orderId, text,
                vatAdjustment, customerIds), pageable).map(ReturnRequestQueries::toItem));
    }

    /** One customer's own returns, newest first: the customer is the caller's profile, never a parameter. */
    public PageResponse<Item> mine(UUID customerId, List<ReturnStatus> statuses, UUID orderId, int page, int size,
                                   String sort) {
        return Pages.toResponse(search.search(new ReturnRequestSearch.Criteria(statuses, customerId, orderId, null,
                null), Pages.of(page, size, SORT.parse(sort))).map(ReturnRequestQueries::toItem));
    }

    /**
     * One return with its history; {@code ownCustomerId} set: only the customer's own (another's, or none, is 404
     * either way, so the existence of someone else's return is not revealed).
     */
    public Detail detail(UUID returnId, UUID ownCustomerId) {
        ReturnRequest request = returns.findById(returnId)
                .filter(found -> ownCustomerId == null || found.belongsTo(ownCustomerId))
                .orElseThrow(() -> notFound(returnId));
        requireStaffWarehouse(request, ownCustomerId);
        return new Detail(request, returns.history(returnId),
                ownCustomerId == null ? cartonReturns.heldFor(returnId) : List.of());
    }

    /**
     * The warehouse the return's goods are sent back to (audit D2): its order's warehouse, where the return receipt is
     * opened ({@code ReturnReceiptService}); empty when the order has none.
     */
    public java.util.Optional<com.stockflow.warehouse.api.WarehouseView> returnWarehouse(ReturnRequest request) {
        if (orders == null || warehouses == null) {
            return java.util.Optional.empty();
        }
        return orders.findById(new com.stockflow.order.internal.domain.OrderId(request.orderId()))
                .map(com.stockflow.order.internal.domain.Order::warehouseId)
                .flatMap(warehouses::findWarehouse);
    }

    /**
     * The warehouse the goods of the returns of the orders {@code orderIds} come back to, by order: their orders'
     * warehouses, read in one statement for a page (an order with none is not in the map).
     */
    public java.util.Map<UUID, UUID> returnWarehouseIds(java.util.Collection<UUID> orderIds) {
        if (orders == null || orderIds.isEmpty()) {
            return java.util.Map.of();
        }
        return orders.warehouseIdsOf(orderIds);
    }

    /** {@link #returnWarehouseIds} of one return; null when its order has no warehouse. */
    public UUID returnWarehouseId(ReturnRequest request) {
        return returnWarehouseIds(List.of(request.orderId())).get(request.orderId());
    }

    @org.springframework.beans.factory.annotation.Autowired
    void returnWarehouses(com.stockflow.order.internal.domain.OrderRepository orders,
                          com.stockflow.warehouse.api.WarehouseService warehouses) {
        this.orders = orders;
        this.warehouses = warehouses;
    }

    /** The cartons of the return held for the customer or whose custody ended (WF-05 Q-4), by LPN. */
    public List<com.stockflow.inventory.api.HeldCarton> custodyCartons(UUID returnId) {
        return cartonReturns.heldFor(returnId);
    }

    /**
     * A short presigned link showing one photo of the return, for the owner or the back office: its display copy -
     * upright, a fraction of the size, without the phone's metadata (where it was taken) - or the photo as uploaded when
     * it has no copy.
     */
    public String evidenceLink(UUID returnId, UUID evidenceId, UUID ownCustomerId) {
        return files.evidenceViewLink(evidence(returnId, evidenceId, ownCustomerId).fileKey(), LINK_LIFETIME).url();
    }

    /**
     * The photo exactly as uploaded, metadata included, saved under its own name. Audited: it is the customer's or the
     * warehouse's evidence in a dispute, and it may say where it was taken.
     */
    @com.stockflow.common.audit.Auditable(action = com.stockflow.common.audit.AuditAction.EXPORT,
            resourceType = "return-evidence", resourceId = "#evidenceId",
            details = "{returnId: #returnId, file: 'original'}")
    public String evidenceOriginalLink(UUID returnId, UUID evidenceId, UUID ownCustomerId) {
        ReturnEvidence photo = evidence(returnId, evidenceId, ownCustomerId);
        return files.downloadLink(photo.fileKey(), photo.originalName()).url();
    }

    /** The thumbnail link of a photo for a detail view, or null when this storage provider signs no browser links. */
    public String thumbnail(String fileKey) {
        return files.evidenceThumbnailLink(fileKey).map(com.stockflow.common.storage.DownloadLink::url).orElse(null);
    }

    private ReturnEvidence evidence(UUID returnId, UUID evidenceId, UUID ownCustomerId) {
        ReturnRequest request = returns.findById(returnId)
                .filter(found -> ownCustomerId == null || found.belongsTo(ownCustomerId))
                .orElseThrow(() -> notFound(returnId));
        requireStaffWarehouse(request, ownCustomerId);
        // A customer downloads their own photos of the claim; photos of an older return's receipt or inspection (before
        // team plan 4D-3) are staff records.
        ReturnEvidence photo = request.evidence().stream().filter(e -> e.id().equals(evidenceId))
                .filter(e -> ownCustomerId == null || e.stage() == ReturnEvidence.Stage.CLAIM).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No photo " + evidenceId));
        return photo;
    }

    /** BR-SEC-002: the one guard every staff path to a return asks ({@link ReturnWarehouseScope}, audit r3 RAD-2). */
    private void requireStaffWarehouse(ReturnRequest request, UUID ownCustomerId) {
        warehouseScope.require(request.orderId(), ownCustomerId);
    }

    private static Item toItem(ReturnRequestSearch.ReturnRequestRow row) {
        return new Item(row.id(), row.rmaNumber(), row.orderId(), row.orderNumber(), row.customerId(), row.status(),
                row.reason(), row.requestedResolution(), row.channel(), row.requestedAt(), row.returnDeadline(),
                row.settlementAmount(), row.refundedAmount(), row.offsetAmount(), row.currency(),
                row.vatAdjustmentRequired(), row.closedAt(), row.version(), row.shipmentId(), row.refusalReason(),
                row.receiptOpenable(), row.receiptDraftOpen(), row.decidedAt());
    }

    private static BusinessException notFound(UUID returnId) {
        return new BusinessException(ErrorCode.RETURN_REQUEST_NOT_FOUND, "No return request " + returnId);
    }
}
