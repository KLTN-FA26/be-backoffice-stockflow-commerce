package com.stockflow.procurement.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.contracts.ReturnedGoodsReceived;
import com.stockflow.fulfillment.api.ShipmentCartons;
import com.stockflow.fulfillment.api.ShipmentReturns;
import com.stockflow.fulfillment.api.ShippedCarton;
import com.stockflow.fulfillment.api.ShippedCartons;
import com.stockflow.inventory.api.CartonReturns;
import com.stockflow.inventory.api.ReceiveReturnedCartonsCommand;
import com.stockflow.inventory.api.ReturnedCarton;
import com.stockflow.inventory.api.StockPackageView;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ReturnReceiptTracking;
import com.stockflow.order.api.ReturnRequestLookup;
import com.stockflow.order.api.ReturnRequestReference;
import com.stockflow.procurement.internal.domain.GoodsReceiptRepository;
import com.stockflow.procurement.internal.domain.GoodsReceiptStatus;
import com.stockflow.procurement.internal.domain.ReturnCartonEligibility;
import com.stockflow.procurement.internal.domain.ReturnReceipt;
import com.stockflow.procurement.internal.domain.ReturnReceiptRepository;
import com.stockflow.procurement.internal.repository.GoodsReceiptPhotoJpaRepository;
import com.stockflow.procurement.internal.repository.ReturnReceiptSearch;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import com.stockflow.identity.api.IdentityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Return receipts (team plan 4D-2; kltn-docs 03 §4.2 steps 9-12, BR-03, BR-14; 17 BR-18; 09 BR-06): goods that came
 * back are taken in through a receipt, never added to stock directly. The warehouse opens one for a shipment the
 * carrier brought back or an approved return request, at the warehouse the goods left from; scans each carton by LPN,
 * and only a carton that left on that shipment (or was delivered on that order) is taken; confirms, and in that one
 * transaction every carton is back in stock in quarantine ({@code inventory :: api} {@link CartonReturns}), the
 * receipt is CLOSED, and {@link ReturnedGoodsReceived} goes out after commit for the order and payment to act on.
 *
 * <p>What it is against is read from the modules that own it - the shipment and its cartons from
 * {@code fulfillment :: api}, the return request from {@code order :: api} - and checked again by the database
 * ({@code check_return_receipt}, {@code check_return_receipt_carton}). Every step is in the caller's warehouses
 * (BR-SEC-002), checked before anything else is said about the receipt or its source.</p>
 *
 * <p>A return request is against one delivered shipment (WF-05 TH-1): its receipt takes only that shipment's cartons,
 * and lists them as what to expect. A request of an order delivered without shipments takes any carton delivered on
 * the order, as before. Its goods may come in several parcels (WF-05 TH-3): while the request still awaits part of
 * them, each parcel is received on a receipt of its own - one draft at a time - and a carton that came back on one is
 * never taken again by the next (it is no longer CONSUMED).</p>
 *
 * <p>What is inside is counted (WF-05 TH-4): each carton keeps the units found in it, and units with no carton label
 * are loose lines, each with a photo. A carton found opened or empty is not put into stock at all (WF-05 Q-18): it stays
 * consumed, marked so in inventory, its count on the receipt only - no stock is made from a label. Loose units are not
 * either, and are capped at what the return approved and has not received yet. A receipt holding either is confirmed by
 * a warehouse manager who counted nothing on it. The return is refunded for what was counted, at most what it
 * approved.</p>
 *
 * <p><b>Late parcels and second trips</b> (WF-05 Q-11): a receipt for a return request is opened while the return is
 * approved and its refund not settled - not only while it awaits its goods - so goods that come late are received on a
 * document; a shipment the carrier brings back in several trips takes a receipt per trip, one draft at a time. A
 * return's receipt takes only goods of a SKU it approved, while some of them are still to come back
 * ({@code RETURN_CARTON_NOT_CLAIMED}): anything else is the customer's, kept in custody on the return request. The
 * return is told when its draft is opened and closed ({@link ReturnReceiptTracking}, WF-05 BE-23), in the receipt's
 * transaction.</p>
 *
 * <p><b>Never above the approval</b> (WF-05 Q-11 add-on, audit round 2 M3/L6): a carton's units - its label sealed,
 * its count opened - and what the return's receipts already brought never exceed what the return approved, on the scan
 * and on a recount. A carton is never split: one that does not fit is the customer's, kept in custody on the return
 * request, as are goods held for the customer after a return that refunded nothing (Q-4).</p>
 *
 * <p><b>The return takes the goods in this transaction</b> (audit round 2 M1): confirming a return request's receipt
 * applies its goods to the return ({@link ReturnReceiptTracking#goodsReceived}) before inventory takes the cartons, so
 * the draft flag and the goods change together - a refund can never be approved between the two, and a return that
 * cannot take them (its units claimed by another return since, M2) refuses the confirmation instead of leaving an event
 * that fails for ever. {@link ReturnedGoodsReceived} still goes out after commit, for payment, the carrier's return and
 * the return's own listener, which finds the receipt taken already.</p>
 *
 * <p><b>Part 7</b> (plan-giao D5, 03 §4.2): a receipt is against a failed shipment - every carton, source
 * {@code FAILED_SHIPMENT} - or a delivery with exceptions - only its refused cartons, source {@code REFUSED_CARTON};
 * every carton goes into quarantine. Confirming a failed shipment's receipt makes the shipment RETURNED, and the order
 * with it ({@link ShipmentReturns}), before the receipt is locked: shipment, then order, then receipt.</p>
 *
 * <p>Lock order: (a failed shipment's confirmation: the shipment's row and the order's first,) the receipt row
 * ({@code FOR UPDATE}), then the order's row and the return's (telling the return), then
 * - on confirmation, inside inventory - the SKU advisory locks, the cartons, their rows: the global order (receipt
 * before order before SKU locks before cartons before stock rows), as the order's own paths take the order before the
 * SKU locks.</p>
 */
@Service
@Transactional
public class ReturnReceiptService {

    private static final Logger log = LoggerFactory.getLogger(ReturnReceiptService.class);

    /** Receipt numbers follow the business's calendar, as every receipt's does. */
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private static final SortWhitelist SORT = SortWhitelist.of("receivedAt", "receiptNumber", "status")
            .withDefaultUpdated();

    /** What the warehouse asks for: one source, the quarantine area, a note. */
    public record Create(UUID shipmentId, UUID returnRequestId, String quarantineLocationCode, String note) {
    }

    /**
     * A carton on the receipt, as it was shipped, with the condition noted when it was scanned and the units found in
     * it ({@code countedQuantity}, recorded by {@code countedBy}); {@code opened} when fewer than its label.
     * {@code stockEntered} (WF-05 Q-18): whether it goes - or went - back into stock; false for an opened or empty one,
     * whose result is "destroyed" (true on receipts confirmed before, which stocked every carton).
     * {@code heldForCustomer} (WF-05 Q-4): the carton entered stock on this receipt, but its return's refund did not
     * take it back - refunded nothing of its SKU, or not this carton (audit r3 RAD-1) - so this return reversed the
     * stock-in and the goods are the customer's, held for them: not stock, whatever {@code stockEntered} says. Read from
     * that reversal in the ledger, so a later return of the same carton never changes this receipt (RAD-5).
     */
    public record CartonView(String lpn, String sku, String lotNumber, int quantity, String condition, UUID scannedBy,
                             Instant scannedAt, int countedQuantity, boolean opened, boolean stockEntered,
                             UUID countedBy, boolean heldForCustomer, String scannedByName, String countedByName,
                             String quarantineLocationCode, String source) {
    }

    /**
     * Units that came back with no carton label: recorded, never put into stock (WF-05 TH-4); {@code photoId} the
     * receipt photo of them (WF-05 Q-18), {@code recordedBy} whose count it is, {@code recordedByName} their display
     * name.
     */
    public record LooseLineView(UUID id, String sku, String lotNumber, int quantity, UUID recordedBy, UUID photoId,
                                String recordedByName) {
    }

    /**
     * A carton the source carried (03 §4.2 step 11: what was scanned against what was shipped), {@code scanned} when
     * it is on the receipt, {@code receivedEarlier} when it is on another confirmed receipt of the same shipment or
     * return already - came back on an earlier trip or parcel, so not missing (WF-05 Q-11, TH-3). For a CLOSED receipt
     * only the receipts closed before it count: a later trip's carton is not earlier. {@code returnLocationCode} is where
     * it goes, or went, back to: the receipt's QUARANTINE area, or - for a carrier's return for a reason Sales decide
     * (WF-05 redelivery, 2026-12-02) - the DISPATCH area it left from (null when nothing recorded one).
     */
    public record ExpectedCarton(String lpn, String sku, String lotNumber, int quantity, boolean scanned,
                                 boolean receivedEarlier, String returnLocationCode) {
    }

    /**
     * A return request's progress for one SKU it approved (WF-05 receiving progress): the return is received by units
     * of a SKU, not by cartons - any of the source's cartons of that SKU may be the ones the customer sends back.
     *
     * @param confirmedReceivedQuantity units on the return's other CLOSED receipts: officially received
     * @param currentReceiptQuantity    units on this receipt - counted on the draft, or confirmed on it once CLOSED; 0
     *                                  when it is CANCELLED, whose units no longer take any of the approval
     * @param remainingQuantity         what may still come back: the approval less the units on every receipt of the
     *                                  return not cancelled, this one and any other draft included - the figure the scan
     *                                  and the loose units are capped by; never below 0
     */
    public record ReturnProgress(String sku, int approvedQuantity, long confirmedReceivedQuantity,
                                 long currentReceiptQuantity, long remainingQuantity) {
    }

    /**
     * A carton of a return request's source as a candidate for its DRAFT receipt (WF-05 BE-22): whether it may come
     * back and with how many units at most ({@code maxReceivableQuantity}). Advisory: the scan decides again.
     */
    public record CandidateCarton(String lpn, String sku, String lotNumber, int quantity, int maxReceivableQuantity,
                                  ReturnCartonEligibility eligibility) {
    }

    /**
     * One return receipt in full: its source, its cartons, and what its source carried. Every {@code *ByName} is the
     * display name of the person beside it (null with the id, or if unknown); {@code warehouseCode} and
     * {@code warehouseName} name {@code warehouseId}, so the screen needs no warehouse list.
     */
    public record ReturnReceiptView(UUID id, String number, String receiptType, GoodsReceiptStatus status,
                                    UUID warehouseId, UUID orderId, String orderNumber, UUID shipmentId,
                                    String shipmentCode, UUID returnRequestId, String rmaNumber,
                                    UUID quarantineLocationId, String quarantineLocationCode, String note,
                                    Instant receivedAt, UUID receivedBy, Instant confirmedAt, UUID confirmedBy,
                                    Instant closedAt, List<CartonView> cartons, List<ExpectedCarton> expectedCartons,
                                    long version, List<LooseLineView> looseLines,
                                    boolean managerConfirmationRequired, String receivedByName,
                                    String confirmedByName, String warehouseCode, String warehouseName,
                                    List<ReturnProgress> returnProgress, List<CandidateCarton> candidateCartons,
                                    boolean returnsToDispatchOrigin) {
    }

    /**
     * One receipt in the list: its source by id, and how many cartons it lists. {@code shipmentCode} names
     * {@code shipmentId} (null for a receipt against a return request); {@code warehouseCode}/{@code warehouseName}
     * name {@code warehouseId}; {@code receivedByName} is the display name of {@code receivedBy} - each null if unknown.
     */
    public record ReturnReceiptRow(UUID id, String number, String receiptType, GoodsReceiptStatus status,
                                   UUID warehouseId, UUID orderId, UUID shipmentId, UUID returnRequestId,
                                   Instant receivedAt, UUID receivedBy, Instant closedAt, int cartonCount,
                                   String shipmentCode, String warehouseCode, String warehouseName,
                                   String receivedByName) {
    }

    private final ReturnReceiptRepository receipts;
    private final ReturnReceiptSearch search;
    private final GoodsReceiptRepository numbering;
    private final ShipmentCartons shipments;
    private final ReturnRequestLookup returnRequests;
    private final OrderService orders;
    private final CartonReturns cartonReturns;
    private final WarehouseService warehouses;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final ReturnReceiptTracking tracking;
    private final GoodsReceiptPhotoJpaRepository photos;
    private final IdentityService identities;
    private final ShipmentReturns shipmentReturns;

    public ReturnReceiptService(ReturnReceiptRepository receipts, ReturnReceiptSearch search,
                                GoodsReceiptRepository numbering, ShipmentCartons shipments,
                                ReturnRequestLookup returnRequests, OrderService orders, CartonReturns cartonReturns,
                                WarehouseService warehouses, ApplicationEventPublisher events, Clock clock,
                                ReturnReceiptTracking tracking, GoodsReceiptPhotoJpaRepository photos,
                                IdentityService identities, ShipmentReturns shipmentReturns) {
        this.identities = identities;
        this.shipmentReturns = shipmentReturns;
        this.tracking = tracking;
        this.photos = photos;
        this.receipts = receipts;
        this.search = search;
        this.numbering = numbering;
        this.shipments = shipments;
        this.returnRequests = returnRequests;
        this.orders = orders;
        this.cartonReturns = cartonReturns;
        this.warehouses = warehouses;
        this.events = events;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ opening

    /**
     * Opens a return receipt (DRAFT) for one failed shipment - or the refused cartons of a delivery with exceptions -
     * or one approved return request (03 §4.2 step 9), at the warehouse the goods left from, into one of its
     * QUARANTINE areas.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} (neither or both sources); {@code SHIPMENT_NOT_FOUND},
     *         {@code RETURN_REQUEST_NOT_FOUND}; 403 for a source of another warehouse; {@code SHIPMENT_NOT_RETURNED};
     *         {@code RETURN_NOT_AWAITING_GOODS} (a return not approved, or its refund settled); {@code
     *         RETURN_RECEIPT_ALREADY_OPEN} (a DRAFT is already counting this shipment or return); {@code LOCATION_NOT_FOUND},
     *         {@code LOCATION_NOT_USABLE}, {@code LOCATION_AREA_MISMATCH} (not a QUARANTINE area of that warehouse)
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "return-receipt", resourceId = "#result?.id()")
    public ReturnReceiptView create(Create command, UUID userId) {
        if ((command.shipmentId() == null) == (command.returnRequestId() == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A return receipt is against one returned shipment or one return request",
                    List.of(FieldError.of("shipmentId", "name a returned shipment or a return request, not both"),
                            FieldError.of("returnRequestId", "name a returned shipment or a return request, not both")));
        }
        Instant now = clock.instant();
        ReturnReceipt receipt;
        if (command.shipmentId() != null) {
            ShippedCartons shipment = shipments.ofShipment(command.shipmentId()).orElseThrow(() ->
                    new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND, "No shipment " + command.shipmentId()));
            // BR-SEC-002: the goods come back to the warehouse they left from, received by its staff.
            WarehouseScope.requireWarehouse(shipment.warehouseId());
            // P7a (03 §4.2, D5): a failed shipment's goods - or a delivery with exceptions' refused cartons - come back;
            // a shipment received back already takes a later trip of its goods (WF-05 Q-11).
            if (!shipment.receivable()) {
                throw new BusinessException(ErrorCode.SHIPMENT_NOT_RETURNED, ("Shipment %s is %s; goods are received "
                        + "back from a failed delivery, or the cartons refused on a delivery with exceptions (03 §4.2, "
                        + "09 BR-06)").formatted(shipment.code(), shipment.status()));
            }
            // WF-05 Q-11: the carrier may bring the shipment back in several trips, a receipt each; one is counted at
            // a time.
            receipts.findDraftForShipment(shipment.shipmentId()).ifPresent(ReturnReceiptService::alreadyOpen);
            // P7a (owner, plan-giao D5): every carton that comes back goes into quarantine - the D117 path back to the
            // dispatch areas is kept only for receipts opened before Part 7 (check_return_receipt says it again).
            UUID area = quarantineArea(command.quarantineLocationCode(), shipment.warehouseId()).id();
            receipt = ReturnReceipt.forShipment(Identifiers.newId(), nextNumber(now), shipment.warehouseId(),
                    shipment.orderId(), shipment.shipmentId(), area, userId, command.note(), now);
        } else {
            ReturnRequestReference request = returnRequests.find(command.returnRequestId()).orElseThrow(() ->
                    new BusinessException(ErrorCode.RETURN_REQUEST_NOT_FOUND,
                            "No return request " + command.returnRequestId()));
            UUID warehouseId = order(request.orderId()).warehouseId();
            if (warehouseId == null) {
                throw new BusinessException(ErrorCode.RETURN_NOT_AWAITING_GOODS,
                        "Order %s never left a warehouse; nothing of it comes back".formatted(request.orderNumber()));
            }
            WarehouseScope.requireWarehouse(warehouseId);
            // WF-05 Q-11: until its refund is settled - a parcel after the goods were marked complete or the deadline
            // passed is received on a document, not left in the warehouse with none.
            if (!request.receiptOpenable()) {
                // Audit round 2: also a CLOSED order (L-3), or units another return claimed since (M2) - its RMA number
                // in claimedBy, where the goods are received instead.
                throw new BusinessException(ErrorCode.RETURN_NOT_AWAITING_GOODS, request.receiptRefusal() != null
                        ? request.receiptRefusal() : ("Return request %s is %s; its goods are received while it is "
                        + "approved and its refund not settled - anything else that came back is kept in custody on "
                        + "the return request").formatted(request.rmaNumber(), request.status()), List.of(),
                        request.claimedBy().isEmpty() ? Map.of("returnStatus", request.status())
                                : Map.of("returnStatus", request.status(), "claimedBy", request.claimedBy()));
            }
            // WF-05 TH-3: a further parcel of the return gets a receipt of its own; one is counted at a time.
            receipts.findDraftForReturnRequest(request.id()).ifPresent(ReturnReceiptService::alreadyOpen);
            UUID area = quarantineArea(command.quarantineLocationCode(), warehouseId).id();
            receipt = ReturnReceipt.forReturnRequest(Identifiers.newId(), nextNumber(now), warehouseId,
                    request.orderId(), request.id(), area, userId, command.note(), now);
        }
        ReturnReceipt saved = receipts.save(receipt);
        if (saved.returnRequestId() != null) {
            // WF-05 BE-23: the return holds its goods-complete, expiry and refund while this draft is counted.
            tracking.draftOpened(saved.returnRequestId(), saved.id());
        }
        log.info("Return receipt {} opened for order {} ({})", saved.number(), saved.orderId(),
                saved.shipmentId() != null ? "shipment " + saved.shipmentId() : "return request " + saved.returnRequestId());
        return view(saved);
    }

    // ------------------------------------------------------------------ scanning

    /**
     * A carton scanned by LPN (03 §4.2 step 10): taken only when it left on the receipt's shipment - or, for a return
     * request, was delivered on its order - and has not come back already. It keeps its LPN, SKU, count and lot;
     * {@code condition} notes its outside. The same LPN again is the same carton.
     *
     * <p>On a return request's receipt only a carton of a SKU the return approved, while some of those units are still
     * to come back (WF-05 Q-11, BE-22): a carton of another SKU - another return's goods, or goods nobody agreed to take
     * back - or beyond what was approved is the customer's, kept in custody on the return request
     * ({@code RETURN_CARTON_NOT_CLAIMED}). Taken in, it would enter quarantine against a return that does not refund
     * it, and the return it belongs to could never receive it.</p>
     *
     * @throws BusinessException {@code GOODS_RECEIPT_NOT_FOUND}; 403; {@code VALIDATION_FAILED} (no LPN);
     *         {@code INVALID_RECEIPT_TRANSITION} (not a draft); {@code RETURN_CARTON_NOT_OF_SOURCE};
     *         {@code STOCK_PACKAGE_NOT_FOUND}; {@code RETURN_CARTON_IN_WAREHOUSE} (in stock, or back already opened);
     *         {@code RETURN_CARTON_NOT_CLAIMED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{lpn: #lpn}")
    public ReturnReceiptView scan(UUID receiptId, String lpn, String condition, UUID userId) {
        return scan(receiptId, lpn, condition, null, userId);
    }

    /**
     * As {@link #scan(UUID, String, String, UUID)}, with the units found inside the carton (WF-05 TH-4):
     * {@code countedQuantity} null takes it as sealed - its whole label - on the first scan and keeps what was counted
     * on a later one; fewer than its label records it opened. Never above the label ({@code VALIDATION_FAILED}).
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{lpn: #lpn, counted: #countedQuantity}")
    public ReturnReceiptView scan(UUID receiptId, String lpn, String condition, Integer countedQuantity,
                                  UUID userId) {
        ReturnReceipt receipt = lock(receiptId);
        String normal = StockPackageView.normalLpn(lpn);
        if (normal == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Scan a carton's LPN",
                    List.of(FieldError.of("lpn", "must not be blank")));
        }
        receipt.requireScannable();
        Optional<ReturnReceipt.Carton> already = receipt.carton(normal);
        if (already.isEmpty()) {
            if (sourceCartons(receipt).stream().noneMatch(c -> normal.equals(StockPackageView.normalLpn(c.lpn())))) {
                throw new BusinessException(ErrorCode.RETURN_CARTON_NOT_OF_SOURCE, ("Carton %s did not leave on %s; "
                        + "only its own cartons are taken back (03 BR-14)").formatted(normal, sourceName(receipt)),
                        List.of(), Map.of("lpn", normal));
            }
            ReturnedCarton carton = cartonReturns.find(normal).orElseThrow(() -> new BusinessException(
                    ErrorCode.STOCK_PACKAGE_NOT_FOUND, "No stock package " + normal));
            // One rule with the screen's candidates (ReturnCartonEligibility), so what it offers is what is taken.
            ReturnCartonEligibility refused = ReturnCartonEligibility.ofCarton(carton.status(),
                    carton.returnOpenedAt(), carton.customersGoods());
            if (refused != null) {
                String why = switch (refused) {
                    // WF-05 Q-18: it came back opened before and stayed consumed - it is not taken back a second time.
                    case RETURNED_OPENED -> "Carton %s came back opened on an earlier return receipt and was destroyed; "
                            .formatted(normal) + "it is not taken back again";
                    // WF-05 Q-4: its return refunded nothing - held for the customer here, or destroyed on their behalf.
                    case CUSTOMER_GOODS -> "Carton %s is the customer's, held for them after a return that refunded "
                            .formatted(normal) + "nothing; it is not taken back on a receipt";
                    default -> "Carton %s is %s at %s; only a carton that left the warehouse comes back"
                            .formatted(normal, carton.status(), carton.locationCode());
                };
                throw new BusinessException(ErrorCode.RETURN_CARTON_IN_WAREHOUSE, why, List.of(),
                        Map.of("lpn", normal, "reason", refused.name()));
            }
            if (receipt.returnRequestId() != null) {
                requireClaimed(receipt, carton.sku(), normal,
                        countedQuantity == null ? carton.quantity() : countedQuantity, 0);
            }
            receipt.scan(new ReturnReceipt.Carton(Identifiers.newId(), carton.stockPackageId(), carton.lpn(),
                    carton.sku(), carton.lotNumber(), carton.quantity(), condition, userId, clock.instant(),
                    countedQuantity == null ? carton.quantity() : countedQuantity, userId, null,
                    sourceOf(receipt)), countedQuantity != null);
        } else {
            ReturnReceipt.Carton held = already.get();
            if (receipt.returnRequestId() != null && countedQuantity != null
                    && countedQuantity > held.countedQuantity()) {
                // Audit round 2 L6: a recount is held to the approval as the scan was.
                requireClaimed(receipt, held.sku(), normal, countedQuantity, held.countedQuantity());
            }
            receipt.scan(new ReturnReceipt.Carton(held.id(), held.stockPackageId(), held.lpn(), held.sku(),
                    held.lotNumber(), held.quantity(), condition, held.scannedBy(), held.scannedAt(),
                    countedQuantity == null ? held.countedQuantity() : countedQuantity, userId, null,
                    held.source()), countedQuantity != null);
        }
        return view(counted(receipts.save(receipt)));
    }

    /**
     * WF-05 redelivery (team decision 2026-12-03): on a carrier's return for a reason Sales decide, the warehouse sends a
     * carton it finds damaged into the QUARANTINE area {@code quarantineLocationCode} of the receipt's warehouse instead
     * of back to its dispatch area - or, blank, back to the dispatch area again. Only on a draft; an opened carton goes
     * into no stock at all.
     *
     * @throws BusinessException {@code GOODS_RECEIPT_NOT_FOUND}; 403; {@code VALIDATION_FAILED} (no LPN, a carton not
     *         on it, or opened); {@code INVALID_RECEIPT_TRANSITION} (not a draft, or every carton goes into its quarantine
     *         area already); {@code LOCATION_NOT_FOUND}, {@code LOCATION_NOT_USABLE}, {@code LOCATION_AREA_MISMATCH}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{lpn: #lpn, quarantine: #quarantineLocationCode}")
    public ReturnReceiptView quarantineCarton(UUID receiptId, String lpn, String quarantineLocationCode, UUID userId) {
        ReturnReceipt receipt = lock(receiptId);
        String normal = StockPackageView.normalLpn(lpn);
        if (normal == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the carton by its LPN",
                    List.of(FieldError.of("lpn", "must not be blank")));
        }
        ReturnReceipt.Carton carton = receipt.carton(normal).orElseThrow(() -> new BusinessException(
                ErrorCode.VALIDATION_FAILED, "Carton %s is not on return receipt %s; scan it first"
                        .formatted(normal, receipt.number()), List.of(), Map.of("lpn", normal)));
        UUID area = quarantineLocationCode == null || quarantineLocationCode.isBlank() ? null
                : quarantineArea(quarantineLocationCode.strip(), receipt.warehouseId()).id();
        receipt.quarantine(carton.stockPackageId(), area);
        log.info("Return receipt {}: carton {} {}", receipt.number(), normal,
                area == null ? "goes back to its dispatch area" : "goes into quarantine " + quarantineLocationCode);
        return view(receipts.save(receipt));
    }

    /** Loose units with no photo: refused (WF-05 Q-18, {@code RETURN_LOOSE_PHOTO_REQUIRED}). */
    public ReturnReceiptView recordLoose(UUID receiptId, String sku, String lotNumber, int quantity, UUID userId) {
        return recordLoose(receiptId, sku, lotNumber, quantity, null, userId);
    }

    /**
     * Units that came back with no carton label (WF-05 TH-4): their SKU - one of the order's - their lot when it can
     * be read, how many, and a photo of them, one of this receipt's own (taken while it is a draft). Recorded on a
     * return request's receipt only, never put into stock (they are destroyed), and received for the return. The same
     * SKU and lot again replaces the count, the photo and whose count it is.
     *
     * <p>WF-05 Q-18 add-on: one clerk's typed figure was the ground of a refund - with BE-21 the way to refund the same
     * goods twice. So the photo is required, the units of the SKU back for the return (cartons counted and loose, on
     * every receipt of it) never exceed what it approved, and the receipt is then confirmed by a warehouse manager who
     * counted nothing on it ({@link #confirm(UUID, UUID, boolean)}).</p>
     *
     * @throws BusinessException {@code GOODS_RECEIPT_NOT_FOUND}; 403; {@code VALIDATION_FAILED} (no SKU, no unit, a SKU
     *         the order does not have); {@code INVALID_RECEIPT_TRANSITION} (not a draft, or a receipt of a shipment
     *         the carrier brought back); {@code RETURN_LOOSE_PHOTO_REQUIRED} (no photo, or not one of this receipt's);
     *         {@code RETURN_LOOSE_EXCEEDS_APPROVED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{loose: #sku, quantity: #quantity, photo: #photoId}")
    public ReturnReceiptView recordLoose(UUID receiptId, String sku, String lotNumber, int quantity, UUID photoId,
                                         UUID userId) {
        ReturnReceipt receipt = lock(receiptId);
        String code = sku == null ? null : sku.strip();
        if (code == null || code.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the SKU of the loose units",
                    List.of(FieldError.of("sku", "must not be blank")));
        }
        boolean ofOrder = order(receipt.orderId()).lines().stream().anyMatch(line -> code.equals(line.sku()));
        if (!ofOrder) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("%s is not a SKU of the order: only its own "
                    + "goods are taken back (03 BR-14)").formatted(code), List.of(FieldError.of("sku",
                    "not a SKU of the order")));
        }
        // A draft of a return request's receipt first: a refusal for what the receipt is comes before photo and cap.
        receipt.requireLooseRecordable();
        if (photoId == null || photos.findByIdAndReceiptId(photoId, receipt.id()).isEmpty()) {
            throw new BusinessException(ErrorCode.RETURN_LOOSE_PHOTO_REQUIRED, ("Loose units of %s on return receipt %s "
                    + "come with a photo of them, taken on this receipt").formatted(code, receipt.number()),
                    List.of(FieldError.of("photoId", "a photo of this receipt is required")));
        }
        ReturnReceipt.LooseLine replaced = receipt.looseLines().stream()
                .filter(l -> l.sku().equals(code) && java.util.Objects.equals(l.lotNumber(), lotOf(lotNumber)))
                .findFirst().orElse(null);
        long approved = approvedOf(receipt, code);
        long back = receipts.unitsReceivedForReturn(receipt.returnRequestId(), code,
                replaced == null ? null : replaced.id());
        if (back + quantity > approved) {
            throw new BusinessException(ErrorCode.RETURN_LOOSE_EXCEEDS_APPROVED, ("%d loose unit(s) of %s would bring "
                    + "back %d of the %d the return approved; anything beyond is kept in custody on the return request")
                    .formatted(quantity, code, back + quantity, approved), List.of(),
                    Map.of("sku", code, "approved", approved, "alreadyBack", back));
        }
        receipt.recordLoose(new ReturnReceipt.LooseLine(Identifiers.newId(), code, lotNumber, quantity, userId,
                photoId));
        return view(counted(receipts.save(receipt)));
    }

    /** A lot as the loose line keeps it: blank is none. */
    private static String lotOf(String lotNumber) {
        return lotNumber == null || lotNumber.isBlank() ? null : lotNumber.strip();
    }

    /** What the receipt's return approved of {@code sku}: 0 for one it does not claim. */
    private long approvedOf(ReturnReceipt receipt, String sku) {
        return returnRequests.find(receipt.returnRequestId()).map(r -> r.approvedOf(sku)).orElse(0);
    }

    /**
     * WF-05 Q-11 (BE-22; audit round 2 M3, L6): a return's receipt takes a carton of a SKU the return approved, and only
     * while its {@code units} - the label of a sealed carton, the count of an opened one - fit in what is still to come
     * back on the return's receipts. A sealed 1,000 on a 500 approval went into stock whole before, the 500 over it
     * company stock; a carton is never split, so one that does not fit is the customer's, kept in custody on the return
     * request (Q-11 add-on: "Hàng vượt số duyệt ... giữ hộ, không nhập tồn"). {@code already}: what this carton counts on
     * the receipt now (a recount), 0 for a new one. The database checks the same ({@code check_return_receipt_carton}).
     */
    private void requireClaimed(ReturnReceipt receipt, String sku, String lpn, int units, int already) {
        long approved = approvedOf(receipt, sku);
        long back = approved == 0 ? 0
                : receipts.unitsReceivedForReturn(receipt.returnRequestId(), sku, null) - already;
        if (approved == 0 || back + units > approved) {
            throw new BusinessException(ErrorCode.RETURN_CARTON_NOT_CLAIMED, approved == 0
                    ? "Carton %s holds %s, which the return did not approve: keep it in custody on the return request"
                            .formatted(lpn, sku)
                    : ("Carton %s brings %d unit(s) of %s; %d of the %d the return approved are back already, so it "
                            + "does not fit: keep it in custody on the return request").formatted(lpn, units, sku,
                            back, approved), List.of(),
                    Map.of("lpn", lpn, "sku", sku, "approved", approved, "alreadyBack", back, "units", units));
        }
    }

    /**
     * The return a draft counts goods for is brought to the top of the list of returns (WF-05, owner decision
     * SORT-COL-0303): nothing in its own row moves until the draft is confirmed, and the list is the return changed last
     * first. A receipt of a carrier's return names no return request and tells nobody.
     */
    private ReturnReceipt counted(ReturnReceipt saved) {
        if (saved.returnRequestId() != null) {
            tracking.countChanged(saved.returnRequestId());
        }
        return saved;
    }

    /** Loose units recorded by mistake come off the draft. */
    @Auditable(action = AuditAction.UPDATE, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{removedLoose: #lineId}")
    public ReturnReceiptView removeLoose(UUID receiptId, UUID lineId) {
        ReturnReceipt receipt = lock(receiptId);
        receipt.removeLoose(lineId);
        return view(counted(receipts.save(receipt)));
    }

    /** A carton scanned by mistake comes off the draft. */
    @Auditable(action = AuditAction.UPDATE, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{removed: #lpn}")
    public ReturnReceiptView removeCarton(UUID receiptId, String lpn) {
        ReturnReceipt receipt = lock(receiptId);
        String normal = StockPackageView.normalLpn(lpn);
        if (normal == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the carton's LPN",
                    List.of(FieldError.of("lpn", "must not be blank")));
        }
        receipt.remove(normal);
        return view(counted(receipts.save(receipt)));
    }

    // ------------------------------------------------------------------ deciding

    /**
     * Confirms the receipt (03 §4.2 step 12): every sealed carton on it comes back into stock in its QUARANTINE area,
     * every opened or empty one stays consumed - marked so, its count on the receipt only (WF-05 Q-18) - the receipt is
     * CLOSED, and {@link ReturnedGoodsReceived} is published after commit: each carton says whether it entered stock
     * ({@code stockEntered}), and a carrier's return names the cartons of its shipment still not back
     * ({@code missingCartons}). Confirmed again, it answers as it is.
     *
     * <p>Here with no approval: a receipt holding an opened carton or loose units is refused
     * ({@code RETURN_RECEIPT_MANAGER_CONFIRMATION_REQUIRED}); {@link #confirm(UUID, UUID, boolean)} is the HTTP path.</p>
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{to: 'CLOSED'}")
    public ReturnReceiptView confirm(UUID receiptId, UUID userId) {
        return confirmAs(receiptId, userId, false);
    }

    /**
     * As {@link #confirm(UUID, UUID)} by {@code userId}, who holds the warehouse manager's approval of return receipts
     * ({@code procurement-return-receipt-approvals:APPROVE}) or not ({@code managerApproval}, read by the controller
     * from the caller's grants): a receipt holding an opened carton or loose units needs it, and a confirmer who counted
     * nothing on it (WF-05 Q-18 add-on).
     *
     * @throws BusinessException {@code INVALID_RECEIPT_TRANSITION} (cancelled, or nothing received);
     *         {@code RETURN_RECEIPT_MANAGER_CONFIRMATION_REQUIRED} (403); {@code RETURN_RECEIPT_SELF_CONFIRMATION};
     *         as {@link CartonReturns#receive} - {@code INVALID_STOCK_PACKAGE_TRANSITION} when a carton came back on
     *         another receipt meanwhile
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{to: 'CLOSED'}")
    public ReturnReceiptView confirm(UUID receiptId, UUID userId, boolean managerApproval) {
        return confirmAs(receiptId, userId, managerApproval);
    }

    private ReturnReceiptView confirmAs(UUID receiptId, UUID userId, boolean managerApproval) {
        backAtTheWarehouse(receiptId, userId);
        ReturnReceipt receipt = lock(receiptId);
        if (receipt.status() == GoodsReceiptStatus.CLOSED) {
            return view(receipt);
        }
        Instant now = clock.instant();
        receipt.confirm(userId, now, managerApproval);
        // WF-05 redelivery (2026-12-02): no quarantine area - each carton back to the dispatch area it left from, or
        // (2026-12-03) into the quarantine area the warehouse chose for it when it found it damaged.
        Map<String, String> origins = receipt.quarantineLocationId() == null ? dispatchOrigins(receipt) : Map.of();
        Map<String, String> quarantined = new java.util.HashMap<>();
        if (receipt.quarantineLocationId() == null) {
            receipt.cartons().stream().filter(on -> !on.opened() && on.quarantined()).forEach(on ->
                    quarantined.put(on.lpn(), location(on.quarantineLocationId()).locationCode()));
        }
        String area = receipt.quarantineLocationId() == null
                ? java.util.stream.Stream.concat(origins.values().stream(), quarantined.values().stream()).distinct()
                        .sorted().collect(Collectors.joining(", "))
                : location(receipt.quarantineLocationId()).locationCode();
        OrderSummary order = order(receipt.orderId());
        // CLOSED first: the return names only a confirmed receipt (check_return_request_goods_receipt). What it closes
        // with - every carton in stock or kept out as opened, the return having taken the goods - is checked at commit.
        ReturnReceipt saved = receipts.save(receipt);
        if (saved.returnRequestId() != null) {
            // Audit round 2 M1 (WF-05 BE-23): the return takes the goods and lets go of its draft together, here - the
            // order and return locks before the SKU locks inventory takes, as the order's own paths take them.
            tracking.goodsReceived(goodsOf(saved, order, area, userId, now, List.of()));
        }
        // A sealed carton goes into quarantine whole; an opened or empty one stays out of stock (WF-05 Q-18). One of a
        // return request waits there for its refund decision before it is the company's (Q-4).
        List<String> lpns = saved.cartons().stream().map(ReturnReceipt.Carton::lpn).toList();
        Set<String> opened = saved.cartons().stream().filter(ReturnReceipt.Carton::opened)
                .map(ReturnReceipt.Carton::lpn).collect(Collectors.toSet());
        List<ReturnedCarton> received = saved.cartons().isEmpty() ? List.of()
                : cartonReturns.receive(saved.quarantineLocationId() == null
                        ? ReceiveReturnedCartonsCommand.toDispatchOrigins(saved.id(), saved.orderId(), lpns, userId,
                                now, opened, origins, quarantined)
                        : new ReceiveReturnedCartonsCommand(saved.id(), saved.orderId(), area, lpns, userId, now,
                                opened, saved.returnRequestId()));
        // A carrier's return names the cartons of its shipment on no confirmed receipt yet, this one now included.
        events.publishEvent(goodsOf(saved, order, area, userId, now,
                saved.shipmentId() == null ? List.of() : missingCartons(saved.shipmentId())));
        log.info("Return receipt {} confirmed and closed: {} carton(s) ({} opened) and {} loose line(s) of order {} "
                        + "into {}", saved.number(), received.size(),
                saved.cartons().stream().filter(ReturnReceipt.Carton::opened).count(), saved.looseLines().size(),
                order.orderNumber(), area);
        return view(saved);
    }

    /**
     * P7a (03 §4.2 step 12, 09 §5): confirming a receipt of a failed shipment is what makes the shipment RETURNED -
     * nobody records "RETURNED" by hand any more - and the order follows, in this transaction ({@link ShipmentReturns}).
     * Read before the receipt's lock, so the shipment's and the order's rows are taken first, as every path of the order
     * takes them before a receipt; a receipt of refused cartons leaves its delivered shipment as it is. Any refusal of
     * the confirmation afterwards rolls this back with it.
     */
    private void backAtTheWarehouse(UUID receiptId, UUID userId) {
        ReturnReceipt unlocked = receipts.findById(receiptId).orElseThrow(() -> notFound(receiptId));
        WarehouseScope.requireWarehouse(unlocked.warehouseId());
        if (unlocked.status() != GoodsReceiptStatus.DRAFT || unlocked.shipmentId() == null) {
            return;
        }
        boolean failed = shipments.ofShipment(unlocked.shipmentId()).map(ShippedCartons::failed).orElse(false);
        if (failed) {
            shipmentReturns.returnedToWarehouse(unlocked.shipmentId(), userId, clock.instant());
        }
    }

    /**
     * Why a carton scanned on {@code receipt} comes back (P7a, D5): a return request's carton has no source; a
     * shipment's is a failed shipment's, or a refused one of a delivery with exceptions - as the shipment stands now.
     */
    private String sourceOf(ReturnReceipt receipt) {
        if (receipt.shipmentId() == null) {
            return null;
        }
        return shipments.ofShipment(receipt.shipmentId()).map(ShippedCartons::cartonSource)
                .orElse(ShippedCartons.SOURCE_FAILED_SHIPMENT);
    }

    /**
     * What came back on the receipt, as it counted it: the cartons as scanned - LPN, SKU, label and lot, checked against
     * the carton by {@code check_return_receipt_carton} - with the units found in an opened one, and the loose units.
     */
    private static ReturnedGoodsReceived goodsOf(ReturnReceipt receipt, OrderSummary order, String area, UUID userId,
                                                 Instant now, List<String> missing) {
        return new ReturnedGoodsReceived(receipt.id(), receipt.number(), receipt.warehouseId(), receipt.orderId(),
                order.orderNumber(), order.customerId(), receipt.shipmentId(), receipt.returnRequestId(), area,
                receipt.cartons().stream().map(on -> new ReturnedGoodsReceived.Carton(on.lpn(), on.sku(),
                        on.lotNumber(), on.quantity(), on.condition(), on.opened() ? on.countedQuantity() : null,
                        on.stockEntered(), on.quarantined())).toList(), userId, now,
                receipt.looseLines().stream().map(l -> new ReturnedGoodsReceived.LooseLine(l.sku(), l.lotNumber(),
                        l.quantity())).toList(), missing);
    }

    /**
     * Cancels a draft (03 BR-05): nothing was received; its return no longer waits for it (WF-05 BE-23). Cancelled
     * again, it answers as it is.
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "return-receipt", resourceId = "#receiptId",
            details = "{to: 'CANCELLED'}")
    public ReturnReceiptView cancel(UUID receiptId) {
        ReturnReceipt receipt = lock(receiptId);
        if (receipt.status() != GoodsReceiptStatus.CANCELLED) {
            receipt.cancel();
            if (receipt.returnRequestId() != null) {
                tracking.draftClosed(receipt.returnRequestId(), receipt.id());
            }
            receipt = receipts.save(receipt);
        }
        return view(receipt);
    }

    /**
     * The cartons of a shipment the carrier brought back that are on none of its confirmed receipts yet, this one
     * included (WF-05 BE-24): what Sales ask the carrier for. Counted over every receipt of the shipment - it may come
     * back in several trips (Q-11) - so a second trip's receipt does not report the first trip's cartons missing.
     */
    private List<String> missingCartons(UUID shipmentId) {
        java.util.Set<String> back = receipts.lpnsReceivedForShipment(shipmentId).stream()
                .map(StockPackageView::normalLpn).collect(Collectors.toSet());
        return shipments.ofShipment(shipmentId).map(ShippedCartons::comingBack).orElse(List.of()).stream()
                .map(c -> StockPackageView.normalLpn(c.lpn())).filter(lpn -> lpn != null && !back.contains(lpn))
                .distinct().sorted().toList();
    }

    // ------------------------------------------------------------------ reading

    @Transactional(readOnly = true)
    public ReturnReceiptView get(UUID receiptId) {
        ReturnReceipt receipt = receipts.findById(receiptId).orElseThrow(() -> notFound(receiptId));
        WarehouseScope.requireWarehouse(receipt.warehouseId());
        return view(receipt);
    }

    @Transactional(readOnly = true)
    public PageResponse<ReturnReceiptRow> list(List<GoodsReceiptStatus> statuses, UUID warehouseId,
                                                      UUID orderId, UUID shipmentId, UUID returnRequestId,
                                                      String number, int page, int size, String sort) {
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
        }
        var found = search.search(new ReturnReceiptSearch.Criteria(statuses, warehouseId, orderId,
                shipmentId, returnRequestId, number == null || number.isBlank() ? null : number.strip()),
                Pages.of(page, size, SORT.parse(sort)));
        // The page's shipments, warehouses and people, each in one call.
        Map<UUID, String> shipmentCodes = shipments.codesOf(found.getContent().stream()
                .map(ReturnReceiptSearch.Row::shipmentId).filter(java.util.Objects::nonNull).collect(Collectors.toSet()));
        Map<UUID, WarehouseView> warehouseById = warehouses.findWarehouses(found.getContent().stream()
                .map(ReturnReceiptSearch.Row::warehouseId).collect(Collectors.toSet()));
        Map<UUID, String> names = identities.displayNames(found.getContent().stream()
                .map(ReturnReceiptSearch.Row::receivedBy).filter(java.util.Objects::nonNull).distinct().toList());
        return Pages.toResponse(found.map(r -> {
            WarehouseView warehouse = warehouseById.get(r.warehouseId());
            return new ReturnReceiptRow(r.id(), r.number(), "RETURN", r.status(), r.warehouseId(), r.orderId(),
                    r.shipmentId(), r.returnRequestId(), r.receivedAt(), r.receivedBy(), r.closedAt(), r.cartonCount(),
                    r.shipmentId() == null ? null : shipmentCodes.get(r.shipmentId()),
                    warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                    r.receivedBy() == null ? null : names.get(r.receivedBy()));
        }));
    }

    // ------------------------------------------------------------------ helpers

    private ReturnReceipt lock(UUID receiptId) {
        ReturnReceipt receipt = receipts.findByIdForUpdate(receiptId).orElseThrow(() -> notFound(receiptId));
        WarehouseScope.requireWarehouse(receipt.warehouseId());
        return receipt;
    }

    private static BusinessException notFound(UUID receiptId) {
        return new BusinessException(ErrorCode.GOODS_RECEIPT_NOT_FOUND, "No return receipt " + receiptId);
    }

    private static void alreadyOpen(ReturnReceipt open) {
        throw new BusinessException(ErrorCode.RETURN_RECEIPT_ALREADY_OPEN, ("Return receipt %s (%s) is already open "
                + "for these goods; confirm or cancel it first").formatted(open.number(), open.status()), List.of(),
                Map.of("receiptId", open.id(), "receiptNumber", open.number()));
    }

    private String nextNumber(Instant now) {
        return numbering.nextNumber(LocalDate.ofInstant(now, BUSINESS_ZONE));
    }

    /**
     * WF-05 redelivery (team decision 2026-12-02): the DISPATCH area each carton of the receipt's shipment left from, by
     * LPN - what fulfillment recorded on the pick that took it ({@code ShippedCarton.dispatchLocationCode}). The cartons
     * that came back sealed must each have one; an opened carton enters no stock and needs none.
     *
     * @throws BusinessException {@code RETURN_DISPATCH_ORIGIN_UNKNOWN} naming the cartons whose area is unknown
     */
    private Map<String, String> dispatchOrigins(ReturnReceipt receipt) {
        ShippedCartons shipment = shipments.ofShipment(receipt.shipmentId()).orElseThrow(() ->
                new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND, "No shipment " + receipt.shipmentId()));
        Map<String, String> origins = new java.util.HashMap<>();
        shipment.cartons().forEach(c -> {
            if (c.dispatchLocationCode() != null) {
                origins.put(StockPackageView.normalLpn(c.lpn()), c.dispatchLocationCode());
            }
        });
        requireDispatchOrigins(shipment, shipment.cartons().stream()
                .filter(c -> receipt.cartons().stream().anyMatch(on -> !on.opened() && !on.quarantined()
                        && on.lpn().equals(StockPackageView.normalLpn(c.lpn())))).toList());
        Map<String, String> wanted = new java.util.HashMap<>();
        receipt.cartons().stream().filter(on -> !on.opened() && !on.quarantined() && origins.containsKey(on.lpn()))
                .forEach(on -> wanted.put(on.lpn(), origins.get(on.lpn())));
        return wanted;
    }

    /**
     * Every one of {@code cartons} has a usable DISPATCH area of the shipment's warehouse recorded as where it left
     * from; else the goods are not received anywhere instead - neither quarantine nor a guessed area (WF-05 redelivery).
     */
    private void requireDispatchOrigins(ShippedCartons shipment, List<ShippedCarton> cartons) {
        List<String> unknown = new java.util.ArrayList<>();
        Map<String, Boolean> usable = new java.util.HashMap<>();
        for (ShippedCarton carton : cartons) {
            String code = carton.dispatchLocationCode();
            boolean ok = code != null && usable.computeIfAbsent(code, c -> warehouses.findLocation(c)
                    .filter(view -> view.warehouseId().equals(shipment.warehouseId())
                            && view.areaType() == StorageLocationView.AreaType.DISPATCH && view.usable())
                    .isPresent());
            if (!ok) {
                unknown.add(carton.lpn());
            }
        }
        if (!unknown.isEmpty()) {
            throw new BusinessException(ErrorCode.RETURN_DISPATCH_ORIGIN_UNKNOWN, ("Shipment %s: the dispatch area "
                    + "carton(s) %s left from is not recorded, or no longer takes stock; a carrier's return for a reason "
                    + "Sales decide goes back there, never into quarantine instead").formatted(shipment.code(),
                    String.join(", ", unknown)), List.of(), Map.of("lpns", unknown));
        }
    }

    /** A usable QUARANTINE area of the warehouse (03 BR-14). */
    private StorageLocationView quarantineArea(String code, UUID warehouseId) {
        if (code == null || code.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Choose the quarantine area the goods go into",
                    List.of(FieldError.of("quarantineLocationCode", "must not be blank")));
        }
        StorageLocationView area = warehouses.findLocation(code.strip()).orElseThrow(() ->
                new BusinessException(ErrorCode.LOCATION_NOT_FOUND, "No location " + code));
        if (!warehouseId.equals(area.warehouseId()) || area.areaType() != StorageLocationView.AreaType.QUARANTINE) {
            throw new BusinessException(ErrorCode.LOCATION_AREA_MISMATCH, ("%s is not a QUARANTINE area of the "
                    + "warehouse the goods left from; returned goods go into one (03 BR-14)").formatted(code));
        }
        if (!area.usable()) {
            throw new BusinessException(ErrorCode.LOCATION_NOT_USABLE,
                    "%s cannot take stock now: it or its warehouse is not active".formatted(code));
        }
        return area;
    }

    private StorageLocationView location(UUID locationId) {
        return warehouses.findLocation(locationId).orElseThrow(() ->
                new IllegalStateException("No location " + locationId));
    }

    private OrderSummary order(UUID orderId) {
        return orders.findById(orderId).orElseThrow(() ->
                new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
    }

    /**
     * The cartons the receipt's source carried: the shipment's; for a return request, those of the delivered shipment
     * it is against (WF-05 TH-1) - or, for an order delivered without shipments, those delivered on the order.
     */
    private List<ShippedCarton> sourceCartons(ReturnReceipt receipt) {
        if (receipt.shipmentId() != null) {
            // P7a (D5): only the refused cartons of a delivery with exceptions; every carton of a failed shipment.
            return shipments.ofShipment(receipt.shipmentId()).map(ShippedCartons::comingBack).orElse(List.of());
        }
        return requestCartons(returnRequests.find(receipt.returnRequestId()), receipt.orderId());
    }

    /** What a return request takes back: its shipment's cartons, else every carton delivered on its order. */
    private List<ShippedCarton> requestCartons(Optional<ReturnRequestReference> request, UUID orderId) {
        UUID against = request.map(ReturnRequestReference::shipmentId).orElse(null);
        if (against != null) {
            return shipments.ofShipment(against).map(ShippedCartons::cartons).orElse(List.of());
        }
        return shipments.deliveredToOrder(orderId);
    }

    private String sourceName(ReturnReceipt receipt) {
        if (receipt.shipmentId() != null) {
            return shipments.ofShipment(receipt.shipmentId()).map(s -> "shipment " + s.code())
                    .orElse("its shipment");
        }
        Optional<ReturnRequestReference> request = returnRequests.find(receipt.returnRequestId());
        UUID against = request.map(ReturnRequestReference::shipmentId).orElse(null);
        if (against != null) {
            return shipments.ofShipment(against).map(s -> "shipment " + s.code() + " the return is against")
                    .orElse("the shipment the return is against");
        }
        return request.map(r -> "order " + r.orderNumber()).orElse("its order");
    }

    private ReturnReceiptView view(ReturnReceipt receipt) {
        // WF-05 2026-12-03: the quarantine area the warehouse chose per carton, by LPN.
        Map<String, String> quarantineCodes = new java.util.HashMap<>();
        receipt.cartons().stream().filter(ReturnReceipt.Carton::quarantined).forEach(c ->
                quarantineCodes.put(c.lpn(), location(c.quarantineLocationId()).locationCode()));
        String shipmentCode = null;
        List<ShippedCarton> expected;
        String rmaNumber = null;
        Set<String> backEarlier;
        List<ReturnProgress> progress = List.of();
        List<CandidateCarton> candidates = List.of();
        Set<String> scanned = receipt.cartons().stream().map(ReturnReceipt.Carton::lpn).collect(Collectors.toSet());
        // "Earlier" is earlier than this receipt: once it is confirmed, a carton back on a later trip is not earlier, and
        // the confirmed receipt reads the same however many trips follow it.
        Instant closedBefore = receipt.status() == GoodsReceiptStatus.CLOSED ? receipt.closedAt() : null;
        if (receipt.shipmentId() != null) {
            Optional<ShippedCartons> shipment = shipments.ofShipment(receipt.shipmentId());
            shipmentCode = shipment.map(ShippedCartons::code).orElse(null);
            expected = shipment.map(ShippedCartons::comingBack).orElse(List.of());
            // WF-05 Q-11: a carrier's return may come back in several trips; a carton of an earlier trip is not missing.
            backEarlier = receipts.lpnsReceivedForShipment(receipt.shipmentId(), closedBefore);
        } else {
            Optional<ReturnRequestReference> request = returnRequests.find(receipt.returnRequestId());
            rmaNumber = request.map(ReturnRequestReference::rmaNumber).orElse(null);
            List<ShippedCarton> source = requestCartons(request, receipt.orderId());
            // WF-05 BE-22: what to expect is the goods the return approved, not every carton of its shipment - the
            // screen listing them all invited taking another return's cartons.
            expected = source.stream()
                    .filter(c -> request.map(r -> r.approvedOf(c.sku()) > 0).orElse(false)).toList();
            backEarlier = receipts.lpnsReceivedForReturn(receipt.returnRequestId(), closedBefore);
            if (request.isPresent()) {
                Map<String, long[]> units = unitsBySku(receipt);
                progress = progressOf(request.get(), units);
                if (receipt.status() == GoodsReceiptStatus.DRAFT) {
                    candidates = candidatesOf(source, request.get(), units, receipt);
                }
            }
        }
        // A carton on this receipt is "scanned", not "received earlier", even once this receipt is CLOSED.
        Set<String> earlier = backEarlier.stream().map(StockPackageView::normalLpn)
                .filter(lpn -> lpn != null && !scanned.contains(lpn)).collect(Collectors.toSet());
        // One read for every carton of the receipt (WF-05 Q-4): those whose stock-in this receipt's return reversed -
        // from the ledger, never from the carton's ownership now, which a later return of the same carton overwrites
        // (audit r3 RAD-5: the 01-VT of the first receipt would turn to "giữ hộ" when the carton was refused later).
        Set<String> customers = receipt.status() == GoodsReceiptStatus.CLOSED && receipt.returnRequestId() != null
                && !scanned.isEmpty() ? cartonReturns.reversedBy(receipt.returnRequestId(), scanned) : Set.of();
        String orderNumber = orders.findById(receipt.orderId()).map(OrderSummary::orderNumber).orElse(null);
        String areaCode = receipt.quarantineLocationId() == null ? null
                : warehouses.findLocation(receipt.quarantineLocationId()).map(StorageLocationView::locationCode)
                        .orElse(null);
        boolean toDispatch = receipt.shipmentId() != null && receipt.quarantineLocationId() == null;
        WarehouseView warehouse = warehouses.findWarehouses(List.of(receipt.warehouseId())).get(receipt.warehouseId());
        // Every person the receipt names, in one call.
        Set<UUID> people = new java.util.HashSet<>();
        java.util.stream.Stream.of(receipt.receivedBy(), receipt.confirmedBy()).forEach(people::add);
        receipt.cartons().forEach(c -> {
            people.add(c.scannedBy());
            people.add(c.countedBy());
        });
        receipt.looseLines().forEach(l -> people.add(l.recordedBy()));
        people.remove(null);
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        return new ReturnReceiptView(receipt.id(), receipt.number(), "RETURN", receipt.status(), receipt.warehouseId(),
                receipt.orderId(), orderNumber, receipt.shipmentId(), shipmentCode, receipt.returnRequestId(),
                rmaNumber, receipt.quarantineLocationId(), areaCode, receipt.note(), receipt.receivedAt(),
                receipt.receivedBy(), receipt.confirmedAt(), receipt.confirmedBy(), receipt.closedAt(),
                receipt.cartons().stream().map(c -> new CartonView(c.lpn(), c.sku(), c.lotNumber(), c.quantity(),
                        c.condition(), c.scannedBy(), c.scannedAt(), c.countedQuantity(), c.opened(),
                        receipt.stockEntered(c),
                        c.countedBy(), customers.contains(c.lpn()), nameIn(names, c.scannedBy()),
                        nameIn(names, c.countedBy()), quarantineCodes.get(c.lpn()), c.source())).toList(),
                expected.stream().map(c -> new ExpectedCarton(c.lpn(), c.sku(), c.lotNumber(), c.quantity(),
                        scanned.contains(StockPackageView.normalLpn(c.lpn())),
                        earlier.contains(StockPackageView.normalLpn(c.lpn())),
                        quarantineCodes.getOrDefault(StockPackageView.normalLpn(c.lpn()),
                                toDispatch ? c.dispatchLocationCode() : areaCode))).toList(),
                receipt.version(),
                receipt.looseLines().stream().map(l -> new LooseLineView(l.id(), l.sku(), l.lotNumber(), l.quantity(),
                        l.recordedBy(), l.photoId(), nameIn(names, l.recordedBy()))).toList(),
                receipt.status() == GoodsReceiptStatus.DRAFT && receipt.needsManagerConfirmation(),
                nameIn(names, receipt.receivedBy()), nameIn(names, receipt.confirmedBy()),
                warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                progress, candidates, toDispatch);
    }

    /**
     * Per SKU of the return: {@code [0]} units on its other CLOSED receipts, {@code [1]} on its other drafts (none while
     * this one is the draft: one at a time), {@code [2]} on this receipt - read from the aggregate, so a scan's view
     * counts what it just wrote whatever was flushed. A CANCELLED receipt holds none: its units are given back.
     */
    private Map<String, long[]> unitsBySku(ReturnReceipt receipt) {
        Map<String, long[]> units = new java.util.HashMap<>();
        for (ReturnReceiptRepository.ReceiptUnits row : receipts.unitsOnOtherReceipts(receipt.returnRequestId(),
                receipt.id())) {
            units.computeIfAbsent(row.sku(), k -> new long[3])[row.status() == GoodsReceiptStatus.CLOSED ? 0 : 1]
                    += row.units();
        }
        if (receipt.status() != GoodsReceiptStatus.CANCELLED) {
            receipt.cartons().forEach(c -> units.computeIfAbsent(c.sku(), k -> new long[3])[2] += c.countedQuantity());
            receipt.looseLines().forEach(l -> units.computeIfAbsent(l.sku(), k -> new long[3])[2] += l.quantity());
        }
        return units;
    }

    /** What the return approved, per SKU, and what of it is back, on this receipt and still to come. */
    private static List<ReturnProgress> progressOf(ReturnRequestReference request, Map<String, long[]> units) {
        return request.claimedLines().stream().filter(line -> line.approvedQuantity() > 0).map(line -> {
            long[] of = units.getOrDefault(line.sku(), new long[3]);
            return new ReturnProgress(line.sku(), line.approvedQuantity(), of[0], of[2],
                    Math.max(0, line.approvedQuantity() - of[0] - of[1] - of[2]));
        }).toList();
    }

    /**
     * Every carton of the return's source, each classified as the scan would decide it now (WF-05 BE-22): the carton's
     * state from inventory - every one in one read, not one per carton - and its SKU against the approval and what is
     * back. One that does not fit sealed is offered as needing a count, never dropped for its label alone (Q-11:
     * opened, it may hold what still fits).
     */
    private List<CandidateCarton> candidatesOf(List<ShippedCarton> source, ReturnRequestReference request,
                                               Map<String, long[]> units, ReturnReceipt receipt) {
        Map<String, ReturnedCarton> books = cartonReturns.findAll(source.stream().map(ShippedCarton::lpn).toList())
                .stream().collect(Collectors.toMap(c -> StockPackageView.normalLpn(c.lpn()), c -> c, (a, b) -> a));
        Map<String, CandidateCarton> byLpn = new java.util.LinkedHashMap<>();
        for (ShippedCarton shipped : source) {
            String lpn = StockPackageView.normalLpn(shipped.lpn());
            if (lpn == null || byLpn.containsKey(lpn)) {
                continue;
            }
            int approved = request.approvedOf(shipped.sku());
            long[] of = units.getOrDefault(shipped.sku(), new long[3]);
            long remaining = approved - of[0] - of[1] - of[2];
            ReturnedCarton carton = books.get(lpn);
            ReturnCartonEligibility eligibility;
            Optional<ReturnReceipt.Carton> onReceipt = receipt.carton(lpn);
            if (onReceipt.isPresent()) {
                eligibility = ReturnCartonEligibility.ON_THIS_RECEIPT;
            } else if (carton == null) {
                eligibility = ReturnCartonEligibility.NOT_FOUND;
            } else {
                ReturnCartonEligibility state = ReturnCartonEligibility.ofCarton(carton.status(),
                        carton.returnOpenedAt(), carton.customersGoods());
                eligibility = state != null ? state
                        : ReturnCartonEligibility.ofUnits(approved, remaining, carton.quantity());
            }
            int label = onReceipt.map(ReturnReceipt.Carton::quantity)
                    .orElse(carton == null ? shipped.quantity() : carton.quantity());
            // On the receipt already: a recount may raise its count by what is still to come, up to its label (L6).
            int max = onReceipt.map(c -> (int) Math.min(label, c.countedQuantity() + Math.max(0, remaining)))
                    .orElseGet(() -> ReturnCartonEligibility.maxReceivable(eligibility, remaining, label));
            byLpn.put(lpn, new CandidateCarton(lpn, shipped.sku(), shipped.lotNumber(), label, max, eligibility));
        }
        return List.copyOf(byLpn.values());
    }

    private static String nameIn(Map<UUID, String> names, UUID userId) {
        return userId == null ? null : names.get(userId);
    }

}
