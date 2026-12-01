package com.stockflow.inventory.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.ReturnRequestNumbers;
import com.stockflow.inventory.api.ReturnedShipmentCases;
import com.stockflow.inventory.internal.domain.WarehouseDirectory;
import com.stockflow.inventory.internal.repository.ReturnOriginSearch;
import com.stockflow.inventory.internal.repository.ReturnOriginSearch.QuarantinedReturn;
import com.stockflow.inventory.internal.repository.ReturnOriginSearch.ReturnEntry;
import com.stockflow.inventory.spi.ReturnReceiptReferences;
import com.stockflow.warehouse.api.PutawaySource;
import com.stockflow.warehouse.api.PutawayTaskView;
import com.stockflow.warehouse.api.PutawayTasks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Where a returned carton came from (WF-05; kltn-docs 17 §4.15, 20 §4.4, 05 §4.4): the return receipt it came back
 * into quarantine on, that receipt's order, shipment or return request, and the shipment's delivery failure case.
 * The receipt is read from the carton's own ledger ({@link ReturnOriginSearch}); everything else from the module that
 * owns it, one question per kind of fact for the whole list. Without a module (a module test) its facts are left out.
 *
 * <p>Two screens ask: the quarantine, which works the cartons of one return at a time ({@link #quarantinedReturns}),
 * and putaway, which shows the order a released carton goes back to stock for ({@link #ofTasks}).</p>
 */
@Service
@Transactional(readOnly = true)
public class ReturnedCartonOrigins {

    /**
     * Where a returned carton came from. Every field but {@code returnReceiptId} may be null when its module does not
     * answer; {@code shipmentId} is null for a return request's receipt, {@code returnRequestId} for a carrier's.
     */
    public record Origin(UUID returnReceiptId, String returnReceiptNumber, UUID orderId, String orderNumber,
                         UUID shipmentId, String shipmentCode, UUID returnRequestId, String rmaNumber,
                         UUID deliveryFailureCaseId, String deliveryFailureCaseStatus, Instant receivedAt) {
    }

    /**
     * What may be done with a carton of a return in quarantine now (20 §4.8 step 3), in the order the checks of
     * {@code CartonQuarantineService.release} refuse it.
     */
    public enum CartonState {
        /** Neither released nor written off: the warehouse manager decides. */
        AWAITING_DECISION,
        /** Released: its putaway task is open, it becomes AVAILABLE once put away (05 §4.4). */
        PUTAWAY_PENDING,
        /** A write-off of it awaits approval (20 §4.3). */
        WRITE_OFF_PENDING,
        /** Its return request's refund is not decided (WF-05 Q-4): neither released nor written off yet. */
        REFUND_DECISION_PENDING
    }

    /** One carton of a return in quarantine. {@code putawayTaskId} names its open release task, if any. */
    public record Carton(UUID stockPackageId, String lpn, String sku, String lotNumber, int quantity,
                         String locationCode, CartonState state, UUID putawayTaskId) {
    }

    /** A return receipt with cartons still in quarantine, and those cartons. */
    public record QuarantinedReturnGroup(Origin origin, UUID warehouseId, List<Carton> cartons) {
    }

    private final ReturnOriginSearch search;
    private final WarehouseDirectory warehouses;
    private final PutawayTasks tasks;
    private final ObjectProvider<ReturnReceiptReferences> receipts;
    private final ObjectProvider<ReturnedShipmentCases> cases;
    private final ObjectProvider<ReturnRequestNumbers> returnNumbers;

    public ReturnedCartonOrigins(ReturnOriginSearch search, WarehouseDirectory warehouses, PutawayTasks tasks,
                                 ObjectProvider<ReturnReceiptReferences> receipts,
                                 ObjectProvider<ReturnedShipmentCases> cases,
                                 ObjectProvider<ReturnRequestNumbers> returnNumbers) {
        this.search = search;
        this.warehouses = warehouses;
        this.tasks = tasks;
        this.receipts = receipts;
        this.cases = cases;
        this.returnNumbers = returnNumbers;
    }

    /**
     * For the {@code QUARANTINE_RELEASE} tasks among {@code tasks} (task id → its source and carton's LPN), where the
     * carton they put away came back from; a task of a receipt, or of a carton quarantined by hand, is absent.
     */
    public Map<UUID, Origin> ofTasks(Collection<PutawayService.TaskView> tasks) {
        Map<UUID, String> released = tasks.stream()
                .filter(task -> task.source() == PutawaySource.QUARANTINE_RELEASE && task.lpn() != null)
                .collect(Collectors.toMap(PutawayService.TaskView::id, PutawayService.TaskView::lpn, (a, b) -> a));
        if (released.isEmpty()) {
            return Map.of();
        }
        Map<UUID, ReturnEntry> entries = search.ofPutawayTasks(released);
        Map<UUID, Origin> origins = origins(entries.values());
        Map<UUID, Origin> byTask = new LinkedHashMap<>();
        entries.forEach((task, entry) -> byTask.put(task, origins.get(entry.returnReceiptId())));
        return byTask;
    }

    /**
     * The return receipts with cartons in stock in quarantine now - and those cartons - in {@code warehouseId} (any of
     * the caller's when null), the oldest return first (kltn-docs 20 §4.4 step 3, 17 §4.15 step 63). A carton is in
     * one stay in quarantine at a time, so it is under one receipt, of one order. Only confirmed receipts write the
     * ledger line this is read from, so a draft's cartons never show.
     *
     * @throws BusinessException {@code OUT_OF_DATA_SCOPE}; {@code WAREHOUSE_NOT_FOUND}
     */
    public List<QuarantinedReturnGroup> quarantinedReturns(UUID warehouseId) {
        String prefix = null;
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
            prefix = warehouses.prefixOf(warehouseId).orElseThrow(() -> new BusinessException(
                    ErrorCode.WAREHOUSE_NOT_FOUND, "No warehouse " + warehouseId));
        }
        List<QuarantinedReturn> cartons = search.quarantinedReturns(
                WarehouseScope.restriction().map(AssignedWarehouses::prefixes).orElse(null), prefix);
        if (cartons.isEmpty()) {
            return List.of();
        }
        Map<UUID, Origin> origins = origins(cartons.stream().map(QuarantinedReturn::entry).toList());
        Map<UUID, PutawayTaskView> open = tasks.openTasksOf(cartons.stream().map(QuarantinedReturn::stockPackageId)
                .toList());
        Map<String, UUID> warehouseOf = warehouses.warehousesOf(cartons.stream().map(QuarantinedReturn::locationCode)
                .filter(Objects::nonNull).distinct().toList());
        Map<UUID, List<QuarantinedReturn>> byReceipt = new LinkedHashMap<>();
        cartons.forEach(carton -> byReceipt.computeIfAbsent(carton.entry().returnReceiptId(), id -> new ArrayList<>())
                .add(carton));
        List<QuarantinedReturnGroup> groups = new ArrayList<>();
        byReceipt.forEach((receiptId, ofReceipt) -> groups.add(new QuarantinedReturnGroup(origins.get(receiptId),
                warehouseOf.get(ofReceipt.getFirst().locationCode()),
                ofReceipt.stream().map(carton -> carton(carton, open.get(carton.stockPackageId()))).toList())));
        return groups;
    }

    /**
     * Refuses to release a carton while working the cartons of {@code returnReceiptId} when its stay in quarantine
     * did not begin on that receipt: it belongs to another order's return, or was quarantined by hand.
     *
     * @throws BusinessException {@code STOCK_PACKAGE_NOT_IN_RETURN}
     */
    @Transactional
    public void requireCameBackOn(UUID stockPackageId, String lpn, UUID returnReceiptId) {
        var entry = search.currentReturnOf(stockPackageId);
        if (entry.map(ReturnEntry::returnReceiptId).filter(returnReceiptId::equals).isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("lpn", lpn);
            details.put("returnReceiptId", returnReceiptId);
            entry.ifPresent(found -> {
                details.put("cameBackOnReceiptId", found.returnReceiptId());
                if (found.orderNumber() != null) {
                    details.put("orderNumber", found.orderNumber());
                }
            });
            throw new BusinessException(ErrorCode.STOCK_PACKAGE_NOT_IN_RETURN, entry.isPresent()
                    ? "%s came back on another return receipt%s, not the one being worked".formatted(lpn,
                    entry.get().orderNumber() == null ? "" : " (order " + entry.get().orderNumber() + ")")
                    : "%s did not come back into quarantine on a return receipt".formatted(lpn), List.of(), details);
        }
    }

    private static Carton carton(QuarantinedReturn carton, PutawayTaskView openTask) {
        UUID releaseTask = openTask != null && openTask.source() == PutawaySource.QUARANTINE_RELEASE
                ? openTask.id() : null;
        CartonState state;
        if (releaseTask != null) {
            state = CartonState.PUTAWAY_PENDING;
        } else if ("PENDING".equals(carton.returnOwnership())) {
            state = CartonState.REFUND_DECISION_PENDING;
        } else if (carton.writeOffPending()) {
            state = CartonState.WRITE_OFF_PENDING;
        } else {
            state = CartonState.AWAITING_DECISION;
        }
        return new Carton(carton.stockPackageId(), carton.lpn(), carton.sku(), carton.lotNumber(), carton.quantity(),
                carton.locationCode(), state, releaseTask);
    }

    /** By return receipt id, where the cartons of {@code entries} came from: one question per module. */
    private Map<UUID, Origin> origins(Collection<ReturnEntry> entries) {
        List<UUID> receiptIds = entries.stream().map(ReturnEntry::returnReceiptId).distinct().toList();
        ReturnReceiptReferences receiptsOf = receipts.getIfAvailable();
        Map<UUID, ReturnReceiptReferences.Receipt> receipt = receiptsOf == null ? Map.of()
                : receiptsOf.receiptsOf(receiptIds);
        ReturnedShipmentCases casesOf = cases.getIfAvailable();
        List<UUID> shipments = receipt.values().stream().map(ReturnReceiptReferences.Receipt::shipmentId)
                .filter(Objects::nonNull).distinct().toList();
        Map<UUID, ReturnedShipmentCases.ShipmentCase> caseOf = casesOf == null || shipments.isEmpty() ? Map.of()
                : casesOf.casesOf(shipments);
        ReturnRequestNumbers numbers = returnNumbers.getIfAvailable();
        List<UUID> requests = receipt.values().stream().map(ReturnReceiptReferences.Receipt::returnRequestId)
                .filter(Objects::nonNull).distinct().toList();
        Map<UUID, String> rma = numbers == null || requests.isEmpty() ? Map.of() : numbers.rmaNumbers(requests);
        Map<UUID, Origin> origins = new LinkedHashMap<>();
        for (ReturnEntry entry : entries) {
            UUID id = entry.returnReceiptId();
            if (origins.containsKey(id)) {
                continue;
            }
            ReturnReceiptReferences.Receipt r = receipt.get(id);
            ReturnedShipmentCases.ShipmentCase c = r == null || r.shipmentId() == null ? null
                    : caseOf.get(r.shipmentId());
            origins.put(id, new Origin(id, r == null ? null : r.number(),
                    entry.orderId() != null ? entry.orderId() : r == null ? null : r.orderId(), entry.orderNumber(),
                    r == null ? null : r.shipmentId(), r == null ? null : r.shipmentCode(),
                    r == null ? null : r.returnRequestId(),
                    r == null || r.returnRequestId() == null ? null : rma.get(r.returnRequestId()),
                    c == null ? null : c.caseId(), c == null ? null : c.status(),
                    r != null && r.confirmedAt() != null ? r.confirmedAt() : entry.enteredAt()));
        }
        return origins;
    }
}
