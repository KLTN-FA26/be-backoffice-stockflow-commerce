package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.id.Identifiers;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadPackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadUnloadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadAssignmentJpaEntity;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reads a {@link DispatchLoad} from its header, manifest rows and loaded parcels, and writes it back. A load holds a
 * few dozen rows at most, so every row is written on save; rows taken off are kept inactive, never deleted (who took
 * a parcel off and when stays on record).
 *
 * <p>Order of writes: rows going inactive before rows going active, then the header - the partial unique indexes
 * ({@code uk_dispatch_load_*_active}) and the triggers see the state each statement leaves behind.</p>
 */
@Component
public class DispatchLoadStore {

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadShipmentJpaRepository members;
    private final DispatchLoadPackageJpaRepository parcels;
    private final DispatchLoadUnloadJpaRepository unloads;
    private final LoadAssignmentJpaRepository assignments;

    DispatchLoadStore(DispatchLoadJpaRepository loads, DispatchLoadShipmentJpaRepository members,
                      DispatchLoadPackageJpaRepository parcels, DispatchLoadUnloadJpaRepository unloads,
                      LoadAssignmentJpaRepository assignments) {
        this.loads = loads;
        this.members = members;
        this.parcels = parcels;
        this.unloads = unloads;
        this.assignments = assignments;
    }

    public DispatchLoad load(DispatchLoadJpaEntity header) {
        List<DispatchLoad.Member> onManifest = members.findByLoadIdOrderByAddedAtAscIdAsc(header.getId()).stream()
                .map(r -> new DispatchLoad.Member(r.getShipmentId(), r.isActive(), r.getAddedAt(), r.getAddedBy(),
                        r.getRemovedAt(), r.getRemovedBy()))
                .toList();
        List<DispatchLoad.Loaded> onVehicle = parcels.findByLoadIdOrderByLoadedAtAscIdAsc(header.getId()).stream()
                .map(r -> new DispatchLoad.Loaded(r.getPackageId(), r.getShipmentId(), r.getScanId(), r.getLoadedAt(),
                        r.getLoadedBy(), r.isActive(), r.getRemovedAt(), r.getRemovedBy(), r.getScannedLabelVersion()))
                .toList();
        List<DispatchLoad.Unload> toUnload = unloads.findByLoadIdOrderByRequestedAtAscIdAsc(header.getId()).stream()
                .map(r -> new DispatchLoad.Unload(r.getPackageId(), r.getShipmentId(), r.getReason(), r.getRequestedAt(),
                        r.getUnloadedAt(), r.getUnloadedBy(), r.getReasonCode(), r.isOverridden(),
                        r.getOverrideNote()))
                .toList();
        return DispatchLoad.restore(new DispatchLoad.Snapshot(header.getId(), header.getCode(), header.getRequestId(),
                header.getWarehouseId(), header.getLoadPlanVehicleId(),
                header.getVehiclePlate(), header.getDriverName(), header.getDriverPhone(), header.getStatus(),
                header.getLoadingStartedAt(), header.getLoadingStartedBy(), header.getDispatchedAt(),
                header.getDispatchedBy(), header.getCarrierRepresentative(), header.getSignatureRef(),
                header.getHandoverNote(), header.getCancelledAt(), header.getCancelledBy(),
                header.getCancelReason(), header.getVersion(), onManifest, onVehicle, header.getBookedAt(),
                header.getBookedBy(), header.getBookingCancelledAt(), header.getBookingCancelledBy(),
                header.getBookingCancelReason(), toUnload, header.getCancelReasonCode(), header.getWaybillNo(),
                header.bookedPrice(),
                // Once handed over the count is the parcels placed on the vehicle (ck_dispatch_load_dispatched needs it
                // above zero on a load nobody scanned): a later save must keep it.
                header.getStatus() == com.stockflow.fulfillment.internal.domain.LoadStatus.DISPATCHED
                        ? header.getPackageCount() : null,
                header.getBookingNote(), header.assignment()));
    }

    /** Inserts a new load (header first: the manifest rows reference it). */
    public DispatchLoadJpaEntity insert(DispatchLoad load) {
        DispatchLoad.Snapshot s = load.snapshot();
        DispatchLoadJpaEntity header = new DispatchLoadJpaEntity(s);
        header.apply(s);
        header = loads.saveAndFlush(header);
        writeRows(s);
        return header;
    }

    public DispatchLoadJpaEntity save(DispatchLoad load, DispatchLoadJpaEntity header) {
        DispatchLoad.Snapshot s = load.snapshot();
        writeRows(s);
        header.apply(s);
        DispatchLoadJpaEntity saved = loads.saveAndFlush(header);
        writeAssignmentChanges(load);
        return saved;
    }

    /**
     * 09 BR-49: each assignment and unassignment made since the trip was read, into its history - after the header,
     * whose row the history names and whose trigger checked the vehicle and the driver.
     */
    private void writeAssignmentChanges(DispatchLoad load) {
        List<LoadAssignmentJpaEntity> rows = load.takeAssignmentChanges().stream()
                .map(c -> new LoadAssignmentJpaEntity(Identifiers.newId(), load.id(), c)).toList();
        if (!rows.isEmpty()) {
            assignments.saveAllAndFlush(rows);
        }
    }

    private void writeRows(DispatchLoad.Snapshot s) {
        Map<UUID, DispatchLoadShipmentJpaEntity> manifest = members.findByLoadIdOrderByAddedAtAscIdAsc(s.id()).stream()
                .collect(Collectors.toMap(DispatchLoadShipmentJpaEntity::getShipmentId, Function.identity()));
        Map<UUID, DispatchLoadPackageJpaEntity> vehicle = parcels.findByLoadIdOrderByLoadedAtAscIdAsc(s.id()).stream()
                .collect(Collectors.toMap(DispatchLoadPackageJpaEntity::getPackageId, Function.identity()));
        List<DispatchLoadPackageJpaEntity> parcelsOff = new ArrayList<>();
        List<DispatchLoadPackageJpaEntity> parcelsOn = new ArrayList<>();
        for (DispatchLoad.Loaded l : s.loaded()) {
            DispatchLoadPackageJpaEntity row = vehicle.get(l.packageId());
            if (row != null && row.isActive() == l.active() && row.getScanId().equals(l.scanId())
                    && java.util.Objects.equals(row.getScannedLabelVersion(), l.scannedLabelVersion())) {
                continue;
            }
            if (row == null) {
                row = new DispatchLoadPackageJpaEntity(Identifiers.newId(), s.id(), l.packageId(), l.shipmentId());
            }
            row.apply(l.scanId(), l.loadedAt(), l.loadedBy(), l.active(), l.removedAt(), l.removedBy());
            row.scannedLabelVersion(l.scannedLabelVersion());
            (l.active() ? parcelsOn : parcelsOff).add(row);
        }
        List<DispatchLoadShipmentJpaEntity> shipmentsOff = new ArrayList<>();
        List<DispatchLoadShipmentJpaEntity> shipmentsOn = new ArrayList<>();
        for (DispatchLoad.Member m : s.members()) {
            DispatchLoadShipmentJpaEntity row = manifest.get(m.shipmentId());
            if (row == null) {
                row = new DispatchLoadShipmentJpaEntity(Identifiers.newId(), s.id(), m.shipmentId());
            }
            boolean wasActive = row.isActive();
            row.apply(m.active(), m.addedAt(), m.addedBy(), m.removedAt(), m.removedBy());
            (m.active() && !wasActive ? shipmentsOn : shipmentsOff).add(row);
        }
        // Off before on: a parcel off the vehicle before its shipment leaves the manifest, a shipment on the manifest
        // before its parcels are loaded (fk_dispatch_load_package_shipment, tg_dispatch_load_package_check).
        parcels.saveAllAndFlush(parcelsOff);
        members.saveAllAndFlush(shipmentsOff);
        members.saveAllAndFlush(shipmentsOn);
        parcels.saveAllAndFlush(parcelsOn);
        writeUnloads(s);
    }

    /** SCRUM-392: parcels to unload, before the header (tg_dispatch_load_unload_pending reads them). */
    private void writeUnloads(DispatchLoad.Snapshot s) {
        if (s.unloads() == null || s.unloads().isEmpty()) {
            return;
        }
        Map<UUID, DispatchLoadUnloadJpaEntity> known = unloads.findByLoadIdOrderByRequestedAtAscIdAsc(s.id()).stream()
                .collect(Collectors.toMap(DispatchLoadUnloadJpaEntity::getPackageId, Function.identity()));
        List<DispatchLoadUnloadJpaEntity> changed = new ArrayList<>();
        for (DispatchLoad.Unload u : s.unloads()) {
            DispatchLoadUnloadJpaEntity row = known.get(u.packageId());
            if (row == null) {
                row = new DispatchLoadUnloadJpaEntity(Identifiers.newId(), s.id(), u.packageId(), u.shipmentId(),
                        u.reason(), u.reasonCode(), u.requestedAt());
            } else if (java.util.Objects.equals(row.getUnloadedAt(), u.unloadedAt())) {
                continue;
            }
            row.apply(u.unloadedAt(), u.unloadedBy(), u.overridden(), u.overrideNote());
            changed.add(row);
        }
        unloads.saveAllAndFlush(changed);
    }

    /**
     * UNLOAD-DESIGN point 4: of these parcels, the ones still to be scanned off a vehicle, with the load each is on (a
     * parcel is locked while it appears here).
     */
    public Map<UUID, UUID> pendingUnloadLoads(java.util.Collection<UUID> packageIds) {
        if (packageIds == null || packageIds.isEmpty()) {
            return Map.of();
        }
        return unloads.findByPackageIdInAndUnloadedAtIsNull(packageIds).stream().collect(Collectors.toMap(
                DispatchLoadUnloadJpaEntity::getPackageId, DispatchLoadUnloadJpaEntity::getLoadId, (a, b) -> a));
    }

    /** The unloads still pending on these loads (SCRUM-474: the screen of what is left to scan off). */
    public List<DispatchLoadUnloadJpaEntity> pendingUnloads(java.util.Collection<UUID> loadIds) {
        return loadIds == null || loadIds.isEmpty() ? List.of()
                : unloads.findByLoadIdInAndUnloadedAtIsNull(loadIds);
    }
}
