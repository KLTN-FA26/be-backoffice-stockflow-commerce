package com.stockflow.fulfillment.internal.domain;

import com.stockflow.support.Bookings;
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

    /** The driver every vehicle below is booked with. */
    private static final String DRIVER = "Le Van Lai";

    /** A plan's vehicle booked with its plate, waybill number and driver recorded, and being loaded. */
    private static DispatchLoad loading() {
        DispatchLoad load = vehicle();
        Bookings.book(load, "51C-123.45", DRIVER, null, "WB-0001", DISPATCHER, NOW);
        load.startLoading(DISPATCHER, NOW);
        return load;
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
    @DisplayName("waybill number (09 §4.4, BR-23; NC-2): the system's - asked for at the first booking only, kept while the "
            + "booking is replaced, voided with the cancelled booking (kept in its history) and never reused, required "
            + "to leave")
    void theWaybillNumber() {
        DispatchLoad load = vehicle();
        java.util.concurrent.atomic.AtomicInteger made = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<String> mint = () -> "SFC-HCM-261022-00" + made.incrementAndGet() + "-0";
        assertThat(load.waybillNo()).isNull();
        assertThat(load.book("51C-1", "Tai", "0900", null, DISPATCHER, NOW, null, mint)).isTrue();
        assertThat(load.waybillNo()).isEqualTo("SFC-HCM-261022-001-0");
        // Booked again with other details: replaced, the number is the vehicle's and stays; nobody is asked for another.
        assertThat(load.book("51C-2", "Tai", "0900", "morning", DISPATCHER, NOW, null, mint)).isTrue();
        assertThat(load.waybillNo()).isEqualTo("SFC-HCM-261022-001-0");
        assertThat(load.snapshot().bookingNote()).isEqualTo("morning");
        assertThat(made).hasValue(1);
        // The same details again change nothing.
        assertThat(load.book("51C-2", "Tai", "0900", " morning ", DISPATCHER, NOW, null, mint)).isFalse();
        assertThat(made).hasValue(1);

        assertThat(load.cancelBooking("the truck is not coming", DISPATCHER, NOW)).isTrue();
        assertThat(load.waybillNo()).isNull();
        assertThat(load.snapshot().bookingNote()).isNull();
        assertThat(load.takeCancelledBookings()).singleElement().satisfies(b -> {
            assertThat(b.waybillNo()).isEqualTo("SFC-HCM-261022-001-0");
            assertThat(b.bookingNote()).isEqualTo("morning");
        });
        // The next booking is a new one, with a number of its own.
        assertThat(load.book("51C-2", "Tai", "0900", null, DISPATCHER, NOW, null, mint)).isTrue();
        assertThat(load.waybillNo()).isEqualTo("SFC-HCM-261022-002-0");

        // A booking made before the system made numbers has none: it is given one when booked again - even with the
        // same details - and without it the vehicle does not leave.
        DispatchLoad old = withoutNumber(load);
        assertThat(old.waybillNo()).isNull();
        UUID s1 = UUID.randomUUID();
        UUID parcel = UUID.randomUUID();
        old.addShipment(ftl(s1, null), DISPATCHER, NOW);
        old.startLoading(DISPATCHER, NOW);
        old.scan(UUID.randomUUID(), placed(parcel, ftl(s1, null), HERE), DISPATCHER, NOW);
        assertThat(code(() -> old.handOver(SIGNED, Map.of(s1, Set.of(parcel)), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.LOAD_WAYBILL_MISSING);
        DispatchLoad sameDetails = withoutNumber(load);
        assertThat(sameDetails.book("51C-2", "Tai", "0900", null, DISPATCHER, NOW, null, mint)).isTrue();
        assertThat(sameDetails.waybillNo()).isEqualTo("SFC-HCM-261022-003-0");

        // Nothing here types a number; once the vehicle left the number is on the signed documents and stays.
        DispatchLoad left = vehicle();
        left.addShipment(ftl(s1, null), DISPATCHER, NOW);
        left.book("51C-1", "Tai", "0900", null, DISPATCHER, NOW, null, () -> "SFC-HCM-261022-009-6");
        left.startLoading(DISPATCHER, NOW);
        left.scan(UUID.randomUUID(), placed(parcel, ftl(s1, null), HERE), DISPATCHER, NOW);
        assertThat(left.handOver(SIGNED, Map.of(s1, Set.of(parcel)), DISPATCHER, NOW)).containsExactly(s1);
        assertThat(DispatchLoad.restore(left.snapshot()).waybillNo()).isEqualTo("SFC-HCM-261022-009-6");
    }

    @Test
    @DisplayName("WF4-DRIVER: a load with no driver name is not handed over (LOAD_DRIVER_MISSING); typed, the driver "
            + "lets it go")
    void noDriverNoHandover() {
        DispatchLoad load = vehicle();
        UUID s1 = UUID.randomUUID();
        UUID parcel = UUID.randomUUID();
        load.addShipment(ftl(s1, null), DISPATCHER, NOW);
        Bookings.book(load, "51C-1", null, null, "WB-1", DISPATCHER, NOW);
        load.startLoading(DISPATCHER, NOW);
        load.scan(UUID.randomUUID(), placed(parcel, ftl(s1, null), HERE), DISPATCHER, NOW);
        Map<UUID, Set<UUID>> parcels = Map.of(s1, Set.of(parcel));

        assertThat(code(() -> load.handOver(SIGNED, parcels, DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.LOAD_DRIVER_MISSING);
        assertThat(load.status()).isEqualTo(LoadStatus.LOADING);
        assertThat(load.snapshot().driverName()).isNull();

        assertThat(load.recordDriver(" Tài xế Hùng ", null)).isTrue();
        assertThat(load.handOver(SIGNED, parcels, DISPATCHER, NOW)).containsExactly(s1);
        assertThat(load.snapshot().driverName()).isEqualTo("Tài xế Hùng");
    }

    @Test
    @DisplayName("WF4-DRIVER: the driver is typed on a booked or loading vehicle (name required, phone kept when left "
            + "out, same values: no change, the waybill number untouched); with no vehicle booked, cancelled or once "
            + "it left, it is refused")
    void theDriverByHand() {
        DispatchLoad load = vehicle();
        assertThat(code(() -> load.recordDriver("Tài", null))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);

        Bookings.book(load, null, null, null, "AHA-1", DISPATCHER, NOW);
        assertThat(code(() -> load.recordDriver(" ", "0900"))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(code(() -> load.recordDriver(null, "0900"))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(load.recordDriver(" Tài ", "0900")).isTrue();
        assertThat(load.recordDriver("Tài", "0900")).isFalse();
        assertThat(load.recordDriver("Tài", null)).isFalse();
        assertThat(load.recordDriver("Hùng", null)).isTrue();
        assertThat(load.snapshot().driverName()).isEqualTo("Hùng");
        assertThat(load.snapshot().driverPhone()).isEqualTo("0900");
        assertThat(load.snapshot().waybillNo()).isEqualTo("AHA-1");

        load.startLoading(DISPATCHER, NOW);
        assertThat(load.recordDriver("Tài", null)).isTrue();

        DispatchLoad cancelled = vehicle();
        cancelled.cancel("Plan reopened", DISPATCHER, NOW);
        assertThat(code(() -> cancelled.recordDriver("Tài", null))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);

        // Once the vehicle left, the driver is on its signed manifest.
        DispatchLoad left = vehicle();
        UUID s1 = UUID.randomUUID();
        UUID parcel = UUID.randomUUID();
        left.addShipment(ftl(s1, null), DISPATCHER, NOW);
        Bookings.book(left, "51C-1", "Tài", null, "WB-1", DISPATCHER, NOW);
        left.startLoading(DISPATCHER, NOW);
        left.scan(UUID.randomUUID(), placed(parcel, ftl(s1, null), HERE), DISPATCHER, NOW);
        left.handOver(SIGNED, Map.of(s1, Set.of(parcel)), DISPATCHER, NOW);
        assertThat(code(() -> left.recordDriver("Hùng", null))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(left.snapshot().driverName()).isEqualTo("Tài");
    }

    @Test
    @DisplayName("handover: nothing on it LOAD_EMPTY, no plate LOAD_PLATE_MISSING, a shipment with no parcel placed on "
            + "the vehicle PACKAGE_NOT_READY; nobody scanned anything and nothing is signed in the system; a shipment "
            + "withdrawn from the manifest lets the rest go; package_count is the parcels placed; again: nothing changes")
    void theHandover() {
        DispatchLoad empty = loading();
        assertThat(code(() -> empty.handOver(SIGNED, Map.of(), DISPATCHER, NOW))).isEqualTo(ErrorCode.LOAD_EMPTY);

        DispatchLoad noPlate = vehicle();
        UUID only = UUID.randomUUID();
        noPlate.addShipment(ready(only), DISPATCHER, NOW);
        Bookings.book(noPlate, null, DRIVER, null, "WB-0001", DISPATCHER, NOW);
        noPlate.startLoading(DISPATCHER, NOW);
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
    @DisplayName("PLANNED -> booked (again: replaced; same: no-op) -> booking cancelled with a reason back to PLANNED "
            + "-> booked -> LOADING; loading before booking, booking or cancelling the booking once loading are "
            + "INVALID_LOAD_TRANSITION")
    void bookingAndLoading() {
        DispatchLoad load = vehicle();
        assertThat(code(() -> load.startLoading(DISPATCHER, NOW))).isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(load.cancelBooking("nothing booked", DISPATCHER, NOW)).isFalse();
        assertThat(Bookings.book(load, "51C-1", "Tai", null, DISPATCHER, NOW)).isTrue();
        assertThat(load.status()).isEqualTo(LoadStatus.VEHICLE_BOOKED);
        assertThat(Bookings.book(load, "51C-1", "Tai", null, DISPATCHER, NOW)).isFalse();
        // The booking's details are replaced before loading (a driver or a truck changes): no cancellation needed.
        assertThat(Bookings.book(load, "51C-2", null, null, DISPATCHER, NOW)).isTrue();
        assertThat(load.snapshot().vehiclePlate()).isEqualTo("51C-2");
        assertThat(code(() -> load.cancelBooking(" ", DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(load.cancelBooking("the truck has no driver", DISPATCHER, NOW)).isTrue();
        DispatchLoad.Snapshot cancelled = load.snapshot();
        assertThat(cancelled.status()).isEqualTo(LoadStatus.PLANNED);
        assertThat(cancelled.waybillNo()).isNull();
        assertThat(cancelled.vehiclePlate()).isNull();
        assertThat(cancelled.bookedAt()).isNull();
        assertThat(cancelled.bookingCancelReason()).isEqualTo("the truck has no driver");

        assertThat(Bookings.book(load, null, null, null, DISPATCHER, NOW)).isTrue();
        assertThat(load.startLoading(DISPATCHER, NOW)).isTrue();
        assertThat(load.startLoading(DISPATCHER, NOW)).isFalse();
        assertThat(load.status()).isEqualTo(LoadStatus.LOADING);
        assertThat(code(() -> load.cancelBooking("too late", DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        assertThat(code(() -> Bookings.book(load, null, null, null, DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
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
        Bookings.book(load, "51C-1", DRIVER, null, "WB-0001", DISPATCHER, NOW);
        load.startLoading(DISPATCHER, NOW);
        UUID mine = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();
        Throwable wrong = catchThrowable(() -> load.scan(UUID.randomUUID(), placed(theirs, shipment,
                new DispatchLoad.Placement(false, "LP-1", 2, "LD-20261022-0002")), DISPATCHER, NOW));
        assertThat(((BusinessException) wrong).errorCode()).isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(wrong.getMessage()).contains("vehicle 2").contains("LD-20261022-0002");
        assertThat(((BusinessException) wrong).fieldErrors()).extracting(f -> f.field() + "=" + f.message())
                .contains("vehicleSeq=2", "loadCode=LD-20261022-0002");
        assertThat(((BusinessException) wrong).details()).containsEntry("planCode", "LP-1")
                .containsEntry("vehicleSeq", 2).containsEntry("loadCode", "LD-20261022-0002")
                .containsEntry("packageStatus", "SEALED");
        assertThat(code(() -> load.scan(UUID.randomUUID(), placed(theirs, shipment,
                new DispatchLoad.Placement(false, null, null, null)), DISPATCHER, NOW)))
                .isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        assertThat(load.scan(UUID.randomUUID(), placed(mine, shipment, HERE), DISPATCHER, NOW)).isTrue();
        // Only this vehicle's parcels are expected; the shipment's parcel on vehicle 2 is not.
        assertThat(load.handOver(SIGNED, Map.of(s1, Set.of(mine)), DISPATCHER, NOW))
                .containsExactly(s1);
    }

    @Test
    @DisplayName("an order cancelled while its parcels are on board leaves the manifest; the scanned parcels are to be "
            + "unloaded and the handover is LOAD_UNLOAD_PENDING until they are; not scanned or not loading: nothing to "
            + "unload")
    void unloadingACancelledOrder() {
        DispatchLoad load = vehicle();
        UUID doomed = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        load.addShipment(ftl(doomed, null), DISPATCHER, NOW);
        load.addShipment(ftl(kept, null), DISPATCHER, NOW);
        assertThat(load.withdrawShipment(UUID.randomUUID(), "x", NOW)).isFalse();
        Bookings.book(load, "51C-1", DRIVER, null, "WB-0001", DISPATCHER, NOW);
        load.startLoading(DISPATCHER, NOW);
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

        // Booked but not loading: nothing is on board, nothing to unload.
        DispatchLoad booked = vehicle();
        UUID s = UUID.randomUUID();
        booked.addShipment(ftl(s, null), DISPATCHER, NOW);
        Bookings.book(booked, null, null, null, DISPATCHER, NOW);
        assertThat(booked.withdrawShipment(s, null, NOW)).isTrue();
        assertThat(booked.pendingUnloads()).isEmpty();
    }

    @Test
    @DisplayName("UNLOAD-DESIGN points 2, 4, 5, 7: a vehicle being loaded is cancelled under control - CANCELLED at once "
            + "with code, note, actor and time; its shipments leave the manifest; every scanned parcel is left locked "
            + "as a pending unload carrying the code, until scanned off or confirmed off without a scan (overridden, "
            + "note); an unload of a cancelled order keeps its own (no code) reason; again changes nothing")
    void cancelledUnderControl() {
        DispatchLoad load = vehicle();
        UUID doomed = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        load.addShipment(ftl(doomed, null), DISPATCHER, NOW);
        load.addShipment(ftl(kept, null), DISPATCHER, NOW);
        assertThat(code(() -> load.cancelControlled(UnloadReasonCode.XE_HONG, "axle", DISPATCHER, NOW)))
                .as("not loading yet: the booking is cancelled the plain way").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        Bookings.book(load, "51C-1", null, null, DISPATCHER, NOW);
        load.startLoading(DISPATCHER, NOW);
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

        DispatchLoad booked = vehicle();
        Bookings.book(booked, "51C-1", null, null, DISPATCHER, NOW);
        assertThat(code(() -> booked.dropFromPlan(UnloadReasonCode.KHAC, "x", DISPATCHER, NOW)))
                .as("a booked vehicle has its booking cancelled first").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        booked.startLoading(DISPATCHER, NOW);
        assertThat(code(() -> booked.dropFromPlan(UnloadReasonCode.KHAC, "x", DISPATCHER, NOW)))
                .as("a vehicle being loaded is cancelled under control").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
    }
}
