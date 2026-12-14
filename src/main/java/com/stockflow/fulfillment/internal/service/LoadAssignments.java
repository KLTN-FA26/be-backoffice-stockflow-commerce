package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DriverProfileJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadAssignmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DriverProfileJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadAssignmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffAccount;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Who may drive a trip and with what (kltn-docs 09 §4.2 step 6, BR-42, BR-48, BR-49; XR-2; owner decisions q2, q3, q5):
 * the checks of an assignment, the candidates of the form, the check again at the handover, and the trip's history.
 * Runs in its caller's transaction, under the trip's row lock the caller holds.
 *
 * <p>A vehicle is eligible when it belongs to the trip's warehouse, is of the vehicle type the plan put the trip on, and
 * is AVAILABLE; a driver when their profile is at the trip's warehouse and ACTIVE and the account is still an ACTIVE
 * DRIVER assigned to that warehouse (a profile "Lệch kho" is not given a trip, q5). Neither may be on another trip that
 * is ASSIGNED or DISPATCHED (q3). The table says the same of what lives in its schema
 * ({@code tg_dispatch_load_assignment}, {@code uk_dispatch_load_*_on_trip}); the account spans {@code identity} and is
 * checked here only, through {@code identity :: api}, as {@link DriverService} does.</p>
 */
@Component
class LoadAssignments {

    /** The statuses of a trip that holds its vehicle and driver (09 BR-49, q3). */
    static final List<LoadStatus> ON_TRIP = List.of(LoadStatus.ASSIGNED, LoadStatus.DISPATCHED);
    private static final String DRIVER_ROLE = Role.DRIVER.authority();

    private final VehicleJpaRepository vehicles;
    private final DriverProfileJpaRepository profiles;
    private final DispatchLoadJpaRepository loads;
    private final LoadAssignmentJpaRepository history;
    private final IdentityService identity;
    private final AvailableDrivers availableDrivers;

    LoadAssignments(VehicleJpaRepository vehicles, DriverProfileJpaRepository profiles, DispatchLoadJpaRepository loads,
                    LoadAssignmentJpaRepository history, IdentityService identity, AvailableDrivers availableDrivers) {
        this.availableDrivers = availableDrivers;
        this.vehicles = vehicles;
        this.profiles = profiles;
        this.loads = loads;
        this.history = history;
        this.identity = identity;
    }

    /**
     * The crew picked for {@code trip}, checked: the vehicle with its plate, the driver with the account's name and the
     * profile's phone - what the assignment copies onto the trip (q2).
     *
     * @param planTypeId the vehicle type the trip's plan vehicle is
     * @throws BusinessException {@code VALIDATION_FAILED} (no vehicle or driver named), {@code LOAD_VEHICLE_NOT_ELIGIBLE},
     *         {@code LOAD_VEHICLE_BUSY}, {@code LOAD_DRIVER_NOT_ELIGIBLE}, {@code LOAD_DRIVER_BUSY}
     */
    DispatchLoad.Crew requireEligible(DispatchLoadJpaEntity trip, UUID planTypeId, UUID vehicleId, UUID driverUserId) {
        List<FieldError> missing = new java.util.ArrayList<>();
        if (vehicleId == null) {
            missing.add(FieldError.of("vehicleId", "required"));
        }
        if (driverUserId == null) {
            missing.add(FieldError.of("driverUserId", "required"));
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "An assignment names a vehicle and a driver",
                    missing);
        }
        VehicleJpaEntity vehicle = vehicles.findById(vehicleId).orElse(null);
        if (vehicle == null || !trip.getWarehouseId().equals(vehicle.getWarehouseId())
                || !Objects.equals(planTypeId, vehicle.getVehicleTypeId())
                || !Vehicles.AVAILABLE.equals(vehicle.getStatus())) {
            throw new BusinessException(ErrorCode.LOAD_VEHICLE_NOT_ELIGIBLE, vehicle == null
                    ? "No vehicle " + vehicleId
                    : ("Vehicle %s is not an AVAILABLE vehicle of trip %s's warehouse and of the type its plan put it on")
                    .formatted(vehicle.getPlate(), trip.getCode()), List.of(FieldError.of("vehicleId",
                    String.valueOf(vehicleId))));
        }
        busyElsewhere(loads.findByVehicleIdInAndStatusIn(List.of(vehicleId), ON_TRIP), trip).ifPresent(other -> {
            throw new BusinessException(ErrorCode.LOAD_VEHICLE_BUSY, "Vehicle %s is on trip %s".formatted(
                    vehicle.getPlate(), other.getCode()), List.of(FieldError.of("vehicleId", String.valueOf(vehicleId))),
                    Map.of("loadId", other.getId().toString(), "loadCode", other.getCode()));
        });
        DriverProfileJpaEntity profile = profiles.findByUserId(driverUserId).orElse(null);
        StaffAccount account = requireDriverEligible(trip, profile, driverUserId);
        busyElsewhere(loads.findByDriverUserIdInAndStatusIn(List.of(driverUserId), ON_TRIP), trip).ifPresent(other -> {
            throw new BusinessException(ErrorCode.LOAD_DRIVER_BUSY, "Driver %s is on trip %s".formatted(
                    account.displayName(), other.getCode()), List.of(FieldError.of("driverUserId",
                    String.valueOf(driverUserId))), Map.of("loadId", other.getId().toString(), "loadCode",
                    other.getCode()));
        });
        return new DispatchLoad.Crew(vehicle.getId(), vehicle.getPlate(), driverUserId, account.displayName(),
                profile.getPhone());
    }

    /**
     * At the handover (BR-23; contract P2): the trip's driver may still drive it - the System Admin may have taken the
     * warehouse off the account, or the account was stopped, after the assignment. A trip of before (no driver
     * account) is not checked.
     *
     * @throws BusinessException {@code LOAD_DRIVER_NOT_ELIGIBLE}
     */
    void requireDriverStillEligible(DispatchLoadJpaEntity trip) {
        UUID driverUserId = trip.getDriverUserId();
        if (driverUserId != null) {
            requireDriverEligible(trip, profiles.findByUserId(driverUserId).orElse(null), driverUserId);
        }
    }

    /**
     * Whether the trip's assigned driver would pass the handover's check now (the screen's
     * {@code missingForPack DRIVER_NOT_ELIGIBLE}); true for a trip with no driver account (of before). The same rule
     * as {@link #requireDriverStillEligible}, without throwing; one trip, so one identity read - the list asks
     * nothing.
     */
    boolean driverStillEligible(DispatchLoadJpaEntity trip) {
        UUID driverUserId = trip.getDriverUserId();
        if (driverUserId == null) {
            return true;
        }
        DriverProfileJpaEntity profile = profiles.findByUserId(driverUserId).orElse(null);
        return eligible(trip, profile, identity.staffAccounts(List.of(driverUserId)).get(driverUserId), driverUserId);
    }

    /** The one rule: profile ACTIVE at the trip's warehouse, account an ACTIVE DRIVER still assigned to it. */
    private boolean eligible(DispatchLoadJpaEntity trip, DriverProfileJpaEntity profile, StaffAccount account,
                             UUID driverUserId) {
        return profile != null && trip.getWarehouseId().equals(profile.getWarehouseId())
                && Drivers.ACTIVE.equals(profile.getStatus()) && account != null && account.active()
                && account.warehouseIds().contains(trip.getWarehouseId())
                && identity.isActiveUserWithAnyRole(driverUserId, DRIVER_ROLE);
    }

    private StaffAccount requireDriverEligible(DispatchLoadJpaEntity trip, DriverProfileJpaEntity profile,
                                               UUID driverUserId) {
        StaffAccount account = identity.staffAccounts(List.of(driverUserId)).get(driverUserId);
        if (!eligible(trip, profile, account, driverUserId)) {
            throw new BusinessException(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE, ("Driver %s has no ACTIVE profile at trip "
                    + "%s's warehouse, or the account is no longer an active driver of it").formatted(
                    account == null ? driverUserId : account.displayName(), trip.getCode()),
                    List.of(FieldError.of("driverUserId", String.valueOf(driverUserId))));
        }
        return account;
    }

    /** The first trip other than {@code trip} in {@code holding}. */
    private static java.util.Optional<DispatchLoadJpaEntity> busyElsewhere(List<DispatchLoadJpaEntity> holding,
                                                                          DispatchLoadJpaEntity trip) {
        return holding.stream().filter(l -> !l.getId().equals(trip.getId())).findFirst();
    }

    /** A vehicle of the form: AVAILABLE, of the trip's warehouse and type; busy when on another trip not back. */
    record VehicleCandidate(UUID vehicleId, String plate, String status, UUID busyLoadId, String busyLoadCode) { }

    /** A driver of the form: ACTIVE at the trip's warehouse, account active and assigned; busy as above. */
    record DriverCandidate(UUID userId, String name, String phone, String licenseClass, UUID busyLoadId,
                           String busyLoadCode) { }

    /** The vehicles the form offers for {@code trip}, by plate; the trip's own vehicle is not busy. */
    List<VehicleCandidate> vehicles(DispatchLoadJpaEntity trip, UUID planTypeId) {
        if (planTypeId == null) {
            return List.of();
        }
        List<VehicleJpaEntity> found = vehicles.findByWarehouseIdAndVehicleTypeIdAndStatusOrderByPlateAsc(
                trip.getWarehouseId(), planTypeId, Vehicles.AVAILABLE);
        Map<UUID, DispatchLoadJpaEntity> busy = found.isEmpty() ? Map.of()
                : loads.findByVehicleIdInAndStatusIn(found.stream().map(VehicleJpaEntity::getId).toList(), ON_TRIP)
                .stream().filter(l -> !l.getId().equals(trip.getId()))
                .collect(Collectors.toMap(DispatchLoadJpaEntity::getVehicleId, Function.identity(), (a, b) -> a));
        return found.stream().map(v -> {
            DispatchLoadJpaEntity other = busy.get(v.getId());
            return new VehicleCandidate(v.getId(), v.getPlate(), v.getStatus(), other == null ? null : other.getId(),
                    other == null ? null : other.getCode());
        }).toList();
    }

    /** The drivers the form offers for {@code trip}, by name; the trip's own driver is not busy. */
    List<DriverCandidate> drivers(DispatchLoadJpaEntity trip) {
        Set<UUID> available = new HashSet<>(availableDrivers.at(trip.getWarehouseId()));
        if (available.isEmpty()) {
            return List.of();
        }
        List<DriverProfileJpaEntity> eligible = profiles.findByWarehouseIdAndStatus(trip.getWarehouseId(),
                Drivers.ACTIVE).stream().filter(p -> available.contains(p.getUserId())).toList();
        Map<UUID, StaffAccount> accounts = identity.staffAccounts(available);
        Map<UUID, DispatchLoadJpaEntity> busy = eligible.isEmpty() ? Map.of()
                : loads.findByDriverUserIdInAndStatusIn(eligible.stream().map(DriverProfileJpaEntity::getUserId)
                        .toList(), ON_TRIP).stream().filter(l -> !l.getId().equals(trip.getId()))
                .collect(Collectors.toMap(DispatchLoadJpaEntity::getDriverUserId, Function.identity(), (a, b) -> a));
        return eligible.stream().map(p -> {
            DispatchLoadJpaEntity other = busy.get(p.getUserId());
            return new DriverCandidate(p.getUserId(), accounts.get(p.getUserId()).displayName(), p.getPhone(),
                    p.getLicenseClass(), other == null ? null : other.getId(), other == null ? null : other.getCode());
        }).sorted(Comparator.comparing(DriverCandidate::name, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(DriverCandidate::userId)).toList();
    }

    /** One line of a trip's history, with who acted by name. */
    record Entry(UUID id, String action, UUID vehicleId, String vehiclePlate, UUID driverUserId, String driverName,
                 String driverPhone, String note, String reason, UUID actedBy, String actedByName,
                 java.time.Instant actedAt) { }

    /** The trip's assignments and unassignments, newest first. */
    List<Entry> history(UUID loadId) {
        List<LoadAssignmentJpaEntity> rows = history.findByLoadIdOrderByActedAtDescIdDesc(loadId);
        Set<UUID> people = rows.stream().map(LoadAssignmentJpaEntity::getActedBy).collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return rows.stream().map(r -> new Entry(r.getId(), r.getAction().name(), r.getVehicleId(), r.getVehiclePlate(),
                r.getDriverUserId(), r.getDriverName(), r.getDriverPhone(), r.getNote(), r.getReason(), r.getActedBy(),
                names.get(r.getActedBy()), r.getActedAt())).toList();
    }

    /** The display names of whoever assigned these trips, read once. */
    Map<UUID, String> assignerNames(Collection<DispatchLoadJpaEntity> trips) {
        Set<UUID> people = new HashSet<>();
        trips.stream().map(DispatchLoadJpaEntity::getAssignedBy).filter(Objects::nonNull).forEach(people::add);
        return people.isEmpty() ? Map.of() : identity.displayNames(people);
    }
}
