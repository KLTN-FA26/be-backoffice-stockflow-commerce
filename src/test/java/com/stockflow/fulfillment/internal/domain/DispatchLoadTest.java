package com.stockflow.fulfillment.internal.domain;

import com.stockflow.support.TripAssignments;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A load of kltn-docs 09 §4.2: one vehicle of a load plan - the manifest's list, every scan refused with its own code,
 * idempotent repeats, the signature with every parcel of every shipment on board (BR-03), booking, cancellation and
 * unloading. Every order ships as a full truckload (09 BR-08), so every load here is a plan's vehicle.
 */
class DispatchLoadTest {

    private static final Instant NOW = Instant.parse("2026-10-21T08:00:00Z");
    private static final UUID HCM = UUID.randomUUID();
    private static final UUID DISPATCHER = UUID.randomUUID();

    /** A plan's vehicle, PLANNED. */
    private static DispatchLoad vehicle() {
        return DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-20261022-0001", UUID.randomUUID(), HCM,
                UUID.randomUUID());
    }

    /** The driver every vehicle below is assigned (or, before XR-2, was booked) with. */
    private static final String DRIVER = "Le Van Lai";

    /** A plan's vehicle of before: booked with its plate, waybill number and driver, and being loaded. */
    private static DispatchLoad loading() {
        return TripAssignments.loading(vehicle(), "51C-123.45", DRIVER, "WB-0001", DISPATCHER, NOW);
    }

    private static DispatchLoad.ShipmentFacts ready(UUID id) {
        return new DispatchLoad.ShipmentFacts(id, "SO-1-S1", HCM, ShipmentStatus.READY_TO_DISPATCH, null);
    }

    private static final DispatchLoad.Placement HERE = new DispatchLoad.Placement(true, "LP-1", 1, null);

    /** A sealed parcel the plan placed on this vehicle. */
    private static DispatchLoad.ParcelFacts sealed(UUID packageId, DispatchLoad.ShipmentFacts shipment) {
        return placed(packageId, shipment, HERE);
    }

    private static DispatchLoad.ParcelFacts placed(UUID packageId, DispatchLoad.ShipmentFacts shipment,
                                                   DispatchLoad.Placement where) {
        return new DispatchLoad.ParcelFacts(packageId, "PKG-SO-9-" + packageId.toString().substring(0, 4),
                PackageStatus.SEALED, shipment, null, where);
    }

    private static ErrorCode code(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    /** The handover as the warehouse confirms it now: documents ticked, nobody signs in the system. */
    private static final DispatchLoad.Handover SIGNED = new DispatchLoad.Handover(null);

    @Test
    @DisplayName("a plan's vehicle is created PLANNED; a shipment of another warehouse, load or status is refused; the "
            + "same shipment twice changes nothing")
    void theManifestsList() {
        DispatchLoad load = vehicle();
        assertThat(load.status()).isEqualTo(LoadStatus.PLANNED);
        UUID s1 = UUID.randomUUID();
        assertThat(load.addShipment(ready(s1), DISPATCHER, NOW)).isTrue();
        assertThat(load.addShipment(ready(s1), DISPATCHER, NOW)).isFalse();

        assertThat(code(() -> load.addShipment(new DispatchLoad.ShipmentFacts(UUID.randomUUID(), "S", UUID.randomUUID(),
                ShipmentStatus.READY_TO_DISPATCH, null), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.SHIPMENT_NOT_FOR_LOAD);
        assertThat(code(() -> load.addShipment(new DispatchLoad.ShipmentFacts(UUID.randomUUID(), "S", HCM,
                ShipmentStatus.READY_TO_DISPATCH, "LD-20261021-0002"), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.SHIPMENT_ON_ANOTHER_LOAD);
        assertThat(code(() -> load.addShipment(new DispatchLoad.ShipmentFacts(UUID.randomUUID(), "S", HCM,
                ShipmentStatus.CANCELLED, null), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT);
        assertThat(load.addShipment(new DispatchLoad.ShipmentFacts(UUID.randomUUID(), "S2", HCM,
                ShipmentStatus.READY_TO_DISPATCH, null), DISPATCHER, NOW)).isTrue();
        assertThat(load.activeShipments()).hasSize(2);
    }

    @Test
    @DisplayName("scans: not sealed / shipment cancelled PACKAGE_NOT_READY, on another load PACKAGE_ALREADY_LOADED, "
            + "of a shipment not on the manifest, of another warehouse or in no load plan PACKAGE_NOT_IN_LOAD; the same "
            + "parcel again is a no-op")
    void everyWrongScanIsRefused() {
        DispatchLoad load = loading();
        UUID s1 = UUID.randomUUID();
        load.addShipment(ready(s1), DISPATCHER, NOW);
        UUID parcel = UUID.randomUUID();

        assertThat(code(() -> load.scan(UUID.randomUUID(), new DispatchLoad.ParcelFacts(parcel, "PKG-1",
                PackageStatus.OPEN, null, null, HERE), DISPATCHER, NOW))).isEqualTo(ErrorCode.PACKAGE_NOT_READY);
        assertThat(code(() -> load.scan(UUID.randomUUID(), sealed(parcel, new DispatchLoad.ShipmentFacts(s1, "S1",
                HCM, ShipmentStatus.CANCELLED, null)), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.PACKAGE_NOT_READY);
        assertThat(code(() -> load.scan(UUID.randomUUID(), new DispatchLoad.ParcelFacts(parcel, "PKG-1",
                PackageStatus.SEALED, ready(s1), "LD-20261021-0009", HERE), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.PACKAGE_ALREADY_LOADED);
        assertThat(code(() -> load.scan(UUID.randomUUID(), sealed(UUID.randomUUID(), ready(UUID.randomUUID())),
                DISPATCHER, NOW))).isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(code(() -> load.scan(UUID.randomUUID(), sealed(UUID.randomUUID(), new DispatchLoad.ShipmentFacts(
                UUID.randomUUID(), "S7", UUID.randomUUID(), ShipmentStatus.READY_TO_DISPATCH, null)), DISPATCHER,
                NOW))).isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        Throwable unplanned = catchThrowable(() -> load.scan(UUID.randomUUID(), placed(parcel, ready(s1), null),
                DISPATCHER, NOW));
        assertThat(((BusinessException) unplanned).errorCode()).isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(unplanned.getMessage()).contains("in no load plan");
        assertThat(load.activeParcels()).isEmpty();

        assertThat(load.scan(UUID.randomUUID(), sealed(parcel, ready(s1)), DISPATCHER, NOW)).isTrue();
        assertThat(load.scan(UUID.randomUUID(), sealed(parcel, ready(s1)), DISPATCHER, NOW)).isFalse();
        assertThat(load.activeParcels()).hasSize(1);
        assertThat(load.unscan(parcel, DISPATCHER, NOW)).isTrue();
        assertThat(load.unscan(parcel, DISPATCHER, NOW)).isFalse();
        UUID again = UUID.randomUUID();
        assertThat(load.scan(again, sealed(parcel, ready(s1)), DISPATCHER, NOW)).isTrue();
        assertThat(load.scanned(again)).isPresent();
    }

    /** The booked vehicle as it was read before the system made waybill numbers: no number on it. */
    private static DispatchLoad withoutNumber(DispatchLoad booked) {
        DispatchLoad.Snapshot s = booked.snapshot();
        return DispatchLoad.restore(new DispatchLoad.Snapshot(s.id(), s.code(), s.requestId(), s.warehouseId(),
                s.loadPlanVehicleId(), s.vehiclePlate(), s.driverName(), s.driverPhone(), s.status(),
                s.loadingStartedAt(), s.loadingStartedBy(), s.dispatchedAt(), s.dispatchedBy(),
                s.carrierRepresentative(), s.signatureRef(), s.handoverNote(), s.cancelledAt(), s.cancelledBy(),
                s.cancelReason(), s.version(), s.members(), s.loaded(), s.bookedAt(), s.bookedBy(),
                s.bookingCancelledAt(), s.bookingCancelledBy(), s.bookingCancelReason(), s.unloads(),
                s.cancelReasonCode(), null, s.bookedPrice(), s.parcelCount(), s.bookingNote()));
    }

    @Test
    @DisplayName("handover: nothing on it LOAD_EMPTY, no plate LOAD_PLATE_MISSING, a shipment with no parcel placed on "
            + "the vehicle PACKAGE_NOT_READY; nobody scanned anything and nothing is signed in the system; a shipment "
            + "withdrawn from the manifest lets the rest go; package_count is the parcels placed; again: nothing changes")
    void theHandover() {
        DispatchLoad empty = loading();
        assertThat(code(() -> empty.handOver(SIGNED, Map.of(), DISPATCHER, NOW))).isEqualTo(ErrorCode.LOAD_EMPTY);

        DispatchLoad noPlateYet = vehicle();
        UUID only = UUID.randomUUID();
        noPlateYet.addShipment(ready(only), DISPATCHER, NOW);
        DispatchLoad noPlate = TripAssignments.loading(noPlateYet, null, DRIVER, "WB-0001", DISPATCHER, NOW);
        assertThat(code(() -> noPlate.handOver(SIGNED, Map.of(only, Set.of(UUID.randomUUID())), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.LOAD_PLATE_MISSING);
        assertThat(noPlate.status()).isEqualTo(LoadStatus.LOADING);

        DispatchLoad load = loading();
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        load.addShipment(ready(s1), DISPATCHER, NOW);
        load.addShipment(ready(s2), DISPATCHER, NOW);
        assertThat(load.activeParcels()).as("nothing was scanned").isEmpty();

        Throwable none = catchThrowable(() -> load.handOver(SIGNED, Map.of(s1, Set.of(p1, p2)), DISPATCHER, NOW));
        assertThat(((BusinessException) none).errorCode()).as("s2 has no parcel placed on this vehicle")
                .isEqualTo(ErrorCode.PACKAGE_NOT_READY);
        assertThat(load.status()).isEqualTo(LoadStatus.LOADING);

        // s2 leaves the manifest (its order was cancelled): nothing was on board, so nothing is to unload.
        assertThat(load.withdrawShipment(s2, "The order was cancelled", NOW)).isTrue();
        assertThat(load.pendingUnloads()).isEmpty();
        Map<UUID, Set<UUID>> parcels = Map.of(s1, Set.of(p1, p2));
        assertThat(load.handOver(new DispatchLoad.Handover("  all ticked "), parcels, DISPATCHER, NOW))
                .containsExactly(s1);
        assertThat(load.status()).isEqualTo(LoadStatus.DISPATCHED);
        assertThat(load.snapshot().handoverNote()).isEqualTo("all ticked");
        assertThat(load.snapshot().carrierRepresentative()).as("nobody signs for the carrier").isNull();
        assertThat(load.snapshot().signatureRef()).isNull();
        assertThat(load.snapshot().parcelCount()).as("package_count: the parcels the plan placed").isEqualTo(2);
        assertThat(load.activeParcels()).isEmpty();
        assertThat(load.handOver(SIGNED, parcels, DISPATCHER, NOW)).isEmpty();
        assertThat(code(() -> load.scan(UUID.randomUUID(), sealed(p2, ready(s2)), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(code(() -> load.cancel("too late", DISPATCHER, NOW))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        DispatchLoad.Snapshot s = load.snapshot();
        assertThat(s.driverName()).isEqualTo(DRIVER);
        assertThat(s.vehiclePlate()).isEqualTo("51C-123.45");
        assertThat(s.dispatchedBy()).isEqualTo(DISPATCHER);
    }

    @Test
    @DisplayName("cancelled before it left: every shipment and parcel goes back; it needs a reason; again: no-op")
    void cancelled() {
        DispatchLoad load = loading();
        UUID s1 = UUID.randomUUID();
        load.addShipment(ready(s1), DISPATCHER, NOW);
        load.scan(UUID.randomUUID(), sealed(UUID.randomUUID(), ready(s1)), DISPATCHER, NOW);
        assertThat(code(() -> load.cancel(" ", DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(load.cancel("vehicle did not come", DISPATCHER, NOW)).isTrue();
        assertThat(load.cancel("again", DISPATCHER, NOW)).isFalse();
        assertThat(load.activeShipments()).isEmpty();
        assertThat(load.activeParcels()).isEmpty();
        assertThat(code(() -> load.addShipment(ready(UUID.randomUUID()), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
    }

    @Test
    @DisplayName("restored from its snapshot unchanged")
    void roundTrip() {
        DispatchLoad load = loading();
        UUID s1 = UUID.randomUUID();
        load.addShipment(ready(s1), DISPATCHER, NOW);
        load.scan(UUID.randomUUID(), sealed(UUID.randomUUID(), ready(s1)), DISPATCHER, NOW);
        DispatchLoad back = DispatchLoad.restore(load.snapshot());
        assertThat(back.snapshot()).isEqualTo(load.snapshot());
        assertThat(back.activeParcels()).hasSize(1);
        assertThat(List.copyOf(back.members())).hasSize(1);
    }

    // ---- booking and loading (SCRUM-392) ---------------------------------------------------------------------------

    private static DispatchLoad.ShipmentFacts ftl(UUID id, String otherLoad) {
        return new DispatchLoad.ShipmentFacts(id, "SO-9-S1", HCM, ShipmentStatus.READY_TO_DISPATCH, otherLoad);
    }

    @Test
    @DisplayName("XR-2: PLANNED -> ASSIGNED with the plate and the driver's name and phone copied; the same crew again "
            + "changes nothing; another crew assigns again; unassigning needs a reason and goes back to PLANNED with the "
            + "copy cleared; each change is handed to the store once; a trip that left or was cancelled is "
            + "INVALID_LOAD_TRANSITION")
    void assigningAndUnassigning() {
        DispatchLoad load = vehicle();
        DispatchLoad.Crew first = new DispatchLoad.Crew(UUID.randomUUID(), "51C-123.45", UUID.randomUUID(), " Tai ",
                "0912000001");
        assertThat(load.unassign("nothing assigned", DISPATCHER, NOW)).isFalse();
        assertThat(load.assign(first, " gate 2 ", DISPATCHER, NOW)).isTrue();
        assertThat(load.status()).isEqualTo(LoadStatus.ASSIGNED);
        assertThat(load.vehiclePlate()).isEqualTo("51C-123.45");
        assertThat(load.driverName()).isEqualTo("Tai");
        assertThat(load.driverPhone()).isEqualTo("0912000001");
        assertThat(load.assignment()).isEqualTo(new DispatchLoad.Assignment(first.vehicleId(), first.driverUserId(),
                NOW, DISPATCHER, "gate 2"));
        assertThat(load.assign(first, "gate 2", DISPATCHER, NOW.plusSeconds(5))).as("the same crew and note").isFalse();

        DispatchLoad.Crew second = new DispatchLoad.Crew(UUID.randomUUID(), "51D-999.99", first.driverUserId(),
                "Tai", "0912000001");
        assertThat(load.assign(second, null, DISPATCHER, NOW.plusSeconds(10))).as("another vehicle").isTrue();
        assertThat(load.vehiclePlate()).isEqualTo("51D-999.99");
        assertThat(load.assignment().note()).isNull();
        assertThat(load.takeAssignmentChanges()).extracting(DispatchLoad.AssignmentChange::action,
                DispatchLoad.AssignmentChange::vehiclePlate, DispatchLoad.AssignmentChange::note)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(DispatchLoad.AssignmentAction.ASSIGN,
                                "51C-123.45", "gate 2"),
                        org.assertj.core.groups.Tuple.tuple(DispatchLoad.AssignmentAction.ASSIGN, "51D-999.99", null));
        assertThat(load.takeAssignmentChanges()).as("handed over once").isEmpty();

        assertThat(code(() -> load.unassign(" ", DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(load.unassign(" the truck broke down ", DISPATCHER, NOW.plusSeconds(20))).isTrue();
        assertThat(load.status()).isEqualTo(LoadStatus.PLANNED);
        assertThat(load.assignment()).isNull();
        assertThat(load.vehiclePlate()).isNull();
        assertThat(load.driverName()).isNull();
        assertThat(load.takeAssignmentChanges()).singleElement().satisfies(c -> {
            assertThat(c.action()).isEqualTo(DispatchLoad.AssignmentAction.UNASSIGN);
            assertThat(c.vehicleId()).isEqualTo(second.vehicleId());
            assertThat(c.vehiclePlate()).as("what it let go").isEqualTo("51D-999.99");
            assertThat(c.reason()).isEqualTo("the truck broke down");
            assertThat(c.note()).isNull();
        });
        assertThat(DispatchLoad.restore(load.snapshot()).snapshot()).isEqualTo(load.snapshot());

        DispatchLoad cancelled = vehicle();
        cancelled.cancel("plan reopened", DISPATCHER, NOW);
        assertThat(code(() -> cancelled.assign(first, null, DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(code(() -> cancelled.unassign("x", DISPATCHER, NOW))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        DispatchLoad legacy = loading();
        assertThat(code(() -> legacy.assign(first, null, DISPATCHER, NOW))).as("LOADING of before")
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
    }

    @Test
    @DisplayName("BR-23: a PLANNED trip is not printed for nor handed over (LOAD_NOT_ASSIGNED); an ASSIGNED one is, with "
            + "loading_started_at set at the handover (the plan locked, BR-14); an assigned trip may be cancelled with "
            + "its plan and keeps its crew as history")
    void theHandoverOfAnAssignedTrip() {
        DispatchLoad planned = vehicle();
        UUID s1 = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        planned.addShipment(ready(s1), DISPATCHER, NOW);
        assertThat(code(planned::requireHandoverFacts)).isEqualTo(ErrorCode.LOAD_NOT_ASSIGNED);
        assertThat(code(() -> planned.handOver(SIGNED, Map.of(s1, Set.of(p1)), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.LOAD_NOT_ASSIGNED);

        TripAssignments.assign(planned, "51C-1", "Tai", "0912000001", DISPATCHER, NOW);
        planned.requireHandoverFacts();
        assertThat(planned.handOver(SIGNED, Map.of(s1, Set.of(p1)), DISPATCHER, NOW.plusSeconds(60)))
                .containsExactly(s1);
        DispatchLoad.Snapshot left = planned.snapshot();
        assertThat(left.status()).isEqualTo(LoadStatus.DISPATCHED);
        assertThat(left.loadingStartedAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(left.waybillNo()).as("no waybill number any more").isNull();
        assertThat(left.assignment()).isNotNull();
        assertThat(code(() -> planned.unassign("too late", DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);

        DispatchLoad assigned = vehicle();
        TripAssignments.assign(assigned, "51C-2", "Tai", null, DISPATCHER, NOW);
        assertThat(code(assigned::requireHandoverFacts)).as("nothing on it").isEqualTo(ErrorCode.LOAD_EMPTY);
        assertThat(assigned.cancel("plan reopened", DISPATCHER, NOW)).isTrue();
        assertThat(assigned.assignment()).as("kept as history; the trip no longer holds it").isNotNull();
    }

    @Test
    @DisplayName("a shipment goes on the unbooked vehicle's manifest; a parcel placed on another vehicle is "
            + "PACKAGE_NOT_IN_LOAD naming vehicle and load; the handover checks only the parcels given for this "
            + "vehicle")
    void scanningAVehicle() {
        DispatchLoad load = vehicle();
        UUID s1 = UUID.randomUUID();
        DispatchLoad.ShipmentFacts shipment = ftl(s1, null);
        assertThat(load.addShipment(shipment, DISPATCHER, NOW)).isTrue();
        assertThat(code(() -> load.addShipment(ftl(UUID.randomUUID(), "LD-OTHER"), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.SHIPMENT_ON_ANOTHER_LOAD);
        DispatchLoad loading = TripAssignments.loading(load, "51C-1", DRIVER, "WB-0001", DISPATCHER, NOW);
        UUID mine = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();
        Throwable wrong = catchThrowable(() -> loading.scan(UUID.randomUUID(), placed(theirs, shipment,
                new DispatchLoad.Placement(false, "LP-1", 2, "LD-20261022-0002")), DISPATCHER, NOW));
        assertThat(((BusinessException) wrong).errorCode()).isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(wrong.getMessage()).contains("vehicle 2").contains("LD-20261022-0002");
        assertThat(((BusinessException) wrong).fieldErrors()).extracting(f -> f.field() + "=" + f.message())
                .contains("vehicleSeq=2", "loadCode=LD-20261022-0002");
        assertThat(((BusinessException) wrong).details()).containsEntry("planCode", "LP-1")
                .containsEntry("vehicleSeq", 2).containsEntry("loadCode", "LD-20261022-0002")
                .containsEntry("packageStatus", "SEALED");
        assertThat(code(() -> loading.scan(UUID.randomUUID(), placed(theirs, shipment,
                new DispatchLoad.Placement(false, null, null, null)), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(loading.scan(UUID.randomUUID(), placed(mine, shipment, HERE), DISPATCHER, NOW)).isTrue();
        // Only this vehicle's parcels are expected; the shipment's parcel on vehicle 2 is not.
        assertThat(loading.handOver(SIGNED, Map.of(s1, Set.of(mine)), DISPATCHER, NOW))
                .containsExactly(s1);
    }

    @Test
    @DisplayName("an order cancelled while its parcels are on board leaves the manifest; the scanned parcels are to be "
            + "unloaded and the handover is LOAD_UNLOAD_PENDING until they are; not scanned or not loading: nothing to "
            + "unload")
    void unloadingACancelledOrder() {
        DispatchLoad planned = vehicle();
        UUID doomed = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        planned.addShipment(ftl(doomed, null), DISPATCHER, NOW);
        planned.addShipment(ftl(kept, null), DISPATCHER, NOW);
        assertThat(planned.withdrawShipment(UUID.randomUUID(), "x", NOW)).isFalse();
        DispatchLoad load = TripAssignments.loading(planned, "51C-1", DRIVER, "WB-0001", DISPATCHER, NOW);
        UUID onBoard = UUID.randomUUID();
        UUID keptParcel = UUID.randomUUID();
        load.scan(UUID.randomUUID(), placed(onBoard, ftl(doomed, null), HERE), DISPATCHER, NOW);
        load.scan(UUID.randomUUID(), placed(keptParcel, ftl(kept, null), HERE), DISPATCHER, NOW);

        assertThat(load.withdrawShipment(doomed, "The order was cancelled", NOW)).isTrue();
        assertThat(load.withdrawShipment(doomed, "again", NOW)).isFalse();
        assertThat(load.activeShipments()).containsExactly(kept);
        assertThat(load.pendingUnloads()).singleElement().satisfies(u -> {
            assertThat(u.packageId()).isEqualTo(onBoard);
            assertThat(u.reason()).isEqualTo("The order was cancelled");
        });
        Map<UUID, Set<UUID>> parcels = Map.of(kept, Set.of(keptParcel));
        Throwable pending = catchThrowable(() -> load.handOver(SIGNED, parcels, DISPATCHER, NOW));
        assertThat(((BusinessException) pending).errorCode()).isEqualTo(ErrorCode.LOAD_UNLOAD_PENDING);
        assertThat(code(() -> load.confirmUnload(keptParcel, "PKG-K", DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(load.confirmUnload(onBoard, "PKG-D", DISPATCHER, NOW)).isTrue();
        assertThat(load.confirmUnload(onBoard, "PKG-D", DISPATCHER, NOW)).isFalse();
        assertThat(load.handOver(SIGNED, parcels, DISPATCHER, NOW)).containsExactly(kept);

        // Restored with its unloads.
        DispatchLoad back = DispatchLoad.restore(load.snapshot());
        assertThat(back.snapshot()).isEqualTo(load.snapshot());
        assertThat(back.unloads()).hasSize(1);

        // Assigned, not loading: nothing is on board, nothing to unload.
        DispatchLoad booked = vehicle();
        UUID s = UUID.randomUUID();
        booked.addShipment(ftl(s, null), DISPATCHER, NOW);
        TripAssignments.assign(booked, null, null, null, DISPATCHER, NOW);
        assertThat(booked.withdrawShipment(s, null, NOW)).isTrue();
        assertThat(booked.pendingUnloads()).isEmpty();
    }

    @Test
    @DisplayName("UNLOAD-DESIGN points 2, 4, 5, 7: a vehicle being loaded is cancelled under control - CANCELLED at once "
            + "with code, note, actor and time; its shipments leave the manifest; every scanned parcel is left locked "
            + "as a pending unload carrying the code, until scanned off or confirmed off without a scan (overridden, "
            + "note); an unload of a cancelled order keeps its own (no code) reason; again changes nothing")
    void cancelledUnderControl() {
        DispatchLoad planned = vehicle();
        UUID doomed = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        planned.addShipment(ftl(doomed, null), DISPATCHER, NOW);
        planned.addShipment(ftl(kept, null), DISPATCHER, NOW);
        assertThat(code(() -> planned.cancelControlled(UnloadReasonCode.XE_HONG, "axle", DISPATCHER, NOW)))
                .as("not loading: an assigned trip is unassigned or cancelled the plain way").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        DispatchLoad load = TripAssignments.loading(planned, "51C-1", null, "WB-0001", DISPATCHER, NOW);
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID p3 = UUID.randomUUID();
        load.scan(UUID.randomUUID(), placed(p1, ftl(doomed, null), HERE), DISPATCHER, NOW);
        load.scan(UUID.randomUUID(), placed(p2, ftl(kept, null), HERE), DISPATCHER, NOW);
        load.scan(UUID.randomUUID(), placed(p3, ftl(kept, null), HERE), DISPATCHER, NOW);
        load.withdrawShipment(doomed, "The order was cancelled", NOW);   // its parcel is to unload already (SCRUM-392)

        assertThat(code(() -> load.cancelControlled(null, "axle", DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(code(() -> load.cancelControlled(UnloadReasonCode.XE_HONG, " ", DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        Instant later = NOW.plusSeconds(60);
        assertThat(load.cancelControlled(UnloadReasonCode.XE_HONG, " the rear axle broke ", DISPATCHER, later)).isTrue();
        assertThat(load.status()).isEqualTo(LoadStatus.CANCELLED);
        assertThat(load.cancelReasonCode()).isEqualTo(UnloadReasonCode.XE_HONG);
        assertThat(load.snapshot().cancelReason()).isEqualTo("the rear axle broke");
        assertThat(load.snapshot().cancelledBy()).isEqualTo(DISPATCHER);
        assertThat(load.snapshot().cancelledAt()).isEqualTo(later);
        assertThat(load.activeShipments()).isEmpty();
        assertThat(load.activeParcels()).isEmpty();
        assertThat(load.pendingUnloads()).extracting(DispatchLoad.Unload::packageId)
                .containsExactlyInAnyOrder(p1, p2, p3);
        assertThat(load.pendingUnloads()).filteredOn(u -> u.packageId().equals(p1)).singleElement().satisfies(u -> {
            assertThat(u.reasonCode()).as("the cancelled order's parcel keeps its own reason").isNull();
            assertThat(u.reason()).isEqualTo("The order was cancelled");
        });
        assertThat(load.pendingUnloads()).filteredOn(u -> u.packageId().equals(p2)).singleElement().satisfies(u -> {
            assertThat(u.reasonCode()).isEqualTo(UnloadReasonCode.XE_HONG);
            assertThat(u.reason()).isEqualTo("the rear axle broke");
        });
        assertThat(load.cancelControlled(UnloadReasonCode.KHAC, "again", DISPATCHER, later)).isFalse();
        assertThat(load.cancelReasonCode()).isEqualTo(UnloadReasonCode.XE_HONG);

        // Scanned off (by the dispatcher), then one confirmed off without a scan (its label is damaged).
        assertThat(load.confirmUnload(p2, "PKG-2", DISPATCHER, later)).isTrue();
        UUID manager = UUID.randomUUID();
        assertThat(code(() -> load.confirmUnloadWithoutScan(UUID.randomUUID(), "PKG-X", null, manager, later)))
                .isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(load.confirmUnloadWithoutScan(p3, "PKG-3", " torn label ", manager, later)).isTrue();
        assertThat(load.confirmUnloadWithoutScan(p3, "PKG-3", "again", manager, later)).isFalse();
        assertThat(load.unloads()).filteredOn(u -> u.packageId().equals(p3)).singleElement().satisfies(u -> {
            assertThat(u.overridden()).isTrue();
            assertThat(u.overrideNote()).isEqualTo("torn label");
            assertThat(u.unloadedBy()).isEqualTo(manager);
        });
        assertThat(load.unloads()).filteredOn(u -> u.packageId().equals(p2)).singleElement()
                .satisfies(u -> assertThat(u.overridden()).isFalse());
        assertThat(load.pendingUnloads()).extracting(DispatchLoad.Unload::packageId).containsExactly(p1);
        // Nothing of the cancelled load is ever handed over, and it is restored with all of it.
        assertThat(code(() -> load.handOver(SIGNED, Map.of(), DISPATCHER, later)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(DispatchLoad.restore(load.snapshot()).snapshot()).isEqualTo(load.snapshot());
    }

    @Test
    @DisplayName("UNLOAD-DROP: a vehicle still PLANNED is dropped from its plan - CANCELLED with code, note, actor and "
            + "time, its shipments leave the manifest, nothing is locked (nothing was scanned); a code and a note are "
            + "required; a booked or loading vehicle is refused; again changes nothing")
    void droppedFromItsPlan() {
        DispatchLoad load = vehicle();
        UUID shipment = UUID.randomUUID();
        load.addShipment(ftl(shipment, null), DISPATCHER, NOW);
        assertThat(code(() -> load.dropFromPlan(null, "no truck", DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(code(() -> load.dropFromPlan(UnloadReasonCode.KHAC, "  ", DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(load.status()).isEqualTo(LoadStatus.PLANNED);

        Instant later = NOW.plusSeconds(60);
        assertThat(load.dropFromPlan(UnloadReasonCode.KHAC, " no truck is free ", DISPATCHER, later)).isTrue();
        assertThat(load.status()).isEqualTo(LoadStatus.CANCELLED);
        assertThat(load.cancelReasonCode()).isEqualTo(UnloadReasonCode.KHAC);
        assertThat(load.snapshot().cancelReason()).isEqualTo("no truck is free");
        assertThat(load.snapshot().cancelledBy()).isEqualTo(DISPATCHER);
        assertThat(load.snapshot().cancelledAt()).isEqualTo(later);
        assertThat(load.activeShipments()).isEmpty();
        assertThat(load.pendingUnloads()).isEmpty();
        assertThat(load.dropFromPlan(UnloadReasonCode.XE_HONG, "again", DISPATCHER, later)).isFalse();
        assertThat(load.cancelReasonCode()).isEqualTo(UnloadReasonCode.KHAC);
        assertThat(DispatchLoad.restore(load.snapshot()).cancelReasonCode()).isEqualTo(UnloadReasonCode.KHAC);

        DispatchLoad assigned = vehicle();
        TripAssignments.assign(assigned, "51C-1", null, null, DISPATCHER, NOW);
        assertThat(code(() -> assigned.dropFromPlan(UnloadReasonCode.KHAC, "x", DISPATCHER, NOW)))
                .as("an assigned vehicle is unassigned first").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        DispatchLoad loadingOfBefore = TripAssignments.loading(vehicle(), "51C-1", null, "WB-1", DISPATCHER, NOW);
        assertThat(code(() -> loadingOfBefore.dropFromPlan(UnloadReasonCode.KHAC, "x", DISPATCHER, NOW)))
                .as("a vehicle being loaded is cancelled under control").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
    }
    // ---- "Về kho" (09 BR-55; delivery round P4) ---------------------------------------------------------------------

    /** An assigned trip with one shipment, handed over at {@code NOW}. */
    private static DispatchLoad leftWithItsDriver() {
        DispatchLoad load = vehicle();
        UUID s1 = UUID.randomUUID();
        load.addShipment(ready(s1), DISPATCHER, NOW);
        TripAssignments.assign(load, "51C-1", "Tai", "0912000001", DISPATCHER, NOW);
        load.handOver(SIGNED, Map.of(s1, Set.of(UUID.randomUUID())), DISPATCHER, NOW);
        return load;
    }

    @Test
    @DisplayName("BR-55: a trip that left comes back COMPLETED - when, by whom, on behalf or not - once; it keeps its "
            + "parcels, crew and handover, is final (not handed over, cancelled or unassigned again), and survives "
            + "its snapshot")
    void backAtTheWarehouse() {
        DispatchLoad load = leftWithItsDriver();
        UUID driver = load.assignment().driverUserId();
        assertThat(load.completion()).isNull();
        assertThat(load.complete(driver, false, NOW.plusSeconds(3600))).isTrue();
        assertThat(load.status()).isEqualTo(LoadStatus.COMPLETED);
        assertThat(load.status().hasLeft()).isTrue();
        assertThat(load.status().holdsVehicleAndDriver()).as("the vehicle and the driver are free again").isFalse();
        assertThat(load.completion()).isEqualTo(new DispatchLoad.Completion(NOW.plusSeconds(3600), driver, false));
        assertThat(load.complete(DISPATCHER, true, NOW.plusSeconds(7200))).as("once").isFalse();
        assertThat(load.completion().by()).isEqualTo(driver);

        DispatchLoad.Snapshot back = load.snapshot();
        assertThat(back.completion()).isEqualTo(load.completion());
        assertThat(back.parcelCount()).as("the parcels it left with").isEqualTo(1);
        assertThat(back.assignment()).isNotNull();
        assertThat(DispatchLoad.restore(back).snapshot()).isEqualTo(back);

        assertThat(load.handOver(SIGNED, Map.of(), DISPATCHER, NOW)).as("a trip back answers as it is").isEmpty();
        assertThat(code(() -> load.cancel("x", DISPATCHER, NOW))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(code(() -> load.unassign("x", DISPATCHER, NOW))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
    }

    @Test
    @DisplayName("BR-55: only a trip that is out comes back (TRACKING_MILESTONE_LOAD_NOT_DISPATCHED); a trip of before, "
            + "with no driver on the app, only on the driver's behalf (q3, GT-16); never before it left")
    void onlyATripThatLeftComesBack() {
        DispatchLoad planned = vehicle();
        assertThat(code(() -> planned.complete(DISPATCHER, true, NOW)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED);
        DispatchLoad assigned = vehicle();
        TripAssignments.assign(assigned, "51C-2", "Tai", null, DISPATCHER, NOW);
        assertThat(code(() -> assigned.complete(DISPATCHER, true, NOW)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED);
        assertThat(assigned.status()).isEqualTo(LoadStatus.ASSIGNED);

        DispatchLoad ofBefore = loading();
        UUID s1 = UUID.randomUUID();
        ofBefore.addShipment(ready(s1), DISPATCHER, NOW);
        ofBefore.handOver(SIGNED, Map.of(s1, Set.of(UUID.randomUUID())), DISPATCHER, NOW);
        assertThat(ofBefore.assignment()).isNull();
        assertThat(code(() -> ofBefore.complete(DISPATCHER, false, NOW.plusSeconds(60))))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(ofBefore.status()).isEqualTo(LoadStatus.DISPATCHED);
        assertThat(ofBefore.complete(DISPATCHER, true, NOW.plusSeconds(60))).isTrue();
        assertThat(ofBefore.completion().onBehalf()).isTrue();

        DispatchLoad left = leftWithItsDriver();
        assertThat(catchThrowable(() -> left.complete(DISPATCHER, true, NOW.minusSeconds(1))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
