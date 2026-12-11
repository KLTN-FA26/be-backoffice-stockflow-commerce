package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.ShippingLabelCode;
import com.stockflow.fulfillment.internal.domain.TripCode;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * "Thử quét" at a vehicle (kltn-docs 09 §4.2 step 5; decision 04/12/2026: scanning is a test tool, it writes nothing):
 * what a typed or scanned code is - a carton's LPN, a code its shipping label carries (with its version, and whether that
 * is the newest), a trip code (09 BR-24), or nothing the system knows - and where the carton stands for this vehicle: its order, its number, its
 * SKU, its shipment, the live load whose plan places it and whether that is this one.
 *
 * <p>Read only: no lock, no write, not audited. A carton of a warehouse the caller is not assigned to is answered as
 * unknown (BR-SEC-002, as {@code DispatchService.scan} refuses it), before anything names its order or its load, and so
 * is a label of a version never printed. The code is read as the scan reads it: the label's code with {@code -V<n>}
 * (the version it carries; none means the newest), else the LPN of the newest labelled carton, else of one still at the
 * check station. The answer is the one of the carton check station's own test scan: the same fields, the same words.</p>
 */
@Service
@Transactional(readOnly = true)
public class LoadScanPreviews {

    /**
     * What a code is. {@code kind}: LPN, LABEL, WAYBILL - a trip code (BR-24) or a waybill number of before, its
     * {@code loadCode} the trip it names - or UNKNOWN.
     */
    public record Preview(String kind, String code, String lpn, String labelCode, Integer scannedVersion,
                          Integer currentVersion, Boolean current, String orderNumber, Integer packageNo, String sku,
                          Integer quantity, String cartonStatus, String shipmentCode, String loadCode,
                          boolean inThisContext) {
    }

    /** The longest code anyone types or scans: a label code with its version is well under it. */
    static final int MAX_CODE = 64;

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadShipmentJpaRepository members;
    private final PackageJpaRepository packages;
    private final PackJpaRepository packs;
    private final PickJpaRepository picks;
    private final ShipmentJpaRepository shipments;
    private final ParcelContents contents;
    private final PlanVehicles planVehicles;

    @SuppressWarnings("java:S107")
    LoadScanPreviews(DispatchLoadJpaRepository loads, DispatchLoadShipmentJpaRepository members,
                     PackageJpaRepository packages, PackJpaRepository packs, PickJpaRepository picks,
                     ShipmentJpaRepository shipments, ParcelContents contents, PlanVehicles planVehicles) {
        this.loads = loads;
        this.members = members;
        this.packages = packages;
        this.packs = packs;
        this.picks = picks;
        this.shipments = shipments;
        this.contents = contents;
        this.planVehicles = planVehicles;
    }

    /**
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE} for a load of another warehouse;
     *         {@code VALIDATION_FAILED} for a blank code or one over {@value #MAX_CODE} characters;
     *         {@code WAYBILL_CHECK_DIGIT_INVALID} for a trip code (or a waybill number of before) with a wrong check
     *         digit
     */
    public Preview preview(UUID loadId, String code) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        String typed = code == null ? "" : code.trim();
        if (typed.isEmpty() || typed.length() > MAX_CODE) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A code is 1-%d characters".formatted(MAX_CODE),
                    List.of(FieldError.of("code", "1-%d characters".formatted(MAX_CODE))));
        }
        if (TripCode.hasShape(typed)) {
            // BR-24, NC-2c: a trip code - or a waybill number of before - read in the system's layout must carry the
            // right check digit (400 otherwise). The trip it names: by its code, else by the waybill number of before.
            TripCodes.requireCheckDigit(typed);
            String upperCode = typed.toUpperCase(Locale.ROOT);
            return loads.findByCode(upperCode)
                    .or(() -> loads.findFirstByWaybillNoAndStatusNot(upperCode, LoadStatus.CANCELLED))
                    .filter(l -> WarehouseScope.restriction().map(r -> r.ids().contains(l.getWarehouseId()))
                            .orElse(true))
                    .map(l -> new Preview("WAYBILL", typed, null, null, null, null, null, null, null, null, null, null,
                            null, l.getCode(), l.getId().equals(header.getId())))
                    .orElseGet(() -> unknown(typed));
        }
        ShippingLabelCode.Parsed parsed = ShippingLabelCode.parse(typed);
        Optional<PackageJpaEntity> byLabel = packages.findByLabelCode(parsed.labelCode())
                .filter(PackageJpaEntity::isCarton).filter(this::inScope);
        if (byLabel.isPresent()) {
            int latest = byLabel.get().getLabelVersion();
            // No label of that version was ever printed - a version above the latest, or a carton with no label yet.
            if (latest == 0 || parsed.version() != null && parsed.version() > latest) {
                return unknown(typed);
            }
            return describe("LABEL", typed, byLabel.get(), parsed.version(), header);
        }
        String upper = typed.toUpperCase(Locale.ROOT);
        Optional<PackageJpaEntity> byLpn = packages.findLabeledByLpn(upper).stream().findFirst()
                .or(() -> packages.findUnlabeledByLpn(upper).stream().findFirst())
                .filter(PackageJpaEntity::isCarton).filter(this::inScope);
        if (byLpn.isPresent()) {
            return describe("LPN", typed, byLpn.get(), null, header);
        }
        return unknown(typed);
    }

    private static Preview unknown(String typed) {
        return new Preview("UNKNOWN", typed, null, null, null, null, null, null, null, null, null, null, null, null,
                false);
    }

    /** A carton of a warehouse the caller is not assigned to is not there for them (BR-SEC-002). */
    private boolean inScope(PackageJpaEntity parcel) {
        if (WarehouseScope.restriction().isEmpty()) {
            return true;
        }
        UUID where = picks.warehouseOfPack(parcel.getPackId()).orElse(null);
        return where != null && WarehouseScope.restriction().orElseThrow().ids().contains(where);
    }

    private Preview describe(String kind, String typed, PackageJpaEntity parcel, Integer scannedVersion,
                             DispatchLoadJpaEntity header) {
        int current = parcel.getLabelVersion();
        Boolean isCurrent = "LABEL".equals(kind) ? (scannedVersion == null || scannedVersion == current) : null;
        String orderNumber = packs.findById(parcel.getPackId()).flatMap(pack -> picks.findById(pack.getPickId()))
                .map(pick -> pick.getOrderNumber()).orElse(null);
        ParcelContents.Carton carton = contents.cartons(List.of(parcel.getId())).get(parcel.getId());
        String shipmentCode = parcel.getShipmentId() == null ? null
                : shipments.findById(parcel.getShipmentId()).map(ShipmentJpaEntity::getCode).orElse(null);
        boolean here = false;
        String loadCode = null;
        if (parcel.getShipmentId() != null) {
            for (DispatchLoadShipmentJpaEntity member : members.findByShipmentIdInAndActiveTrue(
                    List.of(parcel.getShipmentId()))) {
                DispatchLoadJpaEntity load = member.getLoadId().equals(header.getId()) ? header
                        : loads.findById(member.getLoadId()).orElse(null);
                if (load == null || load.getStatus() == LoadStatus.CANCELLED || load.getLoadPlanVehicleId() == null
                        || !planVehicles.read(load).placedHere().contains(parcel.getId())) {
                    continue;
                }
                loadCode = load.getCode();
                here = load.getId().equals(header.getId());
                break;
            }
        }
        return new Preview(kind, typed, parcel.getLpn(), parcel.getLabelCode(), scannedVersion,
                current > 0 ? current : null, isCurrent, orderNumber, parcel.getPackageNo(),
                carton == null ? null : carton.sku(), carton == null ? null : carton.units(),
                parcel.getStatus().name(), shipmentCode, loadCode, here);
    }
}
