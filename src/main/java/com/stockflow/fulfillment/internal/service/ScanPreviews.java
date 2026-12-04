package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.ShippingLabelCode;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanPackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickLineJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlacementJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickLineJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * "Thử quét" (XUAT3-KT, 04/12/2026): says what a code is - a carton's LPN, the code of a shipping label (which version,
 * and whether it is the latest), or nothing the system knows - and <b>writes nothing</b>. Scanning no longer checks a
 * carton or loads one; the station and the load keep a test scan so a worker can see what a sticker says. One read-only
 * transaction, no lock, no audit: not even a count of tests is kept.
 *
 * <p>A code of a carton in a warehouse the caller is not assigned to is answered as unknown, like the loading scan
 * ({@code DispatchService.scan}, BR-SEC-002): the answer never names another warehouse's order. A label code whose
 * version was never issued (a version above the latest, or a carton with no label yet) is unknown too, as it is to both
 * scans: no label of that code was ever printed.</p>
 */
@Service
public class ScanPreviews {

    /** The longest code a scan carries: a label code with its version fits in far less. */
    public static final int MAX_CODE_LENGTH = 64;

    private final PickJpaRepository picks;
    private final PackJpaRepository packs;
    private final PackageJpaRepository packages;
    private final PickLineJpaRepository pickLines;
    private final ShipmentJpaRepository shipments;
    private final LoadPlanPackageJpaRepository planPackages;
    private final LoadPlacementJpaRepository placements;
    private final DispatchLoadJpaRepository loads;

    @SuppressWarnings("java:S107")
    ScanPreviews(PickJpaRepository picks, PackJpaRepository packs, PackageJpaRepository packages,
                 PickLineJpaRepository pickLines, ShipmentJpaRepository shipments,
                 LoadPlanPackageJpaRepository planPackages, LoadPlacementJpaRepository placements,
                 DispatchLoadJpaRepository loads) {
        this.picks = picks;
        this.packs = packs;
        this.packages = packages;
        this.pickLines = pickLines;
        this.shipments = shipments;
        this.planPackages = planPackages;
        this.placements = placements;
        this.loads = loads;
    }

    /** What a code scanned at the carton check station of task {@code taskId} is. */
    public enum Kind { LPN, LABEL, UNKNOWN }

    /**
     * What a code is.
     *
     * @param code           the code as typed or scanned, trimmed
     * @param lpn            the carton's LPN; null for an unknown code
     * @param labelCode      the carton's label code without its version ({@code <order>-C<n>}); null when unknown
     * @param scannedVersion the {@code -V<n>} of a label code; null when the code carried none, and for an LPN
     * @param currentVersion the latest version of the carton's label; null when it has none yet
     * @param current        a label code: the code is the carton's latest label (a code with no version means the
     *                       latest); false for an older version. Null for an LPN or an unknown code
     * @param packageNo      the carton's number in its order ({@code C<n>})
     * @param quantity       the units the carton holds
     * @param cartonStatus   {@code TO_CHECK}, {@code CHECKED}, {@code LABELED} or {@code REMOVED}
     * @param shipmentCode   the shipment the carton is in; null while it is in none
     * @param loadCode       the live load (vehicle) whose plan places the carton; null when none does
     * @param inThisContext  the carton belongs to the task (at the station) - or to the load - the scan was made in
     */
    public record Preview(Kind kind, String code, String lpn, String labelCode, Integer scannedVersion,
                          Integer currentVersion, Boolean current, String orderNumber, Integer packageNo, String sku,
                          Integer quantity, String cartonStatus, String shipmentCode, String loadCode,
                          boolean inThisContext) {

        static Preview unknown(String code) {
            return new Preview(Kind.UNKNOWN, code, null, null, null, null, null, null, null, null, null, null, null,
                    null, false);
        }
    }

    /**
     * What {@code code} is, as seen from the check session of task {@code taskId}.
     *
     * @throws BusinessException {@code NOT_FOUND} for an unknown task; {@code OUT_OF_DATA_SCOPE} for a task of a
     *         warehouse the caller is not assigned to; {@code VALIDATION_FAILED} for a blank code or one over
     *         {@link #MAX_CODE_LENGTH}
     */
    @Transactional(readOnly = true)
    public Preview forTask(UUID taskId, String code) {
        PickJpaEntity task = picks.findById(taskId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        WarehouseScope.requireWarehouse(task.getWarehouseId());
        UUID thisSession = packs.findByPickId(taskId).map(PackJpaEntity::getId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return describe(requireCode(code), carton -> carton.getPackId().equals(thisSession));
    }

    /**
     * The code as the scan says it, trimmed.
     *
     * @throws BusinessException {@code VALIDATION_FAILED}
     */
    static String requireCode(String code) {
        String text = code == null ? "" : code.trim();
        if (text.isEmpty() || text.length() > MAX_CODE_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A code of 1 to %d characters is needed"
                    .formatted(MAX_CODE_LENGTH), List.of(FieldError.of("code",
                    "must be between 1 and %d characters".formatted(MAX_CODE_LENGTH))));
        }
        return text;
    }

    /** The preview of a trimmed code, for a carton that is {@code inContext} or not. */
    Preview describe(String code, Predicate<PackageJpaEntity> inContext) {
        ShippingLabelCode.Parsed parsed = ShippingLabelCode.parse(code);
        PackageJpaEntity byLabel = packages.findByLabelCode(parsed.labelCode()).filter(PackageJpaEntity::isCarton)
                .orElse(null);
        if (byLabel != null) {
            int latest = byLabel.getLabelVersion();
            if (latest == 0 || parsed.version() != null && parsed.version() > latest) {
                return Preview.unknown(code);
            }
            boolean current = parsed.version() == null || parsed.version() == latest;
            return answer(Kind.LABEL, code, byLabel, parsed.version(), current, inContext);
        }
        List<PackageJpaEntity> byLpn = packages.findByLpnOrderByCreatedAtDescIdDesc(code.toUpperCase(Locale.ROOT))
                .stream().filter(PackageJpaEntity::isCarton).toList();
        // The carton the worker most likely holds: one of this context, then one still in the order, then the newest.
        Optional<PackageJpaEntity> found = byLpn.stream().min(Comparator
                .comparing((PackageJpaEntity c) -> !inContext.test(c))
                .thenComparing(c -> c.getStatus() == PackageStatus.REMOVED));
        return found.map(carton -> answer(Kind.LPN, code, carton, null, null, inContext)).orElseGet(
                () -> Preview.unknown(code));
    }

    private Preview answer(Kind kind, String code, PackageJpaEntity carton, Integer scannedVersion, Boolean current,
                           Predicate<PackageJpaEntity> inContext) {
        PickJpaEntity task = picks.ofPack(carton.getPackId()).orElse(null);
        if (task == null || !inWarehousesOfCaller(task.getWarehouseId())) {
            return Preview.unknown(code);
        }
        PickLineJpaEntity line = pickLines.findById(carton.getPickLineId()).orElse(null);
        String shipmentCode = carton.getShipmentId() == null ? null
                : shipments.findById(carton.getShipmentId()).map(s -> s.getCode()).orElse(null);
        int latest = carton.getLabelVersion();
        return new Preview(kind, code, carton.getLpn(), carton.getLabelCode(), scannedVersion,
                latest > 0 ? latest : null, current, task.getOrderNumber(), carton.getPackageNo(),
                line == null ? null : line.getSku(), line == null ? null : line.getAllocatedQty(),
                carton.getStatus().name(), shipmentCode, liveLoadOf(carton), inContext.test(carton));
    }

    private static boolean inWarehousesOfCaller(UUID warehouseId) {
        return WarehouseScope.restriction().map(allowed -> allowed.ids().contains(warehouseId)).orElse(true);
    }

    /** The load (vehicle) not cancelled whose plan places this carton now, by its code. */
    private String liveLoadOf(PackageJpaEntity carton) {
        return planPackages.findByPackageIdInAndActiveTrue(List.of(carton.getId())).stream().findFirst()
                .map(LoadPlanPackageJpaEntity::getLoadPlanId)
                .flatMap(plan -> placements.findByLoadPlanIdAndPackageId(plan, carton.getId()))
                .map(placement -> loads.findByLoadPlanVehicleIdIn(List.of(placement.getLoadPlanVehicleId())).stream()
                        .filter(load -> load.getStatus() != LoadStatus.CANCELLED).findFirst()
                        .map(DispatchLoadJpaEntity::getCode).orElse(null))
                .orElse(null);
    }
}
